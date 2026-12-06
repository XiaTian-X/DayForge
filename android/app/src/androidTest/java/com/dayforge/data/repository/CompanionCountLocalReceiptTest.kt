package com.dayforge.data.repository

import androidx.room.withTransaction
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.dayforge.data.model.CheckInResult
import com.dayforge.domain.model.CountActionIdentity
import com.dayforge.domain.service.CheckInService
import com.dayforge.domain.service.CountLocalFact
import com.dayforge.domain.service.CommittedActionRefreshFailed
import com.dayforge.ui.CountCompanionReadFault
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Actual native COUNT writer and post-write service read; no recovery or button delivery is started here. */
@RunWith(AndroidJUnit4::class)
class CompanionCountLocalReceiptTest : NextObjectEditorFixture() {
    private val readFault = CountCompanionReadFault()
    init { storage.isolatedBuilder = { buildDiagnosticFaultDatabase(it, readFault) } }

    private suspend fun seedLegacy() {
        tokens.getOrCreateInstallationId()
        db.withTransaction {
            val sql = db.openHelper.writableDatabase
            sql.execSQL("UPDATE sync_control SET suppressOutbox=1 WHERE id=1")
            habit = habit.copy(appearance = null, planMetadata = null, completionPolicy = null)
            db.habitDao().update(habit)
            sql.execSQL("UPDATE sync_control SET suppressOutbox=0 WHERE id=1")
        }
    }

    @Test(timeout = 150_000) fun originalAddAndUndoAreObservedBeforeTheServiceReturnsWhileFloorAndHistoricalReplayAreSilent() = runBlocking<Unit> {
        seedLegacy()
        val repo = creatingHabits()
        val service = CheckInService(repo, db.completionDao(), db.timeLogDao())
        val reader = CountActionReader(db, tokens, sessions)
        val firstIdentity = reader.legacy(habit)
        suspend fun currentIdentity(): CountActionIdentity {
            // Each later gesture originates on the new row; the preceding write updates
            // its activity rate and timestamp. Keep the original habit and account pinned.
            val row = requireNotNull(db.habitDao().getVisibleHabitById(habit.id))
            assertEquals(habit.uuid, row.uuid)
            return reader.legacy(row).also { assertEquals(firstIdentity.session, it.session) }
        }
        val facts = mutableListOf<CountLocalFact>()
        val deliveryAtObservation = mutableListOf<String>()
        val observer: (CountLocalFact) -> Unit = { fact ->
            facts += fact
            db.openHelper.readableDatabase.query("SELECT delivery FROM count_command_status WHERE commandId=? AND execution='APPLIED'",
                arrayOf(fact.commandId)).use { row ->
                assertTrue(row.moveToFirst())
                deliveryAtObservation += row.getString(0)
                assertFalse(row.moveToNext())
            }
            // A failed optional renderer cannot turn a committed operation into a failed action.
            throw IllegalStateException("Fixture display failure")
        }
        val added = service.incrementCount(app, habit.id, firstIdentity, observer) as CheckInResult.Success
        val add = requireNotNull(added.command)
        assertEquals(listOf(add.commandId), facts.map { it.commandId })
        assertEquals(habit.uuid, facts.single().habitUuid)
        assertFalse(facts.single().undone)
        assertTrue(add.recorded)
        val replay = repo.resumeCountCommand(app, add.reference) as CountCommandRecovery.HistoricalCommitted
        assertEquals(add.commandId, replay.receipt.commandId)
        val unexpected = mutableListOf<CountLocalFact>()
        CountLocalFact.observe(unexpected::add, replay.receipt, habit.uuid, CountCommandRecords.Action.COUNT_ADD)
        CountLocalFact.observe(unexpected::add, add, habit.uuid, CountCommandRecords.Action.COUNT_UNDO)
        CountLocalFact.observe(unexpected::add, add, java.util.UUID.randomUUID().toString(), CountCommandRecords.Action.COUNT_ADD)
        CountLocalFact.observe(unexpected::add, null, habit.uuid, CountCommandRecords.Action.COUNT_ADD)
        assertTrue(unexpected.isEmpty())
        val stale = rejected { reader.legacy(habit) }
        assertEquals("COUNT_ACTIVITY_CHANGED", stale.message)
        val undone = service.decrementCount(app, habit.id, currentIdentity(), observer) as CheckInResult.Success
        val undo = requireNotNull(undone.command)
        assertTrue(undo.recorded)
        assertNotEquals(add.commandId, undo.commandId)
        assertEquals(listOf(add.commandId, undo.commandId), facts.map { it.commandId })
        assertTrue(facts.last().undone)
        assertEquals(listOf("FOLLOW_UP_PENDING", "RESULT_PENDING"), deliveryAtObservation)
        val floor = service.decrementCount(app, habit.id, currentIdentity(), observer) as CheckInResult.Success
        assertFalse(requireNotNull(floor.command).recorded)
        CountLocalFact.observe(unexpected::add, floor.command, habit.uuid, CountCommandRecords.Action.COUNT_UNDO)
        assertTrue(unexpected.isEmpty())
        assertEquals(2, facts.size)
        assertEquals(0, count("completions"))
        assertEquals(0, count("metric_logs"))
    }

    @Test(timeout = 150_000) fun theNativeProgressReadCanStillFailAfterTheOriginalLocalReceiptWasPublished() = runBlocking<Unit> {
        seedLegacy()
        val service = CheckInService(creatingHabits(), db.completionDao(), db.timeLogDao())
        val identity = CountActionReader(db, tokens, sessions).legacy(habit)
        val facts = mutableListOf<CountLocalFact>()
        try {
            service.incrementCount(app, habit.id, identity) { fact ->
                facts += fact
                readFault.arm(CountCompanionReadFault.At.PROGRESS)
            }
            fail("Progress was expected to fail after the applied command")
        } catch (expected: CommittedActionRefreshFailed) {
            assertTrue(generateSequence<Throwable>(expected) { it.cause }.any { it is android.database.sqlite.SQLiteException })
        }
        assertTrue(readFault.failedCommand.isCompleted)
        assertEquals(facts.single().commandId, readFault.failedCommand.await())
        assertEquals(1, count("completions"))
        assertEquals(0, count("metric_logs"))
    }
}
