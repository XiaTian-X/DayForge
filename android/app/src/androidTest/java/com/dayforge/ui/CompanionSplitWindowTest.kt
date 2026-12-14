package com.dayforge.ui

import android.app.Activity
import android.app.ActivityManager
import android.app.Application
import android.content.ComponentName
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.os.Process
import android.os.SystemClock
import android.util.Log
import android.view.View
import android.view.WindowInsets
import androidx.activity.ComponentActivity
import androidx.annotation.RequiresApi
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import com.dayforge.MainActivity
import com.dayforge.sync.AutoSyncCoordinator
import dagger.hilt.android.testing.BindValue
import dagger.hilt.android.testing.HiltAndroidTest
import io.mockk.mockk
import java.io.File
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@HiltAndroidTest
@RequiresApi(32)
@SdkSuppress(minSdkVersion = 32)
@RunWith(AndroidJUnit4::class)
class CompanionSplitWindowTest : CompanionWindowJourneyFixture() {
    @BindValue @JvmField val offlineScheduler: AutoSyncCoordinator = mockk(relaxed = true)

    private data class Pane(val component: String, val task: Int, val display: Int, val split: Boolean, val pip: Boolean,
        val visible: Boolean, val focus: Boolean, val pixels: Rect, val metrics: Rect) {
        fun json() = buildJsonObject {
            put("component", component); put("task", task); put("display", display); put("multi_window", split)
            put("picture_in_picture", pip); put("window_visible", visible); put("focus", focus)
            put("screen_bounds_px", pixels.flattenToString()); put("current_metrics_px", metrics.flattenToString())
        }
    }

    private fun pane(activity: Activity): Pane {
        check(activity.packageName == "com.dayforge.testbed" && activity.applicationInfo.uid == Process.myUid())
        val decor = activity.window.decorView
        val at = IntArray(2).also(decor::getLocationOnScreen)
        return Pane(activity.componentName.flattenToShortString(), activity.taskId, decor.display?.displayId ?: -1,
            activity.isInMultiWindowMode, activity.isInPictureInPictureMode, decor.isAttachedToWindow && decor.isShown &&
                decor.windowVisibility == View.VISIBLE, decor.hasWindowFocus(),
            Rect(at[0], at[1], at[0] + decor.width, at[1] + decor.height),
            if (activity.isDestroyed) Rect() else Rect(activity.windowManager.currentWindowMetrics.bounds))
    }

    /** The panes span opposite edges of the original usable screen and the space between them is narrower than either pane. */
    private fun partitions(a: Pane, b: Pane, full: Rect): Boolean {
        if (!a.split || !b.split || a.pip || b.pip || !a.visible || !b.visible || a.task == b.task ||
            a.display < 0 || a.display != b.display || a.pixels.isEmpty || b.pixels.isEmpty || Rect.intersects(a.pixels, b.pixels)) return false
        fun stacked(top: Rect, bottom: Rect, display: Rect): Boolean =
            top.top <= display.top && bottom.bottom >= display.bottom && bottom.top - top.bottom in 0 until minOf(top.height(), bottom.height()) &&
                top.left <= display.left && bottom.left <= display.left && top.right >= display.right && bottom.right >= display.right
        fun transpose(rect: Rect) = Rect(rect.top, rect.left, rect.bottom, rect.right)
        val first = a.pixels; val second = b.pixels
        return stacked(first, second, full) || stacked(second, first, full) ||
            stacked(transpose(first), transpose(second), transpose(full)) || stacked(transpose(second), transpose(first), transpose(full))
    }

