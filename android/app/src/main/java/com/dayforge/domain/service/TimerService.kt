package com.dayforge.domain.service

import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.SystemClock
import android.util.Log
import com.dayforge.data.local.DatabaseEpochPublication
import com.dayforge.data.local.DatabaseEpochValue
import com.dayforge.data.local.DatabaseRuntimeHost
import com.dayforge.data.local.PreferencesManager
import com.dayforge.data.api.NextSyncHttp
import com.dayforge.data.repository.renewTimerLease
import com.dayforge.data.repository.TimerLeaseResult
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import com.dayforge.data.local.entity.TimeLogEntity
import com.dayforge.data.local.entity.TimerCommandEntity
import com.dayforge.data.local.entity.TimerSegmentEntity
import com.dayforge.data.repository.LegacyWidgetTimerClaim
import com.dayforge.domain.model.TimerActionAuthority
import kotlinx.coroutines.CancellationException
import com.dayforge.util.DateTimeUtils
import com.dayforge.widget.WidgetRefreshScheduler
import com.dayforge.widget.checkin.GoalCompletionActivity
import com.dayforge.widget.timer.CountdownDiscardActivity
import com.dayforge.sync.AutoSyncCoordinator
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.retryWhen
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.time.ZoneId
import java.util.UUID
import javax.inject.Inject

/** The Room hint and the displayed timer must both belong to the current graph and
 * login. A delayed empty hint cannot dismiss a replacement timer in the same graph. */
internal suspend fun DatabaseRuntimeHost.confirmTimerDisplayEmpty(
    observed: DatabaseEpochValue<TimeLogEntity?>, displayed: DatabaseEpochPublication
): Boolean {
    if (observed.value != null || !observed.publication.belongsTo(this) ||
        !observed.publication.isCurrentInMemory() || !displayed.isCurrentInMemory()) return false
    return withSourceGraph(displayed) { it.timeLogDao.getActiveTimeLog() == null }
}

/**
 * Foreground service for reliable background timer execution.
 *
 * Uses Android's foreground service API to keep the timer running when the app
 * is backgrounded or the screen is off. Displays a persistent notification with
 * pause/resume/stop controls.
 *
 * All time calculations use System.currentTimeMillis() for actual timestamps.
 */
@AndroidEntryPoint
class TimerService : Service() {

    companion object {
        private const val TAG = "TimerService"

        // Actions for service commands
        const val ACTION_START = "com.dayforge.timer.START"
        const val ACTION_PAUSE = "com.dayforge.timer.PAUSE"
        const val ACTION_RESUME = "com.dayforge.timer.RESUME"
        const val ACTION_STOP = "com.dayforge.timer.STOP"
        const val ACTION_DISCARD = "com.dayforge.timer.DISCARD"

        // Intent extras
        const val EXTRA_HABIT_ID = "habitId"
        const val EXTRA_TARGET_MINUTES = "targetMinutes"
        const val EXTRA_IS_COUNTDOWN = "isCountdown"

        // Notification
        const val NOTIFICATION_ID = 1001
        const val TARGET_NOTIFICATION_ID = 1002
        const val THRESHOLD_NOTIFICATION_ID = 1003
        const val COUNTDOWN_COMPLETE_NOTIFICATION_ID = 1004
        const val CHANNEL_ID = "timer_channel"

        // Threshold settings
        const val THRESHOLD_MULTIPLIER = 3
        private const val HEARTBEAT_INTERVAL_MILLIS = 120_000L

    }

    // Dependency injection
    @Inject internal lateinit var databaseHost: com.dayforge.data.local.DatabaseRuntimeHost
    private val timeLogDao get() = databaseHost.boundGraph().timeLogDao
    private val habitDao get() = databaseHost.boundGraph().habitDao

    @Inject
    lateinit var preferencesManager: PreferencesManager

    @Inject internal lateinit var heartbeatHttp: NextSyncHttp

    @Inject
    lateinit var autoSyncCoordinator: AutoSyncCoordinator

    private val timerWriter get() = databaseHost.boundGraph().nextTimerWriter
    private val timerHistoryReader get() = databaseHost.boundGraph().timerHistoryReader

    // Coroutine scope for database operations
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val widgetTicker by lazy { com.dayforge.widget.timer.TimerWidgetTicker(this, serviceScope) }
    private val commandMutex = Mutex()
    @Volatile private var handlingStartId = 0
    private var tickerJob: Job? = null  // Periodic check for target notification

    // Timer state (persisted to TimeLogEntity for process recovery)
    private var currentLogId: Long = 0L  // ID of the active TimeLogEntity
    private var habitId: Long = 0
    private var targetMinutes: Int = 0
    private var isCountdown: Boolean = false  // false = countup mode, true = countdown mode
    private var startTime: Long = 0L  // Actual start time (epoch millis)
    private var isPaused: Boolean = false
    private var pausedAt: Long? = null  // Actual pause time (epoch millis)
    private var accumulatedPauseDuration: Long = 0L  // Total time spent paused
    private var timerSessionUuid: String? = null
    private var nextCommandSequence: Int = 1
    private var controlGeneration: Int = 0
    private var lastCommandAt: Long? = null
    private var timerTimezone: String? = null
    private var activeElapsedAtAnchor: Long = 0L
    private var elapsedRealtimeAnchor: Long? = null
    private var timerBootCount: Int? = null
    private var targetReachedNotified: Boolean = false  // Track if target notification was shown
    private val heartbeatInFlight = AtomicBoolean()
    private var activeAuthority: TimerActionAuthority? = null
    private var actionAuthority: TimerActionAuthority? = null
    private var activeLegacyWidget: LegacyWidgetTimerClaim? = null
    private var actionLegacyWidget: LegacyWidgetTimerClaim? = null
    private var maximumDurationSeconds: Int? = null

    // A heartbeat that was started before a pause or resume may finish after it. Its
    // deadline and pending-ACK backoff belong to the exact timer state it sampled.
    private class HeartbeatSchedule {
        val nextAt = AtomicLong()
        val pendingDelay = AtomicLong(5_000L)
    }

    private data class TimerPresentation(val habitId: Long, val targetMinutes: Int, val isCountdown: Boolean,
        val isPaused: Boolean, val startTime: Long, val accumulatedPause: Long, val activeElapsed: Long,
        val anchor: Long?, val bootCount: Int?, val sessionUuid: String?, val controlGeneration: Int,
        val maximumDurationSeconds: Int?, val authority: TimerActionAuthority?, val legacy: LegacyWidgetTimerClaim?,
        val source: com.dayforge.data.local.DatabaseEpochPublication, val heartbeat: HeartbeatSchedule)
    @Volatile private var presentation: TimerPresentation? = null
    private var sourceRegistration: Any? = null
    // A null-action system recovery request contains no old business input or transition.
    // If metadata preparation needs attention, retain only this read/republication intent.
    private var pendingPreparationRecovery = false
    private val sourceRechecks = kotlinx.coroutines.channels.Channel<Unit>(kotlinx.coroutines.channels.Channel.CONFLATED)
    private val sourceListener = object : com.dayforge.data.local.DatabaseRuntimeHost.MemoryListener {
        override fun transition(blocked: Boolean) {
            val old = presentation
            if (blocked || old?.source?.isCurrentInMemory() != true) {
                presentation = null // Synchronous memory revocation, never SQL/Binder/cancel here.
                sourceRechecks.trySend(Unit)
            }
        }
    }

