package com.dayforge.ui

import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.os.Trace
import android.view.FrameMetrics
import android.view.InputDevice
import android.view.MotionEvent
import android.view.Window
import androidx.annotation.RequiresApi
import androidx.compose.ui.geometry.Offset
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.serialization.json.*

/** The window deadline is a budget, in ns. Vsync timestamps and System.nanoTime use
 * CLOCK_MONOTONIC. Input event provenance separately retains its uptime-millis unit. */
@RequiresApi(31)
internal class CompanionDragFrames(private val window: Window) {
    private data class Frame(val intended: Long, val total: Long, val deadline: Long, val dropped: Int)
    private val thread = HandlerThread("companion-window-frames").apply { start() }
    private val frames = mutableListOf<Frame>()
    private val listener = Window.OnFrameMetricsAvailableListener { _, metrics, dropped ->
        val frame = Frame(metrics.getMetric(FrameMetrics.INTENDED_VSYNC_TIMESTAMP),
            metrics.getMetric(FrameMetrics.TOTAL_DURATION), metrics.getMetric(FrameMetrics.DEADLINE), dropped)
        synchronized(frames) { frames.add(frame) }
    }
    private var start = 0L
    private var end = 0L

    init { window.addOnFrameMetricsAvailableListener(listener, Handler(thread.looper)) }

    fun drag(from: Offset, to: Offset): CountJourneyWindows.Input {
        val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
        val down = SystemClock.uptimeMillis()
        fun inject(action: Int, fraction: Float) {
            val point = from + (to - from) * fraction
            val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, point.x, point.y, 0)
            try {
                event.source = InputDevice.SOURCE_TOUCHSCREEN
                check(automation.injectInputEvent(event, true))
            } finally { event.recycle() }
        }
        val began = SystemClock.elapsedRealtimeNanos()
        start = System.nanoTime()
        Trace.beginSection("DF.companion.full.drag")
        try {
            inject(MotionEvent.ACTION_DOWN, 0f)
            val downReturned = SystemClock.elapsedRealtimeNanos()
            // Pacing belongs only to this physical finger, never to a business write.
            for (index in 1..24) {
                SystemClock.sleep(16)
                inject(MotionEvent.ACTION_MOVE, index / 24f)
            }
            inject(MotionEvent.ACTION_UP, 1f)
            return CountJourneyWindows.Input(down, began, downReturned, SystemClock.elapsedRealtimeNanos())
        } finally {
            end = System.nanoTime()
            Trace.endSection()
        }
    }

    /** Remove after subsequent taps/terminal checks so the gesture's reports have drained.
     * Missing callbacks or unknown deadlines cannot establish a zero-overrun session. */
    fun close(): JsonObject {
        window.removeOnFrameMetricsAvailableListener(listener)
        thread.quitSafely()
        thread.join(2_000)
        check(!thread.isAlive)
        val all = synchronized(frames) { frames.toList() }
        val gesture = all.filter { it.intended in start..end }
        val known = gesture.filter { it.deadline > 0 && it.total >= 0 }
        return buildJsonObject {
            put("clock", "CLOCK_MONOTONIC"); put("down_requested_ns", start); put("up_returned_ns", end)
            put("window_reports", all.size); put("dropped_callbacks_whole_window", all.sumOf { it.dropped })
            put("gesture_reports", gesture.size); put("known_deadlines", known.size)
            put("observed_over_deadline", known.count { it.total > it.deadline })
            put("gesture_frames", JsonArray(gesture.map { buildJsonObject {
                put("intended_vsync_ns", it.intended); put("total_duration_ns", it.total); put("deadline_ns", it.deadline)
            } }))
        }
    }
}
