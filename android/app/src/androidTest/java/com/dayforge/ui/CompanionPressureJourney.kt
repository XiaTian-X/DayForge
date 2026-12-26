package com.dayforge.ui

import android.os.Looper
import android.os.SystemClock
import androidx.compose.ui.graphics.PixelMap
import androidx.compose.ui.graphics.toArgb
import com.dayforge.data.companion.CompanionActor
import com.dayforge.data.repository.CheckHouseholdNativeTrace
import com.dayforge.data.repository.CountCommandRecords
import com.dayforge.ui.CompletionDeliveryTiming.Admission
import com.dayforge.ui.CompletionDeliveryTiming.Stage
import com.dayforge.widget.WidgetRefreshScheduler
import io.mockk.every
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*

/** Only the original CHECK's final publication waits. COUNT passes through every boundary.
 * The native observer is shared with the single-count journey. Drain one verified command
 * at a time, before touching the same button again, keeping the observer's original limit. */
internal class CompanionPressureJourney(
    private val checkUuid: String, private val countUuid: String, val total: Int, val unknown: Boolean
) : CompletionDeliveryTiming {
    init { require(total == 2 || total == 40) }

    val native = CheckHouseholdNativeTrace(observeCompanionJourney = true)
    private val start = SystemClock.elapsedRealtime()
    private fun elapsed() = SystemClock.elapsedRealtime() - start
    private val events = Channel<Pair<Long, Stage>>(4)
    private val release = CompletableDeferred<Unit>()
    private val dropped = AtomicBoolean(false)
    private var checkOrder = 0L
    private var latestOrder = 0L
    private var checkRead: ((String) -> Admission)? = null
    private var countRead: ((String) -> Admission)? = null
    private val current = Admission(true, true, true, true)
    private var heldAt = 0L
    private var releasedAt = 0L
    private val asks = JSONArray()
    private val writes = JSONArray()
    private val frames = JSONArray()
    private val terminal = linkedMapOf<String, CountCommandRecords.Status>()

    override suspend fun await(order: Long, stage: Stage, read: ((String) -> Admission)?) {
        check(Looper.myLooper() == Looper.getMainLooper())
        if (checkOrder == 0L) {
            check(stage == Stage.BEFORE_SOURCE && order > 0L)
            checkOrder = order
        }
        check((stage == Stage.ADMITTED) == (read != null))
        if (read != null) {
            if (order == checkOrder) {
                check(read(checkUuid) == current)
                checkRead = read
            } else {
                check(read(countUuid) == current && checkRead?.invoke(checkUuid) == current)
                countRead = read
            }
        }
        val hold = order == checkOrder && stage == Stage.BEFORE_PUBLICATION
        if (hold) heldAt = elapsed()
        check(events.trySend(order to stage).isSuccess)
        if (hold) withTimeout(if (total == 40) 1_400_000L else 90_000L) { release.await() }
    }

    suspend fun admitted() {
        val (order, stage) = withTimeout(15_000) { events.receive() }
        assertEquals(Stage.BEFORE_SOURCE, stage)
        assertTrue(order > latestOrder)
        assertEquals(order to Stage.ADMITTED, withTimeout(15_000) { events.receive() })
        latestOrder = order
    }

    suspend fun publication() {
        assertEquals(latestOrder to Stage.BEFORE_PUBLICATION, withTimeout(45_000) { events.receive() })
    }

    fun releaseCheck() {
        releasedAt = elapsed()
        check(release.complete(Unit))
    }

    fun cancel() {
        release.cancel()
        events.close()
    }

    /** Called on the main thread. Check ownership even when the original row is offscreen. */
    fun slotsSettled(held: Boolean): Boolean {
        val a = requireNotNull(checkRead)(checkUuid)
        val b = requireNotNull(countRead)(countUuid)
        assertEquals(current, a.copy(registered = true))
        assertEquals(current, b.copy(registered = true))
        if (held) assertTrue(a.registered)
        return a.registered == held && !b.registered
    }

    /** Never throw from native END. That would retire this entire database publication.
     * The isolated widget rule already replaces enqueueing. At the last T1 only, drop the
     * call's return before HabitRepository can hand the original receipt to CheckInService.
     * This simulates lost delivery, not an actual widget failure or an unknown database END. */
    fun loseLastReceipt() {
        check(unknown && writes.length() == total - 1 && native.countStatusEnds.isEmpty())
        every { WidgetRefreshScheduler.request(any()) } answers {
            val chain = Thread.currentThread().stackTrace.filter { it.className == "com.dayforge.data.repository.HabitRepository" }
            if (chain.any { it.methodName == "notifyWidgetUpdate" } && chain.any { it.methodName == "logCompletionCore" } &&
                native.ends.size == total + 1 && native.ends.last().kind == CheckHouseholdNativeTrace.Kind.COUNT &&
                native.countStatusEnds.size == 2 && native.countStatusEnds.last().sequence == native.ends.last().sequence &&
                dropped.compareAndSet(false, true)) {
                throw IllegalStateException("Injected loss after COUNT commit before receipt delivery")
            }
            null
        }
    }

    fun observedCheck() {
        assertTrue(heldAt > 0 && !release.isCompleted)
        assertEquals(checkOrder, latestOrder)
        assertEquals(CheckHouseholdNativeTrace.Kind.CHECK, native.ends.single().kind)
        assertTrue(native.countStatusEnds.isEmpty())
    }

    fun observedCount(i: Int) {
        val lost = unknown && i == total
        assertEquals(lost, dropped.get())
        assertTrue(native.observationFailures.toString(), native.observationFailures.isEmpty())
        assertTrue(events.tryReceive().isFailure)
        assertEquals(i + 1, native.ends.size)
        val end = native.ends.last()
        assertEquals(CheckHouseholdNativeTrace.Kind.COUNT, end.kind)
        val stages = native.countStatusEnds.toList()
        val states = stages.map {
            val bytes = it.stateJson.toByteArray(Charsets.UTF_8)
            CountCommandRecords.Status.decode(bytes, bytes.size) {}
        }
        val expected = if (lost) 2 else 3
        assertEquals(listOf(false, true, false).take(expected), stages.map { it.wroteBusinessRows })
        assertEquals(listOf(1L, 2L, 3L).take(expected), states.map { it.revision })
        assertEquals(listOf("PREPARED/PENDING_RESOLUTION", "APPLIED/FOLLOW_UP_PENDING", "APPLIED/CLOSED").take(expected),
            states.map { "${it.execution}/${it.delivery}" })
        assertTrue(stages.zipWithNext().all { (a, b) -> a.sequence < b.sequence && a.endAt < b.endAt })
        assertEquals(end.sequence, stages[1].sequence)
        assertEquals(end.endAt, stages[1].endAt)
        val status = states.last()
        assertTrue(states.all { it.commandId == status.commandId && it.inputHash == status.inputHash &&
            it.parent == null && it.child == null && it.reason == null })
        val fact = end.factUuids.single()
        assertNull(terminal.put(fact, status))
        writes.put(JSONArray().put(i).put(latestOrder).put(status.commandId).put(fact)
            .put(end.originRequests.single()).put(elapsed()).put(status.delivery.name))
        assertTrue(native.countStatusEnds.removeAll(stages.toSet()))
        assertTrue(native.countStatusEnds.isEmpty())
    }

    fun asked(i: Int) { asks.put(i) }

    fun observePose(idle: PressureIdleFrame, image: PixelMap, waiting: Boolean) {
        val at = elapsed()
        val different = idle.differences(image)
        assertEquals("Unexpected pose at $at ms", waiting, different > 0)
        frames.put(JSONArray().put(at).put(different))
    }

    fun verifyResolved(fact: String, status: CountCommandRecords.Status) {
        assertEquals(terminal.getValue(fact), status)
    }

    fun result(): JSONObject {
        assertTrue(native.observationFailures.toString(), native.observationFailures.isEmpty())
        assertTrue(events.tryReceive().isFailure && native.countStatusEnds.isEmpty())
        assertEquals(total + 1, native.ends.size)
        assertEquals(1, native.ends.map { it.nativeIdentity }.distinct().size)
        assertEquals(total, terminal.size)
        assertEquals(total, terminal.values.map { it.commandId }.distinct().size)
        assertTrue(native.ends.zipWithNext().all { (a, b) -> a.sequence < b.sequence && a.endAt < b.endAt })
        val a = native.ends.first()
        return JSONObject().put("total", total).put("unknown", unknown)
            .put("check", JSONArray().put(checkUuid).put(a.factUuids.single()).put(a.originRequests.single()))
            .put("count", countUuid).put("asks", asks).put("writes", writes).put("checkOrder", checkOrder)
            .put("poseSamples", frames)
            .put("checkHeldMs", heldAt).put("checkReleasedMs", releasedAt).put("elapsedMs", elapsed())
    }
}

