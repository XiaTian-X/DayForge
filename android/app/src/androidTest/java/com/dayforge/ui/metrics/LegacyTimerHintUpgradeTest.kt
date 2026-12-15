package com.dayforge.ui.metrics

import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.dayforge.R
import com.dayforge.data.local.*
import com.dayforge.data.local.entity.TimeLogEntity
import com.dayforge.data.local.entity.TimerCommandEntity
import com.dayforge.data.local.entity.TimerSegmentEntity
import com.dayforge.data.repository.*
import com.dayforge.ui.components.MetricInvitationMenu
import com.dayforge.ui.components.MetricValueInput
import com.dayforge.widget.IsolatedWidgetRefreshRule
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** A real migrated Room file and the old scoped DataStore records. The UI uses the production
 * menu and review dialog against one fixed Room lifetime. Separate gates cover APK replacement
 * and reopening per-Stop receipts in a second Android process. */
@RunWith(AndroidJUnit4::class)
class LegacyTimerHintUpgradeTest : LegacyTimerHintUpgradeFixture() {
    @get:Rule(order = -2) val widgets = IsolatedWidgetRefreshRule()
    @get:Rule(order = 0) val compose = createEmptyComposeRule()
    private lateinit var db: HabitDatabase
    private lateinit var writer: NextTimerWriter
    private lateinit var preferences: HabitPreferenceRepository
    private lateinit var coordinator: LinkedMetricCoordinator

    private suspend fun upgrade() {
        db = upgradeLegacyTimerHints()
        writer = NextTimerWriter(db, tokens, sessions, preferences = commandMigrationPreferences)
        val replica = ReplicaPresentationRepository(db, tokens, sessions)
        preferences = HabitPreferenceRepository(db, tokens, sessions, commandMigrationPreferences, replica,
            LegacyWidgetIdentityVerifier(db, tokens, replica))
        val habits = HabitRepository(db.habitDao(), db.completionDao(), db.timeLogDao(), db, timerWriter = writer)
        val metrics = MetricRepository(db, db.metricDao(), db.metricLogDao(), db.habitDao(), db.habitMetricLinkDao(),
            timerWriter = writer)
        coordinator = LinkedMetricCoordinator(context, commandMigrationPreferences, metrics, habits,
            timerWriter = writer, habitPreferences = preferences)
        assertEquals(setOf(withHistoryUuid, withoutHistoryUuid), preferences.pendingTimerReminders.first().map { it.habitUuid }.toSet())
        assertNull(writer.metricStop(withHistoryId, id(400)))
        assertNull(writer.metricStop(withoutHistoryId, id(500)))
    }

    private fun showReviewMenu(): ActivityScenario<ComponentActivity> {
        val stamp = requireNotNull(tokens.capturePersonalDisplayStamp())
        val publication = DatabaseEpochPublication(db, { db.isOpen && tokens.isCurrentPersonalDisplayStamp(stamp) },
            { publish -> tokens.publishPersonalDisplayStamp(stamp) { publish(); true } },
            { publish -> tokens.publishPersonalDisplayStamp(stamp, publish) })
        return ActivityScenario.launch(ComponentActivity::class.java).also { scenario ->
            scenario.onActivity { activity -> activity.setContent { MaterialTheme {
                val items by preferences.pendingTimerReminders.collectAsState(initial = emptyList())
                val prompt by coordinator.postCheckInState.collectAsState()
                val scope = rememberCoroutineScope()
                MetricInvitationMenu(emptyList(), { error("Unexpected automatic invitation") },
                    items.map { PageTimerStop.LegacyReminder(it, publication) }, { entry, _ ->
                        coordinator.showLegacyTimerReminder((entry as PageTimerStop.LegacyReminder).reminder)
                        null
                    }, { error("The old reminder identifies no original Stop") })
                prompt?.let { state -> TimerFollowUpDialog(state, { error("No known Stop") },
                    { error("No saved Stop receipt") }, { scope.launch { coordinator.resolveLegacyTimer(state, null) } },
                    { scope.launch { coordinator.closePrompt(state) } }) }
            } } }
        }
    }

    private fun click(text: String) {
        val control = hasText(text) and hasClickAction()
        compose.waitUntil(12_000) { compose.onAllNodes(control).fetchSemanticsNodes().size == 1 }
        compose.onNode(control).assertIsDisplayed().performTouchInput { click(center) }
    }

