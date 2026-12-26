package com.dayforge.ui

import android.accessibilityservice.AccessibilityServiceInfo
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
import android.view.Display
import android.view.KeyEvent
import android.view.inspector.WindowInspector
import android.view.MotionEvent
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import android.view.accessibility.AccessibilityWindowInfo
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect as ComposeRect
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.TextLayoutResult
import androidx.annotation.RequiresApi
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import com.dayforge.MainActivity
import com.dayforge.R
import com.dayforge.data.local.DatabaseEpochPublication
import com.dayforge.data.local.DatabaseObjectSelection
import com.dayforge.data.model.CheckFactChange
import com.dayforge.domain.service.HabitCompletionOutcome
import com.dayforge.ui.companion.CompanionActivity
import com.dayforge.ui.companion.CompanionInProgressButton
import com.dayforge.ui.companion.CompanionPlaces
import com.dayforge.ui.companion.CompanionReceiptPlace
import com.dayforge.ui.companion.CompanionReceiptTopBar
import com.dayforge.ui.companion.CompanionTimer
import com.dayforge.ui.companion.CompanionVisit
import com.dayforge.ui.companion.LocalCompanionInquiry
import com.dayforge.ui.companion.LocalCompanionPlaces
import com.dayforge.ui.companion.LocalCompanionPresentation
import com.dayforge.ui.companion.watchCompanionTouches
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
import kotlinx.coroutines.withTimeout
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

    @Suppress("DEPRECATION")
    private fun requireUnobstructedGap(x: Int, y: Int) {
        val ui = InstrumentationRegistry.getInstrumentation().uiAutomation
        val flag = AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
        val added = ui.serviceInfo.flags and flag == 0
        try {
            if (added) ui.serviceInfo = ui.serviceInfo.apply { flags = flags or flag }
            val visible = ui.windows
            try {
                check(visible.any { it.type == AccessibilityWindowInfo.TYPE_APPLICATION && it.isFocused })
                // Some system dividers expose no accessible node. A hit on any
                // other accessible surface is never a safe starting point.
                check(visible.none {
                    it.type != AccessibilityWindowInfo.TYPE_SPLIT_SCREEN_DIVIDER &&
                        android.graphics.Region().also(it::getRegionInScreen).contains(x, y)
                }) { "Split divider is obstructed" }
            } finally { visible.forEach { it.recycle() } }
        } finally {
            if (added) ui.serviceInfo = ui.serviceInfo.apply { flags = flags and flag.inv() }
        }
    }

    // K60 opens a minimized task picker if its peer is finished from split mode.
    // Dismiss the divider while BOTH panes are still owned by this fixture.
    private fun expandSource(source: Pane, peer: Pane, full: Rect) {
        check(source.display == Display.DEFAULT_DISPLAY && source.focus && !peer.focus)
        check(partitions(source, peer, full) && source.pixels == source.metrics && peer.pixels == peer.metrics)
        val a = source.pixels
        val b = peer.pixels
        val vertical = a.bottom <= b.top || b.bottom <= a.top
        val visible = Rect(b)
        check(visible.intersect(full))
        val (edge, opposite, target) = when {
            a.bottom <= b.top -> Triple(a.bottom, b.top, visible.bottom - visible.height() * .05f)
            b.bottom <= a.top -> Triple(a.top, b.bottom, visible.top + visible.height() * .05f)
            a.right <= b.left -> Triple(a.right, b.left, visible.right - visible.width() * .05f)
            else -> Triple(a.left, b.right, visible.left + visible.width() * .05f)
        }
        val divider = (edge + opposite) / 2f
        check(kotlin.math.abs(opposite - edge) in 2..(if (vertical) b.height() else b.width()) / 10)
        val x = if (vertical) full.exactCenterX() else divider
        val y = if (vertical) divider else full.exactCenterY()
        check(full.contains(x.toInt(), y.toInt()) && !a.contains(x.toInt(), y.toInt()) && !b.contains(x.toInt(), y.toInt()))
        check(visible.contains((if (vertical) x else target).toInt(), (if (vertical) target else y).toInt()))
        requireUnobstructedGap(x.toInt(), y.toInt())
        val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
        val downTime = SystemClock.uptimeMillis()
        var position = divider
        fun send(action: Int) {
            val event = journeyFinger(downTime, action, if (vertical) x else position, if (vertical) position else y)
            try { check(automation.injectInputEvent(event, true)) { "System rejected divider action $action" } }
            finally { event.recycle() }
        }
        send(MotionEvent.ACTION_DOWN)
        try {
            for (step in 1..20) {
                SystemClock.sleep(16)
                position = divider + (target - divider) * step / 20f
                send(MotionEvent.ACTION_MOVE)
            }
            send(MotionEvent.ACTION_UP)
        } catch (error: Throwable) {
            try { send(MotionEvent.ACTION_CANCEL) } catch (cleanup: Throwable) { error.addSuppressed(cleanup) }
            throw error
        }
    }

    /** The peer is the other real split task. Its timer and receipts are controlled
     * presentation inputs only. The original authenticated card below writes separately. */
    private suspend fun exerciseSplitInquiry(peer: ComponentActivity, observations: MutableList<JsonObject>,
        ownsFocus: () -> Boolean) = withTimeout(35_000L) {
        val source = DatabaseEpochPublication(Any(), { true }, { it(); true }, { it() })
        val timer = CompanionTimer(UUID.randomUUID().toString(), UUID.randomUUID().toString(), "Read", false, source)
        val visit = CompanionVisit { true }
        val places = CompanionPlaces()
        val inputs = withContext(Dispatchers.Main.immediate) {
            check(ownsFocus())
            windows.observeInput(peer.window) { false }
            peer.setContent {
                MaterialTheme {
                    Surface(Modifier.fillMaxSize()) {
                        CompositionLocalProvider(LocalCompanionPresentation provides visit,
                            LocalCompanionInquiry provides visit, LocalCompanionPlaces provides places) {
                            Column(Modifier.fillMaxSize().safeDrawingPadding().watchCompanionTouches(visit)) {
                                CompanionReceiptTopBar { CompanionInProgressButton(reserveHeight = true) }
                            }
                        }
                    }
                }
            }
            visit.updateTimer(timer)
            listOf("Walk", "Water", "Stretch").mapIndexed { index, name ->
                val row = DatabaseObjectSelection.habit(index + 1L, UUID.randomUUID().toString(), source)
                requireNotNull(visit.request(row, name, CompanionActivity.CHECK) {
                    fail("Inquiring must not submit or navigate")
                }).also { it.admitted() }
            }
        }
        suspend fun node(tag: String): CountJourneyWindows.Node = withTimeout(5_000L) {
            var visible: CountJourneyWindows.Node? = null
            while (visible == null) {
                visible = withContext(Dispatchers.Main.immediate) {
                    check(ownsFocus())
                    val snapshot = windows.snapshotOf(peer.window)
                    val found = snapshot?.nodes?.singleOrNull { it.tag == tag && it.fullyVisible }
                    if (found == null && tag == "companion-results") {
                        semantics(peer.window.decorView)?.let(::scrollResults)
                    }
                    found
                }
                if (visible == null) delay(32)
            }
            visible
        }
        suspend fun tap(tag: String) {
            val control = node(tag)
            val events = windows.dispatches(windows.tap(control))
            assertEquals(listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP), events.map { it.action })
            assertTrue(events.all { it.handled && it.window == control.window &&
                control.bounds.contains(Offset(it.rawX, it.rawY)) })
        }
        val answerTag = "companion-list-answer-${timer.uuid}"
        val panel = "companion-in-progress"
        suspend fun answerIdentity(fact: Int): Int = withTimeout(5_000L) {
            val label = "Read · " + peer.getString(fact)
            var id: Int? = null
            while (id == null) {
                id = withContext(Dispatchers.Main.immediate) {
                    check(ownsFocus() && visit.activeAnswer()?.key == timer.session)
                    val key = SemanticsProperties.ContentDescription
                    semantics(peer.window.decorView)?.let { tagged(it, answerTag) }
                        ?.takeIf { it.config.getOrNull(key) == listOf(label) }?.id
                }
                if (id == null) delay(32)
            }
            id
        }
        try {
            tap(panel)
            tap("companion-list-ask-${timer.uuid}")
            val answer = node(answerTag)
            assertEquals(answer.id, answerIdentity(R.string.companion_focusing))
            withContext(Dispatchers.Main.immediate) {
                check(ownsFocus() && visit.activeAnswer()?.key == timer.session)
                inputs.forEachIndexed { i, attempt ->
                    attempt.check(HabitCompletionOutcome(checkChange = CheckFactChange(CheckFactChange.Kind.ADDED, 200L + i)))
                    attempt.finish()
                }
            }
            val toggle = node("companion-results")
            withContext(Dispatchers.Main.immediate) {
                assertEquals(3, visit.receipts().size)
                assertTrue(inputs.all { it.receiptPlace == null })
                visit.updateTimer(timer.copy(paused = true))
            }
            val paused = answerIdentity(R.string.companion_resting)
            assertEquals(answer.id, paused)
            withContext(Dispatchers.Main.immediate) {
                check(ownsFocus() && visit.activeAnswer()?.let { it.key == timer.session && it.paused } == true)
            }
            tap("companion-results")
            // Read through the actual viewport. Tall labels can need a second scroll.
            withTimeout(8_000L) {
                while (true) {
                    delay(100)
                    val read = withContext(Dispatchers.Main.immediate) {
                        check(ownsFocus() && visit.activeAnswer()?.key == timer.session)
                        if (inputs.all { it.receiptPlace == CompanionReceiptPlace.HEADER }) true
                        else {
                            semantics(peer.window.decorView)?.let(::scrollResults)
                            false
                        }
                    }
                    if (read) break
                }
            }
            screenshot("split_peer_results")
            withContext(Dispatchers.Main.immediate) {
                check(ownsFocus())
                observations += buildJsonObject {
                    put("stage", "split_peer_results"); put("controlled_inputs", true)
                    put("image", "split_peer_results.png"); put("peer", pane(peer).json())
                    put("window", answer.window); put("timer", timer.session)
                    put("original_answer", answer.id); put("paused_answer", paused)
                    put("toggle_px", toggle.bounds.toString())
                    put("header_receipts", JsonArray(inputs.map { JsonPrimitive(it.name) }))
                }
                visit.updateTimer(timer)
                check(visit.activeAnswer()?.let { it.key == timer.session && !it.paused } == true)
            }
            assertEquals(answer.id, answerIdentity(R.string.companion_focusing))
            tap(panel)
            withTimeout(5_000L) {
                while (!withContext(Dispatchers.Main.immediate) {
                    check(ownsFocus())
                    visit.activeAnswer() == null && visit.inProgress().singleOrNull()?.key == timer.session
                }) delay(32)
            }
        } finally {
            withContext(NonCancellable + Dispatchers.Main.immediate) { visit.leave() }
        }
    }

    @OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
    private fun semantics(view: View): SemanticsNode? = when (view) {
        is ViewRootForTest -> view.semanticsOwner.unmergedRootSemanticsNode
        is android.view.ViewGroup -> (0 until view.childCount).firstNotNullOfOrNull { semantics(view.getChildAt(it)) }
        else -> null
    }

    private fun tagged(node: SemanticsNode, tag: String): SemanticsNode? =
        if (node.config.getOrNull(SemanticsProperties.TestTag) == tag) node
        else node.children.firstNotNullOfOrNull { tagged(it, tag) }

    private fun scrollResults(node: SemanticsNode): Boolean {
        if (node.children.any(::scrollResults)) return true
        val axis = node.config.getOrNull(SemanticsProperties.VerticalScrollAxisRange) ?: return false
        val move = node.config.getOrNull(SemanticsActions.ScrollBy)?.action ?: return false
        if (axis.value() >= axis.maxValue() || node.boundsInWindow.isEmpty) return false
        if (tagged(node, "companion-results") == null && tagged(node, "companion-header-receipt") == null) return false
        return move(0f, node.boundsInWindow.height / 3f)
    }

    /** Exercise the actual toolbar and goal routes without creating an object. Back
     * dispatch for the menu stays on the focused in-process popup, never the system. */
    private suspend fun exerciseCreationControls(main: MainActivity, observations: MutableList<JsonObject>,
        ownsSplit: () -> Boolean) = withTimeout(25_000L) {
        val compact = withContext(Dispatchers.Main.immediate) {
            val state = requireNotNull(state(main))
            state.metrics.height() / main.resources.displayMetrics.density < 480f
        }
        val window = System.identityHashCode(main.window.decorView)
        suspend fun action(label: Int, tab: Boolean = false): ComposeRect = withTimeout(5_000L) {
            var previous: ComposeRect? = null
            var contents: List<Pair<Int, ComposeRect>>? = null
            var since = 0L
            var current: ComposeRect?
            do {
                delay(40)
                current = withContext(Dispatchers.Main.immediate) {
                    check(ownsSplit())
                    val state = state(main) ?: return@withContext null
                    check(state.windowId == window)
                    val area = actionRect(main, state, label, tab) ?: return@withContext null
                    val screen = windows.snapshotOf(main.window) ?: return@withContext null
                    val layers = screen.nodes.filter { it.tag == "companion-character" || it.tag == "companion-bubble" }
                    if (label == R.string.fab_create_goal_content_description) {
                        // The toolbar may appear before the list has loaded, or survive
                        // the route animation. Include both Text nodes in the stability wait.
                        val labels = listOf(R.string.nested_no_goal_title, R.string.nested_goal_hint).map { res ->
                            screen.nodes.singleOrNull { it.text == listOf(main.getString(res)) } ?: return@withContext null
                        }
                        val now = (labels + layers).map { it.id to it.bounds }
                        if (now != contents) {
                            contents = now
                            return@withContext null
                        }
                    }
                    area.takeUnless { layers.any { it.bounds.overlaps(area) } }
                }
                if (current != previous) {
                    since = SystemClock.elapsedRealtime()
                    previous = current
                }
            } while (current == null || SystemClock.elapsedRealtime() - since < 350)
            requireNotNull(current)
        }
        suspend fun touch(rect: ComposeRect) {
            val events = windows.dispatches(windows.touch(rect, window))
            assertEquals(listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP), events.map { it.action })
            assertTrue(events.all { it.window == window && it.handled && rect.contains(Offset(it.rawX, it.rawY)) })
        }
        if (compact) {
            val add = action(R.string.fab_menu_content_desc)
            touch(add)
            val popup = withTimeout(5_000L) {
                var found: View?
                do {
                    delay(40)
                    found = withContext(Dispatchers.Main.immediate) {
                        check(ownsSplit())
                        val view = WindowInspector.getGlobalWindowViews().singleOrNull {
                            it !== main.window.decorView && it.isAttachedToWindow && it.isShown &&
                                it.hasWindowFocus() && it.context.applicationInfo.uid == Process.myUid()
                        } ?: return@withContext null
                        val tree = windows.focusedSnapshot() ?: return@withContext null
                        if (tree.window != System.identityHashCode(view)) return@withContext null
                        val root = semantics(view) ?: return@withContext null
                        val options = listOf(R.string.fab_menu_habit, R.string.fab_menu_temp_task).map { label ->
                            val choice = tree.button(main.getString(label)) ?: return@withContext null
                            val node = byId(root, choice.id) ?: return@withContext null
                            if (!choice.enabled || !choice.fullyVisible || !whole(node, choice.bounds)) return@withContext null
                            choice
                        }
                        view.takeIf { options[0].id != options[1].id && !options[0].bounds.overlaps(options[1].bounds) }
                    }
                } while (found == null)
                requireNotNull(found)
            }
            screenshot("split_add_options")
            withContext(Dispatchers.Main.immediate) {
                check(ownsSplit() && popup.hasWindowFocus() && popup.isAttachedToWindow)
                val down = KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_BACK)
                check(popup.dispatchKeyEvent(down))
                check(popup.dispatchKeyEvent(KeyEvent.changeAction(down, KeyEvent.ACTION_UP)))
            }
            assertEquals(add, action(R.string.fab_menu_content_desc))
            withContext(Dispatchers.Main.immediate) {
                check(!popup.isAttachedToWindow)
                observations += buildJsonObject {
                    put("stage", "split_add_options"); put("image", "split_add_options.png")
                    put("touch_screen_px", add.toString()); put("options", 2); put("dismissed", true)
                }
            }
        }
        touch(action(R.string.tab_nested, tab = true))
        val goal = action(R.string.fab_create_goal_content_description)
        observations += captureEmptyGoal(main, window, goal, ownsSplit)
        touch(goal)
        val back = action(R.string.action_back)
        withContext(Dispatchers.Main.immediate) {
            check(ownsSplit() && windows.snapshotOf(main.window)?.text(main.getString(R.string.create_goal_title)) == true)
        }
        screenshot("split_goal_editor")
        touch(back)
        assertEquals(goal, action(R.string.fab_create_goal_content_description))
        touch(action(R.string.dashboard_tab_habits, tab = true))
        action(R.string.dashboard_filter_content_desc)
        observations += buildJsonObject {
            put("stage", "split_goal_editor"); put("image", "split_goal_editor.png")
            put("compact_height", compact); put("touch_screen_px", goal.toString())
            put("back_screen_px", back.toString()); put("returned", true)
        }
    }

    /** Pair the exact unclipped layouts with one physical screenshot, including the
     * no-room case where the companion correctly vacates the pane. */
    private suspend fun captureEmptyGoal(main: MainActivity, window: Int, goal: ComposeRect,
        ownsSplit: () -> Boolean): JsonObject {
        suspend fun sample() = withContext(Dispatchers.Main.immediate) {
            check(ownsSplit())
            val frame = requireNotNull(state(main))
            check(frame.multiWindow && frame.windowId == window)
            assertEquals(goal, actionRect(main, frame, R.string.fab_create_goal_content_description))
            val tree = requireNotNull(windows.snapshotOf(main.window))
            check(tree.window == window && tree.focused)
            val root = requireNotNull(semantics(main.window.decorView))
            val layers = tree.nodes.filter { it.tag == "companion-character" || it.tag == "companion-bubble" }
            val tabs = tree.nodes.filter { byId(root, it.id)?.config?.getOrNull(SemanticsProperties.Role) == Role.Tab }
            check(tabs.isNotEmpty())
            val navTop = tabs.minOf { it.bounds.top }
            check(goal.bottom <= navTop && layers.none { it.bounds.overlaps(goal) || it.bounds.bottom > navTop })
            check(layers.all { it.fullyVisible && frame.safe.intersect(it.bounds) == it.bounds })
            val letters = mutableListOf<ComposeRect>()
            val areas = mutableListOf<ComposeRect>()
            fun label(res: Int): JsonObject {
                val text = main.getString(res)
                val item = tree.nodes.single { it.text == listOf(text) }
                val source = requireNotNull(byId(root, item.id))
                val bounds = item.bounds
                val layouts = mutableListOf<TextLayoutResult>()
                check(source.config.getOrNull(SemanticsActions.GetTextLayoutResult)?.action?.invoke(layouts) == true)
                val result = layouts.single()
                check(result.layoutInput.text.text == text && result.lineCount > 0 && !result.hasVisualOverflow &&
                    (0 until result.lineCount).none { result.isLineEllipsized(it) }) {
                    "Truncated empty goal text: $text, size=${result.size}, " +
                        "paragraph=${result.multiParagraph.width}×${result.multiParagraph.height}, " +
                        "constraints=${result.layoutInput.constraints}"
                }
                check(item.fullyVisible && whole(source, bounds) && whole(source, source.boundsInWindow) &&
                    bounds.width >= result.size.width - 1 && bounds.height >= result.size.height - 1 &&
                    frame.safe.intersect(bounds) == bounds && !goal.overlaps(bounds) &&
                    bounds.bottom <= navTop && layers.none { it.bounds.overlaps(bounds) } &&
                    areas.none { it.overlaps(bounds) }) {
                    "Clipped or covered empty goal text: $text at $bounds"
                }
                areas += bounds
                // Check letters only. Spaces and punctuation can have no visible ink.
                for (index in text.indices) if (text[index].isLetterOrDigit()) {
                    letters += result.getBoundingBox(index).translate(bounds.topLeft).intersect(bounds)
                }
                return buildJsonObject {
                    put("text", text); put("node", item.id); put("screen_px", bounds.toString())
                    put("lines", result.lineCount); put("width", result.size.width); put("height", result.size.height)
                    put("font_scale", result.layoutInput.density.fontScale)
                }
            }
            val proof = buildJsonObject {
                put("stage", "split_goal_add"); put("image", "split_goal_add.png")
                put("window", window); put("task", frame.taskId); put("activity", frame.activityId)
                put("safe_px", frame.safe.toString()); put("touch_screen_px", goal.toString())
                put("navigation_px", JsonArray(tabs.map { JsonPrimitive(it.bounds.toString()) }))
                put("title", label(R.string.nested_no_goal_title)); put("hint", label(R.string.nested_goal_hint))
                put("companion", JsonArray(layers.map { layer -> buildJsonObject {
                    put("tag", requireNotNull(layer.tag)); put("node", layer.id); put("screen_px", layer.bounds.toString())
                } }))
                put("letter_boxes", letters.size)
            }
            Triple(frame, proof, letters)
        }
        val before = sample()
        screenshot("split_goal_add")
        assertEquals("Split goal layout changed during capture", before, sample())
        // Semantics alone can outlive the painted text. Check the same PNG for
        // contrast in every measured letter box in both light and dark themes.
        val image = requireNotNull(BitmapFactory.decodeFile(File(evidence, "split_goal_add.png").path))
        try {
            check(before.third.isNotEmpty())
            for (box in before.third) {
                val x = box.left.toInt()
                val y = box.top.toInt()
                val width = box.right.toInt() - x
                val height = box.bottom.toInt() - y
                check(width > 0 && height > 0)
                val pixels = IntArray(width * height)
                image.getPixels(pixels, 0, width, x, y, width, height)
                val brightness = pixels.map { pixel ->
                    (android.graphics.Color.red(pixel) + android.graphics.Color.green(pixel) +
                        android.graphics.Color.blue(pixel)) / 3
                }
                check(brightness.max() - brightness.min() >= 24) { "Missing empty goal letter in $box" }
            }
        } finally { image.recycle() }
        return before.second
    }

    private fun byId(node: SemanticsNode, id: Int): SemanticsNode? =
        if (node.id == id) node else node.children.firstNotNullOfOrNull { byId(it, id) }

    @Test(timeout = 150_000) fun realAdjacentTaskSilencesTheUnfocusedDashboardAndKeepsItsOriginalCheck() = runBlocking<Unit> {
        startWindowJourney("split")
        scenario.onActivity { it.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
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
        val useDivider = Build.DEVICE == "corot" && Build.MODEL == "23078RKD5C"
        var dividerCompleted = false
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
            stage = "peer_controlled_inquiry"
            val inquiryPeer = withContext(Dispatchers.Main.immediate) { requireNotNull(peer) }
            exerciseSplitInquiry(inquiryPeer, observations) {
                inquiryPeer === peer && inquiryPeer.hasWindowFocus() && !main.hasWindowFocus() &&
                    partitions(pane(main), pane(inquiryPeer), full)
            }
            waitFor("peer_inquiry_closed_source_quiet") { a, b ->
                b != null && b.focus && !a.focus && partitions(a, b, full) &&
                    windows.snapshotOf(main.window)?.nodes?.none {
                        it.tag == "companion-character" || it.tag == "companion-bubble"
                    } == true
            }
            epochs.current { graph ->
                assertTrue(graph.completionDao.getAllCompletionsOnce().isEmpty())
                assertTrue(graph.syncOutboxDao.getAll().none { it.recordType == "completion" })
            }
            withContext(Dispatchers.Main.immediate) {
                val tasks = requireNotNull(requireNotNull(peer).getSystemService(ActivityManager::class.java))
                val own = tasks.appTasks.single { it.taskInfo.taskId == sourceTask }
                check(own.taskInfo.baseActivity == main.componentName)
                own.moveToFront()
            }
            waitFor("source_focused_split") { a, b -> b != null && a.focus && partitions(a, b, full) }
            stage = "split_creation_controls"
            exerciseCreationControls(main, observations) {
                val source = pane(main)
                source.task == sourceTask && partitions(source, pane(requireNotNull(peer)), full)
            }
            waitFor("split_home_after_editor") { a, b ->
                b != null && a.focus && partitions(a, b, full) &&
                    windows.snapshotOf(main.window)?.nodes?.any { it.tag == cardTag } == true
            }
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
                    put("activity_rate", rateProof(main, snap, card, chrome))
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
            if (useDivider) {
                stage = "expand_original_task"
                val panes = withContext(Dispatchers.Main.immediate) {
                    val other = requireNotNull(peer)
                    check(main.taskId == sourceTask && !main.isFinishing && !main.isDestroyed)
                    check(other.componentName == target && other.intent.getStringExtra(nonceKey) == nonce)
                    check(other.isTaskRoot && !other.isFinishing && !other.isDestroyed)
                    record()
                    pane(main) to pane(other)
                }
                expandSource(panes.first, panes.second, full)
                dividerCompleted = true
            } else withContext(Dispatchers.Main.immediate) { closePeer() }
            var closeRequested = !useDivider
            waitFor("restored_single_window") { a, b ->
                val restored = a.task == sourceTask && a.focus && !a.split && a.visible && a.metrics == initial.state.metrics
                if (restored && b != null && !closeRequested) {
                    closeRequested = true
                    closePeer()
                }
                b == null && restored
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
                    put("divider_profile", useDivider); put("divider_gesture_completed", dividerCompleted)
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