    private fun publishCurrentNotificationState(): Boolean {
        val source = databaseHost.currentPublication()
        val heartbeat = presentation?.takeIf {
            it.source.isCurrentInMemory() && it.authority == activeAuthority &&
                it.sessionUuid == timerSessionUuid && it.controlGeneration == controlGeneration && it.isPaused == isPaused
        }?.heartbeat ?: HeartbeatSchedule()
        val value = TimerPresentation(habitId, targetMinutes, isCountdown, isPaused, startTime,
            accumulatedPauseDuration, activeElapsedAtAnchor, elapsedRealtimeAnchor, timerBootCount,
            timerSessionUuid, controlGeneration, maximumDurationSeconds, activeAuthority, activeLegacyWidget, source, heartbeat)
        val published = source.publish { presentation = value }
        if (!published) { presentation = null; sourceRechecks.trySend(Unit) }
        return published
    }
    private fun elapsedSeconds(value: TimerPresentation): Int {
        if (value.startTime == 0L) return 0
        val elapsed = if (value.isPaused) value.activeElapsed.coerceAtLeast(0)
        else if (value.anchor != null && value.bootCount == currentBootCount())
            (value.activeElapsed + SystemClock.elapsedRealtime() - value.anchor).coerceAtLeast(0)
        else maxOf(value.activeElapsed, System.currentTimeMillis() - value.startTime - value.accumulatedPause).coerceAtLeast(0)
        return (elapsed / 1_000L).coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()
    }

    private suspend fun withTimerGraph(work: com.dayforge.data.local.DatabaseRuntimeHost.Work =
        com.dayforge.data.local.DatabaseRuntimeHost.Work.COMMAND, body: suspend () -> Unit) {
        try { databaseHost.withGraph(work) {
            if (work == com.dayforge.data.local.DatabaseRuntimeHost.Work.CONTROL &&
                databaseHost.sessionPreparation.value !is com.dayforge.data.local.SessionPreparationState.Satisfied)
                throw com.dayforge.data.local.DatabaseRuntimeHost.SessionPreparationUnavailable(databaseHost.sessionPreparation.value)
            body()
        } }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (_: com.dayforge.data.local.DatabaseRuntimeHost.SessionPreparationUnavailable) {
            // A preparation refusal has not executed a timer transition. Keep any running
            // timer and its anchors; never turn it into STOP/DISCARD or replay its command.
            if (currentLogId == 0L && !pendingPreparationRecovery) stopServiceAndClearNotification()
        }
        catch (failure: Exception) {
            Log.e(TAG, "Timer database lifetime unavailable; persistent state retained", failure)
            clearState(); stopServiceAndClearNotification()
        }
    }
    private fun graphOutcomeIsUnknown(): Boolean {
        val runtime = com.dayforge.data.local.CountTrustRuntime.forDatabase(databaseHost.boundGraph().database)
        return runtime?.retirementReasons?.any { it in setOf(
            com.dayforge.data.local.CountTrustRetirementReason.UNKNOWN_BEGIN,
            com.dayforge.data.local.CountTrustRetirementReason.UNKNOWN_END,
            com.dayforge.data.local.CountTrustRetirementReason.TRANSACTION_STATE_UNKNOWN) } == true
    }

    private lateinit var notificationManager: NotificationManager
    private lateinit var notificationFactory: TimerNotificationFactory

    override fun onCreate() {
        super.onCreate()
        notificationManager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        notificationFactory = TimerNotificationFactory(this)
        notificationFactory.createChannel(notificationManager)
        sourceRegistration = databaseHost.observeMemory(sourceListener)
        serviceScope.launch { observeActiveTimer() }
        serviceScope.launch {
            databaseHost.sessionPreparation.collect { preparation ->
                if (preparation is com.dayforge.data.local.SessionPreparationState.Satisfied) commandMutex.withLock {
                    if (pendingPreparationRecovery) withTimerGraph(com.dayforge.data.local.DatabaseRuntimeHost.Work.CONTROL) {
                        // A fresh independent current-owner read, never the rejected action.
                        pendingPreparationRecovery = false
                        recoverPersistedTimer()
                    }
                }
            }
        }
        serviceScope.launch {
            for (event in sourceRechecks) commandMutex.withLock {
                if (currentLogId > 0L) withTimerGraph(com.dayforge.data.local.DatabaseRuntimeHost.Work.COMMAND) {
                    preserveRunningTimerAfterRejectedWidgetCommand()
                }
            }
        }
    }

    /** Another device's committed terminal can end our timer without changing the account
     * or graph. An empty Room emission may also be delayed across a local timer switch.
     * Recheck the current presentation under the command lock. Never send a Stop or
     * interpret a heartbeat failure as a terminal. */
    private suspend fun observeActiveTimer() {
        databaseHost.observe { it.timeLogDao.getActiveTimeLogFlow() }
            .onEach { observed ->
                if (observed.value != null) return@onEach
                commandMutex.withLock {
                    val view = presentation ?: return@withLock
                    if (!databaseHost.confirmTimerDisplayEmpty(observed, view.source)) return@withLock
                    if (presentation !== view || !view.source.publish(::clearState)) return@withLock
                    // Let an in-flight notification update finish before removing the foreground entry.
                    tickerJob?.cancelAndJoin()
                    stopServiceAndClearNotification()
                    notifyWidgetUpdate(view.habitId)
                }
            }
            .retryWhen { error, _ ->
                if (error is CancellationException || error !is Exception) return@retryWhen false
                Log.w(TAG, "Could not recheck the active timer display: ${error.javaClass.simpleName}")
                delay(5_000)
                true
            }.collect()
    }

