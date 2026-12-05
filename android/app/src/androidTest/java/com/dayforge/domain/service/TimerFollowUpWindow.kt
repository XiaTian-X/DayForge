package com.dayforge.domain.service

import android.graphics.Rect
import android.os.Build
import android.os.Process
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.inspector.WindowInspector
import androidx.activity.ComponentActivity
import androidx.annotation.RequiresApi
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.ComposeTestRule
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.performClick
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.findViewTreeLifecycleOwner
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

/** Before API 29 there is no public process window inventory. Keep the original merged
 * Compose queries and touch input there, including both negative assertions. */
internal class TimerFollowUpWindow(private val compose: () -> ComposeTestRule) {
    suspend fun absent(text: String) {
        if (Build.VERSION.SDK_INT >= 29) PlatformFollowUpWindow.absent(text)
        else check(compose().onAllNodes(hasText(text)).fetchSemanticsNodes(atLeastOneRootRequired = false).isEmpty())
    }

    suspend fun awaitVisible(text: String) {
        if (Build.VERSION.SDK_INT >= 29) PlatformFollowUpWindow.awaitVisible(text)
        else compose().waitUntil(5_000) {
            compose().onAllNodes(hasText(text)).fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty()
        }
    }

    suspend fun awaitDismissal(text: String, owner: ComponentActivity) {
        if (Build.VERSION.SDK_INT >= 29) PlatformFollowUpWindow.awaitDismissal(text, owner)
        else compose().waitUntil(5_000) {
            compose().onAllNodes(hasText(text)).fetchSemanticsNodes(atLeastOneRootRequired = false).isEmpty() &&
                compose().runOnUiThread { owner.isDestroyed }
        }
    }

    suspend fun tap(text: String, owner: ComponentActivity) {
        if (Build.VERSION.SDK_INT >= 29) PlatformFollowUpWindow.tap(text, owner)
        else compose().onNode(hasText(text)).assertIsDisplayed().assertIsEnabled().performClick()
    }
}

/** Keep the Activity's platform frame clock. Inspect the same merged text semantics as the
 * Compose rule, including nonfocused windows for absence, and tap the actual owning view. */
@OptIn(ExperimentalComposeUiApi::class)
@RequiresApi(29)
private object PlatformFollowUpWindow {
    private data class Match(val view: View, val node: SemanticsNode)

    private fun matches(text: String): List<Match> {
        val matcher = hasText(text)
        val matches = mutableListOf<Match>()
        fun visit(view: View) {
            if (view is ViewRootForTest) {
                fun collect(node: SemanticsNode) {
                    if (matcher.matches(node)) matches += Match(view, node)
                    node.children.forEach(::collect)
                }
                collect(view.semanticsOwner.rootSemanticsNode)
            }
            if (view is ViewGroup) for (i in 0 until view.childCount) visit(view.getChildAt(i))
        }
        val windows = WindowInspector.getGlobalWindowViews().filter {
            it.isAttachedToWindow && it.context.applicationInfo.uid == Process.myUid()
        }
        check(windows.isNotEmpty()) { "Cannot verify a follow-up without the test application's windows" }
        windows.forEach(::visit)
        return matches
    }

    suspend fun absent(text: String) = withContext(Dispatchers.Main.immediate) {
        check(matches(text).isEmpty()) { "Metric form appeared before the goal decision" }
    }

    suspend fun awaitVisible(text: String) = withTimeout(5_000) {
        while (!withContext(Dispatchers.Main.immediate) {
            matches(text).any { it.view.isShown && it.view.hasWindowFocus() }
        }) delay(16)
    }

    suspend fun awaitDismissal(text: String, owner: ComponentActivity) = withTimeout(5_000) {
        while (!withContext(Dispatchers.Main.immediate) {
            owner.isDestroyed && matches(text).isEmpty()
        }) delay(16)
    }

    suspend fun tap(text: String, owner: ComponentActivity) = withContext(Dispatchers.Main.immediate) {
        val (view, node) = matches(text).single()
        check(view.findViewTreeLifecycleOwner() === owner) { "The control belongs to another lifecycle" }
        check(owner.lifecycle.currentState == Lifecycle.State.RESUMED && !owner.isFinishing && !owner.isDestroyed)
        check(view.hasWindowFocus() && view.isShown && view.isAttachedToWindow)
        check(node.config.contains(SemanticsActions.OnClick) && !node.config.contains(SemanticsProperties.Disabled))
        val point = node.boundsInRoot.center
        val visible = Rect()
        check(!node.boundsInRoot.isEmpty && view.getLocalVisibleRect(visible) &&
            visible.contains(point.x.toInt(), point.y.toInt()))
        val pointer = MotionEvent.PointerProperties().apply { id = 0; toolType = MotionEvent.TOOL_TYPE_FINGER }
        // Match Compose touch injection. Retain screen coordinates in rawX/rawY
        // while the child view receives its own local coordinates.
        val origin = IntArray(2).also(view::getLocationOnScreen)
        val coords = MotionEvent.PointerCoords().apply {
            x = point.x + origin[0]
            y = point.y + origin[1]
            pressure = 1f
            size = 1f
        }
        val down = SystemClock.uptimeMillis()
        for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
            val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, 1, arrayOf(pointer),
                arrayOf(coords), 0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0)
            event.offsetLocation(-origin[0].toFloat(), -origin[1].toFloat())
            try { check(view.dispatchTouchEvent(event)) { "Follow-up window rejected touch $action" } }
            finally { event.recycle() }
            android.util.Log.i("TimerGoalJourney", "Delivered action=$action to ${owner.javaClass.simpleName}")
        }
    }
}
