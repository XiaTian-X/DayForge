package com.dayforge

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Rect
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.Process
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
import android.view.inspector.WindowInspector
import androidx.activity.ComponentActivity
import androidx.annotation.RequiresApi
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.hasText
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.findViewTreeLifecycleOwner
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import com.dayforge.data.local.DatabaseRuntimeHost
import com.dayforge.data.local.entity.TimeLogEntity
import com.dayforge.data.repository.TimerCompletionFollowUpClaim
import com.dayforge.data.repository.TimerTerminalFeedback
import com.dayforge.domain.model.TimerActionAuthority
import com.dayforge.domain.model.initialChallengeRoundHead
import com.dayforge.domain.service.ActiveTimerStateProvider
import com.dayforge.domain.service.TimerElapsedCalculator
import com.dayforge.domain.service.TimerManager
import com.dayforge.domain.service.TimerService
import com.dayforge.ui.companion.CompanionTimer
import com.dayforge.ui.companion.CompanionVisit
import com.dayforge.widget.checkin.GoalCompletionActivity
import java.time.ZonedDateTime
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onSubscription
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

/** Explicitly quiesce the sticky Service before SIGKILL. Only the real Stop may settle the session. */
internal class ContinuityTimer(
    private val host: DatabaseRuntimeHost,
    private val timers: TimerManager,
    private val activeTimers: ActiveTimerStateProvider,
    private val reading: String
) {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app get() = instrumentation.targetContext
    private val notifications get() = app.getSystemService(NotificationManager::class.java)

    suspend fun start(id: Long) = foreground {
        val now = ZonedDateTime.now()
        check(now.toLocalDate() == now.plusMinutes(4).toLocalDate())
        host.withGraph { graph ->
            check(graph.timeLogDao.getActiveTimeLog() == null)
            val habit = requireNotNull(graph.habitDao.getVisibleHabitById(id))
            val source = requireNotNull(graph.nextTimerWriter.capture(id))
            check(source.habitUuid == reading && source.sessionUuid == null && source.nextSequence == null)
            check(source.challengeHead == initialChallengeRoundHead(reading))
            timers.startTimer(id, 1, source, habit)
        }
        val source = observe(id, 2, paused = false)
        stopServiceOnly(active(requireNotNull(source.sessionUuid)))
    }

    suspend fun recoverAndPause(session: String) = foreground {
        val log = active(session)
        val source = recover(log, 2, paused = false)
        val before = TimerElapsedCalculator.elapsedMillis(log, app)
        delay(1_100)
        check(TimerElapsedCalculator.elapsedMillis(log, app) > before)
        host.withGraph { timers.pauseTimer(log.habitId, 1, source) }
        check(observe(log.habitId, 3, paused = true).sessionUuid == session)
        val paused = active(session)
        check(paused.isPaused && paused.timerActiveElapsedMillis > before)
        stopServiceOnly(paused)
    }

    suspend fun recoverAndStop(session: String) = foreground {
        val log = active(session)
        val source = recover(log, 3, paused = true)
        delay(1_100)
        check(TimerElapsedCalculator.elapsedMillis(log, app) == log.timerActiveElapsedMillis)
        check(active(session) == log)
        host.withGraph { timers.resumeTimer(log.habitId, 1, source) }
        val resumed = observe(log.habitId, 4, paused = false)
        check(resumed.sessionUuid == session)
        val running = active(session)
        check(!running.isPaused && running.timerActiveElapsedMillis == log.timerActiveElapsedMillis)
        // One real active minute, including the first segment. Never advance the device clock.
        delay((61_000L - TimerElapsedCalculator.elapsedMillis(running, app)).coerceAtLeast(1_500L))
        awaitForeground()
        check(TimerElapsedCalculator.elapsedMillis(running, app) in 60_000L until 180_000L)
        stop(running, resumed)
        leavePending(resumed)
    }

    private suspend fun foreground(block: suspend ComponentActivity.() -> Unit) {
        check(app.packageName == "com.dayforge.testbed")
        check(Build.VERSION.SDK_INT >= 29) { "The isolated decision needs a process window inventory" }
        requireStopped()
        val permission = "android.permission.POST_NOTIFICATIONS"
        if (Build.VERSION.SDK_INT >= 33 && app.checkSelfPermission(permission) != PackageManager.PERMISSION_GRANTED) {
            instrumentation.uiAutomation.grantRuntimePermission(app.packageName, permission)
        }
        ActivityScenario.launch(ComponentActivity::class.java).use { scenario ->
            lateinit var activity: ComponentActivity
            var addedFlag = false
            scenario.onActivity {
                activity = it
                addedFlag = (it.window.attributes.flags and FLAG_KEEP_SCREEN_ON) == 0
                if (addedFlag) it.window.addFlags(FLAG_KEEP_SCREEN_ON)
            }
            try {
                activity.awaitForeground()
                activity.block()
                activity.awaitForeground()
            } catch (failure: Throwable) {
                try {
                    app.stopService(Intent(app, TimerService::class.java))
                } catch (cleanup: Throwable) {
                    failure.addSuppressed(cleanup)
                }
                throw failure
            } finally {
                if (addedFlag) withContext(NonCancellable + Dispatchers.Main.immediate) {
                    if (!activity.isDestroyed) activity.window.clearFlags(FLAG_KEEP_SCREEN_ON)
                }
            }
        }
    }

    private suspend fun ComponentActivity.awaitForeground() = withTimeout(10_000) {
        while (!withContext(Dispatchers.Main.immediate) {
            check(!isDestroyed && !isFinishing)
            val view = window.decorView
            lifecycle.currentState == Lifecycle.State.RESUMED && view.isAttachedToWindow &&
                view.isShown && view.hasWindowFocus() && (window.attributes.flags and FLAG_KEEP_SCREEN_ON) != 0
        }) delay(50)
    }

    private suspend fun active(session: String) = host.withGraph { graph ->
        requireNotNull(graph.timeLogDao.getActiveTimeLog()).also { check(it.uuid == session && it.endTime == null) }
    }

    private suspend fun recover(log: TimeLogEntity, next: Int, paused: Boolean): TimerActionAuthority {
        check(log.isPaused == paused && log.timerNextCommandSequence == next)
        val original = host.withGraph { it.timeLogDao.getPendingTimerCommands() }
        check(original.size == next - 1)
        timers.recoverRunningTimer()
        val source = observe(log.habitId, next, paused)
        check(source.sessionUuid == log.uuid && active(log.uuid) == log)
        check(host.withGraph { it.timeLogDao.getPendingTimerCommands() } == original)
        return source
    }

    /** Bind the model to the same published timer and verify a second inquiry cannot dispatch a command. */
    private suspend fun observe(id: Long, next: Int, paused: Boolean): TimerActionAuthority {
        val frame = withTimeout(15_000) {
            activeTimers.observeFrames().first { it.value?.authority?.nextSequence == next }
        }
        val state = requireNotNull(frame.value)
        val source = requireNotNull(state.authority)
        val session = requireNotNull(source.sessionUuid)
        check(frame.publication.isCurrentInMemory() && state.habitId == id && state.isPaused == paused)
        check(state.targetMinutes == 1 && state.isCountdown == false && state.legacyClaim == null)
        check(source.habitUuid == reading && source.challengeHead == initialChallengeRoundHead(reading))
        val (name, commands) = host.withGraph { graph ->
            check(graph.nextTimerWriter.capture(id) == source)
            val habit = requireNotNull(graph.habitDao.getVisibleHabitById(id))
            check(habit.uuid == source.habitUuid)
            habit.name to graph.timeLogDao.getPendingTimerCommands()
        }
        check(commands.size == next - 1 && commands.all { it.sessionUuid == session })
        awaitNotification(source, paused)
        withContext(Dispatchers.Main.immediate) {
            val visit = CompanionVisit { frame.publication.isCurrentInMemory() }
            try {
                visit.updateTimer(CompanionTimer(reading, session, name, paused, frame.publication))
                val owner = Any()
                var previousInput = 0L
                repeat(2) {
                    check(visit.timerPose == if (paused) "timer_pause" else "timer_focus")
                    visit.ask(requireNotNull(visit.subject(reading)), owner)
                    val question = requireNotNull(visit.question)
                    check(question.owner === owner && question.input > previousInput)
                    previousInput = question.input
                    val answer = requireNotNull(visit.answerFor(owner))
                    check(answer.name == "Read" && answer.uuid == reading && answer.key == session && answer.paused == paused)
                    check(answer.attempt == null && !answer.verifyingTimer && answer.timerPublication == frame.publication)
                }
            } finally {
                visit.leave()
            }
        }
        check(host.withGraph { it.timeLogDao.getPendingTimerCommands() } == commands)
        return source
    }

    /** Look up the existing bound control. FLAG_NO_CREATE deliberately cannot repair a stale notification. */
    private suspend fun awaitNotification(source: TimerActionAuthority, paused: Boolean) {
        val action = if (paused) TimerService.ACTION_RESUME else TimerService.ACTION_PAUSE
        val title = app.getString(if (paused) R.string.timer_notification_title_paused else R.string.timer_notification_title_running)
        val intent = Intent(app, TimerService::class.java).setAction(action).also(source::attach)
        withTimeout(15_000) {
            while (true) {
                val control = PendingIntent.getService(app, action.hashCode(), intent,
                    PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE)
                val actual = notifications.activeNotifications.singleOrNull { it.id == TimerService.NOTIFICATION_ID }?.notification
                if (control != null && actual != null && actual.actions?.firstOrNull()?.actionIntent == control &&
                    actual.extras.getCharSequence(Notification.EXTRA_TITLE)?.toString() == title) break
                delay(100)
            }
        }
    }

    private suspend fun stop(log: TimeLogEntity, source: TimerActionAuthority) = coroutineScope {
        val subscribed = CompletableDeferred<Unit>()
        val result = async(start = CoroutineStart.UNDISPATCHED) {
            withTimeout(20_000) {
                host.withGraph { graph ->
                    graph.nextTimerWriter.terminalResults.onSubscription { subscribed.complete(Unit) }
                        .first { it.sessionUuid == log.uuid }
                }
            }
        }
        withTimeout(5_000) { subscribed.await() }
        host.withGraph { check(timers.stopTimer(log.habitId, 1, source) == log.habitId) }
        val receipt = result.await()
        check(receipt.source == source && receipt.legacy == null && receipt.sequence == 4)
        requireStopped()
        val saved = host.withGraph { requireNotNull(it.timeLogDao.getTimeLogByUuid(log.uuid)) }
        check(saved.id == log.id && saved.endTime != null && saved.timerActiveElapsedMillis >= 60_000L)
        check(receipt.outcome == TimerTerminalFeedback.Saved(saved.durationSeconds))
    }

    /** Leave the real decision unanswered. A dismiss callback would itself be a business decision. */
    private suspend fun leavePending(source: TimerActionAuthority) {
        val monitor = ActivityLifecycleMonitorRegistry.getInstance()
        withTimeout(15_000) {
            while (true) {
                val owner = withContext(Dispatchers.Main.immediate) {
                    val activity = monitor.getActivitiesInStage(Stage.RESUMED)
                        .filterIsInstance<GoalCompletionActivity>().singleOrNull() ?: return@withContext null
                    check(!activity.isFinishing && !activity.isDestroyed)
                    check(TimerCompletionFollowUpClaim.read(activity.intent)?.source == source)
                    if (Build.VERSION.SDK_INT < 29 || !decisionVisible(activity)) return@withContext null
                    activity.finish()
                    activity
                }
                if (owner != null) {
                    while (!withContext(Dispatchers.Main.immediate) { owner.isDestroyed }) delay(50)
                    break
                }
                delay(100)
            }
        }
    }

    /** Inspect the same merged Compose semantics as TimerFollowUpWindow. Never mix windows or owners. */
    @RequiresApi(29)
    @OptIn(ExperimentalComposeUiApi::class)
    private fun decisionVisible(owner: GoalCompletionActivity): Boolean {
        if (owner.lifecycle.currentState != Lifecycle.State.RESUMED) return false
        val dialog = WindowInspector.getGlobalWindowViews().singleOrNull {
            it.isAttachedToWindow && it.isShown && it.hasWindowFocus() && it.context.applicationInfo.uid == Process.myUid()
        } ?: return false
        if (dialog === owner.window.decorView) return false
        val labels = listOf(
            owner.getString(R.string.dialog_goal_complete_message, "Read", 1, 1),
            owner.getString(R.string.action_confirm_complete),
            owner.getString(R.string.action_continue_checkin)
        )
        fun visit(view: View): Boolean {
            if (view is ViewRootForTest && view.isShown && view.hasWindowFocus() &&
                view.findViewTreeLifecycleOwner() === owner) {
                val visible = Rect()
                if (!view.getLocalVisibleRect(visible)) return false
                val nodes = mutableListOf<SemanticsNode>()
                fun collect(node: SemanticsNode) {
                    if (!node.boundsInRoot.isEmpty) {
                        val center = node.boundsInRoot.center
                        if (visible.contains(center.x.toInt(), center.y.toInt())) nodes += node
                    }
                    node.children.forEach(::collect)
                }
                collect(view.semanticsOwner.rootSemanticsNode)
                val matches = labels.map { label ->
                    val matcher = hasText(label)
                    nodes.singleOrNull { matcher.matches(it) } ?: return false
                }
                return matches.distinctBy { it.id }.size == labels.size && matches.drop(1).all {
                    it.config.contains(SemanticsActions.OnClick) && !it.config.contains(SemanticsProperties.Disabled)
                }
            }
            return view is ViewGroup && (0 until view.childCount).any { visit(view.getChildAt(it)) }
        }
        return visit(dialog)
    }

    private suspend fun stopServiceOnly(log: TimeLogEntity) {
        check(app.stopService(Intent(app, TimerService::class.java)))
        requireStopped()
        check(active(log.uuid) == log)
    }

    suspend fun requireStopped() {
        withTimeout(15_000) {
            while (true) {
                val descriptor = instrumentation.uiAutomation.executeShellCommand(
                    "dumpsys activity services " + app.packageName + "/com.dayforge.domain.service.TimerService")
                val dump = ParcelFileDescriptor.AutoCloseInputStream(descriptor).bufferedReader().use { it.readText() }
                check(dump.contains("ACTIVITY MANAGER SERVICES"))
                if (!dump.contains("ServiceRecord{") &&
                    notifications.activeNotifications.none { it.id == TimerService.NOTIFICATION_ID }) break
                delay(100)
            }
        }
        instrumentation.waitForIdleSync()
    }
}
