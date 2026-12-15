package com.dayforge.data.repository

import android.os.SystemClock
import android.util.Log
import androidx.room.withTransaction
import com.dayforge.data.local.LocalSyncAccess
import com.dayforge.data.local.PhysicalDatabaseRule
import com.dayforge.data.local.entity.CompletionEntity
import com.dayforge.data.local.entity.SyncOutboxEntity
import com.dayforge.domain.model.initialChallengeRoundHead
import java.time.LocalDate
import java.time.ZoneId
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals

/** Independent fixture deadlines for the original 80-history case. The subsequent
 * 20 samples and cold reopen still have their original JUnit method deadline. */
internal class G0ActionHistoryStages(
    private val fixture: G0RecurringActionFixture,
    private val started: Long
) {
    val owner = SupervisorJob()
    private var running: Thread? = null
    private var prepared = 0
    private var readyAt: Long? = null

    fun register() = fixture.storage.ownRecoveryMethod(owner)

    fun prepare(block: suspend (Int, Int) -> Unit) {
        for (size in listOf(30, 20, 15, 15)) {
            val first = prepared + 1
            val last = prepared + size
            val start = SystemClock.elapsedRealtime()
            var returned = false
            var error: Throwable? = null
            val worker = Thread({
                try {
                    runBlocking(owner) {
                        ensureActive()
                        withTimeout(STAGE_MS) { block(first, last) }
                    }
                    returned = true
                } catch (failure: Throwable) {
                    error = failure
                }
            }, "G0-count-history-$first-$last").apply { isDaemon = true }
            Log.i(TAG, "prepare first=$first last=$last limit_ms=$STAGE_MS start_ms=$start")
            running = worker
            try {
                worker.start()
                val remaining = STAGE_MS - (SystemClock.elapsedRealtime() - start)
                if (remaining > 0L) worker.join(remaining)
                // Also stop the test when a native call ignores coroutine cancellation.
                check(!worker.isAlive && SystemClock.elapsedRealtime() - start <= STAGE_MS) {
                    "Original history $first..$last exceeded its independent preparation deadline"
                }
                error?.let { throw it }
                check(returned && owner.isActive && owner.children.none()) { "History stage did not drain" }
                running = null
                prepared = last
            } finally {
                if (worker.isAlive) worker.interrupt()
                Log.i(TAG, "prepare_end first=$first last=$last sealed=$prepared elapsed_ms=" +
                    (SystemClock.elapsedRealtime() - start))
            }
        }
        check(prepared == 80)
        readyAt = SystemClock.elapsedRealtime()
    }

    fun drain() {
        try {
            // The physical rule cancels and joins the registered owner with its own
            // drain timeout, even when JUnit interrupted runBlocking before child exit.
            runBlocking { fixture.storage.recoveryCleanup { } }
            check(owner.isCompleted)
            running?.let { worker ->
                worker.join(5_000L)
                check(!worker.isAlive) { "Original history worker did not stop" }
            }
        } catch (failure: Throwable) {
            PhysicalDatabaseRule.preserveProcessCleanupFailure(failure)
            throw failure
        }
    }

    fun report(terminal: Long, verified: Boolean) {
        Log.i(TAG, "journey history=80 prepared=$prepared preparation_ms=" +
            (readyAt?.let { it - started } ?: "incomplete") +
            " samples_and_cold_ms=" + (readyAt?.let { terminal - it } ?: "not_started") +
            " samples_and_cold_verified=$verified whole_elapsed_ms=" + (terminal - started))
    }

    private companion object {
        const val TAG = "G0FactHistory"
        const val STAGE_MS = 900_000L
    }
}