/** Compare opaque interiors in the actual actor crop. The card behind a transparent
 * pixel may legitimately change, particularly when the list reorders a completed row. */
internal class PressureIdleFrame(private val initial: PixelMap, actor: CompanionActor) {
    private val ink = 0xff4a3029.toInt()
    private val fur = if (actor == CompanionActor.CAT) 0xfff2ad60.toInt() else 0xffcf613d.toInt()
    private val cream = 0xffffe6b9.toInt()
    private val centers = ArrayList<Pair<Int, Int>>()

    private fun same(a: Int, b: Int) = abs((a and 255) - (b and 255)) <= 3 &&
        abs((a shr 8 and 255) - (b shr 8 and 255)) <= 3 && abs((a shr 16 and 255) - (b shr 16 and 255)) <= 3

    init {
        val colors = listOf(ink, fur, cream)
        val found = mutableSetOf<Int>()
        for (y in 1 until initial.height - 1) for (x in 1 until initial.width - 1) {
            val color = colors.firstOrNull { same(initial[x, y].toArgb(), it) } ?: continue
            if (same(initial[x - 1, y].toArgb(), color) && same(initial[x + 1, y].toArgb(), color) &&
                same(initial[x, y - 1].toArgb(), color) && same(initial[x, y + 1].toArgb(), color)) {
                centers.add(x to y)
                found.add(color)
            }
        }
        assertEquals(colors.toSet(), found)
    }

    fun differences(current: PixelMap): Int {
        assertEquals(initial.width, current.width)
        assertEquals(initial.height, current.height)
        return centers.count { (x, y) -> !same(initial[x, y].toArgb(), current[x, y].toArgb()) }
    }
}
