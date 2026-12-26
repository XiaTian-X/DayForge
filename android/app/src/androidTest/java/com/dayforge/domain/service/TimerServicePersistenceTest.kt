package com.dayforge.domain.service

import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.room.Room
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.dayforge.R
import com.dayforge.data.local.HabitDatabase
import com.dayforge.data.local.HabitDatabaseProvider
import com.dayforge.data.local.SyncSchemaCallback
import com.dayforge.data.local.entity.HabitEntity
import com.dayforge.data.model.HabitSchedule
import com.dayforge.data.model.HabitType
import com.dayforge.data.api.dto.SyncV2Change
import com.dayforge.data.repository.SyncV2Merger
import kotlinx.serialization.json.Json
import com.dayforge.sync.AutoSyncCoordinator
import dagger.hilt.android.testing.BindValue
import dagger.hilt.android.testing.HiltAndroidRule
import dagger.hilt.android.testing.HiltAndroidTest
import io.mockk.mockk
import io.mockk.every
import java.util.UUID
import javax.inject.Inject
import com.dayforge.data.local.TokenManager
import com.dayforge.data.repository.HabitRepository
import com.dayforge.data.repository.NextObjectCreator
import com.dayforge.data.repository.NextTimerWriter
import com.dayforge.data.repository.LegacyWidgetTimerClaim
import com.dayforge.data.repository.decodeNextTimerIntent
import com.dayforge.data.repository.NEXT_TIMER
import com.dayforge.domain.model.IconReference
import com.dayforge.domain.model.ObjectAppearance
import com.dayforge.domain.model.TimerActionAuthority
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.flow.onSubscription
import kotlinx.coroutines.flow.first
import com.dayforge.data.repository.TimerTerminalFeedback
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.async
import kotlinx.coroutines.CoroutineStart
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TestRule
import org.junit.runner.RunWith

@Target(AnnotationTarget.FUNCTION)
@Retention(AnnotationRetention.RUNTIME)
private annotation class UsePlatformWidgetFrames(val minApi: Int = 26)

