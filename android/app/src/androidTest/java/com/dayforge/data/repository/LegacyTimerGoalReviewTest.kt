package com.dayforge.data.repository

import androidx.room.withTransaction
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.dayforge.data.local.entity.HabitMetricLinkEntity
import com.dayforge.data.local.entity.TimeLogEntity
import com.dayforge.data.local.entity.TimerCommandEntity
import com.dayforge.data.local.entity.TimerSegmentEntity
import com.dayforge.data.model.FailMode
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class LegacyTimerGoalReviewTest : NextCoreRequestFixture() {
    private fun writer() = NextTimerWriter(db, tokens, sessions, preferences = preferences)

    private suspend fun stopWithLegacyAccount(target: Int?, bound: Boolean = false): TimerMetricStop {
        tokens.saveLoginSession("synthetic-old-login", "refresh", "old member", "old-v4-account", false)
        tokens.saveSyncDeviceId("old-v4-device")
        if (bound) {
            tokens.saveServerIdentity(id(2), id(3))
            tokens.saveDeviceRegistration("old-v4-device", caps, true, 1)
        }
        db.withTransaction {
            val sql = db.openHelper.writableDatabase
            sql.execSQL("UPDATE sync_control SET suppressOutbox=1 WHERE id=1")
            sql.execSQL("UPDATE habits SET appearance=NULL,planMetadata=NULL,completionPolicy=NULL")
            sql.execSQL("UPDATE metrics SET appearance=NULL")
            timerHabit = requireNotNull(db.habitDao().getHabitById(timerHabit.id)).copy(targetCycles = target, failMode = FailMode.STRICT)
            db.habitDao().update(timerHabit)
            db.habitMetricLinkDao().insert(HabitMetricLinkEntity(habitId = timerHabit.id,
                habitUuid = timerHabit.uuid, metricId = metric.id, metricUuid = metric.uuid, promptOnComplete = true))
            sql.execSQL("UPDATE sync_control SET suppressOutbox=0 WHERE id=1")
        }
        val uuid = id(80)
        val log = TimeLogEntity(habitId = timerHabit.id, startTime = millis, endTime = null, durationSeconds = 0, uuid = uuid,
            timerNextCommandSequence = 2, timerControlGeneration = 1, timerLastCommandAt = millis, timerTimezone = "UTC", date = millis)
        val inserted = writer().write(timerHabit.id, null) {
            db.timeLogDao().insertSyncedTimer(log, TimerCommandEntity(sessionUuid = uuid, sequence = 1,
                commandType = "start", occurredAt = millis, expectedControlGeneration = 0, activityUuid = timerHabit.uuid,
                timezone = "UTC"), TimerSegmentEntity(sessionUuid = uuid, sequence = 1, startedAt = millis))
        }
        writer().writeServiceTerminal(timerHabit.id, null, null, transition = TimerTransition.Stop(inserted,
            millis + 60_000, 60, 0, 3, 60_000, TimerCommandEntity(sessionUuid = uuid, sequence = 2,
                commandType = "stop", occurredAt = millis + 60_000, expectedControlGeneration = 1, activeElapsedMillis = 60_000), false))
        return requireNotNull(writer().metricStop(timerHabit.id, uuid))
    }

    @Test fun aRecoveredGoalRequiresAnExplicitCurrentEditorAndOpensOnlyItsOwnMetric() = runBlocking<Unit> {
        val captured = stopWithLegacyAccount(1)
        assertNull(tokens.localCoreWriteAccess())
        assertNull(captured.goal)
        assertNull(captured.legacy)
        assertTrue(captured.needsLegacyGoalReview)
        storage.reopen()
        val selected = writer().pendingMetricStops().single()
        assertEquals(captured.row, selected.row)
        assertEquals(LegacyTimerGoalReview.EDITOR_REQUIRED, writer().reviewLegacyStopGoal(selected))
        val outbox = db.syncOutboxDao().getAll()
        rejected { writer().applyReviewedLegacyStopGoal(selected, true) }
        assertEquals(outbox, db.syncOutboxDao().getAll())
        tokens.saveDeviceRegistration("old-v4-device", caps, true, 1)
        assertEquals(LegacyTimerGoalReview.READY, writer().reviewLegacyStopGoal(selected))
        tokens.saveDeviceRegistration("old-v4-device", setOf("facts.append", "timer.control"), false, 2)
        rejected { writer().applyReviewedLegacyStopGoal(selected, false) }
        assertEquals(captured.row, writer().pendingMetricStops().single().row)
        tokens.saveDeviceRegistration("old-v4-device", caps, true, 3)
        writer().applyReviewedLegacyStopGoal(selected, false)
        val current = writer().pendingMetricStops().single()
        assertFalse(current.goalPending)
        assertEquals("pending", current.metricStage)
        assertEquals(FailMode.LOOSE, current.habit.failMode)
        assertTrue(current.habit.isActive)
        assertEquals(1, db.timeLogDao().getAllTimeLogsForHabit(timerHabit.id).size)
        assertEquals(0, db.metricLogDao().countAll())
        val finishedOutbox = db.syncOutboxDao().getAll()
        assertTrue(finishedOutbox.size > outbox.size)
        rejected { writer().applyReviewedLegacyStopGoal(selected, true) }
        assertEquals(finishedOutbox, db.syncOutboxDao().getAll())
    }

    @Test fun changedPlansAndMissingOriginalSnapshotsRemainReadOnly() = runBlocking<Unit> {
        val captured = stopWithLegacyAccount(1)
        tokens.saveDeviceRegistration("old-v4-device", caps, true, 1)
        db.habitDao().update(timerHabit.copy(name = "Changed plan"))
        assertEquals(LegacyTimerGoalReview.ORIGINAL_PLAN_UNAVAILABLE, writer().reviewLegacyStopGoal(captured))
        rejected { writer().applyReviewedLegacyStopGoal(captured, false) }
        db.habitDao().update(timerHabit)
        db.openHelper.writableDatabase.execSQL("UPDATE timer_metric_stops SET goalClaim=NULL WHERE sessionUuid=?", arrayOf(captured.sessionUuid))
        val historical = writer().pendingMetricStops().single()
        assertEquals(LegacyTimerGoalReview.ORIGINAL_PLAN_UNAVAILABLE, writer().reviewLegacyStopGoal(historical))
        rejected { writer().applyReviewedLegacyStopGoal(historical, true) }
        assertTrue(writer().pendingMetricStops().single().goalPending)
        tokens.saveLoginSession("synthetic-other", "refresh", "other member", "old-v4-other", false)
        assertTrue(writer().pendingMetricStops().isEmpty())
        rejected { writer().reviewLegacyStopGoal(historical) }
    }

    @Test fun sameOwnerReloginCanInspectTheTerminalHistoryButCannotResumeAnOldAction() = runBlocking<Unit> {
        val captured = stopWithLegacyAccount(1, bound = true)
        val queue = db.syncOutboxDao().getAll()
        assertNotNull(captured.row.storageId)
        assertTrue(writer().pageStopCatalog().second.isEmpty())
        tokens.saveLoginSession("synthetic-new-login", "refresh", "old member", "old-v4-account", false)
        assertTrue(writer().pendingMetricStops().isEmpty())
        assertEquals(HistoricalTimerStop(captured.sessionUuid, timerHabit.id, timerHabit.uuid, timerHabit.name,
            captured.stoppedAt), writer().pageStopCatalog().second.single())
        rejected { writer().applyReviewedLegacyStopGoal(captured, true) }
        rejected { writer().metricStop(timerHabit.id, captured.sessionUuid) }
        assertEquals(queue, db.syncOutboxDao().getAll())
        assertTrue(requireNotNull(db.habitDao().getHabitById(timerHabit.id)).isActive)
        tokens.saveDeviceRegistration("another-device", caps, true, 2)
        assertTrue(writer().pageStopCatalog().second.isEmpty())
        tokens.saveDeviceRegistration("old-v4-device", caps, true, 3)
        tokens.saveServerIdentity(id(2), id(93))
        assertTrue(writer().pageStopCatalog().second.isEmpty())
        tokens.saveLoginSession("synthetic-B-login", "refresh", "other member", "other-account", false)
        tokens.saveServerIdentity(id(2), id(3))
        tokens.saveDeviceRegistration("old-v4-device", caps, true, 1)
        assertTrue(writer().pageStopCatalog().second.isEmpty())
    }

    @Test fun aMetricOnlyStopDoesNotAcquireAGoalAfterThePlanChanges() = runBlocking<Unit> {
        val captured = stopWithLegacyAccount(null)
        assertEquals("pending", captured.metricStage)
        assertFalse(captured.goalPending)
        db.habitDao().update(timerHabit.copy(targetCycles = 1))
        assertFalse(writer().pendingMetricStops().single().needsLegacyGoalReview)
        rejected { writer().reviewLegacyStopGoal(captured) }
    }
}