    private fun openOld(name: String) {
        click(context.getString(R.string.followup_metric_count, 2))
        click(context.getString(R.string.timer_review_old_reminder, name))
        compose.waitUntil(12_000) { coordinator.postCheckInState.value?.habitName == name }
        compose.onNodeWithText(name).assertIsDisplayed()
        compose.onNodeWithText(context.getString(R.string.timer_metrics_historical_message)).assertIsDisplayed()
        compose.onNode(hasSetTextAction()).assertDoesNotExist()
        val prompt = requireNotNull(coordinator.postCheckInState.value)
        assertTrue(requireNotNull(prompt.timerReview).legacy)
        assertTrue(requireNotNull(prompt.timerReview).stops.isEmpty())
        assertTrue(prompt.linkedMetrics.isEmpty())
        assertNull(prompt.timerStop)
    }

    @Test(timeout = 150_000) fun oldNamedMenuShowsOnlyLinkedHistoryAndExplicitClearPreservesTheOriginalRows() = runBlocking<Unit> {
        upgrade()
        val before = businessWitness(db)
        val session = requireNotNull(tokens.localFactAccess()).session
        val both = setOf(withHistoryUuid, withoutHistoryUuid)
        val original = preferences.pendingTimerReminders.first().single { it.habitUuid == withHistoryUuid }
        showReviewMenu().use {
            openOld(withoutHistoryName)
            compose.onNodeWithText(context.getString(R.string.timer_metrics_no_history)).assertIsDisplayed()
            compose.onNodeWithText(historyNote, substring = true).assertDoesNotExist()
            click(context.getString(R.string.action_cancel))
            compose.waitUntil(12_000) { coordinator.postCheckInState.value == null }
            assertEquals(both, commandMigrationPreferences.pendingMetricHabitUuids(session, both).first())
            openOld(withHistoryName)
            val row = hasText(historyNote, substring = true) and hasText(historyMetricName, substring = true) and
                hasText("7.5 points", substring = true)
            compose.onNode(row).assertIsDisplayed()
            compose.onNodeWithText(unrelatedNote, substring = true).assertDoesNotExist()
            assertEquals(before, businessWitness(db))
            click(context.getString(R.string.timer_metrics_review_done))
            compose.waitUntil(12_000) {
                coordinator.postCheckInState.value == null &&
                    compose.onAllNodesWithText(context.getString(R.string.timer_review_old_reminder, withoutHistoryName))
                        .fetchSemanticsNodes().size == 1
            }
            assertEquals(setOf(withoutHistoryUuid), commandMigrationPreferences.pendingMetricHabitUuids(session, both).first())
            compose.onNodeWithText(context.getString(R.string.timer_review_old_reminder, withHistoryName)).assertDoesNotExist()
        }
        assertEquals("TIMER_LEGACY_REMINDER_CHANGED",
            runCatching { coordinator.showLegacyTimerReminder(original) }.exceptionOrNull()?.message)
        assertEquals(before, businessWitness(db))
        assertTrue(db.timerMetricStopDao().outstanding(null).isEmpty())
    }

    @Test(timeout = 150_000) fun replacingTheLoginCannotReopenOrClearAnEarlierAccountsReminder() = runBlocking<Unit> {
        upgrade()
        val before = businessWitness(db)
        val original = preferences.pendingTimerReminders.first().single { it.habitUuid == withHistoryUuid }
        coordinator.showLegacyTimerReminder(original)
        val open = requireNotNull(coordinator.postCheckInState.value)
        suspend fun login(account: String) = sessions.exclusive {
            tokens.saveLoginSession("fixture-access", "fixture-refresh", "member", account, false)
            tokens.saveServerIdentity(id(2), id(3))
        }
        suspend fun rejectsOldActions() {
            val clear = runCatching { coordinator.resolveLegacyTimer(open, null) }.exceptionOrNull()
            assertEquals("HABIT_PREFERENCE_SESSION_CHANGED", clear?.message)
            val reopen = runCatching { coordinator.showLegacyTimerReminder(original) }.exceptionOrNull()
            assertEquals("HABIT_PREFERENCE_SESSION_CHANGED", reopen?.message)
        }
        login(id(91))
        assertTrue(preferences.pendingTimerReminders.first().isEmpty())
        rejectsOldActions()
        login(id(1))
        rejectsOldActions()
        val fresh = preferences.pendingTimerReminders.first().single { it.habitUuid == withHistoryUuid }
        coordinator.showLegacyTimerReminder(fresh)
        assertTrue(requireNotNull(coordinator.postCheckInState.value?.timerReview).history.single().contains(historyNote))
        assertEquals(before, businessWitness(db))
        assertTrue(writer.pendingMetricStops().isEmpty())
    }

