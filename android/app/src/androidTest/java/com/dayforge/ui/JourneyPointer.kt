package com.dayforge.ui

import android.os.Build
import android.os.SystemClock
import android.util.Log
import android.view.Display
import android.view.InputDevice
import android.view.MotionEvent
import androidx.test.platform.app.InstrumentationRegistry

/** Model the same virtual finger for every sample, including its terminal event. */
internal fun journeyFinger(downTime: Long, action: Int, x: Float, y: Float): MotionEvent {
    val finger = MotionEvent.PointerProperties().apply { id = 0; toolType = MotionEvent.TOOL_TYPE_FINGER }
    val point = MotionEvent.PointerCoords().apply { this.x = x; this.y = y; pressure = 1f; size = 1f }
    val at = SystemClock.uptimeMillis()
    return if (Build.VERSION.SDK_INT >= 34) requireNotNull(MotionEvent.obtain(downTime, at, action, 1,
        arrayOf(finger), arrayOf(point), 0, 0, 1f, 1f, -1, 0, InputDevice.SOURCE_TOUCHSCREEN,
        Display.DEFAULT_DISPLAY, 0, MotionEvent.CLASSIFICATION_NONE))
    else MotionEvent.obtain(downTime, at, action, 1, arrayOf(finger), arrayOf(point), 0, 0,
        1f, 1f, -1, 0, InputDevice.SOURCE_TOUCHSCREEN, 0)
}

/** A synchronous injection has no boolean result. Only an exact original-window sample proves delivery. */
internal class JourneyPointerAttempt(val window: Int, val label: String, event: MotionEvent) {
    val action = event.actionMasked
    val downTime = event.downTime
    val sampleTime = event.eventTime
    val x = event.x
    val y = event.y
    val requestedAt = SystemClock.elapsedRealtimeNanos()
    var injectionReturnedAt: Long? = null
    data class Receipt(val entered: Long, val returned: Long, val handled: Boolean, val window: Int,
        val action: Int, val eventTime: Long, val rawX: Float, val rawY: Float, val source: Int,
        val deviceId: Int, val tool: Int, val pointerId: Int)
    @Volatile var receipt: Receipt? = null
    @Volatile var matchingReceipts = 0

    fun matches(windowId: Int, actual: MotionEvent): Boolean {
        if (windowId != window || actual.actionMasked != action || actual.downTime != downTime ||
            actual.source != InputDevice.SOURCE_TOUCHSCREEN || actual.deviceId != -1 || actual.pointerCount != 1 ||
            actual.getPointerId(0) != 0 || actual.getToolType(0) != MotionEvent.TOOL_TYPE_FINGER) return false
        fun at(px: Float, py: Float) = kotlin.math.abs(px - x) < 0.51f && kotlin.math.abs(py - y) < 0.51f
        if (actual.eventTime == sampleTime && at(actual.rawX, actual.rawY)) return true
        // A resampled MOVE can contain this physical sample in its Android history.
        return action == MotionEvent.ACTION_MOVE && (0 until actual.historySize).any { i ->
            actual.getHistoricalEventTime(i) == sampleTime && at(
                actual.getHistoricalX(i) + (actual.rawX - actual.x),
                actual.getHistoricalY(i) + (actual.rawY - actual.y))
        }
    }
}

/** Both screen fixtures forward their original callbacks and require the same UID-targeted receipts. */
internal class JourneyWindowInput {
    val attempts = mutableListOf<JourneyPointerAttempt>()
    @Volatile private var awaiting: JourneyPointerAttempt? = null

    fun observe(window: Int, event: MotionEvent, original: () -> Boolean): Boolean {
        val attempt = awaiting?.takeIf { it.downTime == event.downTime } ?: return original()
        val entered = SystemClock.elapsedRealtimeNanos()
        val matches = attempt.matches(window, event)
        val rawX = event.rawX
        val rawY = event.rawY
        val handled = original()
        attempt.receipt = JourneyPointerAttempt.Receipt(entered, SystemClock.elapsedRealtimeNanos(), handled,
            window, event.actionMasked, event.eventTime, rawX, rawY, event.source, event.deviceId,
            event.getToolType(0), event.getPointerId(0))
        if (matches) attempt.matchingReceipts++
        return handled
    }

    fun <T> gesture(window: Int, down: MotionEvent, label: String, body: ((MotionEvent) -> Unit) -> T): T {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        fun send(event: MotionEvent): Boolean {
            check(awaiting == null)
            val attempt = JourneyPointerAttempt(window, label, event)
            attempts.add(attempt)
            awaiting = attempt
            try {
                instrumentation.sendPointerSync(event)
                attempt.injectionReturnedAt = SystemClock.elapsedRealtimeNanos()
                return attempt.matchingReceipts == 1
            } finally { awaiting = null }
        }
        return dispatchJourneyPointer(down, label, ::send, { cancel ->
            check(send(cancel)) { "Original window did not confirm cancellation" }
        }, body)
    }
}

internal fun <T> dispatchJourneyPointer(down: MotionEvent, label: String, dispatch: (MotionEvent) -> Boolean,
    cancelInTarget: (MotionEvent) -> Unit, body: ((MotionEvent) -> Unit) -> T): T {
    require(down.actionMasked == MotionEvent.ACTION_DOWN && down.pointerCount == 1)
    var pending = false
    var lastX = down.x
    var lastY = down.y
    var step = 0
    var failure: Throwable? = null
    fun description(event: MotionEvent) = "$label step=$step ${MotionEvent.actionToString(event.action)} " +
        "downTimeMs=${event.downTime} inputDevice=${event.deviceId} source=${event.source} pointer=${event.getPointerId(0)}"
    fun inject(event: MotionEvent) {
        step++
        val accepted = try { dispatch(event) } catch (error: Throwable) {
            error.addSuppressed(IllegalStateException(description(event)))
            throw error
        }
        check(accepted) { "Missing or duplicate original-window receipt for ${description(event)}" }
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> pending = true
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> pending = false
        }
        lastX = event.x
        lastY = event.y
    }
    try {
        return body(::inject).also { check(!pending) { "$label finished without a terminal pointer event" } }
    } catch (error: Throwable) {
        failure = error
        throw error
    } finally {
        if (pending) {
            try {
                // Continue only the virtual finger admitted at the original window.
                val pointer = MotionEvent.PointerProperties().also { down.getPointerProperties(0, it) }
                val point = MotionEvent.PointerCoords().also {
                    down.getPointerCoords(0, it)
                    it.x = lastX
                    it.y = lastY
                }
                val cancel = MotionEvent.obtain(down.downTime, SystemClock.uptimeMillis(), MotionEvent.ACTION_CANCEL,
                    1, arrayOf(pointer), arrayOf(point), down.metaState, down.buttonState, down.xPrecision, down.yPrecision,
                    down.deviceId, down.edgeFlags, down.source, down.flags or MotionEvent.FLAG_CANCELED)
                try {
                    cancelInTarget(cancel)
                    Log.i("JourneyPointer", "Requested target-app cancellation for ${description(cancel)}")
                } finally { cancel.recycle() }
            } catch (cancelFailure: Throwable) {
                val original = failure
                if (original == null) throw cancelFailure
                original.addSuppressed(cancelFailure)
            }
        }
    }
}