    override fun onStartCommand(received: Intent?, flags: Int, startId: Int): Int {
        val intent = received?.let(::Intent) // Freeze the command's scalar/string extras before asynchronous work.
        // A service promoted with startForegroundService must enter the foreground
        // before Room recovery can run. The placeholder is replaced as soon as
        // persisted state has been restored on the IO dispatcher.
        startForegroundWithNotification()
        val action = intent?.action
        val hasLegacyWidgetClaim = LegacyWidgetTimerClaim.isPresent(intent)
        val hasActionAuthority = TimerActionAuthority.isPresent(intent)
        val unclaimedSystemRecovery = action == null && !hasLegacyWidgetClaim && !hasActionAuthority
        val expectedHabitId = intent?.getLongExtra(EXTRA_HABIT_ID, 0L)?.takeIf { it > 0 }
        // Enter the mutex in Android delivery order. Execute the command on IO afterward;
        // two commands delivered together must not race each other to the mutex on Dispatchers.IO.
        serviceScope.launch(Dispatchers.Main.immediate) {
            commandMutex.withLock {
                handlingStartId = startId
                withContext(Dispatchers.IO) {
                    if (unclaimedSystemRecovery) pendingPreparationRecovery = true
                    // Only the original null-action persisted-state recovery is CONTROL.
                    // Explicit user/OS commands, threshold stops and heartbeat are ordinary work.
                    withTimerGraph(if (action == null) com.dayforge.data.local.DatabaseRuntimeHost.Work.CONTROL
                        else com.dayforge.data.local.DatabaseRuntimeHost.Work.COMMAND) {
                    runCatching {
                        val knownAction = action in setOf(ACTION_START, ACTION_PAUSE, ACTION_RESUME, ACTION_STOP, ACTION_DISCARD)
                        // A malformed or misrouted explicit claim is never a system recovery entry.
                        require(!hasLegacyWidgetClaim || knownAction) { "LEGACY_WIDGET_TIMER_ACTION_REQUIRED" }
                        require(action != null || !hasActionAuthority) { "TIMER_ACTION_REQUIRED" }
                        actionAuthority = TimerActionAuthority.read(intent)
                        actionLegacyWidget = LegacyWidgetTimerClaim.read(intent)
                        require(!hasLegacyWidgetClaim || actionLegacyWidget != null) { "LEGACY_WIDGET_TIMER_CLAIM_REQUIRED" }
                        require(actionAuthority == null || actionLegacyWidget == null)
                        if (knownAction) {
                            // Old unbound notification formats are rejected, never converted to
                            // a new current-owner command. The explicit null-action system recovery
                            // below is a separate read/republication entry.
                            require(actionAuthority != null || actionLegacyWidget != null) { "TIMER_ACTION_SOURCE_REQUIRED" }
                            timerWriter.requireAction(requireNotNull(expectedHabitId), actionAuthority, actionLegacyWidget)
                        }
                        when (action) {
                            ACTION_START -> handleStart(intent)
                            ACTION_PAUSE -> handlePause(expectedHabitId)
                            ACTION_RESUME -> handleResume(expectedHabitId)
                            ACTION_STOP -> handleStop(expectedHabitId, com.dayforge.domain.model.TimerStopOrigin.read(intent))
                            ACTION_DISCARD -> handleDiscard(expectedHabitId)
                            null -> { pendingPreparationRecovery = false; recoverPersistedTimer() }
                            else -> stopIfNoPersistedTimer()
                        }
                    }.onFailure { error ->
                        if (error is CancellationException) throw error
                        Log.e(TAG, "Timer command failed: $action", error)
                        // A rejected widget command does not become the owner of a different persisted timer.
                        actionAuthority = null
                        actionLegacyWidget = null
                        if (graphOutcomeIsUnknown()) {
                            // Do not queue a new SQLite writer behind an uncertain original END.
                            // The Host's actual native drain and original persistent recovery own it.
                            clearState(); stopServiceAndClearNotification()
                        } else if (action != null) {
                            preserveRunningTimerAfterRejectedWidgetCommand()
                        } else {
                            // Failed current-owner recovery must not fall through to an unbound recovery.
                            clearState()
                            stopServiceAndClearNotification()
                        }
                    }
                    }
                }
            }
        }
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        super.onDestroy()
        presentation = null
        sourceRegistration = null
        sourceRechecks.close()
        tickerJob?.cancel()
        serviceScope.cancel()
    }

    /**
     * Starts a periodic ticker to check for target duration and update notification.
     * Checks every second when timer is running (not paused).
     */
    private fun startTicker() {
        tickerJob?.cancel()
        notifyWidgetUpdate()
        tickerJob = serviceScope.launch {
            while (isActive) {
                delay(1000)  // Check every second
                val view = presentation?.takeIf { it.source.isCurrentInMemory() } ?: continue
                if (!view.isPaused) {
                    // Update notification with current elapsed time
                    updateNotification()

                    // Conflated display work is owned by this foreground service.
                    widgetTicker.tick(view.habitId)

                    // Countdown mode: check for auto-complete at zero
                    // Per TIMER-06: countdown stops at zero, cannot exceed target
                    if (view.isCountdown) {
                        val elapsedSeconds = elapsedSeconds(view)
                        val targetSeconds = view.targetMinutes * 60
                        val remainingSeconds = targetSeconds - elapsedSeconds

                        if (remainingSeconds <= 0) {
                            // Per TIMER-05: countdown auto-completes at zero and records TimeLogEntity
                            launchTerminalStop(view)
                            return@launch  // Exit ticker loop
                        }
                    } else {
                        // Countup mode: check for target completion notification
                        // Per TIMER-07: countup mode continues past target
                        if (view.targetMinutes > 0 && !targetReachedNotified) {
                            val elapsedSeconds = elapsedSeconds(view)
                            val targetSeconds = view.targetMinutes * 60

                            if (elapsedSeconds >= targetSeconds) {
                                commandMutex.withLock {
                                    if (presentation === view && view.source.isCurrentInMemory()) {
                                        showTargetReachedNotification(); targetReachedNotified = true
                                    }
                                }
                            }
                        }

                        // Check for threshold (D-07: target × 3, D-08: auto-stop)
                        val thresholdMinutes = view.targetMinutes * THRESHOLD_MULTIPLIER
                        if (thresholdMinutes > 0 && view.targetMinutes > 0) {
                            val elapsedSeconds = elapsedSeconds(view)
                            val elapsedMinutes = elapsedSeconds / 60

                            if (elapsedMinutes >= thresholdMinutes || view.maximumDurationSeconds?.let { elapsedSeconds >= it } == true) {
                                launchTerminalStop(view)
                                return@launch  // Exit ticker loop
                            }
                        }
                        if (view.targetMinutes == 0 && view.maximumDurationSeconds?.let { elapsedSeconds(view) >= it } == true) {
                            launchTerminalStop(view)
                            return@launch
                        }
                    }
                }
                maybeHeartbeat(view)
            }
        }
    }

    private suspend fun launchTerminalStop(view: TimerPresentation) {
        val finishingTicker = kotlinx.coroutines.currentCoroutineContext()[Job]
        val capturedAuthority = view.authority
        val capturedLegacy = view.legacy
        val capturedHabitId = view.habitId
        serviceScope.launch {
            commandMutex.withLock {
                if (presentation !== view || !view.source.isCurrentInMemory()) {
                    // Pause/resume can republish on the same ticker while this tick waits.
                    // Leave any replacement ticker alone and never run an old stop on its graph.
                    if (tickerJob === finishingTicker && presentation?.source?.isCurrentInMemory() == true) startTicker()
                    return@withLock
                }
                withTimerGraph {
                    actionAuthority = capturedAuthority
                    actionLegacyWidget = capturedLegacy
                    runCatching {
                        timerWriter.requireAction(capturedHabitId, capturedAuthority, capturedLegacy)
                        // A peer may have ended this session before Room delivered the empty hint.
                        if (presentation === view && view.source.isCurrentInMemory()) {
                            if (view.isCountdown) showCountdownCompleteNotification() else showThresholdReachedNotification()
                        }
                        handleStop(capturedHabitId.takeIf { it > 0 }, com.dayforge.domain.model.TimerStopOrigin.AUTOMATIC)
                    }.onFailure {
                        if (it is CancellationException) throw it
                        Log.e(TAG, "Automatic timer stop failed", it)
                        // A queued tick can outlive its presentation and a newer Android start ID.
                        if (presentation === view) stopServiceAndClearNotification()
                    }
                }
            }
        }
    }