/** Read-only evidence of each handoff. No authorization is carried forward. */
internal class G0ActionHistoryPrefix(
    private val fixture: G0RecurringActionFixture,
    private val requests: NextCoreRequestStore
) {
    private data class Accepted(val fact: CompletionEntity, val journalDigest: String)
    private val database = fixture.db
    private val zone = ZoneId.systemDefault()
    private val day = LocalDate.now(zone)
    private val queue = mutableListOf<SyncOutboxEntity>()
    private var retained = emptyList<Accepted>()
    private lateinit var authority: LocalSyncAccess
    private lateinit var installation: String
    private lateinit var handoff: String

    suspend fun open() {
        fixture.sessions.exclusive {
            authority = fixture.access()
            installation = requireNotNull(fixture.tokens.registeredInstallationId())
            handoff = database.withTransaction {
                requireEmptyQueue()
                check(fixture.count("completions") == 0 && fixture.count("next_request_origins") == 0 &&
                    fixture.count("next_transmissions") == 0 && fixture.count("next_acceptances") == 0)
                checkpoint()
            }
            requireCurrent()
        }
    }

    private suspend fun requireCurrent(): LocalSyncAccess {
        check(fixture.db === database && database.isOpen)
        val current = fixture.access()
        check(current == authority && fixture.tokens.registeredInstallationId() == installation)
        check(zone == ZoneId.systemDefault() && day == LocalDate.now(zone)) { "History crossed its business day" }
        return current
    }

    private suspend fun checkpoint() = nextRestartDatabaseProof(database, only = setOf(
        "habits", "completions", "count_days", "next_request_origins", "next_transmissions",
        "next_acceptances", "sync_entity_state", "sync_outbox", "next_challenge_rounds",
        "next_challenge_births", "next_challenge_state", "count_trust_control", "count_trust_root"
    ))

    private fun requireEmptyQueue() {
        assertEquals(0, fixture.count("sync_outbox"))
        NextRequestSql.requireOutboxEnabled(database.openHelper.writableDatabase)
    }

    suspend fun requireContinuation(count: Int) {
        check(retained.size == count && queue.size == count)
        fixture.sessions.exclusive {
            requireCurrent()
            database.withTransaction {
                requireEmptyQueue()
                assertEquals("History handoff changed after $count receipts", handoff, checkpoint())
            }
            requireCurrent()
        }
    }

    fun append(index: Int, row: SyncOutboxEntity) {
        check(index == queue.size + 1 && row.referenceUuid == fixture.habit.uuid)
        check(queue.none { it.operationId == row.operationId || it.entityUuid == row.entityUuid || it.id == row.id })
        queue += row
    }

    suspend fun seal(count: Int) {
        check(queue.size == count && count > retained.size)
        fixture.sessions.exclusive {
            val access = requireCurrent()
            val (checked, snapshot) = database.withTransaction {
                requireEmptyQueue()
                for (table in listOf("completions", "next_request_origins", "next_transmissions",
                    "next_acceptances", "next_challenge_births")) {
                    assertEquals(table, count, fixture.count(table))
                }
                val facts = database.completionDao().getAllCompletionsOnce().sortedBy { it.id }
                assertEquals(count, facts.size)
                val births = database.nextChallengeDao().births().associateBy { it.entityUuid }
                val round = initialChallengeRoundHead(fixture.habit.uuid)
                val prefix = queue.mapIndexed { index, row ->
                    currentCoroutineContext().ensureActive()
                    val fact = facts[index]
                    check(fact.uuid == row.entityUuid && fact.habitId == fixture.habit.id &&
                        fact.habitUuid == fixture.habit.uuid && fact.value == 1)
                    val birth = births.getValue(fact.uuid)
                    check(birth.entityType == "activity_event" && birth.roundUuid == round.roundUuid)
                    val origin = requireNotNull(database.nextRequestDao().origin(NEXT_OPERATION, row.operationId))
                    check(origin.queueId == row.id && origin.sourceHash == NextRequestSql.sourceHash(row))
                    // Includes original transmission bytes, account, device, result and acceptance hashes.
                    val (operation, proof) = requests.recoveryAcceptedFactProof(access, row.operationId)
                    check(operation.operationId == row.operationId && operation.entityType == "activity_event" &&
                        operation.entityUuid == fact.uuid && "count_policy" in operation.payload)
                    Accepted(fact, proof)
                }
                check(prefix.take(retained.size) == retained) { "Previously accepted history changed" }
                prefix to checkpoint()
            }
            requireCurrent()
            retained = checked
            handoff = snapshot
        }
    }
}
