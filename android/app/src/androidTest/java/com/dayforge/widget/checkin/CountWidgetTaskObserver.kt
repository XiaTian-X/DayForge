package com.dayforge.widget.checkin

import android.app.Activity
import android.app.ActivityManager
import android.app.Application
import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import androidx.test.platform.app.InstrumentationRegistry
import java.util.Collections
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue

/** Observe real system task handoff and completion of the original Activity jobs. */
abstract class CountWidgetTaskObserver {
    protected val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    protected val app get() = instrumentation.targetContext
    protected data class Seen(val activity: ComponentActivity, val intent: Intent, val task: Int,
        val systemBase: Intent?, val job: Job, val destroyed: AtomicBoolean = AtomicBoolean())
    private val seen = Collections.synchronizedList(arrayListOf<Seen>())
    private val changed = MutableStateFlow(0)
    private val callbacks = object : Application.ActivityLifecycleCallbacks {
        override fun onActivityCreated(activity: Activity, state: Bundle?) {
            if (activity !is CountWidgetActionActivity && activity !is WidgetFactActionActivity &&
                activity !is MetricPromptActivity && activity !is GoalCompletionActivity) return
            val component = activity as ComponentActivity
            val task = activity.getSystemService(ActivityManager::class.java).appTasks.map { it.taskInfo }
                .singleOrNull { taskId(it) == activity.taskId }
            seen += Seen(component, Intent(activity.intent), activity.taskId, task?.baseIntent?.let(::Intent),
                requireNotNull(component.lifecycleScope.coroutineContext[Job]))
            changed.value++
        }
        override fun onActivityDestroyed(activity: Activity) {
            synchronized(seen) { seen.singleOrNull { it.activity === activity } }?.destroyed?.set(true)
            changed.value++
        }
        override fun onActivityStarted(activity: Activity) = Unit
        override fun onActivityResumed(activity: Activity) = Unit
        override fun onActivityPaused(activity: Activity) = Unit
        override fun onActivityStopped(activity: Activity) = Unit
        override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
    }
    @Suppress("DEPRECATION")
    private fun taskId(info: ActivityManager.RecentTaskInfo) = if (android.os.Build.VERSION.SDK_INT >= 29) info.taskId else info.id

    protected fun observeTasks() {
        (app.applicationContext as Application).registerActivityLifecycleCallbacks(callbacks)
    }

    protected suspend fun finishObservedTasks() {
        try {
            val all = synchronized(seen) { seen.toList() }
            withContext(Dispatchers.Main) { all.forEach { if (!it.activity.isFinishing) it.activity.finish() } }
            for (item in all) withTimeout(5_000) { item.job.join() }
        } finally {
            (app.applicationContext as Application).unregisterActivityLifecycleCallbacks(callbacks)
        }
    }

    protected suspend fun awaitSeen(predicate: (Seen) -> Boolean): Seen = withTimeout(30_000) {
        var result: Seen? = null
        changed.first { synchronized(seen) { seen.firstOrNull(predicate) }.also { result = it } != null }
        requireNotNull(result)
    }
    protected suspend fun ended(item: Seen) {
        withTimeout(30_000) { changed.first { item.destroyed.get() } }
        withTimeout(5_000) { item.job.join() }
    }

    protected fun launch(intent: Intent) = instrumentation.runOnMainSync { app.startActivity(intent) }
    protected fun after(index: Int): List<Seen> = synchronized(seen) { seen.drop(index) }
    protected fun size() = synchronized(seen) { seen.size }

    protected suspend fun completeFresh(intent: Intent, expectPrompt: Boolean = true): Seen {
        val initial = size(); launch(intent)
        val known = awaitSeen { item -> after(initial).any { it === item } && item.activity is CountWidgetActionActivity &&
            item.intent.data?.scheme == "dayforge-count-known" }
        assertEquals(known.intent.component, known.systemBase?.component)
        assertEquals(known.intent.data, known.systemBase?.data)
        val raw = awaitSeen { item -> after(initial).any { it === item } && item.activity is CountWidgetActionActivity &&
            item.intent.data?.scheme == "dayforge-count-raw" }
        assertEquals(raw.task, known.task)
        ended(raw); ended(known)
        if (expectPrompt) {
            val prompt = awaitSeen { item -> after(initial).any { it === item } && item.activity is MetricPromptActivity }
            ended(prompt)
        } else assertTrue(after(initial).none { it.activity is MetricPromptActivity || it.activity is GoalCompletionActivity })
        return known
    }
}