/** Real Android service lifecycle, foreground notifications, Room and outbox transactions. */
@HiltAndroidTest
@RunWith(AndroidJUnit4::class)
class TimerServicePersistenceTest {
    // These synthetic accounts keep the original commands pending for inspection. Capture the
    // service's scheduling signal here; its network retry would otherwise outlive the fixture.
    @BindValue @JvmField val syncWake: AutoSyncCoordinator = mockk(relaxUnitFun = true)
    @get:Rule(order = 0) val widgetRefresh = com.dayforge.widget.IsolatedWidgetRefreshRule()
    @get:Rule(order = 1) val epochs = com.dayforge.data.local.PhysicalDatabaseEpochFixture().apply {
        queryCallback = object : androidx.room.RoomDatabase.QueryCallback {
            override fun onQuery(sqlQuery: String, bindArgs: List<Any?>) {
                if (sqlQuery.startsWith("INSERT", ignoreCase = true) && sqlQuery.contains("timer_command_outbox")) {
                    commandInsertAttempts.incrementAndGet()
                }
                val normalized = sqlQuery.trim().lowercase().replace("`", "").replace(Regex("\\s+"), "")
                if (normalized == "select*fromtimelogswherehabitid=?orderbystarttimedesc")
                    completeTimerReads.incrementAndGet()
                if (normalized == "select*fromtimelogswherehabitid=?andendtimeisnullorderbyid")
                    finiteTimerReads.incrementAndGet()
            }
        }
    }
    @get:Rule(order = 2) val hilt = HiltAndroidRule(this)
    private val compose by lazy { createEmptyComposeRule() }
    @get:Rule(order = 3) val windowFrames = TestRule { test, description ->
        val platform = description.getAnnotation(UsePlatformWidgetFrames::class.java)
        if (platform != null && android.os.Build.VERSION.SDK_INT >= platform.minApi) test
        else compose.apply(test, description)
    }
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private lateinit var database: HabitDatabase
    private lateinit var activity: ActivityScenario<ComponentActivity>
    private val databaseName = "habit_database"
    // These service and START-guard methods test lifetime/timer semantics against one original
    // graph. A real accepted lease pins that graph; separate Host gates test actual DB swaps.
    private val fixtureScope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.IO)
    private val releaseGraph = kotlinx.coroutines.CompletableDeferred<Unit>()
    private var pinnedGraph: kotlinx.coroutines.Deferred<Unit>? = null
    private val commandInsertAttempts = AtomicInteger()
    private val completeTimerReads = AtomicInteger()
    private val finiteTimerReads = AtomicInteger()
    private var habitId = 0L
    @Inject lateinit var tokens: TokenManager
    @Inject lateinit var sessions: AccountSessionCoordinator
    private lateinit var habits: HabitRepository
    private lateinit var creator: NextObjectCreator
    private lateinit var timerWriter: NextTimerWriter
    @Inject lateinit var timerManager: TimerManager
    private lateinit var metrics: com.dayforge.data.repository.MetricRepository
    @Inject lateinit var metricCoordinator: com.dayforge.ui.metrics.LinkedMetricCoordinator

    @Before fun setup() = runBlocking {
        check(context.packageName == "com.dayforge.testbed")
        hilt.inject(); epochs.connect()
        epochs.login("ac350000-0000-4000-8000-000000000001")
        val admitted = kotlinx.coroutines.CompletableDeferred<com.dayforge.data.local.DatabaseEpochGraph>()
        pinnedGraph = fixtureScope.async {
            epochs.host.withGraph(com.dayforge.data.local.DatabaseRuntimeHost.Work.CONTROL) { graph ->
                admitted.complete(graph); releaseGraph.await()
            }
        }
        val graph = withTimeout(5_000) { admitted.await() }
        database = graph.database; habits = graph.habitRepository; creator = graph.nextObjectCreator
        timerWriter = graph.nextTimerWriter; metrics = graph.metricRepository
        activity = ActivityScenario.launch(ComponentActivity::class.java)
        if (android.os.Build.VERSION.SDK_INT >= 33) {
            instrumentation.uiAutomation.grantRuntimePermission(context.packageName, "android.permission.POST_NOTIFICATIONS")
        }
        habitId = database.habitDao().insert(HabitEntity(name = "Focus", habitType = HabitType.TIMER,
            iconResId = 1, colorHex = "#123456", schedule = HabitSchedule.Daily, targetValue = 1))
    }

    @After fun cleanup() = runBlocking<Unit> {
        try {
            stopService()
            if (::tokens.isInitialized) sessions.exclusive { tokens.clearTokens() }
            if (::activity.isInitialized) activity.close()
        } finally {
            releaseGraph.complete(Unit)
            withTimeout(5_000) { pinnedGraph?.await() }
            fixtureScope.coroutineContext[kotlinx.coroutines.Job]?.cancel()
        }
        // Shared physical fixture waits for real accepted work before its actual close.

    }

    private fun send(action: String?, id: Long = habitId, authority: TimerActionAuthority? = null,
        legacy: LegacyWidgetTimerClaim? = null) {
        val intent = Intent(context, TimerService::class.java).apply {
            this.action = action
            putExtra(TimerService.EXTRA_HABIT_ID, id)
            authority?.attach(this)
            legacy?.attach(this)
        }
        if (action == TimerService.ACTION_START) context.startForegroundService(intent)
        else context.startService(intent)
    }

    private suspend fun awaitState(predicate: suspend () -> Boolean) = withTimeout(15_000) {
        while (!predicate()) delay(50)
    }

    private suspend fun awaitCommands(count: Int) = awaitState {
        database.timeLogDao().getPendingTimerCommands().size == count
    }

    private suspend fun legacyClaim(id: Long = habitId): LegacyWidgetTimerClaim {
        val row = requireNotNull(database.habitDao().getHabitById(id))
        return timerWriter.captureLegacyForDisplay(row, database.timeLogDao().getActiveTimeLogForHabit(id))
    }

    @Test fun staleLegacyWidgetControlKeepsTheDifferentCurrentTimerAndNotification() = runBlocking {
        send(TimerService.ACTION_START, legacy = legacyClaim())
        awaitCommands(1)
        val original = legacyClaim()
        awaitState { widgetRefresh.requestCount >= 1 } // After the bound active notification replaces the FGS placeholder.
        awaitState { context.getSystemService(NotificationManager::class.java).activeNotifications.any { it.id == TimerService.NOTIFICATION_ID } }
        val oldNotificationPause = context.getSystemService(NotificationManager::class.java).activeNotifications
            .single { it.id == TimerService.NOTIFICATION_ID }.notification.actions.first().actionIntent
        send(TimerService.ACTION_DISCARD, legacy = original)
        awaitCommands(2); awaitServiceStopped()
        val second = database.habitDao().insert(requireNotNull(database.habitDao().getHabitById(habitId))
            .copy(id = 0, uuid = UUID.randomUUID().toString(), name = "Different current timer"))
        send(TimerService.ACTION_START, second, legacy = legacyClaim(second))
        awaitCommands(3)
        awaitState { widgetRefresh.requestCount >= 3 }
        val current = requireNotNull(database.timeLogDao().getActiveTimeLog())
        val commands = database.timeLogDao().getPendingTimerCommands()
        val refreshed = widgetRefresh.requestCount
        oldNotificationPause.send() // Immutable PendingIntent retains the old widget scope and transition.
        // Rejection retains only the already-owned current timer, without claiming a different persisted session.
        awaitState { widgetRefresh.requestCount > refreshed }
        assertEquals(current, database.timeLogDao().getActiveTimeLog())
        assertEquals(commands, database.timeLogDao().getPendingTimerCommands())
        assertTrue(context.getSystemService(NotificationManager::class.java).activeNotifications.any {
            it.id == TimerService.NOTIFICATION_ID &&
                it.notification.extras.getCharSequence(Notification.EXTRA_TITLE)?.toString() == context.getString(R.string.timer_notification_title_running)
        })
        send(TimerService.ACTION_DISCARD, second, legacy = legacyClaim(second))
        awaitCommands(4); awaitServiceStopped()
        assertFalse(database.nextRequestDao().hasAny())
    }

    @Test fun coldRejectedLegacyCommandsNeverAcquirePersistedTimerButSystemRecoveryStillWorks() = runBlocking {
        val oldStart = legacyClaim()
        send(TimerService.ACTION_START, legacy = oldStart)
        awaitCommands(1)
        awaitState { widgetRefresh.requestCount >= 1 }
        val current = requireNotNull(database.timeLogDao().getActiveTimeLog())
        val currentClaim = legacyClaim()
        val commands = database.timeLogDao().getPendingTimerCommands()
        stopService()
        fun explicit(action: String?, claim: LegacyWidgetTimerClaim) = Intent(context, TimerService::class.java).apply {
            this.action = action
            putExtra(TimerService.EXTRA_HABIT_ID, habitId)
            claim.attach(this)
        }
        val invalid = listOf(
            explicit(TimerService.ACTION_PAUSE, oldStart), // A start display cannot control the later active session.
            explicit(TimerService.ACTION_PAUSE, currentClaim).apply {
                putExtra("com.dayforge.widget.timer.legacy_claim", "malformed")
            },
            explicit(null, currentClaim), // An explicit claim cannot impersonate a system restart.
            explicit("com.dayforge.timer.UNKNOWN", currentClaim)
        )
        for (intent in invalid) {
            context.startService(intent)
            awaitServiceStopped()
            assertEquals(current, database.timeLogDao().getActiveTimeLog())
            assertEquals(commands, database.timeLogDao().getPendingTimerCommands())
            assertFalse(context.getSystemService(NotificationManager::class.java).activeNotifications.any {
                it.id == TimerService.NOTIFICATION_ID
            })
        }
        val refreshed = widgetRefresh.requestCount
        send(null) // Independent, genuinely unclaimed system recovery is still supported.
        awaitState { widgetRefresh.requestCount > refreshed }
        assertEquals(current, database.timeLogDao().getActiveTimeLog())
        assertTrue(context.getSystemService(NotificationManager::class.java).activeNotifications.any {
            it.id == TimerService.NOTIFICATION_ID
        })
        send(TimerService.ACTION_DISCARD, legacy = legacyClaim())
        awaitCommands(2); awaitServiceStopped()
        assertFalse(database.nextRequestDao().hasAny())
    }

    @UsePlatformWidgetFrames
    @Test fun legacySwitchAndOrdinaryAppDiscardRetainExactSessionsAndRejectIdOnlyColdDialog() = runBlocking {
        send(TimerService.ACTION_START, legacy = legacyClaim())
        awaitCommands(1)
        val first = requireNotNull(database.timeLogDao().getActiveTimeLog())
        val second = database.habitDao().insert(requireNotNull(database.habitDao().getHabitById(habitId))
            .copy(id = 0, uuid = UUID.randomUUID().toString(), name = "Second legacy timer", isCountdown = true))
        fun switchIntent(claim: LegacyWidgetTimerClaim) = Intent(context, com.dayforge.widget.timer.TimerConfirmationActivity::class.java)
            .apply { claim.attach(this) }
        val old = legacyClaim(second)
        ActivityScenario.launch<com.dayforge.widget.timer.TimerConfirmationActivity>(switchIntent(old)).use { scenario ->
            switchFromLegacyWindow(instrumentation, old) {
                send(TimerService.ACTION_PAUSE, legacy = legacyClaim())
                awaitCommands(2)
            }
            awaitState { scenario.state == androidx.lifecycle.Lifecycle.State.DESTROYED }
        }
        assertEquals(first.uuid, database.timeLogDao().getActiveTimeLog()!!.uuid)
        assertEquals(2, database.timeLogDao().getPendingTimerCommands().size)
        val switched = async(start = CoroutineStart.UNDISPATCHED) {
            withTimeout(15_000) { timerWriter.terminalResults.first { it.sessionUuid == first.uuid } }
        }
        val fresh = legacyClaim(second)
        ActivityScenario.launch<com.dayforge.widget.timer.TimerConfirmationActivity>(switchIntent(fresh)).use { scenario ->
            switchFromLegacyWindow(instrumentation, fresh) {
                assertEquals(first.uuid, database.timeLogDao().getActiveTimeLog()!!.uuid)
                assertTrue(database.timeLogDao().getActiveTimeLog()!!.isPaused)
                assertEquals(2, database.timeLogDao().getPendingTimerCommands().size)
            }
            awaitState { scenario.state == androidx.lifecycle.Lifecycle.State.DESTROYED }
        }
        awaitCommands(4)
        val current = requireNotNull(database.timeLogDao().getActiveTimeLog())
        assertEquals(second, current.habitId)
        assertNull(database.timeLogDao().getById(first.id))
        val switchReceipt = switched.await()
        assertEquals(3, switchReceipt.sequence)
        assertSame(TimerTerminalFeedback.Abandoned, switchReceipt.outcome)
        val unknown = com.dayforge.widget.timer.CountdownDiscardActivity.createIntent(context, second, 1, 59)
        ActivityScenario.launch<com.dayforge.widget.timer.CountdownDiscardActivity>(unknown).use { scenario ->
            awaitState { scenario.state == androidx.lifecycle.Lifecycle.State.DESTROYED }
        }
        assertEquals(current, database.timeLogDao().getActiveTimeLog())
        val discardClaim = legacyClaim(second)
        assertEquals(current.uuid, discardClaim.sessionUuid)
        assertEquals(2, discardClaim.nextSequence)
        assertNull(epochs.host.withGraph { timerManager.stopTimer(second, 1, legacyClaim = discardClaim) })
        lateinit var discarded: kotlinx.coroutines.Deferred<TimerTerminalFeedback>
        discardFromLegacyWindow(instrumentation, discardClaim) {
            assertEquals(current, database.timeLogDao().getActiveTimeLog())
            assertEquals(4, database.timeLogDao().getPendingTimerCommands().size)
            discarded = async(start = CoroutineStart.UNDISPATCHED) {
                withTimeout(15_000) { timerWriter.terminalResults.first { it.sessionUuid == current.uuid } }
            }
        }
        awaitCommands(5); awaitServiceStopped()
        val discardReceipt = discarded.await()
        assertEquals(2, discardReceipt.sequence)
        assertSame(TimerTerminalFeedback.Abandoned, discardReceipt.outcome)
        assertNull(database.timeLogDao().getActiveTimeLog())
        assertEquals(listOf("start", "pause", "cancel", "start", "cancel"),
            database.timeLogDao().getPendingTimerCommands().map { it.commandType })
    }

    private suspend fun stopService() {
        context.stopService(Intent(context, TimerService::class.java))
        awaitServiceStopped()
    }

    private suspend fun awaitServiceStopped() {
        awaitState {
            val descriptor = instrumentation.uiAutomation.executeShellCommand(
                "dumpsys activity services ${context.packageName}/com.dayforge.domain.service.TimerService"
            )
            val dump = ParcelFileDescriptor.AutoCloseInputStream(descriptor).bufferedReader().use { it.readText() }
            !dump.contains("ServiceRecord{")
        }
        instrumentation.waitForIdleSync()
    }

    @Test fun startPauseRecreateResumeStopPersistsOneCompleteSession() = runBlocking {
        val startInput = legacyClaim()
        val startBefore = SystemClock.elapsedRealtime()
        send(TimerService.ACTION_START, legacy = startInput)
        awaitCommands(1)
        val startAfter = SystemClock.elapsedRealtime()
        val started = requireNotNull(database.timeLogDao().getActiveTimeLog())
        awaitState { widgetRefresh.requestCount == 1 }
        assertEquals(habitId, started.habitId)
        assertEquals(java.time.ZoneId.systemDefault().id, started.timerTimezone)
        // Real elapsed time: no system clock changes or fabricated completed timer rows.
        delay(61_000)
        val pauseBefore = SystemClock.elapsedRealtime()
        send(TimerService.ACTION_PAUSE, legacy = legacyClaim())
        awaitCommands(2)
        val pauseAfter = SystemClock.elapsedRealtime()
        val paused = requireNotNull(database.timeLogDao().getById(started.id))
        assertTrue(paused.isPaused)
        assertTrue(paused.timerActiveElapsedMillis in (pauseBefore - startAfter)..(pauseAfter - startBefore))
        // A committed command is observable before the service's post-commit invalidation.
        // Join that boundary before deliberately destroying its owning service scope.
        awaitState { widgetRefresh.requestCount == 2 }
        stopService()
        send(null)
        val pausedTitle = context.getString(R.string.timer_notification_title_paused)
        awaitState {
            context.getSystemService(NotificationManager::class.java).activeNotifications.any {
                it.notification.extras.getCharSequence(Notification.EXTRA_TITLE)?.toString() == pausedTitle
            }
        }
        // A real pause makes accidental inclusion of paused/recreation time observable.
        delay(5_000)
        assertEquals(3, widgetRefresh.requestCount)
        val restored = requireNotNull(database.timeLogDao().getById(started.id))
        assertTrue(restored.isPaused)
        assertEquals(paused.timerActiveElapsedMillis, restored.timerActiveElapsedMillis)
        val resumeBefore = SystemClock.elapsedRealtime()
        send(TimerService.ACTION_RESUME, legacy = legacyClaim())
        awaitCommands(3)
        val resumeAfter = SystemClock.elapsedRealtime()
        assertFalse(database.timeLogDao().getById(started.id)!!.isPaused)
        awaitState { widgetRefresh.requestCount == 4 }
        delay(1_100)
        val stopInput = legacyClaim()
        val stopped = async(start = CoroutineStart.UNDISPATCHED) {
            withTimeout(15_000) { timerWriter.terminalResults.first { it.sessionUuid == started.uuid } }
        }
        val stopBefore = SystemClock.elapsedRealtime()
        send(TimerService.ACTION_STOP, legacy = stopInput)
        awaitCommands(4)
        val stopAfter = SystemClock.elapsedRealtime()
        awaitState { database.timeLogDao().getActiveTimeLog() == null }
        awaitServiceStopped()
        val completed = database.timeLogDao().getById(started.id)!!
        assertNotNull(completed.endTime)
        assertTrue(completed.durationSeconds >= 60)
        val receipt = stopped.await()
        assertEquals(stopInput.nextSequence, receipt.sequence)
        assertEquals(TimerTerminalFeedback.Saved(completed.durationSeconds), receipt.outcome)
        assertTrue(receipt.matches(com.dayforge.domain.model.ActiveTimerState(habitId, 0, false, 1, legacyClaim = stopInput)))
        assertFalse(receipt.matches(com.dayforge.domain.model.ActiveTimerState(habitId, 0, false, 1, legacyClaim = startInput)))
        // Independent monotonic observations bound each active interval. Do not derive the
        // only duration oracle from the service's own stored duration, segments or commands.
        val minimumActiveMillis = pauseBefore - startAfter + stopBefore - resumeAfter
        val maximumActiveMillis = pauseAfter - startBefore + stopAfter - resumeBefore
        assertTrue("Active milliseconds must exclude the observed pause: $completed",
            completed.timerActiveElapsedMillis in minimumActiveMillis..maximumActiveMillis)
        assertTrue("Saved seconds must match independently observed active time: $completed",
            completed.durationSeconds.toLong() in (minimumActiveMillis / 1_000)..(maximumActiveMillis / 1_000))
        assertEquals(completed.timerActiveElapsedMillis / 1_000, completed.durationSeconds.toLong())
        val commands = database.timeLogDao().getPendingTimerCommands()
        assertEquals(listOf("start", "pause", "resume", "stop"), commands.map { it.commandType })
        assertEquals(listOf(1, 2, 3, 4), commands.map { it.sequence })
        assertEquals(setOf(started.uuid), commands.map { it.sessionUuid }.toSet())
        assertEquals(paused.timerActiveElapsedMillis, commands[1].activeElapsedMillis)
        assertEquals(completed.timerActiveElapsedMillis, commands.last().activeElapsedMillis)
        assertEquals(completed.endTime, commands.last().occurredAt)
        val segments = database.timeLogDao().getTimerSegments(started.uuid)
        assertEquals(2, segments.size)
        assertTrue(segments.all { it.endedAt != null })
        assertEquals(completed.timerActiveElapsedMillis, segments.sumOf { requireNotNull(it.endedAt) - it.startedAt })
        val allocations = database.timeLogDao().getDayAllocations(started.uuid)
        assertFalse(allocations.isEmpty())
        assertEquals(completed.timerActiveElapsedMillis, allocations.sumOf { it.durationMillis })
        assertTrue(allocations.all { it.sessionUuid == started.uuid && it.habitId == habitId && it.timezone == started.timerTimezone })
        Room.databaseBuilder(context, HabitDatabase::class.java, databaseName).build().let { reopened ->
            try {
                assertEquals(completed, reopened.timeLogDao().getById(started.id))
                assertEquals(commands, reopened.timeLogDao().getPendingTimerCommands())
                assertEquals(segments, reopened.timeLogDao().getTimerSegments(started.uuid))
                assertEquals(allocations, reopened.timeLogDao().getDayAllocations(started.uuid))
            }
            finally { reopened.close() }
        }
        send(TimerService.ACTION_STOP, legacy = stopInput)
        instrumentation.waitForIdleSync()
        awaitServiceStopped()
        assertEquals(commands, database.timeLogDao().getPendingTimerCommands())
        // Start, pause, cold recovery, resume and stop invalidate once each; elapsed ticks do not.
        assertEquals(5, widgetRefresh.requestCount)
    }

    @Test fun countdownSurvivesParentSyncAndAutomaticallyQueuesOneStop() = runBlocking {
        val habit = requireNotNull(database.habitDao().getHabitById(habitId)).copy(isCountdown = true)
        database.habitDao().update(habit)
        val beforeStart = SystemClock.elapsedRealtime()
        send(TimerService.ACTION_START, legacy = legacyClaim())
        awaitCommands(1)
        val started = requireNotNull(database.timeLogDao().getActiveTimeLog())
        val merger = SyncV2Merger(database, database.habitDao(), database.completionDao(),
            database.timeLogDao(), database.metricDao(), database.metricLogDao(),
            database.habitMetricLinkDao(), database.syncOutboxDao(), database.syncConflictDao())
        val change = Json.decodeFromString<SyncV2Change>("""{"sequence":1,"entity_type":"plan_node","entity_uuid":"${habit.uuid}","operation":"upsert","revision":1,"payload":{"node_kind":"activity","title":"Focus synced","status":"active","activity":{"tracking_mode":"duration","target_value":60,"is_countdown":true}},"changed_at":"2026-09-21T00:00:00Z"}""")
        repeat(2) { merger.apply(listOf(change)) }
        assertEquals(started, database.timeLogDao().getActiveTimeLog())
        assertEquals(1, database.timeLogDao().getTimerSegments(started.uuid).size)
        // Observe the real one-minute automatic completion; never fabricate a stop/fact.
        val automatic = async(start = CoroutineStart.UNDISPATCHED) {
            withTimeout(75_000) { timerWriter.terminalResults.first { it.sessionUuid == started.uuid } }
        }
        withTimeout(75_000) {
            while (database.timeLogDao().getPendingTimerCommands().size < 2) delay(100)
        }
        assertTrue(SystemClock.elapsedRealtime() - beforeStart >= 60_000)
        awaitServiceStopped()
        val completed = requireNotNull(database.timeLogDao().getById(started.id))
        assertEquals(60, completed.durationSeconds)
        assertEquals(60_000L, completed.timerActiveElapsedMillis)
        val terminal = automatic.await()
        assertEquals(2, terminal.sequence)
        assertEquals(TimerTerminalFeedback.Saved(60), terminal.outcome)
        // Start and completed stop invalidate once each, never each of the real minute's ticks.
        assertEquals(2, widgetRefresh.requestCount)
        assertNotNull(completed.endTime)
        assertNull(database.timeLogDao().getActiveTimeLog())
        val commands = database.timeLogDao().getPendingTimerCommands()
        assertEquals(listOf("start", "stop"), commands.map { it.commandType })
        assertEquals(listOf(1, 2), commands.map { it.sequence })
        assertEquals(setOf(started.uuid), commands.map { it.sessionUuid }.toSet())
        assertEquals(60_000L, commands.last().activeElapsedMillis)
        val segments = database.timeLogDao().getTimerSegments(started.uuid)
        val allocations = database.timeLogDao().getDayAllocations(started.uuid)
        assertEquals(60_000L, segments.sumOf { requireNotNull(it.endedAt) - it.startedAt })
        assertEquals(60_000L, allocations.sumOf { it.durationMillis })
        merger.apply(listOf(change))
        assertEquals(completed, database.timeLogDao().getById(started.id))
        assertEquals(commands, database.timeLogDao().getPendingTimerCommands())
        assertEquals(segments, database.timeLogDao().getTimerSegments(started.uuid))
        assertEquals(allocations, database.timeLogDao().getDayAllocations(started.uuid))
    }

    @Test fun visibleTimerCompanionUsesOnlyItsCapturedSessionAndConfirmedCancel() = runBlocking<Unit> {
        send(TimerService.ACTION_START, legacy = legacyClaim())
        awaitCommands(1)
        val claim = legacyClaim()
        val selection = epochs.habitSelection(habitId)
        val visit = com.dayforge.ui.companion.CompanionVisit { true }
        val subscribed = kotlinx.coroutines.CompletableDeferred<Unit>()
        val results = epochs.host.observe { graph -> graph.nextTimerWriter.terminalResults.onSubscription { subscribed.complete(Unit) } }
        val active = com.dayforge.domain.model.ActiveTimerState(habitId, 0, false, 1, legacyClaim = claim)
        activity.onActivity { screen -> screen.setContent {
            androidx.compose.runtime.CompositionLocalProvider(com.dayforge.ui.companion.LocalCompanionPresentation provides visit) {
                com.dayforge.ui.companion.ObserveTimerCompanion(visit, active, selection, "Focus", results) { }
                com.dayforge.ui.companion.CompanionCardStatus(selection.uuid)
            }
        } }
        withTimeout(5_000) { subscribed.await() }
        compose.runOnIdle { assertNull(visit.current) }
        send(TimerService.ACTION_DISCARD, legacy = claim)
        awaitCommands(2)
        compose.waitUntil(5_000) { visit.current?.phase == com.dayforge.ui.companion.CompanionPhase.ABANDONED }
        compose.onNodeWithText(context.getString(R.string.companion_abandoned)).assertExists()
        compose.runOnIdle {
            assertNull(visit.current?.durationSeconds)
            assertEquals(selection.uuid, visit.current?.selection?.uuid)
        }
        awaitServiceStopped()
    }

    @Test fun runningRecoveryAndStaleCommandsCannotCreateASecondSession() = runBlocking {
        val originalStart = legacyClaim()
        send(TimerService.ACTION_START, legacy = originalStart)
        awaitCommands(1)
        val original = database.timeLogDao().getActiveTimeLog()!!
        stopService()
        val running = legacyClaim()
        // Queue the stale and valid controls while the first account check is waiting.
        // Rejection must not stop the Android service or cancel the later valid PAUSE.
        sessions.exclusive {
            send(TimerService.ACTION_PAUSE, habitId + 100, legacy = running)
            send(TimerService.ACTION_START, legacy = originalStart)
            send(TimerService.ACTION_PAUSE, legacy = running)
        }
        awaitCommands(2)
        assertEquals(original.uuid, database.timeLogDao().getActiveTimeLog()!!.uuid)
        assertEquals(listOf("start", "pause"), database.timeLogDao().getPendingTimerCommands().map { it.commandType })
        send(TimerService.ACTION_DISCARD, legacy = legacyClaim())
        awaitCommands(3)
        assertNull(database.timeLogDao().getById(original.id))
        assertEquals("cancel", database.timeLogDao().getPendingTimerCommands().last().commandType)
        awaitServiceStopped()
    }

    @Test fun outboxFailureRollsBackTimerAndAllowsRetry() = runBlocking {
        val originalStart = legacyClaim()
        database.openHelper.writableDatabase.execSQL("CREATE TRIGGER reject_timer_command BEFORE INSERT ON timer_command_outbox BEGIN SELECT RAISE(ABORT, 'test command failure'); END")
        send(TimerService.ACTION_START, legacy = originalStart)
        awaitState { commandInsertAttempts.get() > 0 }
        awaitServiceStopped()
        assertNull(database.timeLogDao().getActiveTimeLog())
        assertTrue(database.timeLogDao().getPendingTimerCommands().isEmpty())
        database.openHelper.writableDatabase.query("SELECT COUNT(*) FROM timer_segments").use {
            assertTrue(it.moveToFirst()); assertEquals(0, it.getInt(0))
        }
        database.openHelper.writableDatabase.execSQL("DROP TRIGGER reject_timer_command")
        send(TimerService.ACTION_START, legacy = originalStart)
        awaitCommands(1)
        assertNotNull(database.timeLogDao().getActiveTimeLog())
    }

    private suspend fun typed(countdown: Boolean) {
        sessions.exclusive {
            tokens.saveLoginSession("synthetic-timer", "synthetic-refresh", "member",
                "ac350000-0000-4000-8000-000000000001", false)
        }
        habitId = habits.createHabit("Typed focus", "", HabitType.TIMER, 0, "#123456", HabitSchedule.Daily,
            targetValue = 1, isCountdown = countdown, targetCycles = 3, completionPolicy = "recurring",
            appearance = ObjectAppearance(IconReference.Role("habit.custom"), "#123456", "theme"),
            creationAuthority = creator.capture())
    }

    private suspend fun startTypedLog(habit: HabitEntity, began: Long, session: String, zone: java.time.ZoneId): Long {
        val day = java.time.Instant.ofEpochMilli(began).atZone(zone).toLocalDate()
        return timerWriter.write(habitId, timerWriter.capture(habitId)) {
            timerWriter.applyTransition(com.dayforge.data.repository.TimerTransition.Start(
                com.dayforge.data.local.entity.TimeLogEntity(habitId = habitId, uuid = session, startTime = began,
                    date = day.atStartOfDay(zone).toInstant().toEpochMilli(), endTime = null, durationSeconds = 0,
                    timerNextCommandSequence = 2, timerControlGeneration = 1, timerLastCommandAt = began,
                    timerTimezone = zone.id, createdAt = began, updatedAt = began),
                com.dayforge.data.local.entity.TimerCommandEntity(sessionUuid = session, sequence = 1, commandType = "start",
                    occurredAt = began, expectedControlGeneration = 0, activityUuid = habit.uuid, timezone = zone.id),
                com.dayforge.data.local.entity.TimerSegmentEntity(sessionUuid = session, sequence = 1, startedAt = began)))
        }
    }

    /** Complete an original START/STOP chain at a fixed business date through the real writer. */
    private suspend fun completeTypedStop(habit: HabitEntity, day: java.time.LocalDate, seconds: Int): TimerActionAuthority {
        val zone = java.time.ZoneId.systemDefault()
        val elapsedMillis = seconds * 1_000L
        val began = day.atTime(12, 0).atZone(zone).toInstant().toEpochMilli()
        val session = UUID.randomUUID().toString()
        val logId = startTypedLog(habit, began, session, zone)
        val source = requireNotNull(timerWriter.capture(habitId))
        timerWriter.write(habitId, source) {
            timerWriter.applyTransition(com.dayforge.data.repository.TimerTransition.Stop(logId, began + elapsedMillis, seconds, 0, 3, elapsedMillis,
                com.dayforge.data.local.entity.TimerCommandEntity(sessionUuid = session, sequence = 2, commandType = "stop",
                    occurredAt = began + elapsedMillis, expectedControlGeneration = 1, activeElapsedMillis = elapsedMillis), false))
        }
        return source
    }

    @Test fun runningPresentationClosesOnlyAfterIndependentTerminalCommit() = runBlocking<Unit> {
        independentTerminalCommit(paused = false)
    }

    @Test fun pausedPresentationClosesOnlyAfterIndependentTerminalCommit() = runBlocking<Unit> {
        independentTerminalCommit(paused = true)
    }

    /** RemoteTimerRoundPullTest covers the peer's signed mixed page. Here the real writer
     * changes the same Room activity predicate independently of the live service. */
    private suspend fun independentTerminalCommit(paused: Boolean) {
        typed(false)
        val dao = database.timeLogDao()
        val habit = requireNotNull(database.habitDao().getHabitById(habitId))
        val session = UUID.randomUUID().toString()
        val oldEmpty = epochs.host.observe { it.timeLogDao.getActiveTimeLogFlow() }.first()
        assertNull(oldEmpty.value)
        val began = System.currentTimeMillis() - 65_000
        val logId = startTypedLog(habit, began, session, java.time.ZoneId.systemDefault())
        val manager = context.getSystemService(NotificationManager::class.java)
        fun foreground() = manager.activeNotifications.singleOrNull { it.id == TimerService.NOTIFICATION_ID }?.notification
        suspend fun awaitBoundNotification(isPaused: Boolean): TimerActionAuthority {
            val authority = requireNotNull(timerWriter.capture(habitId))
            assertEquals(session, authority.sessionUuid)
            val expected = TimerNotificationFactory(context).createTimerNotification(0, isPaused, 1, false, habitId, authority)
            awaitState { foreground()?.actions?.firstOrNull()?.actionIntent == expected.actions.first().actionIntent }
            return authority
        }

        send(null)
        val running = awaitBoundNotification(false)
        if (paused) {
            send(TimerService.ACTION_PAUSE, authority = running)
            awaitCommands(2)
        }
        val authority = if (paused) awaitBoundNotification(true) else running
        val visibleAction = requireNotNull(foreground()).actions.first().actionIntent
        val frame = epochs.host.snapshot { it.timeLogDao.getActiveTimeLog() }
        val active = requireNotNull(frame.value)
        // Deliver the actual earlier Room signal after this session has started.
        assertTrue(oldEmpty.publication.isCurrentInMemory())
        assertFalse(epochs.host.confirmTimerDisplayEmpty(oldEmpty, frame.publication))
        assertEquals(logId, active.id)
        assertEquals(paused, active.isPaused)
        val before = dao.getPendingTimerCommands()
        val at = maxOf(System.currentTimeMillis(), requireNotNull(active.timerLastCommandAt) + 1)
        val elapsed = if (paused) active.timerActiveElapsedMillis else at - began
        val stop = com.dayforge.data.local.entity.TimerCommandEntity(sessionUuid = session,
            sequence = active.timerNextCommandSequence, commandType = "stop", occurredAt = at,
            expectedControlGeneration = active.timerControlGeneration, activeElapsedMillis = elapsed)
        val terminal = com.dayforge.data.repository.TimerTransition.Stop(logId, at, (elapsed / 1_000).toInt(),
            active.accumulatedPauseMillis, stop.sequence + 1, elapsed, stop, paused)
        class Rollback : RuntimeException()
        val rollback = Rollback()
        try {
            timerWriter.write<Unit>(habitId, authority) {
                timerWriter.applyTransition(terminal)
                assertNull(dao.getActiveTimeLog())
                throw rollback
            }
            fail("Expected a rolled-back terminal")
        } catch (failure: Rollback) {
            assertSame(rollback, failure)
        }
        assertEquals(active, dao.getActiveTimeLog())
        assertEquals(before, dao.getPendingTimerCommands())
        assertEquals(visibleAction, requireNotNull(foreground()).actions.first().actionIntent)

        timerWriter.write(habitId, authority) { timerWriter.applyTransition(terminal) }
        awaitServiceStopped()
        awaitState { foreground() == null }
        assertNull(dao.getActiveTimeLog())
        assertEquals(at, requireNotNull(dao.getById(logId)).endTime)
        assertEquals(elapsed, dao.getDayAllocations(session).sumOf { it.durationMillis })
        val commands = dao.getPendingTimerCommands()
        assertEquals(before + stop.copy(id = commands.last().id), commands)
        assertNotNull(database.nextRequestDao().origin(NEXT_TIMER, stop.commandId))
        assertTrue(epochs.host.confirmTimerDisplayEmpty(oldEmpty, frame.publication))
        sessions.exclusive {
            tokens.saveLoginSession("synthetic-relogin", "synthetic-refresh", "member", authority.accountId, false)
        }
        val freshEmpty = epochs.host.observe { it.timeLogDao.getActiveTimeLogFlow() }.first()
        assertNull(freshEmpty.value)
        assertTrue(epochs.host.confirmTimerDisplayEmpty(freshEmpty, freshEmpty.publication))
        assertFalse(epochs.host.confirmTimerDisplayEmpty(oldEmpty, freshEmpty.publication))
        assertFalse(epochs.host.confirmTimerDisplayEmpty(freshEmpty, frame.publication))
    }

    @Test(timeout = 150_000) fun typedManagerAndServiceKeepSeparateWarmStartGuardsAndRecoveryStillWins() = runBlocking<Unit> {
        typed(false)
        val habit = requireNotNull(database.habitDao().getHabitById(habitId))
        val reader = com.dayforge.data.repository.TimerHistoryReader(database, tokens, sessions)
        fun cleanRoot(): com.dayforge.data.repository.CountTrustSeal.Header {
            database.openHelper.writableDatabase.query("SELECT dirty FROM count_trust_control WHERE id=1").use {
                assertTrue(it.moveToFirst()); assertEquals(0L, it.getLong(0)); assertFalse(it.moveToNext())
            }
            return requireNotNull(com.dayforge.data.repository.CountTrustSeal.read(database.openHelper.writableDatabase))
        }
        completeTimerReads.set(0); reader.read(habit)
        assertTrue("Positive control must observe the original complete TIMER SELECT", completeTimerReads.get() > 0)
        reader.readProjection(habit); val prepared = cleanRoot()
        assertTrue(finiteTimerReads.get() > 0)
        val initial = requireNotNull(timerWriter.capture(habitId))
        completeTimerReads.set(0); finiteTimerReads.set(0)
        epochs.host.withGraph { timerManager.startTimer(habitId, 1, initial, habit) }
        awaitCommands(1); awaitState { widgetRefresh.requestCount >= 1 }
        assertEquals("Manager before dispatch and Service after dispatch each validate their own finite snapshot", 2, finiteTimerReads.get())
        assertEquals(0, completeTimerReads.get()); assertEquals(prepared.revision + 1, cleanRoot().revision)
        val active = requireNotNull(database.timeLogDao().getActiveTimeLog()); val runningRoot = cleanRoot()
        stopService()
        val refreshed = widgetRefresh.requestCount
        send(TimerService.ACTION_START, authority = timerWriter.capture(habitId))
        awaitState { widgetRefresh.requestCount > refreshed }
        assertEquals("An existing session is restored before a new-start daily guard", 2, finiteTimerReads.get())
        assertEquals(active, database.timeLogDao().getActiveTimeLog()); assertEquals(runningRoot, cleanRoot())
        assertEquals(0, completeTimerReads.get()); assertEquals(1, database.timeLogDao().getPendingTimerCommands().size)
        send(TimerService.ACTION_DISCARD, authority = timerWriter.capture(habitId))
        awaitCommands(2); awaitServiceStopped(); assertEquals(runningRoot.revision + 1, cleanRoot().revision)

        // A complete original writer chain is the fixture for daily rejection. It does not
        // claim Service elapsed-clock proof; the earlier real Service start/recovery/cancel
        // above and the existing real-minute tests retain that separate responsibility.
        val today = java.time.LocalDate.now()
        completeTypedStop(habit, today, 60)
        val full = reader.read(habit)
        assertEquals(60L, full.todaySeconds); assertTrue(full.completedToday)
        val completedRoot = cleanRoot(); val commands = database.timeLogDao().getPendingTimerCommands()
        assertEquals(listOf("start", "cancel", "start", "stop"), commands.map { it.commandType })
        val idle = requireNotNull(timerWriter.capture(habitId))
        completeTimerReads.set(0); finiteTimerReads.set(0)
        epochs.host.withGraph { timerManager.startTimer(habitId, 1, idle, habit) }
        assertEquals("Manager must independently reject a completed day before dispatch", 1, finiteTimerReads.get())
        assertEquals(commands, database.timeLogDao().getPendingTimerCommands()); assertEquals(completedRoot, cleanRoot())
        send(TimerService.ACTION_START, authority = idle)
        awaitState { finiteTimerReads.get() == 2 }; awaitServiceStopped()
        assertEquals("Direct Service entry retains its separate completed-day guard", 2, finiteTimerReads.get())
        assertEquals(0, completeTimerReads.get()); assertEquals(commands, database.timeLogDao().getPendingTimerCommands())
        assertNull(database.timeLogDao().getActiveTimeLog()); assertEquals(completedRoot, cleanRoot())
        assertEquals(today, java.time.LocalDate.now())
    }

    @Test fun typedCountupKeepsBirthPolicyAfterConfigEditPauseServiceRecoveryAndOldNotification() = runBlocking {
        typed(false)
        val metricId = metrics.createMetric(com.dayforge.data.local.entity.MetricEntity(name = "Timer measurement", unit = "kg",
            decimalPlaces = 2, iconResId = 0, colorHex = "#123456",
            appearance = ObjectAppearance(IconReference.Role("metric.custom"), "#123456", "theme")),
            creationAuthority = creator.capture())
        metrics.linkHabits(requireNotNull(database.metricDao().getMetricById(metricId)), setOf(habitId))
        send(TimerService.ACTION_START, authority = timerWriter.capture(habitId))
        awaitCommands(1)
        val started = requireNotNull(database.timeLogDao().getActiveTimeLog())
        val startCommand = database.timeLogDao().getPendingTimerCommands().single()
        val birth = requireNotNull(database.nextRequestDao().origin(NEXT_TIMER, startCommand.commandId))
        val policy = requireNotNull(decodeNextTimerIntent(birth.intentJson).command.startPolicy)
        assertEquals(60, policy.targetSeconds); assertFalse(policy.isCountdown); assertEquals(180, policy.maxDurationSeconds)
        val oldAuthority = requireNotNull(timerWriter.capture(habitId))
        val expectedPause = TimerNotificationFactory(context).createTimerNotification(0, false, 1, false, habitId, oldAuthority).actions[0].actionIntent
        awaitState { context.getSystemService(NotificationManager::class.java).activeNotifications.any {
            it.id == TimerService.NOTIFICATION_ID && it.notification.actions[0].actionIntent == expectedPause
        } }
        val oldPause = context.getSystemService(NotificationManager::class.java).activeNotifications.single {
            it.id == TimerService.NOTIFICATION_ID
        }.notification.actions[0].actionIntent
        val edit = habits.getHabitForEditing(habitId)
        habits.updateHabit(requireNotNull(edit.value).copy(targetValue = 5, isCountdown = true), editAuthority = edit.authority)
        delay(61_000)
        send(TimerService.ACTION_PAUSE, authority = oldAuthority)
        awaitCommands(2)
        val paused = requireNotNull(database.timeLogDao().getActiveTimeLog())
        assertTrue(paused.isPaused)
        stopService()
        send(null)
        awaitState { context.getSystemService(NotificationManager::class.java).activeNotifications.any {
            it.id == TimerService.NOTIFICATION_ID && it.notification.extras.getCharSequence(Notification.EXTRA_TITLE)?.toString() == context.getString(R.string.timer_notification_title_paused)
        } }
        val restoredNotification = context.getSystemService(NotificationManager::class.java).activeNotifications.single { it.id == TimerService.NOTIFICATION_ID }.notification
        assertEquals(TimerNotificationFactory(context).formatTimeText(TimerElapsedCalculator.elapsedSeconds(paused, context), 1, false),
            restoredNotification.extras.getCharSequence(Notification.EXTRA_TEXT)?.toString())
        send(TimerService.ACTION_RESUME, authority = timerWriter.capture(habitId))
        awaitCommands(3)
        assertTrue(oldPause != context.getSystemService(NotificationManager::class.java).activeNotifications.single { it.id == TimerService.NOTIFICATION_ID }.notification.actions[0].actionIntent)
        oldPause.send()
        // A fresh valid stop is serialized after the rejected old transition; the old pause cannot consume sequence 4.
        val stopAuthority = requireNotNull(timerWriter.capture(habitId))
        var followUpCount = 0
        val followUp = async(start = CoroutineStart.UNDISPATCHED) {
            timerWriter.afterCompletion(habitId, stopAuthority) {
                val committed = requireNotNull(database.timeLogDao().getById(started.id))
                assertNotNull(committed.endTime)
                assertEquals(committed.timerActiveElapsedMillis,
                    database.timeLogDao().getDayAllocations(started.uuid).sumOf { it.durationMillis })
                followUpCount++
            }
        }
        delay(50)
        assertFalse(followUp.isCompleted)
        send(TimerService.ACTION_STOP, authority = stopAuthority)
        awaitCommands(4)
        awaitServiceStopped()
        withTimeout(5000) { sessions.exclusive { assertNotNull(tokens.localCoreWriteAccess()) } }
        val completed = requireNotNull(database.timeLogDao().getById(started.id))
        assertNotNull(completed.endTime); assertTrue(completed.durationSeconds in 60..180)
        assertEquals(listOf("start", "pause", "resume", "stop"), database.timeLogDao().getPendingTimerCommands().map { it.commandType })
        assertEquals(birth, database.nextRequestDao().origin(NEXT_TIMER, startCommand.commandId))
        assertEquals(completed.timerActiveElapsedMillis, database.timeLogDao().getDayAllocations(started.uuid).sumOf { it.durationMillis })
        followUp.await()
        assertEquals(1, followUpCount)
        withTimeout(5000) { epochs.host.withGraph { metricCoordinator.showPromptAfterTimerStop(habitId, stopAuthority) } }
        val promptFrame = requireNotNull(metricCoordinator.postCheckInFrames.value)
        val prompt = requireNotNull(promptFrame.value)
        val metricProof = requireNotNull(prompt.timerPrompt)
        assertEquals(metricId, prompt.linkedMetrics.single().metricId)
        val editMetric = metrics.getMetricForEditing(metricId)
        metrics.updateMetric(requireNotNull(editMetric.value).copy(unit = "g"), editMetric.authority)
        val inputs = listOf(com.dayforge.ui.components.MetricValueInput(metricId, 1.25, "widget completed timer"))
        assertFalse(kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            epochs.host.withGraph { metricCoordinator.recordMetricValues(habitId, inputs, expectedTimerPrompt = metricProof, frame = promptFrame) }
        })
        assertNull(metricCoordinator.postCheckInFrames.value)
        assertEquals("pending", database.timerMetricStopDao().get(started.uuid)?.metricStage)
        assertTrue(database.metricLogDao().getAllLogsForMetric(metricId).isEmpty())
        epochs.host.withGraph { metricCoordinator.showPromptAfterTimerStop(habitId, stopAuthority) }
        val refreshedFrame = requireNotNull(metricCoordinator.postCheckInFrames.value)
        val refreshed = requireNotNull(refreshedFrame.value?.timerPrompt)
        assertNotSame(metricProof, refreshed)
        assertEquals("g", requireNotNull(refreshedFrame.value).linkedMetrics.single().unit)
        val link = requireNotNull(database.habitMetricLinkDao().getLink(habitId, metricId))
        assertTrue(epochs.host.withGraph { metricCoordinator.recordMetricValues(habitId, inputs, expectedTimerPrompt = refreshed, frame = refreshedFrame) })
        assertTrue(epochs.host.withGraph { metricCoordinator.recordMetricValues(habitId, inputs, expectedTimerPrompt = refreshed, frame = refreshedFrame) }) // exact UI retry, not another observation
        val metricLog = database.metricLogDao().getAllLogsForMetric(metricId).single()
        assertEquals("g", metricLog.unit); assertEquals(1.25, metricLog.value, 0.0)
        val recordQueue = database.syncOutboxDao().getAll().single { it.recordType == "metric_log" }
        assertNotNull(database.nextRequestDao().origin(com.dayforge.data.repository.NEXT_OPERATION, recordQueue.operationId))
        // A delivered STOP cannot open another editable form. A separate unfilled STOP still
        // exercises the original link-removal and account-change checks below.
        epochs.host.withGraph { metricCoordinator.closePrompt(refreshedFrame.value, refreshedFrame) }
        epochs.host.withGraph { metricCoordinator.showPromptAfterTimerStop(habitId, stopAuthority) }
        assertNull(metricCoordinator.postCheckInFrames.value)
        val currentHabit = requireNotNull(database.habitDao().getHabitById(habitId))
        val secondStop = completeTypedStop(currentHabit, java.time.LocalDate.now().plusDays(1), currentHabit.targetValue * 60)
        assertNotEquals(stopAuthority.sessionUuid, secondStop.sessionUuid)
        epochs.host.withGraph { metricCoordinator.showPromptAfterTimerStop(habitId, secondStop) }
        val unsubmittedFrame = requireNotNull(metricCoordinator.postCheckInFrames.value)
        val unsubmitted = requireNotNull(unsubmittedFrame.value?.timerPrompt)
        assertNotSame(refreshed, unsubmitted)
        metrics.unlinkHabit(link.id, link.uuid)
        val pendingDelete = database.syncOutboxDao().getAll()
        assertEquals(link, database.habitMetricLinkDao().getLinkByUuid(link.uuid))
        assertFalse(kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
            epochs.host.withGraph { metricCoordinator.recordMetricValues(habitId, inputs, expectedTimerPrompt = unsubmitted, frame = unsubmittedFrame) }
        })
        assertTrue(runCatching {
            metrics.linkHabits(requireNotNull(database.metricDao().getMetricById(metricId)), setOf(habitId))
        }.exceptionOrNull() is IllegalStateException)
        assertEquals(pendingDelete, database.syncOutboxDao().getAll())
        assertEquals(listOf(metricLog), database.metricLogDao().getAllLogsForMetric(metricId))
        // A NEW association is possible after its real delete ACK, covered by the complete
        // NextMetricDeletionWorkflowTest HTTP chain; never cancel/erase this pending source.
        // Verify ownership independently of the now-removed link, not merely another rejection.
        var published = 0
        timerWriter.publish(habitId, stopAuthority) { published++ }
        assertEquals(1, published)
        sessions.exclusive { tokens.saveLoginSession("synthetic-other", "synthetic-refresh", "other",
            "ac350000-0000-4000-8000-000000000099", false) }
        assertEquals("TIMER_FOLLOW_UP_STALE_ACCOUNT", runCatching {
            timerWriter.publish(habitId, stopAuthority) { published++ }
        }.exceptionOrNull()?.message)
        assertEquals(1, published)
        assertFalse(kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
            epochs.host.withGraph { metricCoordinator.recordMetricValues(habitId, inputs, expectedTimerPrompt = unsubmitted, frame = unsubmittedFrame) }
        })
        assertEquals(listOf(metricLog), database.metricLogDao().getAllLogsForMetric(metricId))
    }

    @UsePlatformWidgetFrames
    @Test fun actualWidgetActivityStartsPausesResumesAndDiscardsOriginalSessionWithoutFallback() = runBlocking {
        typed(false)
        suspend fun claim() = com.dayforge.widget.timer.WidgetTimerAction.from(requireNotNull(timerWriter.widgetSnapshot(
            requireNotNull(database.habitDao().getHabitById(habitId)))))
        suspend fun launch(action: String, proof: com.dayforge.widget.timer.WidgetTimerAction) {
            ActivityScenario.launch<com.dayforge.widget.timer.WidgetTimerActionActivity>(proof.intent(context, action)).use { scenario ->
                awaitState { scenario.state == androidx.lifecycle.Lifecycle.State.DESTROYED }
            }
        }
        launch("start", claim())
        awaitCommands(1)
        val started = requireNotNull(database.timeLogDao().getActiveTimeLog())
        val runningClaim = claim()
        val edit = habits.getHabitForEditing(habitId)
        habits.updateHabit(requireNotNull(edit.value).copy(targetValue = 2, isCountdown = true), editAuthority = edit.authority)
        launch("pause", runningClaim)
        awaitCommands(2)
        assertTrue(database.timeLogDao().getActiveTimeLog()!!.isPaused)
        // The stale widget cannot consume a later transition or silently capture a new authority.
        launch("resume", runningClaim)
        assertEquals(2, database.timeLogDao().getPendingTimerCommands().size)
        launch("resume", claim())
        awaitCommands(3)
        val beforeStop = database.timeLogDao().getPendingTimerCommands()
        val stop = claim()
        launch("stop", stop)
        discardFromOriginalWidgetWindow(instrumentation, stop.authority) {
            assertEquals(beforeStop, database.timeLogDao().getPendingTimerCommands())
            assertNull(metricCoordinator.postCheckInState.value)
        }
        awaitCommands(4)
        awaitServiceStopped()
        assertNull(database.timeLogDao().getActiveTimeLog())
        assertNull(database.timeLogDao().getById(started.id))
        assertEquals(listOf("start", "pause", "resume", "cancel"), database.timeLogDao().getPendingTimerCommands().map { it.commandType })
        database.timeLogDao().getPendingTimerCommands().forEach {
            assertNotNull(database.nextRequestDao().origin(NEXT_TIMER, it.commandId))
        }
        val malformed = com.dayforge.widget.timer.CountdownDiscardActivity.createIntent(context, habitId, 1, 1).apply {
            putExtra("com.dayforge.timer.authority", "{\"accountId\":1}")
        }
        ActivityScenario.launch<com.dayforge.widget.timer.CountdownDiscardActivity>(malformed).use { scenario ->
            awaitState { scenario.state == androidx.lifecycle.Lifecycle.State.DESTROYED }
        }
    }

    @Test fun widgetSwitchConfirmationCannotAdoptChangedIncumbentAndFreshConfirmationSwitchesExactlyOnce() = runBlocking {
        // START, PAUSE and even a heartbeat can request the same no-argument wake. Record only
        // START handoffs so an unrelated tick cannot satisfy the successful switch assertion.
        val startWakes = AtomicInteger()
        every { syncWake.enqueueNow() } answers {
            val caller = Throwable().stackTrace.firstOrNull { it.className == TimerService::class.java.name }
            if (caller?.methodName == "handleStart") startWakes.incrementAndGet()
            Unit
        }
        typed(false)
        val secondId = habits.createHabit("Second widget timer", "", HabitType.TIMER, 0, "#123456", HabitSchedule.Daily,
            targetValue = 1, isCountdown = true, completionPolicy = "recurring",
            appearance = ObjectAppearance(IconReference.Role("habit.custom"), "#123456", "theme"), creationAuthority = creator.capture())
        send(TimerService.ACTION_START, authority = timerWriter.capture(habitId))
        awaitCommands(1)
        awaitState { startWakes.get() == 1 }
        val first = requireNotNull(database.timeLogDao().getActiveTimeLog())
        suspend fun switchClaim() = com.dayforge.widget.timer.WidgetTimerAction.from(requireNotNull(timerWriter.widgetSnapshot(
            requireNotNull(database.habitDao().getHabitById(secondId)))))
        val oldClaim = switchClaim()
        fun awaitDialog() = compose.waitUntil(5000) {
            // The visible initial button is disabled until the real Room/authority read completes.
            // Clicking that initial node is a no-op, not a successful or rejected confirmation.
            compose.onAllNodes(androidx.compose.ui.test.hasText(context.getString(R.string.action_confirm)) and
                androidx.compose.ui.test.isEnabled()).fetchSemanticsNodes().isNotEmpty()
        }
        ActivityScenario.launch<com.dayforge.widget.timer.TimerConfirmationActivity>(oldClaim.intent(context, "start", confirmation = true)).use { scenario ->
            awaitDialog()
            send(TimerService.ACTION_PAUSE, authority = timerWriter.capture(habitId))
            awaitCommands(2)
            compose.onNodeWithText(context.getString(R.string.action_confirm)).performClick()
            awaitState { scenario.state == androidx.lifecycle.Lifecycle.State.DESTROYED }
        }
        assertEquals(first.uuid, database.timeLogDao().getActiveTimeLog()!!.uuid)
        assertTrue(database.timeLogDao().getActiveTimeLog()!!.isPaused)
        assertEquals(2, database.timeLogDao().getPendingTimerCommands().size)
        assertEquals(1, startWakes.get())
        val fresh = switchClaim()
        ActivityScenario.launch<com.dayforge.widget.timer.TimerConfirmationActivity>(fresh.intent(context, "start", confirmation = true)).use { scenario ->
            awaitDialog()
            compose.onNodeWithText(context.getString(R.string.action_confirm)).performClick()
            awaitState { scenario.state == androidx.lifecycle.Lifecycle.State.DESTROYED }
        }
        awaitCommands(4)
        awaitState { startWakes.get() == 2 }
        assertEquals(secondId, database.timeLogDao().getActiveTimeLog()!!.habitId)
        assertNull(database.timeLogDao().getById(first.id))
        assertEquals(listOf("start", "pause", "cancel", "start"), database.timeLogDao().getPendingTimerCommands().map { it.commandType })
        database.timeLogDao().getPendingTimerCommands().forEach { assertNotNull(database.nextRequestDao().origin(NEXT_TIMER, it.commandId)) }
        send(TimerService.ACTION_DISCARD, secondId, timerWriter.capture(secondId))
        awaitCommands(5)
        awaitServiceStopped()
        send(TimerService.ACTION_START, authority = timerWriter.capture(habitId))
        awaitCommands(6)
        val beforeAccountChange = database.timeLogDao().getActiveTimeLog()
        val accountBound = switchClaim()
        ActivityScenario.launch<com.dayforge.widget.timer.TimerConfirmationActivity>(accountBound.intent(context, "start", confirmation = true)).use { scenario ->
            awaitDialog()
            sessions.exclusive { tokens.saveLoginSession("synthetic-other", "synthetic-refresh", "other",
                "ac350000-0000-4000-8000-000000000099", false) }
            awaitState { scenario.state == androidx.lifecycle.Lifecycle.State.DESTROYED }
        }
        assertEquals(beforeAccountChange, database.timeLogDao().getActiveTimeLog())
        assertEquals(6, database.timeLogDao().getPendingTimerCommands().size)
    }

    @Test fun typedCountdownAutoCompletesOriginalMinuteAfterTargetAndModeChange() = runBlocking {
        typed(true)
        val before = SystemClock.elapsedRealtime()
        send(TimerService.ACTION_START, authority = timerWriter.capture(habitId))
        awaitCommands(1)
        val started = requireNotNull(database.timeLogDao().getActiveTimeLog())
        val edit = habits.getHabitForEditing(habitId)
        habits.updateHabit(requireNotNull(edit.value).copy(targetValue = 5, isCountdown = false), editAuthority = edit.authority)
        withTimeout(75_000) { while (database.timeLogDao().getPendingTimerCommands().size < 2) delay(100) }
        awaitServiceStopped()
        withTimeout(5000) { sessions.exclusive { assertNotNull(tokens.localCoreWriteAccess()) } }
        assertTrue(SystemClock.elapsedRealtime() - before >= 60_000)
        val completed = requireNotNull(database.timeLogDao().getById(started.id))
        assertEquals(60, completed.durationSeconds); assertEquals(60_000L, completed.timerActiveElapsedMillis)
        assertEquals(listOf("start", "stop"), database.timeLogDao().getPendingTimerCommands().map { it.commandType })
        assertEquals(60_000L, database.timeLogDao().getDayAllocations(started.uuid).sumOf { it.durationMillis })
        assertEquals(5, habits.getHabitById(habitId)!!.targetValue); assertFalse(habits.getHabitById(habitId)!!.isCountdown)
    }

    @UsePlatformWidgetFrames(minApi = 29)
    @Test fun recoveredTypedCountdownPublishesOriginalGoalBeforeExplicitMetricsAndRejectsItsLateIntent() = runBlocking {
        typed(true)
        val edit = habits.getHabitForEditing(habitId)
        habits.updateHabit(requireNotNull(edit.value).copy(targetCycles = 1), editAuthority = edit.authority)
        val metricId = metrics.createMetric(com.dayforge.data.local.entity.MetricEntity(name = "Recovered timer metric", unit = "kg",
            iconResId = 0, colorHex = "#123456", appearance = ObjectAppearance(IconReference.Role("metric.custom"), "#123456", "theme")),
            creationAuthority = creator.capture())
        metrics.linkHabits(requireNotNull(database.metricDao().getMetricById(metricId)), setOf(habitId))
        // A legitimate persisted start from before process recreation. The real service performs
        // the first stop; no finished row, completed result, or receipt is fabricated by this fixture.
        val began = System.currentTimeMillis() - 61_000
        val session = UUID.randomUUID().toString()
        val row = requireNotNull(habits.getHabitById(habitId))
        // Keep this one-minute goal fixture away from midnight; cross-day allocation has its own suite.
        val zone = java.time.ZoneId.of(if (java.time.Instant.ofEpochMilli(began).atZone(java.time.ZoneOffset.UTC).hour in setOf(0, 23))
            "Asia/Shanghai" else "UTC")
        timerWriter.write(habitId, timerWriter.capture(habitId)) {
            database.timeLogDao().insertSyncedTimer(com.dayforge.data.local.entity.TimeLogEntity(habitId = habitId,
                uuid = session, startTime = began, endTime = null, durationSeconds = 0,
                date = java.time.Instant.ofEpochMilli(began).atZone(zone).toLocalDate().atStartOfDay(zone).toInstant().toEpochMilli(),
                timerNextCommandSequence = 2, timerControlGeneration = 1, timerLastCommandAt = began, timerTimezone = zone.id),
                com.dayforge.data.local.entity.TimerCommandEntity(sessionUuid = session, sequence = 1, commandType = "start",
                    occurredAt = began, expectedControlGeneration = 0, activityUuid = row.uuid, timezone = zone.id),
                com.dayforge.data.local.entity.TimerSegmentEntity(sessionUuid = session, sequence = 1, startedAt = began))
        }
        val originalStop = requireNotNull(timerWriter.capture(habitId))
        val followUps = mutableSetOf<android.app.Activity>()
        val monitor = androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry.getInstance()
        val callback = androidx.test.runner.lifecycle.ActivityLifecycleCallback { candidate, _ ->
            val owned = when (candidate) {
                is com.dayforge.widget.checkin.GoalCompletionActivity ->
                    com.dayforge.data.repository.TimerCompletionFollowUpClaim.read(candidate.intent)?.source?.sessionUuid == session
                is com.dayforge.widget.checkin.MetricPromptActivity ->
                    TimerActionAuthority.read(candidate.intent)?.sessionUuid == session
                else -> false
            }
            if (owned) followUps += candidate
        }
        instrumentation.runOnMainSync { monitor.addLifecycleCallback(callback) }
        try {
            send(null)
            awaitCommands(2); awaitServiceStopped()
            val confirm = context.getString(R.string.action_confirm_complete)
            val title = context.getString(R.string.post_checkin_title)
            val windows = TimerFollowUpWindow { compose }
            windows.awaitVisible(confirm)
            val (goal, displayed) = withContext(Dispatchers.Main.immediate) {
                check(followUps.none { it is com.dayforge.widget.checkin.MetricPromptActivity })
                val owner = monitor.getActivitiesInStage(androidx.test.runner.lifecycle.Stage.RESUMED)
                    .filterIsInstance<com.dayforge.widget.checkin.GoalCompletionActivity>().single()
                check(owner in followUps)
                owner to requireNotNull(com.dayforge.data.repository.TimerCompletionFollowUpClaim.read(owner.intent))
            }
            assertEquals(originalStop, displayed.source)
            windows.absent(title)
            val completed = requireNotNull(database.timeLogDao().getTimeLogByUuid(session))
            assertEquals(60_000L, completed.timerActiveElapsedMillis)
            assertEquals(listOf("start", "stop"), database.timeLogDao().getPendingTimerCommands().map { it.commandType })
            android.util.Log.i("TimerGoalJourney", "Verified original stop and goal before confirmation")
            if (android.os.Build.VERSION.SDK_INT >= 29) withContext(Dispatchers.Main.immediate) {
                check(followUps.none { it is com.dayforge.widget.checkin.MetricPromptActivity })
                windows.tap(confirm, goal)
            } else windows.tap(confirm, goal)
            windows.awaitVisible(title)
            val metricWindow = withContext(Dispatchers.Main.immediate) {
                monitor.getActivitiesInStage(androidx.test.runner.lifecycle.Stage.RESUMED)
                    .filterIsInstance<com.dayforge.widget.checkin.MetricPromptActivity>().single()
                    .also {
                        check(it in followUps)
                        assertEquals(originalStop, TimerActionAuthority.read(it.intent))
                    }
            }
            val obligation = requireNotNull(timerWriter.metricStop(habitId, session))
            assertFalse(obligation.goalPending)
            assertEquals("pending", obligation.metricStage)
            assertFalse(requireNotNull(habits.getHabitById(habitId)).isActive)
            assertEquals(completed, database.timeLogDao().getTimeLogByUuid(session))
            android.util.Log.i("TimerGoalJourney", "Verified metric invitation after the original goal decision")
            windows.tap(context.getString(R.string.post_checkin_skip), metricWindow)
            windows.awaitDismissal(title, metricWindow)
            assertEquals("skipped", requireNotNull(timerWriter.metricStop(habitId, session)).metricStage)
            val queues = database.syncOutboxDao().getAll()
            android.util.Log.i("TimerGoalJourney", "Verified skip before reopening the old intent")
            val late = com.dayforge.widget.checkin.GoalCompletionActivity.createIntent(context, habitId, "ignored", 1, 1,
                timerCompletion = displayed)
            ActivityScenario.launch<com.dayforge.widget.checkin.GoalCompletionActivity>(late).use { scenario ->
                awaitState { scenario.state == androidx.lifecycle.Lifecycle.State.DESTROYED }
            }
            assertEquals(queues, database.syncOutboxDao().getAll())
            assertEquals(completed, database.timeLogDao().getTimeLogByUuid(session))
            assertEquals(0, database.metricLogDao().countAll())
        } catch (failure: Throwable) {
            // Preserve the first failing assertion even if Android crashes while destroying a window.
            android.util.Log.e("TimerGoalJourney", "Failed before follow-up cleanup", failure)
            throw failure
        } finally {
            // Stop the producer before closing only this session's follow-up Activities. A failed
            // wait must not leave their lifecycle coroutines alive when @After closes this Room DB.
            try { stopService() } finally {
                try {
                    instrumentation.runOnMainSync { followUps.filterNot { it.isDestroyed }.forEach { it.finish() } }
                    awaitState {
                        var destroyed = false
                        instrumentation.runOnMainSync { destroyed = followUps.all { it.isDestroyed } }
                        destroyed
                    }
                } finally { instrumentation.runOnMainSync { monitor.removeLifecycleCallback(callback) } }
            }
        }
    }
}