    private fun maybeHeartbeat(view: TimerPresentation) {
        val ticket = view.authority ?: return
        val session = view.sessionUuid ?: return
        val now = SystemClock.elapsedRealtime()
        if (ticket.challengeContract != 1 || ticket.sessionUuid != session ||
            now < view.heartbeat.nextAt.get() || !heartbeatInFlight.compareAndSet(false, true)) return
        val next = now + HEARTBEAT_INTERVAL_MILLIS
        view.heartbeat.nextAt.set(next)
        // This job owns no command mutex. A blocked socket cannot delay ticks, pause, stop or the threshold.
        serviceScope.launch {
            fun current() = presentation === view && view.source.isCurrentInMemory()
            suspend fun capture() = databaseHost.withSourceGraph(view.source) { graph ->
                check(current())
                graph.nextTimerWriter.heartbeatAccess(view.habitId, ticket, view.controlGeneration, view.isPaused)
            }
            try {
                val access = capture()
                if (access == null) {
                    // The original timer command is still queued. Do not send a heartbeat for an unacknowledged state.
                    if (current()) {
                        val delay = view.heartbeat.pendingDelay.get()
                        view.heartbeat.pendingDelay.compareAndSet(delay, (delay * 2).coerceAtMost(HEARTBEAT_INTERVAL_MILLIS))
                        view.heartbeat.nextAt.compareAndSet(next, now + delay)
                    }
                    return@launch
                }
                view.heartbeat.pendingDelay.set(5_000L)
                val result = renewTimerLease(heartbeatHttp, access, ticket.habitUuid, session, view.controlGeneration, view.isPaused) {
                    current() && capture() == access
                }
                if (result == TimerLeaseResult.REFRESH_REQUIRED && current()) autoSyncCoordinator.enqueueNow()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                // Connectivity and stale proofs cannot modify the local timer or publish another controller.
                Log.d(TAG, "Timer lease renewal deferred", error)
            } finally {
                heartbeatInFlight.set(false)
            }
        }
    }

    /** Full invalidation after a committed timer transition, never once per second. */
    private fun notifyWidgetUpdate() {
        notifyWidgetUpdate(habitId)
    }

    private fun notifyWidgetUpdate(updatedHabitId: Long) {
        if (updatedHabitId == 0L) return

        WidgetRefreshScheduler.request(this)
    }

    /**
     * Shows a notification when the target duration is reached.
     * Per D-14, timer continues running after target is reached.
     */
    private fun showTargetReachedNotification() {
        notificationManager.notify(
            TARGET_NOTIFICATION_ID,
            notificationFactory.createTargetReachedNotification()
        )
    }

    /**
     * Shows a notification when the threshold duration is reached.
     * Per D-08, timer auto-stops when reaching threshold.
     */
    private fun showThresholdReachedNotification() {
        notificationManager.notify(
            THRESHOLD_NOTIFICATION_ID,
            notificationFactory.createThresholdReachedNotification()
        )
    }

    /**
     * Shows a notification when countdown reaches zero.
     * Per TIMER-05: countdown auto-completes at zero and records TimeLogEntity.
     */
    private fun showCountdownCompleteNotification() {
        notificationManager.notify(
            COUNTDOWN_COMPLETE_NOTIFICATION_ID,
            notificationFactory.createCountdownCompleteNotification()
        )
    }

    private suspend fun handleStart(intent: Intent) {
        val requestedHabitId = intent.getLongExtra(EXTRA_HABIT_ID, 0L)
        if (requestedHabitId <= 0L) {
            stopIfNoPersistedTimer()
            return
        }
        val widgetGuard = com.dayforge.domain.model.TimerStartGuard.read(intent)
        if (widgetGuard != null) timerWriter.requireWidgetStart(requestedHabitId, requireNotNull(actionAuthority), widgetGuard)
        actionLegacyWidget?.let { timerWriter.requireLegacyWidgetStart(it) }

        // Recovery must win over the daily-completion guard. Otherwise a
        // process-recreated timer can be orphaned merely because an earlier
        // session already met today's target.
        val existingLog = timeLogDao.getActiveTimeLog()
        if (existingLog?.habitId == requestedHabitId) {
            if (!restoreState(existingLog)) {
                stopServiceAndClearNotification()
                return
            }
            updateNotification()
            autoSyncCoordinator.enqueueNow()
            startTicker()
            return
        }

        val requestedHabit = habitDao.getVisibleHabitByIdSync(requestedHabitId)
        if (requestedHabit == null) {
            stopIfNoPersistedTimer()
            return
        }

        val todayStart = DateTimeUtils.startOfDayMillis()
        val todayEnd = DateTimeUtils.startOfNextDayMillis(todayStart)
        val completedSecondsToday: Long = if (requestedHabit.appearance != null) timerHistoryReader.readProjection(requestedHabit).todaySeconds else timeLogDao.getCompletedDurationSecondsForDate(
            requestedHabitId,
            java.time.LocalDate.now().toString(),
            todayStart,
            todayEnd
        ).toLong()
        val targetSeconds = requestedHabit.targetValue * 60
        if (targetSeconds > 0 && completedSecondsToday >= targetSeconds) {
            Log.d(TAG, "handleStart: habit $requestedHabitId already completed today")
            if (existingLog != null && restoreState(existingLog)) {
                updateNotification()
                startTicker()
            } else {
                clearState()
                stopServiceAndClearNotification()
            }
            return
        }

        if (existingLog != null) {
            interruptTimer(existingLog, widgetGuard?.incumbent)
            // Only consume the incumbent after its exact original session has committed its terminal transition.
            // Keep the original requested identity; the final START transaction still requires global absence.
            actionLegacyWidget = actionLegacyWidget?.copy(incumbent = null)
        }

        habitId = requestedHabitId
        targetMinutes = requestedHabit.targetValue
        isCountdown = requestedHabit.isCountdown

        startTime = System.currentTimeMillis()
        isPaused = false
        pausedAt = null
        accumulatedPauseDuration = 0L
        nextCommandSequence = 2
        controlGeneration = 1
        lastCommandAt = startTime
        timerTimezone = ZoneId.systemDefault().id
        activeElapsedAtAnchor = 0L
        elapsedRealtimeAnchor = SystemClock.elapsedRealtime()
        timerBootCount = currentBootCount()

        val sessionUuid = UUID.randomUUID().toString()
        timerSessionUuid = sessionUuid
        val capturedTimezone = requireNotNull(timerTimezone)
        currentLogId = timerWriter.write(habitId, actionAuthority, actionLegacyWidget) { timerWriter.applyTransition(com.dayforge.data.repository.TimerTransition.Start(
            TimeLogEntity(
                habitId = habitId,
                startTime = startTime,
                endTime = null,
                durationSeconds = 0,
                isPaused = false,
                pausedAt = null,
                accumulatedPauseMillis = 0,
                timerNextCommandSequence = nextCommandSequence,
                timerControlGeneration = controlGeneration,
                timerLastCommandAt = startTime,
                timerTimezone = capturedTimezone,
                timerActiveElapsedMillis = 0,
                timerElapsedRealtimeAnchor = elapsedRealtimeAnchor,
                timerBootCount = timerBootCount,
                date = DateTimeUtils.startOfDayMillis(),
                uuid = sessionUuid
            ),
            timerCommand(
                sessionUuid = sessionUuid,
                sequence = 1,
                type = "start",
                occurredAt = startTime,
                generation = 0,
                activityUuid = requestedHabit.uuid,
                timezone = capturedTimezone
            ),
            TimerSegmentEntity(
                sessionUuid = sessionUuid,
                sequence = 1,
                startedAt = startTime
            )
        )) }
        activeAuthority = if (actionLegacyWidget != null) null else timerWriter.capture(habitId)
        activeLegacyWidget = actionLegacyWidget?.running(sessionUuid, nextCommandSequence)
        maximumDurationSeconds = timerWriter.policy(habitId, sessionUuid)?.maxDurationSeconds
        publishCurrentNotificationState()
        updateNotification()
        autoSyncCoordinator.enqueueNow()
        startTicker()
    }