    @Test(timeout = 150_000) fun twoNewStopsKeepIndependentActionsAndNeitherConsumesTheHistoricalReminder() = runBlocking<Unit> {
        upgrade()
        val original = preferences.pendingTimerReminders.first().single { it.habitUuid == withHistoryUuid }
        val oldRows = db.metricLogDao().getAllLogsForMetric(201)
        val oldQueue = db.syncOutboxDao().getAll().filter { it.recordType == "metric_log" }
        val now = System.currentTimeMillis()
        completeStop(700, now - 300_000L)
        completeStop(800, now - 120_000L)
        assertEquals(listOf(id(700), id(800)), writer.pendingMetricStops(withHistoryId).map { it.sessionUuid })
        coordinator.showLegacyTimerReminder(original)
        val historical = requireNotNull(coordinator.postCheckInState.value)
        assertTrue(requireNotNull(historical.timerReview).stops.isEmpty())
        assertEquals(oldRows, db.metricLogDao().getAllLogsForMetric(201))
        coordinator.closePrompt(historical)

        coordinator.showTimerStopEntry(withHistoryId, id(700))
        val first = requireNotNull(coordinator.postCheckInState.value)
        assertEquals(id(700), first.timerStop?.sessionUuid)
        coordinator.skipPrompt(withHistoryId, expectedPreferenceClaim = requireNotNull(first.preferenceClaim))
        assertEquals("skipped", db.timerMetricStopDao().get(id(700))?.metricStage)
        assertEquals("pending", db.timerMetricStopDao().get(id(800))?.metricStage)
        assertEquals(oldQueue, db.syncOutboxDao().getAll().filter { it.recordType == "metric_log" })

        coordinator.showTimerStopEntry(withHistoryId, id(800))
        val second = requireNotNull(coordinator.postCheckInState.value)
        assertEquals(id(800), second.timerStop?.sessionUuid)
        withContext(Dispatchers.Main) {
            assertTrue(coordinator.recordMetricValues(withHistoryId,
                listOf(MetricValueInput(second.linkedMetrics.single().metricId, 7.5, "Explicit new Stop")),
                expectedPreferenceClaim = requireNotNull(second.preferenceClaim)))
        }
        val logs = db.metricLogDao().getAllLogsForMetric(201)
        val added = logs.single { it.note == "Explicit new Stop" }
        assertEquals(oldRows, logs - added)
        val queue = db.syncOutboxDao().getAll().filter { it.recordType == "metric_log" }
        assertEquals(oldQueue, queue.filterNot { it.entityUuid == added.uuid })
        assertEquals(1, queue.count { it.entityUuid == added.uuid })
        assertEquals("delivered", db.timerMetricStopDao().get(id(800))?.metricStage)
        assertTrue(writer.pendingMetricStops(withHistoryId).isEmpty())
        assertEquals(setOf(withHistoryUuid, withoutHistoryUuid), preferences.pendingTimerReminders.first().map { it.habitUuid }.toSet())
    }

    private suspend fun completeStop(number: Int, start: Long) {
        val date = java.time.Instant.ofEpochMilli(start).atZone(java.time.ZoneOffset.UTC).toLocalDate()
            .atStartOfDay(java.time.ZoneOffset.UTC).toInstant().toEpochMilli()
        val session = id(number)
        val log = writer.write(withHistoryId, null) { writer.applyTransition(TimerTransition.Start(
            TimeLogEntity(habitId = withHistoryId, startTime = start, endTime = null, date = date, durationSeconds = 0,
                uuid = session, timerControlGeneration = 1, timerNextCommandSequence = 2, timerLastCommandAt = start, timerTimezone = "UTC"),
            TimerCommandEntity(commandId = id(number + 1), sessionUuid = session, sequence = 1, commandType = "start",
                occurredAt = start, expectedControlGeneration = 0, activityUuid = withHistoryUuid, timezone = "UTC"),
            TimerSegmentEntity(sessionUuid = session, sequence = 1, startedAt = start))) }
        writer.write(withHistoryId, null) { writer.applyTransition(TimerTransition.Stop(log, start + 60_000L, 60, 0, 3, 60_000,
            TimerCommandEntity(commandId = id(number + 2), sessionUuid = session, sequence = 2, commandType = "stop",
                occurredAt = start + 60_000L, expectedControlGeneration = 1, activeElapsedMillis = 60_000), false)) }
    }
}
