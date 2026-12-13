package com.dayforge.data.repository

import android.database.Cursor
import androidx.room.withTransaction
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.dayforge.data.local.businessDate
import com.dayforge.data.local.entity.CompletionEntity
import com.dayforge.data.local.entity.HabitEntity
import com.dayforge.data.model.HabitSchedule
import com.dayforge.data.model.HabitType
import com.dayforge.domain.service.ActivityRateCalculator
import com.dayforge.util.DateTimeUtils
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** The real account coordinator and file Room; never a synthetic widget-cache authority. */
@RunWith(AndroidJUnit4::class)
class LegacyActivityRateRefresherTest : NextCoreRequestFixture() {
    private val fault = SyncConflictNativeFault()
    init { storage.isolatedBuilder = { buildDiagnosticFaultDatabase(it, fault, storage.queryCallback) } }

    private fun refresher() = LegacyActivityRateRefresher(db, tokens, sessions)
    private suspend fun proof() = db.withTransaction { nextRestartDatabaseProof(db) }
    private suspend fun legacy(name: String, created: Long = millis): HabitEntity {
        val row = HabitEntity(name = name, habitType = HabitType.CHECK_IN, iconResId = 1,
            colorHex = "#123456", schedule = HabitSchedule.Daily, createdAt = created,
            activityRate = 7, activityRateUpdatedAt = 1L)
        return row.copy(id = db.habitDao().insert(row))
    }

    @Test fun legacyRefreshPreservesTypedPlansFactsAndQueuesIncludingPartiallyInitializedRows() = runBlocking<Unit> {
        val row = legacy("Legacy cache")
        val day = DateTimeUtils.startOfDayMillis()
        db.completionDao().insert(CompletionEntity(habitId = row.id, date = day))
        val partial = habit.copy(id = 0, uuid = id(60), name = "Partial typed", appearance = null,
            activityRate = 4, activityRateUpdatedAt = 1L)
        val partialId = db.habitDao().insert(partial)
        val evidence = CountConsumerReadFixtureAssertions(db, tokens, sessions)
        val before = evidence.capture()
        val dates = db.completionDao().getByHabitOnce(row.id).map { it.businessDate }
        refresher().refresh()
        val saved = requireNotNull(db.habitDao().getHabitById(row.id))
        assertEquals(ActivityRateCalculator.calculate(row.schedule, row.createdAt, dates), saved.activityRate)
        assertTrue(saved.activityRateUpdatedAt > row.activityRateUpdatedAt)
        assertEquals(row, saved.copy(activityRate = row.activityRate, activityRateUpdatedAt = row.activityRateUpdatedAt))
        assertEquals(partial.copy(id = partialId), db.habitDao().getHabitById(partialId))

        // One real UPDATE invalidates trust once. Preserve even the other columns of that
        // habit and the original command root, as well as every source, queue and fact.
        fun integer(value: Long) = ConsumerNativeCell(Cursor.FIELD_TYPE_INTEGER, value)
        val control = before.getValue("count_trust_control").single()
        assertEquals(integer(1), control.getValue("id"))
        assertEquals(integer(1), control.getValue("dirty"))
        val generation = control.getValue("generation")
        assertEquals(Cursor.FIELD_TYPE_INTEGER, generation.type)
        val next = integer(Math.addExact(generation.value as Long, 1L))
        val habits = before.getValue("habits")
        val target = habits.single { it.getValue("id") == integer(row.id) }
        val updated = target + mapOf(
            "activityRate" to integer(saved.activityRate.toLong()),
            "activityRateUpdatedAt" to integer(saved.activityRateUpdatedAt)
        )
        val expected = before + mapOf(
            "habits" to habits.map { if (it === target) updated else it },
            "count_trust_control" to listOf(control + ("generation" to next))
        )
        val actual = evidence.capture()
        assertEquals(expected.keys, actual.keys)
        expected.forEach { (table, rows) -> assertEquals(table, rows, actual.getValue(table)) }
    }

    @Test fun loggedOutAndUnboundAuthenticationDoNotRefreshRetainedPersonalData() = runBlocking<Unit> {
        legacy("Retained account cache")
        tokens.clearTokens()
        val before = proof()
        refresher().refresh(); assertEquals(before, proof())
        // Deliberately no login/cache adoption: new authentication is not a local-data owner.
        tokens.saveTokens("synthetic-unbound", "synthetic-refresh", userId = id(50), isAdmin = false)
        refresher().refresh(); assertEquals(before, proof())
    }

    @Test fun lateCacheWriteFailureRollsBackEarlierUpdatesAndColdReopenRetainsOriginalState() = runBlocking<Unit> {
        val first = legacy("First refreshed", millis + 1)
        val second = legacy("Later failed", millis)
        val order = db.habitDao().getVisibleHabitsOnce().map { it.id }
        assertTrue(order.indexOf(first.id) < order.indexOf(second.id))
        val before = proof()
        fault.arm(SyncConflictNativeFault.Operation.LATE_RATE_UPDATE, second.id, earlierHabitId = first.id)
        fault.requireRejected(rejected { refresher().refresh() })
        assertEquals(before, proof())
        storage.reopen()
        fault.requireReleasedByReopen()
        assertEquals(before, proof())
    }

    @Test fun cancelledRefreshDuringAccountTransitionDoesNotWriteOrLeakItsJob() = runBlocking<Unit> {
        legacy("Queued refresh")
        val before = proof()
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val holder = launch(Dispatchers.IO) { sessions.exclusive { entered.complete(Unit); release.await() } }
        entered.await()
        val began = CompletableDeferred<Unit>()
        val update = launch(Dispatchers.IO) { began.complete(Unit); refresher().refresh() }
        try {
            began.await(); update.cancelAndJoin()
            assertEquals(before, proof())
        } finally { update.cancelAndJoin(); release.complete(Unit); holder.join() }
        assertTrue(update.isCancelled); assertTrue(holder.isCompleted)
    }
}
