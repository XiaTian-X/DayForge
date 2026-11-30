package com.dayforge.ui

import android.os.SystemClock
import android.util.Log
import android.view.MotionEvent
import androidx.test.platform.app.InstrumentationRegistry

/** Own exactly the one synthetic pointer whose DOWN this call successfully injected. */
internal fun <T> withJourneyPointer(down: MotionEvent, label: String, body: ((MotionEvent) -> Unit) -> T): T {
    val instrumentation = InstrumentationRegistry.getInstrumentation()
    val automation = instrumentation.uiAutomation
    return dispatchJourneyPointer(down, label, { automation.injectInputEvent(it, true) }, instrumentation::sendPointerSync, body)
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
        check(accepted) { "InputDispatcher rejected ${description(event)}" }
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
                // Both clients use the default-display obtain() overload throughout the same gesture.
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