    private suspend fun recoverPersistedTimer() {
        activeAuthority = null; activeLegacyWidget = null
        actionAuthority = null; actionLegacyWidget = null
        val existingLog = timeLogDao.getActiveTimeLog()
        if (existingLog != null) {
            val currentHabit = requireNotNull(habitDao.getHabitById(existingLog.habitId))
            if (currentHabit.appearance == null) {
                // A system restart is a distinct current-owner entry, never a retry that upgrades an old widget claim.
                actionLegacyWidget = timerWriter.captureLegacyConfirmation(currentHabit, existingLog)
            }
        }
        if (existingLog == null || !restoreState(existingLog)) {
            stopServiceAndClearNotification()
            return
        }
        updateNotification()
        startTicker()
    }

    private suspend fun restoreState(log: TimeLogEntity): Boolean {
        val habit = habitDao.getHabitByIdSync(log.habitId) ?: return false
        val policy = timerWriter.policy(log.habitId, log.uuid)
        currentLogId = log.id
        habitId = log.habitId
        targetMinutes = policy?.targetSeconds?.div(60) ?: habit.targetValue
        isCountdown = policy?.isCountdown ?: habit.isCountdown
        maximumDurationSeconds = policy?.maxDurationSeconds
        activeLegacyWidget = (actionLegacyWidget ?: activeLegacyWidget)?.takeIf {
            it.identity.habitId == log.habitId && it.sessionUuid == log.uuid
        }
        activeAuthority = if (activeLegacyWidget != null) null else timerWriter.capture(log.habitId)
        startTime = log.startTime
        isPaused = log.isPaused
        pausedAt = log.pausedAt
        accumulatedPauseDuration = log.accumulatedPauseMillis
        timerSessionUuid = log.uuid
        nextCommandSequence = log.timerNextCommandSequence
        controlGeneration = log.timerControlGeneration
        lastCommandAt = log.timerLastCommandAt
        timerTimezone = log.timerTimezone
        activeElapsedAtAnchor = log.timerActiveElapsedMillis
        elapsedRealtimeAnchor = log.timerElapsedRealtimeAnchor
        timerBootCount = log.timerBootCount
        targetReachedNotified = targetMinutes > 0 &&
            calculateElapsedSeconds() >= targetMinutes * 60
        return publishCurrentNotificationState()
    }

    private suspend fun ensureRestoredState(expectedHabitId: Long?): Boolean {
        val expectedSession = actionAuthority?.sessionUuid ?: actionLegacyWidget?.sessionUuid
        val expectedSequence = actionAuthority?.nextSequence ?: actionLegacyWidget?.nextSequence
        val inMemoryMatches = presentation?.source?.isCurrentInMemory() == true && currentLogId > 0L && timerSessionUuid != null &&
            (expectedHabitId == null || habitId == expectedHabitId) && expectedSession == timerSessionUuid &&
            expectedSequence == nextCommandSequence
        if (inMemoryMatches) return true

        val active = timeLogDao.getActiveTimeLog() ?: return false
        if (expectedHabitId != null && active.habitId != expectedHabitId) {
            Log.w(TAG, "Ignoring stale timer command for habit $expectedHabitId")
            return false
        }
        return restoreState(active)
    }

    private suspend fun interruptTimer(log: TimeLogEntity, capturedIncumbent: TimerActionAuthority? = null) {
        val interruptedHabit = habitDao.getHabitByIdSync(log.habitId)
        val policy = timerWriter.policy(log.habitId, log.uuid)
        val oldAction = actionAuthority
        val oldLegacy = actionLegacyWidget
        actionAuthority = capturedIncumbent ?: timerWriter.capture(log.habitId)
        actionLegacyWidget = oldLegacy?.incumbentClaim()
        check(oldAction == null || actionAuthority?.session() == oldAction.session()) { "TIMER_INTERRUPTION_STALE_ACCOUNT" }
        val elapsedSeconds = calculateElapsedSecondsForLog(log)
        val targetSeconds = policy?.targetSeconds ?: ((interruptedHabit?.targetValue ?: 0) * 60)
        val shouldSave = (policy?.isCountdown ?: interruptedHabit?.isCountdown) != true &&
            targetSeconds > 0 && elapsedSeconds >= targetSeconds

        if (shouldSave) {
            val safeElapsed = elapsedSeconds.coerceAtMost(
                policy?.maxDurationSeconds ?: calculateSafeDurationLimit(false, interruptedHabit?.targetValue ?: 0)
            )
            finishInterruptedTimer(log, safeElapsed, oldLegacy)
        } else {
            cancelInterruptedTimer(log, oldLegacy)
        }
        notifyWidgetUpdate(log.habitId)
        tickerJob?.cancel()
        tickerJob = null
        clearState()
        actionAuthority = oldAction
        actionLegacyWidget = oldLegacy
    }

    /**
     * Calculates elapsed seconds for a given TimeLogEntity.
     * Used when stopping an existing timer for a different habit.
     */
    private fun calculateElapsedSecondsForLog(log: TimeLogEntity): Int {
        return TimerElapsedCalculator.elapsedSeconds(log, this)
    }

