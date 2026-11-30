package com.dayforge.ui

import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.os.Trace
import android.view.FrameMetrics
import android.view.MotionEvent
import android.view.Window
import androidx.annotation.RequiresApi
import androidx.compose.ui.geometry.Offset
import kotlinx.serialization.json.*

/** The window deadline is a budget, in ns. Vsync timestamps and System.nanoTime use
 * CLOCK_MONOTONIC. Input event provenance separately retains its uptime-millis unit. */
@RequiresApi(31)
internal class CompanionDragFrames(private val window: Window, private val observer: CountJourneyWindows) {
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
    private var downTimeMs = 0L
    private var pointerStage = "not_started"

    init { window.addOnFrameMetricsAvailableListener(listener, Handler(thread.looper)) }

    suspend fun drag(from: Offset, to: Offset): CountJourneyWindows.Input {
        val originalWindow = System.identityHashCode(window.decorView)
        observer.preparePointerWindow(originalWindow)
        val downTime = SystemClock.uptimeMillis()
        downTimeMs = downTime
        fun event(action: Int, fraction: Float): MotionEvent {
            val point = from + (to - from) * fraction
            return journeyFinger(downTime, action, point.x, point.y)
        }
        val down = event(MotionEvent.ACTION_DOWN, 0f)
        val began = SystemClock.elapsedRealtimeNanos()
        start = System.nanoTime()
        Trace.beginSection("DF.companion.full.drag")
        try {
            return observer.withPointer(originalWindow, down, "drag") { inject ->
                fun send(action: Int, fraction: Float) {
                    val sample = event(action, fraction)
                    try { inject(sample) } finally { sample.recycle() }
                }
                try {
                    pointerStage = "down"
                    inject(down)
                    val downReturned = SystemClock.elapsedRealtimeNanos()
                    // Pacing belongs only to this physical finger, never to a business write.
                    for (index in 1..24) {
                        SystemClock.sleep(16)
                        pointerStage = "move_$index"
                        send(MotionEvent.ACTION_MOVE, index / 24f)
                    }
                    pointerStage = "up"
                    send(MotionEvent.ACTION_UP, 1f)
                    pointerStage = "up_returned"
                    CountJourneyWindows.Input(downTime, began, downReturned, SystemClock.elapsedRealtimeNanos())
                } finally {
                    // Diagnostic cleanup can itself redraw the window. Keep those frames out of the gesture.
                    end = System.nanoTime()
                }
            }
        } finally {
            down.recycle()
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
            put("clock", "CLOCK_MONOTONIC"); put("down_requested_ns", start)
            put("down_event_uptime_ms", downTimeMs); put("pointer_stage", pointerStage); put("gesture_ended_ns", end)
            put("up_returned_ns", if (pointerStage == "up_returned") JsonPrimitive(end) else JsonNull)
            put("window_reports", all.size); put("dropped_callbacks_whole_window", all.sumOf { it.dropped })
            put("gesture_reports", gesture.size); put("known_deadlines", known.size)
            put("observed_over_deadline", known.count { it.total > it.deadline })
            put("gesture_frames", JsonArray(gesture.map { buildJsonObject {
                put("intended_vsync_ns", it.intended); put("total_duration_ns", it.total); put("deadline_ns", it.deadline)
            } }))
        }
    }
}