    @Test(timeout = 150_000) fun realAdjacentTaskSilencesTheUnfocusedDashboardAndKeepsItsOriginalCheck() = runBlocking<Unit> {
        startWindowJourney("split")
        val initial = windowFrame("before_split")
        val preference = placePartner(initial)
        val nonceKey = "com.dayforge.testbed.WINDOW_JOURNEY"
        val nonce = UUID.randomUUID().toString()
        lateinit var main: MainActivity
        scenario.onActivity { main = it }
        val app = main.application
        val sourceTask = initial.state.taskId
        val target = ComponentName(main.packageName, ComponentActivity::class.java.name)
        var peer: ComponentActivity? = null
        val observations = mutableListOf<JsonObject>()
        var stage = "before_launch"
        var failure: Throwable? = null
        var requestedOriginalTask = false
        val cardTag = "dashboard-habit-$checkUuid"
        lateinit var full: Rect
        val callbacks = object : Application.ActivityLifecycleCallbacks {
            override fun onActivityCreated(activity: Activity, state: Bundle?) {
                if (activity is MainActivity && activity.taskId == sourceTask) main = activity
                if (activity is ComponentActivity && activity.componentName == target &&
                    activity.intent.getStringExtra(nonceKey) == nonce) peer = activity
            }
            override fun onActivityDestroyed(activity: Activity) { if (peer === activity) peer = null }
            override fun onActivityStarted(activity: Activity) = Unit
            override fun onActivityResumed(activity: Activity) = Unit
            override fun onActivityPaused(activity: Activity) = Unit
            override fun onActivityStopped(activity: Activity) = Unit
            override fun onActivitySaveInstanceState(activity: Activity, out: Bundle) = Unit
        }
        fun record() {
            val observation = buildJsonObject {
                put("stage", stage); put("elapsed_ms", SystemClock.elapsedRealtime())
                put("source", pane(main).json()); peer?.let { put("peer", pane(it).json()) }
            }
            observations += observation
            Log.i("CompanionSplitWindow", observation.toString())
        }
        suspend fun waitFor(label: String, condition: (Pane, Pane?) -> Boolean) {
            stage = label
            val observed = withTimeoutOrNull(15_000) {
                while (!withContext(Dispatchers.Main.immediate) { condition(pane(main), peer?.let(::pane)) }) delay(100)
                true
            }
            withContext(Dispatchers.Main.immediate) { record() }
            check(observed == true) { "System window condition unconfirmed: $label. Actual ${observations.last()}" }
        }
        fun closePeer() {
            val other = peer ?: return
            check(other.componentName == target && other.intent.getStringExtra(nonceKey) == nonce)
            if (other.isTaskRoot && other.taskId != sourceTask) other.finishAndRemoveTask() else other.finish()
        }
        withContext(Dispatchers.Main.immediate) { app.registerActivityLifecycleCallbacks(callbacks) }
        try {
            withContext(Dispatchers.Main.immediate) {
                val before = pane(main)
                check(before.task == sourceTask && before.focus && before.visible && !before.split && !before.pip)
                val insets = requireNotNull(main.window.decorView.rootWindowInsets).getInsetsIgnoringVisibility(
                    WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
                full = Rect(before.pixels).apply { inset(insets.left, insets.top, insets.right, insets.bottom) }
                record()
                stage = "launch_adjacent"
                main.startActivity(Intent().setComponent(target).putExtra(nonceKey, nonce).addFlags(
                    Intent.FLAG_ACTIVITY_LAUNCH_ADJACENT or Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_MULTIPLE_TASK))
            }
            waitFor("system_split_observed") { a, b ->
                b != null && partitions(a, b, full) &&
                    listOf(a, b).all { it.metrics.width() < initial.state.metrics.width() ||
                        it.metrics.height() < initial.state.metrics.height() }
            }
            waitFor("peer_focused_source_quiet") { a, b ->
                b != null && b.focus && !a.focus && partitions(a, b, full) &&
                    windows.snapshotOf(main.window)?.let { snap ->
                        snap.nodes.any { it.tag == cardTag } && snap.text(checkName) &&
                            snap.nodes.none { it.tag == "companion-character" || it.tag == "companion-bubble" }
                    } == true
            }
            withContext(Dispatchers.Main.immediate) {
                val tasks = requireNotNull(requireNotNull(peer).getSystemService(ActivityManager::class.java))
                val own = tasks.appTasks.single { it.taskInfo.taskId == sourceTask }
                check(own.taskInfo.baseActivity == main.componentName)
                own.moveToFront()
            }
            waitFor("source_focused_split") { a, b -> b != null && a.focus && partitions(a, b, full) }
            stage = "reveal_original_card_in_split"
            val control = revealOriginalCheck("split_check") { it.taskId == sourceTask && it.multiWindow }
            withContext(Dispatchers.Main.immediate) {
                val owner = requireNotNull(state(main))
                val snap = requireNotNull(windows.snapshotOf(main.window))
                check(owner.windowId == control.window && main.hasWindowFocus() &&
                    partitions(pane(main), pane(requireNotNull(peer)), full))
                val card = snap.nodes.single { it.tag == cardTag }
                check(control.id in card.descendants && control.id != card.id)
                check(control.enabled && control.fullyVisible && owner.safe.contains(control.bounds.topLeft) &&
                    control.bounds.right <= owner.safe.right && control.bounds.bottom <= owner.safe.bottom)
                val chrome = requireNotNull(protectedChrome(main, owner))
                check(chrome.none { it.contains(control.bounds.center) }) { "Original check touch point is behind page controls" }
                val guards = chrome + control.bounds
                val actor = snap.nodes.singleOrNull { it.tag == "companion-character" }
                if (actor != null) {
                    check(actor.fullyVisible && owner.safe.contains(actor.bounds.topLeft) &&
                        actor.bounds.right <= owner.safe.right && actor.bounds.bottom <= owner.safe.bottom)
                    check(guards.none { it.overlaps(actor.bounds) })
                }
                observations += buildJsonObject {
                    put("stage", "split_action"); put("habit", checkUuid); put("window", control.window)
                    put("button_screen_px", control.bounds.toString()); put("card_screen_px", card.bounds.toString())
                    put("character_screen_px", actor?.bounds?.toString()?.let(::JsonPrimitive) ?: JsonNull)
                    put("guarded_px", JsonArray(guards.map { JsonPrimitive(it.toString()) }))
                }
            }
            assertEquals(preference, position())
            stage = "check_in_split"
            val savedFact = tapAndProve(control)
            visibleSavedCheck("split_saved")
            waitFor("check_completed_in_split") { a, b -> b != null && a.focus && partitions(a, b, full) }
            withContext(Dispatchers.Main.immediate) { closePeer() }
            waitFor("restored_single_window") { a, b ->
                // Closing the peer can leave the original task minimized in the
                // system split picker. Only bring back the exact surviving test
                // task. Never relaunch the dashboard or select another task.
                if (!requestedOriginalTask && b == null && a.task == sourceTask && a.split && !a.pip &&
                    !a.focus && a.visible && !a.pixels.isEmpty && !full.contains(a.pixels) &&
                    !main.isFinishing && !main.isDestroyed) {
                    val visible = Rect(a.pixels)
                    if (visible.intersect(full) &&
                        (visible.height() < a.pixels.height() / 2 || visible.width() < a.pixels.width() / 2)) {
                        val manager = requireNotNull(app.getSystemService(ActivityManager::class.java))
                        val own = manager.appTasks.single { it.taskInfo.taskId == sourceTask }
                        val info = own.taskInfo
                        check(info.baseActivity == main.componentName && info.topActivity == main.componentName)
                        requestedOriginalTask = true
                        stage = "return_to_minimized_source"
                        record()
                        stage = "restored_single_window"
                        own.moveToFront()
                    }
                }
                b == null && a.task == sourceTask && a.focus && !a.split && a.visible && a.metrics == initial.state.metrics
            }
            waitFor("restored_dashboard") { a, _ ->
                a.focus && windows.snapshotOf(main.window)?.let { snap ->
                    snap.nodes.any { it.tag == cardTag } && snap.nodes.any { it.tag == "companion-character" }
                } == true
            }
            visibleSavedCheck("restored_saved")
            assertEquals(preference, position())
            epochs.current { graph ->
                assertEquals(savedFact, graph.completionDao.getAllCompletionsOnce().single().uuid)
                assertEquals(savedFact, graph.syncOutboxDao.getAll().single { it.recordType == "completion" }.entityUuid)
            }
            stage = "restored"
        } catch (error: Throwable) {
            failure = error
            try {
                val source = withContext(Dispatchers.Main.immediate) { pane(main) }
                windows.failureEvidence(stage, source.json())
                // Only crop a visible owned source pane. The complete observation retains the physical display coordinates.
                if (source.split && source.visible) {
                    val screen = requireNotNull(BitmapFactory.decodeFile(File(evidence, "failure.png").path))
                    try {
                        val area = Rect(source.pixels)
                        check(area.intersect(0, 0, screen.width, screen.height))
                        val crop = Bitmap.createBitmap(screen, area.left, area.top, area.width(), area.height())
                        try {
                            File(evidence, "failed_source_pane.png").outputStream().use {
                                check(crop.compress(Bitmap.CompressFormat.PNG, 100, it))
                            }
                        } finally { if (crop !== screen) crop.recycle() }
                    } finally { screen.recycle() }
                }
            } catch (evidenceFailure: Exception) { error.addSuppressed(evidenceFailure) }
            throw error
        } finally {
            try {
                withContext(NonCancellable + Dispatchers.Main.immediate) {
                    try { record() } finally {
                        try {
                            closePeer()
                            val manager = requireNotNull(app.getSystemService(ActivityManager::class.java))
                            manager.appTasks.filter { task ->
                                val info = task.taskInfo
                                info.taskId != sourceTask && info.baseIntent.component == target &&
                                    info.baseIntent.getStringExtra(nonceKey) == nonce
                            }.forEach { it.finishAndRemoveTask() }
                        } finally { app.unregisterActivityLifecycleCallbacks(callbacks) }
                    }
                }
            } catch (cleanup: Throwable) {
                val originalFailure = failure
                if (originalFailure == null) throw cleanup else originalFailure.addSuppressed(cleanup)
            } finally {
                File(evidence, "split-windows.json").writeText(buildJsonObject {
                    put("requested_original_task", requestedOriginalTask)
                    put("nonce", nonce); put("model", Build.MODEL); put("sdk", Build.VERSION.SDK_INT)
                    put("uid", Process.myUid()); put("pid", Process.myPid()); put("requested_component", target.flattenToShortString())
                    put("original_metrics_px", initial.state.metrics.flattenToString())
                    put("last_stage", stage); put("failure", failure?.toString()?.let(::JsonPrimitive) ?: JsonNull)
                    put("observations", JsonArray(observations))
                }.toString())
            }
        }
    }
}