    private suspend fun finishInterruptedTimer(log: TimeLogEntity, durationSeconds: Int,
        legacySwitchTarget: LegacyWidgetTimerClaim? = null) {
        val endTime = if (!log.isPaused) {
            val segments = timeLogDao.getTimerSegments(log.uuid)
            val closedDuration = segments.sumOf { segment ->
                segment.endedAt?.let { (it - segment.startedAt).coerceAtLeast(0) } ?: 0L
            }
            val open = segments.lastOrNull { it.endedAt == null }
            if (open != null) {
                open.startedAt + (durationSeconds * 1_000L - closedDuration).coerceAtLeast(1)
            } else {
                maxOf(System.currentTimeMillis(), (log.timerLastCommandAt ?: log.startTime) + 1)
            }
        } else {
            maxOf(System.currentTimeMillis(), (log.timerLastCommandAt ?: log.startTime) + 1)
        }
        timerWriter.writeServiceTerminal(log.habitId, actionAuthority, actionLegacyWidget, legacySwitchTarget, transition = com.dayforge.data.repository.TimerTransition.Stop(
            id = log.id,
            endTime = endTime,
            durationSeconds = durationSeconds,
            accumulatedPauseMillis = log.accumulatedPauseMillis,
            nextSequence = log.timerNextCommandSequence + 1,
            activeElapsedMillis = durationSeconds * 1_000L,
            command = timerCommand(
                log.uuid,
                log.timerNextCommandSequence,
                "stop",
                endTime,
                log.timerControlGeneration,
                activeElapsedMillis = durationSeconds * 1_000L
            ),
            wasPaused = log.isPaused
        ))
    }

    private suspend fun cancelInterruptedTimer(log: TimeLogEntity, legacySwitchTarget: LegacyWidgetTimerClaim? = null) {
        val commandAt = maxOf(
            System.currentTimeMillis(),
            (log.timerLastCommandAt ?: log.startTime) + 1
        )
        timerWriter.writeServiceTerminal(log.habitId, actionAuthority, actionLegacyWidget, legacySwitchTarget, transition = com.dayforge.data.repository.TimerTransition.Cancel(
            log,
            timerCommand(
                log.uuid,
                log.timerNextCommandSequence,
                "cancel",
                commandAt,
                log.timerControlGeneration
            )
        ))
    }

    private fun nextCommandTime(): Long {
        val value = maxOf(System.currentTimeMillis(), (lastCommandAt ?: 0L) + 1)
        lastCommandAt = value
        return value
    }

    private fun timerCommand(
        sessionUuid: String,
        sequence: Int,
        type: String,
        occurredAt: Long,
        generation: Int = controlGeneration,
        activityUuid: String? = null,
        timezone: String? = null,
        activeElapsedMillis: Long? = null
    ) = TimerCommandEntity(
        sessionUuid = sessionUuid,
        sequence = sequence,
        commandType = type,
        occurredAt = occurredAt,
        expectedControlGeneration = generation,
        activityUuid = activityUuid,
        timezone = timezone,
        activeElapsedMillis = activeElapsedMillis
    )

    private suspend fun handlePause(expectedHabitId: Long?) {
        if (!ensureRestoredState(expectedHabitId)) {
            stopIfNoPersistedTimer()
            return
        }
        if (isPaused) return

        val activeElapsed = calculateElapsedMillis()
        val commandAt = nextRunningBoundary(activeElapsed)
        val sessionUuid = requireNotNull(timerSessionUuid)
        val sequence = nextCommandSequence
        timerWriter.write(habitId, actionAuthority, actionLegacyWidget) { timerWriter.applyTransition(com.dayforge.data.repository.TimerTransition.Pause(
            id = currentLogId,
            isPaused = true,
            pausedAt = commandAt,
            accumulatedPauseMillis = accumulatedPauseDuration,
            nextSequence = sequence + 1,
            commandAt = commandAt,
            activeElapsedMillis = activeElapsed,
            elapsedRealtimeAnchor = null,
            bootCount = timerBootCount,
            command = timerCommand(
                sessionUuid, sequence, "pause", commandAt,
                activeElapsedMillis = activeElapsed
            ),
            resumedSegment = null
        )) }

        activeElapsedAtAnchor = activeElapsed
        elapsedRealtimeAnchor = null
        isPaused = true
        pausedAt = commandAt
        nextCommandSequence = sequence + 1
        activeAuthority = if (actionLegacyWidget != null) null else timerWriter.capture(habitId)
        // A successful ordinary App control explicitly takes over its existing v4 path.
        activeLegacyWidget = actionLegacyWidget?.running(sessionUuid, nextCommandSequence)
        publishCurrentNotificationState()
        notifyWidgetUpdate()
        autoSyncCoordinator.enqueueNow()
        updateNotification()
    }

    private suspend fun handleResume(expectedHabitId: Long?) {
        if (!ensureRestoredState(expectedHabitId)) {
            stopIfNoPersistedTimer()
            return
        }
        val previousPausedAt = pausedAt
        if (!isPaused || previousPausedAt == null) return

        val resumedAt = nextCommandTime()
        val resumedAccumulatedPause = accumulatedPauseDuration +
            (resumedAt - previousPausedAt).coerceAtLeast(0L)
        val resumedElapsedAnchor = SystemClock.elapsedRealtime()
        val resumedBootCount = currentBootCount()
        val sessionUuid = requireNotNull(timerSessionUuid)
        val sequence = nextCommandSequence
        timerWriter.write(habitId, actionAuthority, actionLegacyWidget) { timerWriter.applyTransition(com.dayforge.data.repository.TimerTransition.Pause(
            id = currentLogId,
            isPaused = false,
            pausedAt = null,
            accumulatedPauseMillis = resumedAccumulatedPause,
            nextSequence = sequence + 1,
            commandAt = resumedAt,
            activeElapsedMillis = activeElapsedAtAnchor,
            elapsedRealtimeAnchor = resumedElapsedAnchor,
            bootCount = resumedBootCount,
            command = timerCommand(sessionUuid, sequence, "resume", resumedAt),
            resumedSegment = TimerSegmentEntity(
                sessionUuid = sessionUuid,
                sequence = sequence,
                startedAt = resumedAt
            )
        )) }

        accumulatedPauseDuration = resumedAccumulatedPause
        isPaused = false
        pausedAt = null
        elapsedRealtimeAnchor = resumedElapsedAnchor
        timerBootCount = resumedBootCount
        nextCommandSequence = sequence + 1
        activeAuthority = if (actionLegacyWidget != null) null else timerWriter.capture(habitId)
        activeLegacyWidget = actionLegacyWidget?.running(sessionUuid, nextCommandSequence)
        publishCurrentNotificationState()
        notifyWidgetUpdate()
        autoSyncCoordinator.enqueueNow()
        updateNotification()
    }

