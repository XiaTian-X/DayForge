package com.dayforge.domain.service

import android.app.Instrumentation
import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import com.dayforge.R
import com.dayforge.domain.model.TimerActionAuthority
import com.dayforge.widget.timer.CountdownDiscardActivity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

/** Observe the Widget's own Dialog using Android frames, then dispatch one accessibility click. */
@Suppress("DEPRECATION")
internal suspend fun discardFromOriginalWidgetWindow(
    instrumentation: Instrumentation,
    authority: TimerActionAuthority,
    beforeClick: suspend () -> Unit
) {
    val app = instrumentation.targetContext
    check(app.packageName == "com.dayforge.testbed")
    suspend fun owner() = withContext(Dispatchers.Main.immediate) {
        val resumed = ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED)
            .filter { it.packageName == app.packageName }
        (resumed.singleOrNull() as? CountdownDiscardActivity)?.takeIf {
            !it.isFinishing && !it.isDestroyed && it.applicationInfo.uid == app.applicationInfo.uid &&
                TimerActionAuthority.read(it.intent) == authority
        }
    }
    val buttonText = app.getString(R.string.action_discard)
    val continueText = app.getString(R.string.action_continue_timer)
    val title = app.getString(R.string.dialog_discard_title)

    fun currentButton(): AccessibilityNodeInfo? {
        val root = instrumentation.uiAutomation.rootInActiveWindow ?: return null
        val acquired = mutableListOf(root)
        try {
            if (root.packageName?.toString() != app.packageName || !root.isVisibleToUser) return null
            val viewport = Rect().also(root::getBoundsInScreen)
            val buttons = mutableSetOf<AccessibilityNodeInfo>()
            val labels = mutableSetOf<String>()
            // Compose exposes virtual children; a platform search by text can miss them.
            fun visit(node: AccessibilityNodeInfo, parentButton: AccessibilityNodeInfo?, depth: Int): Boolean {
                check(depth <= 32 && acquired.size <= 256) { "Unexpected Widget Dialog accessibility tree" }
                if (node.windowId != root.windowId || node.packageName?.toString() != app.packageName) return false
                val button = if (node.isClickable) node else parentButton
                val label = node.text?.toString()?.takeIf { node.isVisibleToUser }
                if (label == title || label == continueText) labels.add(label)
                if (label == buttonText && node.isEnabled && button != null && button.isVisibleToUser && button.isEnabled &&
                    button.actionList.any { it.id == AccessibilityNodeInfo.ACTION_CLICK }) {
                    val bounds = Rect().also(button::getBoundsInScreen)
                    if (!bounds.isEmpty && viewport.contains(bounds)) buttons.add(button)
                }
                for (index in 0 until node.childCount) {
                    val child = node.getChild(index) ?: return false
                    acquired.add(child)
                    if (!visit(child, button, depth + 1)) return false
                }
                return true
            }
            if (!visit(root, null, 0)) return null
            val found = buttons.singleOrNull() ?: return null
            return if (title in labels && continueText in labels) AccessibilityNodeInfo.obtain(found) else null
        } finally {
            acquired.forEach { it.recycle() }
        }
    }

    val (activity, original) = withTimeout(5_000) {
        var candidate = owner()
        var button = candidate?.let { currentButton() }
        while (candidate == null || button == null) {
            delay(16)
            candidate = owner()
            button = candidate?.let { currentButton() }
        }
        candidate to button
    }
    try {
        beforeClick()
        val current = checkNotNull(currentButton()) { "Original Widget discard button is no longer actionable" }
        try {
            check(current.windowId == original.windowId && current == original) { "Widget discard button was replaced" }
            check(owner() === activity) { "Original Widget discard Activity lost its authority" }
            check(current.performAction(AccessibilityNodeInfo.ACTION_CLICK)) { "Original Widget discard action was rejected" }
        } finally { current.recycle() }
    } finally { original.recycle() }
}
