package com.dayforge.ui

import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class JourneyPointerTest {
    @Test fun inputMustMatchTheOriginalWindowAndTheActualTouchscreenFinger() {
        val down = journeyFinger(SystemClock.uptimeMillis(), MotionEvent.ACTION_DOWN, 10f, 20f)
        fun changed(change: (MotionEvent) -> Unit): MotionEvent = MotionEvent.obtain(down).also(change)
        try {
            val attempt = JourneyPointerAttempt(7, "tap", down)
            assertTrue(attempt.matches(7, down))
            assertFalse(attempt.matches(8, down))
            val mismatches = listOf(changed { it.source = InputDevice.SOURCE_MOUSE },
                changed { it.action = MotionEvent.ACTION_UP }, journeyFinger(down.downTime, MotionEvent.ACTION_DOWN, 12f, 20f),
                MotionEvent.obtain(down.downTime, down.eventTime, down.action, down.x, down.y, 0))
            for (other in mismatches) try { assertFalse(attempt.matches(7, other)) } finally { other.recycle() }
        } finally { down.recycle() }
    }

    @Test fun onlyAnAcceptedUnfinishedGestureRequestsOneMatchingFlaggedCancellation() {
        val time = SystemClock.uptimeMillis()
        val down = MotionEvent.obtain(time, time, MotionEvent.ACTION_DOWN, 10f, 20f, 0)
        down.source = InputDevice.SOURCE_TOUCHSCREEN
        val move = MotionEvent.obtain(down).apply { action = MotionEvent.ACTION_MOVE }
        val up = MotionEvent.obtain(down).apply { action = MotionEvent.ACTION_UP }
        try {
            for (reject in listOf(down, move, up, null)) {
                var requests = 0
                var sends = 0
                val result = runCatching {
                    dispatchJourneyPointer(down, "exercise", { sends++; it !== reject }, { cancel ->
                        requests++
                        assertEquals(MotionEvent.ACTION_CANCEL, cancel.action)
                        assertTrue(cancel.flags and MotionEvent.FLAG_CANCELED != 0)
                        assertEquals(down.downTime, cancel.downTime); assertTrue(cancel.eventTime >= down.eventTime)
                        assertEquals(down.deviceId, cancel.deviceId); assertEquals(down.source, cancel.source)
                        assertEquals(1, cancel.pointerCount); assertEquals(down.getPointerId(0), cancel.getPointerId(0))
                        assertEquals(down.getToolType(0), cancel.getToolType(0))
                    }) { inject -> inject(down); inject(move); inject(up) }
                }
                if (reject == null) result.getOrThrow() else {
                    assertTrue(result.exceptionOrNull() is IllegalStateException)
                    assertTrue(result.exceptionOrNull()!!.message!!.contains(MotionEvent.actionToString(reject.action)))
                    assertEquals(0, result.exceptionOrNull()!!.suppressed.size)
                }
                assertEquals(if (reject === down || reject == null) 0 else 1, requests)
                assertEquals(when (reject) { down -> 1; move -> 2; else -> 3 }, sends)
            }
            val primary = IllegalArgumentException("original input failure")
            val cleanup = IllegalStateException("cancel failure")
            val thrown = runCatching { dispatchJourneyPointer(down, "exercise", { true }, { throw cleanup }) {
                it(down); throw primary
            } }.exceptionOrNull()
            assertSame(primary, thrown)
            assertEquals(listOf(cleanup), primary.suppressed.toList())
        } finally { down.recycle(); move.recycle(); up.recycle() }
    }
}