    private suspend fun handleStop(expectedHabitId: Long?, origin: com.dayforge.domain.model.TimerStopOrigin) {
        if (!ensureRestoredState(expectedHabitId)) {
            stopIfNoPersistedTimer()
            return
        }
        // Per TIMER-08: Check if timer is incomplete before stopping
        // Countdown: incomplete if remaining > 0
        // Countup: incomplete if elapsed < target
        val targetSeconds = targetMinutes * 60
        val elapsedSeconds = calculateElapsedSeconds()
        val isIncomplete = if (isCountdown) {
            (targetSeconds - elapsedSeconds) > 0
        } else {
            targetMinutes > 0 && elapsedSeconds < targetSeconds
        }

        if (isIncomplete) {
            // Show discard confirmation dialog for incomplete sessions
            Log.d(TAG, "handleStop: incomplete session (isCountdown=$isCountdown, elapsed=$elapsedSeconds, target=$targetSeconds)")
            val remainingOrElapsedSeconds = if (isCountdown) {
                targetSeconds - elapsedSeconds  // remaining for countdown
            } else {
                elapsedSeconds  // elapsed for countup
            }
            val intent = CountdownDiscardActivity.createIntent(
                this,
                habitId,
                targetMinutes,
                remainingOrElapsedSeconds,
                isCountdown,
                actionAuthority,
                actionLegacyWidget ?: if (actionAuthority == null) {
                    val log = requireNotNull(timeLogDao.getById(currentLogId))
                    check(log.uuid == timerSessionUuid)
                    timerWriter.captureLegacyConfirmation(requireNotNull(habitDao.getHabitById(habitId)), log)
                } else null
            )
            startActivity(intent)
            return  // Don't stop the timer, let user decide
        }

        // Stop the ticker
        tickerJob?.cancel()
        tickerJob = null

        val stoppedHabitId = habitId
        val logIdToStop = currentLogId
        if (logIdToStop > 0L) {
            val rawActiveElapsedMillis = calculateElapsedMillis()
            val rawDurationSeconds = (rawActiveElapsedMillis / 1_000L)
                .coerceIn(0, Int.MAX_VALUE.toLong()).toInt()

            // Clamp duration to safe limit to prevent abnormal values from system date changes
            val safeDurationLimit = maximumDurationSeconds ?: calculateSafeDurationLimit(isCountdown, targetMinutes)
            val durationSeconds = rawDurationSeconds.coerceAtMost(safeDurationLimit)
            val activeElapsedMillis = rawActiveElapsedMillis.coerceAtMost(
                safeDurationLimit * 1_000L
            )
            val endTime = if (isPaused) {
                nextCommandTime()
            } else {
                nextRunningBoundary(activeElapsedMillis)
            }

            if (rawDurationSeconds > safeDurationLimit) {
                Log.w(TAG, "Duration clamped: raw=$rawDurationSeconds, limit=$safeDurationLimit, isCountdown=$isCountdown")
            }

            val sessionUuid = requireNotNull(timerSessionUuid)
            val sequence = nextCommandSequence
            timerWriter.writeServiceTerminal(habitId, actionAuthority, actionLegacyWidget, stopOrigin = origin, transition = com.dayforge.data.repository.TimerTransition.Stop(
                id = logIdToStop,
                endTime = endTime,
                durationSeconds = durationSeconds,
                accumulatedPauseMillis = accumulatedPauseDuration,
                nextSequence = sequence + 1,
                activeElapsedMillis = activeElapsedMillis,
                command = timerCommand(
                    sessionUuid, sequence, "stop", endTime,
                    activeElapsedMillis = activeElapsedMillis
                ),
                wasPaused = isPaused
            ))
            nextCommandSequence = sequence + 1
            val stopLegacy = if (actionAuthority == null) timerWriter.metricStop(stoppedHabitId, sessionUuid)?.legacy else null
            timerWriter.publishCompletion(stoppedHabitId, actionAuthority, actionLegacyWidget) { habit, progress ->
            autoSyncCoordinator.enqueueNow()

            // Check for goal reached (TARGET-08, TARGET-13)
            // TIMER habits use timelogs for progress calculation
            // Only count days where duration target was met
            if (stoppedHabitId != 0L) {
                if (habit?.targetCycles != null && progress != null) {
                    if (progress >= habit.targetCycles && (actionAuthority != null || stopLegacy != null)) {
                        val claim = actionAuthority?.let {
                            com.dayforge.data.repository.TimerCompletionFollowUpClaim.displayed(habit, it)
                        }
                        val session = claim?.source?.session() ?: requireNotNull(stopLegacy).session()
                        val goalIntent = GoalCompletionActivity.createIntent(this@TimerService, stoppedHabitId,
                            habit.name, progress, habit.targetCycles, timerOrigin = origin, stopSessionUuid = sessionUuid,
                            legacyIdentity = stopLegacy, timerCompletion = claim)
                        if (origin == com.dayforge.domain.model.TimerStopOrigin.EXTERNAL) startActivity(goalIntent)
                        else ForegroundMetricEditors.launchUnlessEditing(session, canReopen = {
                            // publishCompletion owns the account lock. Verify the original named Stop without reacquiring it.
                            val pending = try {
                                timerWriter.metricStopWhileAccountLocked(stoppedHabitId, sessionUuid)
                            } catch (error: Exception) {
                                if (error is CancellationException) throw error
                                Log.w(TAG, "Could not verify the pending Stop for a foreground metric editor", error)
                                null
                            }
                            pending != null && pending.goalPending && pending.ownerSession == session &&
                                pending.goal == claim && pending.legacy == stopLegacy && pending.origin == origin.name
                        }) { startActivity(goalIntent) }
                    }
                }
            }

            // Notify all widgets to update (Progress, Motivation, etc.)
            WidgetRefreshScheduler.request(this@TimerService)
            }
        }

        clearState()
        stopServiceAndClearNotification()
    }

    /**
     * Discards the timer session without saving.
     * Per TIMER-09: Deletes TimeLogEntity instead of saving duration.
     * Called when user confirms to abandon an incomplete countdown session.
     */
    private suspend fun handleDiscard(expectedHabitId: Long?) {
        if (!ensureRestoredState(expectedHabitId)) {
            stopIfNoPersistedTimer()
            return
        }
        Log.d(TAG, "handleDiscard: discarding timer for habitId=$habitId")

        // Stop the ticker first
        tickerJob?.cancel()
        tickerJob = null

        // Save habitId for widget broadcast before clearing state
        val stoppedHabitId = habitId
        val logIdToDelete = currentLogId

        if (logIdToDelete > 0) {
            val logToDelete = timeLogDao.getById(logIdToDelete)
            if (logToDelete != null && logToDelete.endTime == null) {
                val commandAt = maxOf(
                    System.currentTimeMillis(),
                    (logToDelete.timerLastCommandAt ?: logToDelete.startTime) + 1
                )
                timerWriter.writeServiceTerminal(habitId, actionAuthority, actionLegacyWidget, transition = com.dayforge.data.repository.TimerTransition.Cancel(
                    logToDelete,
                    timerCommand(
                        logToDelete.uuid,
                        logToDelete.timerNextCommandSequence,
                        "cancel",
                        commandAt,
                        logToDelete.timerControlGeneration
                    )
                ))
            }
            autoSyncCoordinator.enqueueNow()
        }

        notifyWidgetUpdate(stoppedHabitId)

        clearState()
        stopServiceAndClearNotification()
    }

