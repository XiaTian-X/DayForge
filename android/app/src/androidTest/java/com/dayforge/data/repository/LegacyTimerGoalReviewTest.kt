package com.dayforge.data.repository

import androidx.room.withTransaction
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.dayforge.data.local.entity.HabitMetricLinkEntity
import com.dayforge.data.local.entity.TimeLogEntity
import com.dayforge.data.local.entity.TimerCommandEntity
import com.dayforge.data.local.entity.TimerSegmentEntity
import com.dayforge.data.model.FailMode
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.flow.first
import com.dayforge.ui.metrics.LinkedMetricCoordinator
import com.dayforge.ui.components.MetricValueInput
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class LegacyTimerGoalReviewTest : NextCoreRequestFixture() {
    private fun writer() = NextTimerWriter(db, tokens, sessions, preferences = preferences)

    private suspend fun withMetricCoordinator(body: suspend (LinkedMetricCoordinator) -> Unit) {
        val icons = com.dayforge.domain.service.AccountIconController(app, tokens, sessions)
        try {
            val writer = writer()
            val editor = NextObjectEditor(db, tokens, sessions, icons)
            val metrics = MetricRepository(db, db.metricDao(), db.metricLogDao(), db.habitDao(), db.habitMetricLinkDao(),
                nextObjectEditor = editor, timerWriter = writer)
            val replica = ReplicaPresentationRepository(db, tokens, sessions)
            val prefs = HabitPreferenceRepository(db, tokens, sessions, preferences, replica, LegacyWidgetIdentityVerifier(db, tokens, replica))
            body(LinkedMetricCoordinator(app, preferences, metrics, habits(), timerWriter = writer, habitPreferences = prefs))
        } finally { icons.close() }
    }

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
        withMetricCoordinator { ui ->
            ui.showTimerStopEntry(timerHabit.id, current.sessionUuid)
            val form = requireNotNull(ui.postCheckInState.value)
            assertFalse(requireNotNull(form.timerStop).supportsNeverAsk)
            ui.skipPrompt(timerHabit.id, expectedPreferenceClaim = requireNotNull(form.preferenceClaim))
            assertEquals("skipped", db.timerMetricStopDao().get(current.sessionUuid)?.metricStage)
            assertEquals(0, db.metricLogDao().countAll())
        }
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
        withMetricCoordinator { ui ->
            ui.showPromptIfNeeded(timerHabit.id, timerHabit.name)
            val form = requireNotNull(ui.postCheckInState.value)
            val claim = requireNotNull(form.preferenceClaim)
            assertEquals(captured.sessionUuid, form.timerStop?.sessionUuid)
            assertFalse(requireNotNull(form.timerStop).supportsNeverAsk)
            assertEquals(listOf(metric.id), form.linkedMetrics.map { it.metricId })
            val values = listOf(MetricValueInput(metric.id, 4.0, "after focus"))
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                assertFalse(ui.recordMetricValues(timerHabit.id, values, expectedPreferenceClaim = claim, neverAskAgain = true))
            }
            assertEquals(0, db.metricLogDao().countAll())
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                assertTrue(ui.recordMetricValues(timerHabit.id, values, expectedPreferenceClaim = claim))
                assertTrue(ui.recordMetricValues(timerHabit.id, values, expectedPreferenceClaim = claim))
            }
            assertEquals(1, db.metricLogDao().countAll())
            assertEquals(1, db.syncOutboxDao().getAll().count { it.recordType == "metric_log" })
            assertEquals("delivered", db.timerMetricStopDao().get(captured.sessionUuid)?.metricStage)
            assertTrue(dataStore.data.first().asMap().keys.none { it.name.startsWith("stable_habit_preferences_") })
        }
    }
}