    private suspend fun stopIfNoPersistedTimer() {
        val restored = try {
            val persisted = timeLogDao.getActiveTimeLog()
            persisted != null && restoreState(persisted)
        } catch (error: Exception) {
            if (error is CancellationException) throw error
            Log.e(TAG, "Timer recovery rejected; persistent state retained", error)
            false
        }
        if (restored) {
            updateNotification()
            startTicker()
        } else {
            clearState()
            stopServiceAndClearNotification()
        }
    }

    /** Rejection may keep an already-owned timer, but must not acquire a persisted one. */
    private suspend fun preserveRunningTimerAfterRejectedWidgetCommand() {
        if (graphOutcomeIsUnknown()) { clearState(); stopServiceAndClearNotification(); return }
        val preserved = try {
            val persisted = timeLogDao.getActiveTimeLog()
            val alreadyRunning = tickerJob?.isActive == true && currentLogId > 0L && timerSessionUuid != null &&
                persisted != null && persisted.id == currentLogId && persisted.habitId == habitId &&
                persisted.uuid == timerSessionUuid && persisted.timerNextCommandSequence == nextCommandSequence
            if (alreadyRunning) timerWriter.requireAction(habitId, activeAuthority, activeLegacyWidget)
            alreadyRunning
        } catch (error: Exception) {
            if (error is CancellationException) throw error
            Log.e(TAG, "Existing timer owner no longer valid; persistent state retained", error)
            false
        }
        if (preserved) {
            publishCurrentNotificationState()
            updateNotification()
            notifyWidgetUpdate()
        } else {
            clearState()
            stopServiceAndClearNotification()
        }
    }

    private fun stopServiceAndClearNotification() {
        val completedStart = handlingStartId
        tickerJob?.cancel()
        tickerJob = null
        serviceScope.launch(Dispatchers.Main.immediate) {
            // A rejected cold command owns only its own start ID. Android may already
            // have delivered another validated control whose coroutine is waiting on the mutex.
            if (completedStart != 0 && stopSelfResult(completedStart)) {
                stopForeground(STOP_FOREGROUND_REMOVE)
                notificationManager.cancel(NOTIFICATION_ID)
            }
        }
    }

    private fun clearState() {
        presentation = null
        currentLogId = 0L
        habitId = 0L
        targetMinutes = 0
        isCountdown = false
        startTime = 0L
        isPaused = false
        pausedAt = null
        accumulatedPauseDuration = 0L
        timerSessionUuid = null
        nextCommandSequence = 1
        controlGeneration = 0
        lastCommandAt = null
        timerTimezone = null
        activeElapsedAtAnchor = 0L
        elapsedRealtimeAnchor = null
        timerBootCount = null
        targetReachedNotified = false
        activeAuthority = null
        activeLegacyWidget = null
        maximumDurationSeconds = null
    }

    /**
     * Starts the foreground service with notification.
     */
    private fun startForegroundWithNotification() {
        val view = presentation?.takeIf { it.source.isCurrentInMemory() }
        val notification = notificationFactory.createTimerNotification(
            elapsedSeconds = view?.let(::elapsedSeconds) ?: 0,
            isPaused = view?.isPaused ?: false,
            targetMinutes = view?.targetMinutes ?: 0,
            isCountdown = view?.isCountdown ?: false,
            habitId = view?.habitId ?: 0,
            authority = view?.authority,
            legacyWidget = view?.legacy
        )

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            // Android 14+ requires foreground service type
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    /**
     * Updates the notification with current timer state.
     */
    private fun updateNotification() {
        val view = presentation?.takeIf { it.source.isCurrentInMemory() }
        val notification = notificationFactory.createTimerNotification(
            elapsedSeconds = view?.let(::elapsedSeconds) ?: 0,
            isPaused = view?.isPaused ?: false,
            targetMinutes = view?.targetMinutes ?: 0,
            isCountdown = view?.isCountdown ?: false,
            habitId = view?.habitId ?: 0,
            authority = view?.authority,
            legacyWidget = view?.legacy
        )
        notificationManager.notify(NOTIFICATION_ID, notification)
    }

    private fun currentBootCount(): Int? = runCatching {
        android.provider.Settings.Global.getInt(
            contentResolver,
            android.provider.Settings.Global.BOOT_COUNT
        )
    }.getOrNull()

    private fun calculateElapsedMillis(): Long {
        if (startTime == 0L) return 0L
        if (isPaused) return activeElapsedAtAnchor.coerceAtLeast(0)
        val anchor = elapsedRealtimeAnchor
        if (anchor != null && timerBootCount == currentBootCount()) {
            return (activeElapsedAtAnchor + SystemClock.elapsedRealtime() - anchor).coerceAtLeast(0)
        }
        // elapsedRealtime cannot survive a reboot. Fall back to persisted wall
        // history without ever reducing the known active duration.
        val recovered = System.currentTimeMillis() - startTime - accumulatedPauseDuration
        return maxOf(activeElapsedAtAnchor, recovered).coerceAtLeast(0)
    }

    /** Produce a stable UTC boundary from monotonic active time while running. */
    private fun nextRunningBoundary(activeElapsedMillis: Long): Long {
        val activeDelta = (activeElapsedMillis - activeElapsedAtAnchor).coerceAtLeast(1)
        val value = (lastCommandAt ?: startTime) + activeDelta
        lastCommandAt = value
        return value
    }

    private fun calculateElapsedSeconds(): Int =
        (calculateElapsedMillis() / 1_000L)
            .coerceIn(0, Int.MAX_VALUE.toLong())
            .toInt()

    /**
     * Calculates safe duration limit to prevent abnormal values from system date changes.
     * Countdown mode: maximum is target value (cannot exceed target)
     * Countup mode: maximum is 3x target (threshold limit per D-07)
     * When target is 0 (no target): maximum is 24 hours (absolute limit for sanity)
     */
    private fun calculateSafeDurationLimit(isCountdown: Boolean, targetMinutes: Int): Int {
        // Absolute maximum: 24 hours (prevent runaway values from system date changes)
        val absoluteMaxSeconds = 24 * 60 * 60

        return if (isCountdown) {
            // Countdown: cannot exceed target (countdown habits always have a target)
            targetMinutes * 60
        } else {
            // Countup with target: threshold limit (target × 3)
            // Countup without target: absolute maximum
            if (targetMinutes > 0) {
                targetMinutes * THRESHOLD_MULTIPLIER * 60
            } else {
                absoluteMaxSeconds
            }
        }
    }

}
