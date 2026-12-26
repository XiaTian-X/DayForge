package com.dayforge

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Rect
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.view.MotionEvent
import android.view.PixelCopy
import android.view.View
import android.view.ViewGroup
import android.view.inspector.WindowInspector
import androidx.annotation.RequiresApi
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.lifecycle.Lifecycle
import com.dayforge.data.repository.nextRequestHash
import com.dayforge.ui.CountJourneyWindows
import java.io.File
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject

/** Read the live unmerged tree on the UI thread. No Compose test rule replaces its frame clock. */
@RequiresApi(31)
@OptIn(ExperimentalComposeUiApi::class)
internal class CompanionLongReadingWindow(
    private val owner: MainActivity,
    private val evidence: ReadingEvidence,
    private val timerUuid: String,
    private val countUuid: String,
    private val timerName: String
) {
    companion object {
        // These are the authored timings in CompanionMotion.kt. A timing mismatch
        // makes the gesture inconclusive as evidence of a mid-motion interruption.
        private const val QUIET_NS = 75_000_000_000L
        private const val LIFT_NS = 440_000_000L
        private const val RETURN_NS = 640_000_000L

        fun requireNormalMotion(context: Context) {
            val scale = Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f)
            check(scale == 1f && ValueAnimator.areAnimatorsEnabled() &&
                (Build.VERSION.SDK_INT < 33 || ValueAnimator.getDurationScale() == 1f)) {
                "Cannot establish the full-motion interval without normal (1x) animator duration"
            }
        }
    }

    private val windows = CountJourneyWindows(evidence.directory, inspectTags = true)
    private val pictures = JSONObject()
    private val questions = JSONArray()
    private val presses = JSONArray()
    private val card = "dashboard-habit-$timerUuid"
    private val counter = "dashboard-habit-$countUuid"
    private val panel = "companion-in-progress"
    private val actor = "companion-character"
    private val main get() = owner.window.decorView

    suspend fun observe() = withContext(Dispatchers.Main.immediate) {
        windows.observeInput(owner.window) { false }
        evidence.result.put("questions", questions).put("frames", pictures).put("touches", presses)
    }

    suspend fun close() = windows.close()

    private fun label(id: Int) = owner.getString(id)
    private val SemanticsNode.tag get() = config.getOrNull(SemanticsProperties.TestTag)
    private val SemanticsNode.clickable get() = config.contains(SemanticsActions.OnClick) &&
        !config.contains(SemanticsProperties.Disabled) && !boundsInWindow.isEmpty
    private fun SemanticsNode.branch(): List<SemanticsNode> = listOf(this) + children.flatMap { it.branch() }
    private fun SemanticsNode.containsLabel(label: String) = branch().any { child ->
        label in child.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty() ||
            child.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == label }
    }
    private fun List<SemanticsNode>.tagged(value: String) = singleOrNull { it.tag == value && !it.boundsInWindow.isEmpty }
    private fun List<SemanticsNode>.button(label: String): SemanticsNode? {
        // The card can open details. A disabled control must never fall back to
        // that clickable ancestor, even during a transition between two states.
        val choices = filter { it.config.contains(SemanticsActions.OnClick) && it.containsLabel(label) }
        val candidates = choices.map { it.id }.toSet()
        return choices.singleOrNull { node -> node.branch().drop(1).none { it.id in candidates } }
            ?.takeIf { it.clickable }
    }

    private fun tree(root: View): List<SemanticsNode> = buildList {
        fun visit(view: View) {
            if (view is ViewRootForTest) addAll(view.semanticsOwner.unmergedRootSemanticsNode.branch())
            if (view is ViewGroup) for (index in 0 until view.childCount) visit(view.getChildAt(index))
        }
        visit(root)
    }

    private fun foreground() = owner.lifecycle.currentState == Lifecycle.State.RESUMED &&
        main.hasWindowFocus() && main.isShown && main.isAttachedToWindow

    private suspend fun <T : Any> await(condition: List<SemanticsNode>.() -> T?): T = withTimeout(12_000L) {
        suspend fun sample() = withContext(Dispatchers.Main.immediate) {
            if (foreground()) condition(tree(main)) else null
        }
        var found = sample()
        while (found == null) { delay(60); found = sample() }
        found
    }

    private suspend fun tap(event: String, find: List<SemanticsNode>.() -> SemanticsNode?): Long {
        evidence.stage = "touch-$event"
        val control = await {
            val node = find()?.takeIf { it.clickable } ?: return@await null
            windows.snapshotOf(owner.window)?.nodes?.singleOrNull {
                it.id == node.id && it.click && it.enabled && it.fullyVisible
            }
        }
        val input = windows.tap(control)
        val dispatch = windows.dispatches(input)
        check(dispatch.map { it.action } == listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP))
        check(dispatch.all { it.window == control.window && it.handled && control.bounds.contains(Offset(it.rawX, it.rawY)) })
        presses.put(JSONObject().put("event", event).put("down_ns", dispatch.first().enteredAt)
            .put("up_ns", dispatch.last().returnedAt))
        return dispatch.first().enteredAt
    }

    suspend fun timerAction(event: String, icon: Int): Long {
        return tap(event) { tagged(card)?.branch()?.button(label(icon)) }
    }

    suspend fun controls(paused: Boolean) {
        evidence.stage = if (paused) "paused-controls" else "running-controls"
        val expected = label(if (paused) R.string.action_resume else R.string.action_pause)
        await {
            val contents = tagged(card)?.branch() ?: return@await null
            contents.button(expected)?.takeIf { contents.button(label(R.string.action_stop)) != null &&
                tagged(actor) != null && tagged(panel) != null && tagged("companion-ask-$timerUuid") != null }
        }
    }

    /** Match the actual visible countdown against the authoritative monotonic session.
     * One ticking second may be on screen while the next UI snapshot is being applied. */
    suspend fun readout(paused: Boolean, elapsedSeconds: () -> Int) {
        evidence.stage = if (paused) "paused-clock" else "running-clock"
        val format = if (paused) R.string.timer_remaining_paused_format else R.string.timer_remaining_format
        await {
            val row = tagged(card) ?: return@await null
            val left = 1_500 - elapsedSeconds()
            (left..minOf(1_500, left + if (paused) 0 else 1)).firstOrNull {
                row.containsLabel(owner.getString(format, it / 60, it % 60, 25))
            }
        }
    }

    suspend fun count() = tap("count") { tagged(counter)?.branch()?.button(label(R.string.action_check_in)) }

    suspend fun firstCountChange(): Long? = withContext(Dispatchers.Main.immediate) {
        check(foreground())
        val row = tree(main).tagged(counter) ?: return@withContext null
        val changed = row.containsLabel(owner.getString(R.string.timer_countdown_remaining, 2L)) ||
            row.branch().any { it.config.getOrNull(SemanticsProperties.StateDescription) == label(R.string.count_action_saved_add) }
        if (changed) SystemClock.elapsedRealtimeNanos() else null
    }

    suspend fun countSaved() {
        val expected = label(R.string.count_action_saved_add)
        val quantity = owner.getString(R.string.timer_countdown_remaining, 2L)
        await {
            val row = tagged(counter)
            val projected = row?.containsLabel(quantity) == true
            val saved = row?.branch()?.any { it.config.getOrNull(SemanticsProperties.StateDescription) == expected } == true
            evidence.observation = "row=${row != null} remainingTwo=$projected saved=$saved"
            row?.takeIf { projected && saved }
        }
    }

    suspend fun completed() {
        evidence.stage = "completed-card"
        await {
            tagged(card)?.takeIf { node ->
                node.containsLabel(label(R.string.habit_card_status_completed)) &&
                    !node.containsLabel(label(R.string.action_start_timer)) &&
                    !node.containsLabel(label(R.string.action_pause)) &&
                    !node.containsLabel(label(R.string.action_resume)) &&
                    !node.containsLabel(label(R.string.action_stop)) &&
                    tagged(panel) == null && tagged("companion-ask-$timerUuid") == null
            }
        }
    }

    suspend fun ask(stage: String, paused: Boolean = false, listing: Boolean = false,
        twice: Boolean = false, leaveOpen: Boolean = false, motionEndNs: Long? = null) {
        val stem = if (listing) "companion-list" else "companion"
        val answerTag = "$stem-answer-$timerUuid"
        if (listing) tap("open-$stage") { tagged(panel) }
        val names = if (listing) setOf(timerName, label(R.string.companion_current_timer)) else setOf(timerName)
        val state = label(if (paused) R.string.companion_resting else R.string.companion_focusing)
        var previousId = withContext(Dispatchers.Main.immediate) { tree(main).tagged(answerTag)?.id }
        repeat(if (twice) 2 else 1) { index ->
            val request = if (index == 0) stage else "repeat"
            tap("ask-$request") { tagged("$stem-ask-$timerUuid") }
            evidence.stage = "answer-$request"
            val response = await {
                val row = tagged(answerTag) ?: return@await null
                val description = row.config.getOrNull(SemanticsProperties.ContentDescription)?.singleOrNull()
                val title = names.singleOrNull { description == "$it · $state" } ?: return@await null
                val button = tagged("$stem-ask-$timerUuid") ?: return@await null
                row.id.takeIf { row.id != previousId && button.clickable &&
                    button.containsLabel(owner.getString(R.string.companion_ask_named, title)) &&
                    row.config.getOrNull(SemanticsProperties.LiveRegion) == LiveRegionMode.Polite }
            }
            if (motionEndNs != null) {
                check(SystemClock.elapsedRealtimeNanos() < motionEndNs) {
                    "Could not witness the named answer before the unbroken gesture's earliest finish"
                }
            }
            // A second reading is an explicit new announcement, not a tick-driven replacement.
            delay(1_200L)
            suspend fun sameAnswer() = withContext(Dispatchers.Main.immediate) {
                foreground() && tree(main).tagged(answerTag)?.id == response
            }
            check(sameAnswer())
            if (motionEndNs != null) {
                // The CALM acknowledgement has settled. Verify the timer pose while
                // the same answer is still open, before any further gesture.
                verifyFrame("replied", running = true)
                check(sameAnswer())
            }
            previousId = response
            if (!listing) controls(paused)
            questions.put(request)
        }
        if (leaveOpen) {
            check(!listing)
            return
        }
        tap("close-$stage") { tagged("$stem-close-$timerUuid") }
        await { true.takeIf { tagged(answerTag) == null } }
        if (listing) {
            tap("hide-$stage") { tagged(panel) }
            await { true.takeIf { tagged("$stem-ask-$timerUuid") == null } }
        }
    }

    suspend fun pausedReply() {
        val reply = "$timerName · ${label(R.string.companion_resting)}"
        await {
            tagged("companion-answer-$timerUuid")?.takeIf {
                it.config.getOrNull(SemanticsProperties.ContentDescription)?.singleOrNull() == reply
            }
        }
    }

    /** The filter's popup owns a second window. Use its own explicit semantics action, never
     * a positional pointer aimed through it at the underlying application window. */
    suspend fun filter(hide: Boolean) {
        tap(if (hide) "filter" else "unfilter") { button(label(R.string.dashboard_filter_content_desc)) }
        val choice = label(if (hide) R.string.filter_mode_terminated else R.string.filter_mode_all)
        withTimeout(12_000L) {
            while (true) {
                val selected = withContext(Dispatchers.Main.immediate) {
                    val popup = WindowInspector.getGlobalWindowViews().singleOrNull { view ->
                        view !== main && view.context.applicationInfo.uid == android.os.Process.myUid() &&
                            view.isAttachedToWindow && view.isShown && view.hasWindowFocus()
                    } ?: return@withContext false
                    val option = tree(popup).button(choice) ?: return@withContext false
                    check(option.config.getOrNull(SemanticsActions.OnClick)?.action?.invoke() == true)
                    true
                }
                if (selected) break
                delay(80)
            }
        }
        if (hide) await {
            true.takeIf { tagged(card) == null && tagged(panel) != null &&
                any { node -> node.config.getOrNull(SemanticsProperties.Text).orEmpty()
                    .any { it.text == label(R.string.dashboard_empty_terminated) } } }
        } else controls(false)
    }

    suspend fun tab(goals: Boolean) {
        val name = label(if (goals) R.string.tab_nested else R.string.dashboard_tab_habits)
        fun List<SemanticsNode>.tabNode() = singleOrNull {
            it.config.getOrNull(SemanticsProperties.Role) == Role.Tab && it.containsLabel(name)
        }
        tap(if (goals) "goals" else "home") { tabNode() }
        await { tabNode()?.takeIf { it.config.getOrNull(SemanticsProperties.Selected) == true && tagged(panel) != null &&
            (!goals || tagged(card) == null && tagged("companion-ask-$timerUuid") == null) } }
    }

    private fun List<SemanticsNode>.avatarBounds(): Rect? {
        val bounds = tagged(actor)?.boundsInWindow ?: return null
        val region = Rect(bounds.left.roundToInt(), bounds.top.roundToInt(),
            bounds.right.roundToInt(), bounds.bottom.roundToInt())
        return region.takeIf { it.width() > 0 && abs(it.width() - it.height()) <= 1 &&
            it.left >= 0 && it.top >= 0 && it.right <= main.width && it.bottom <= main.height }
    }

    /** PixelCopy is bounded to the active testbed window and to the actual displayed avatar. */
    private suspend fun capture(): Bitmap {
        val bounds = await { avatarBounds() }
        val image = Bitmap.createBitmap(bounds.width(), bounds.height(), Bitmap.Config.ARGB_8888)
        val copied = CompletableDeferred<Int>()
        PixelCopy.request(owner.window, bounds, image, { copied.complete(it) }, Handler(Looper.getMainLooper()))
        check(withTimeout(1_500L) { copied.await() } == PixelCopy.SUCCESS)
        check(withContext(Dispatchers.Main.immediate) { foreground() && tree(main).avatarBounds() == bounds })
        return image
    }

    /** Compare two stable visual invariants of the calm cat. The hourglass on the right
     * stays visible throughout a running blink. Only the ear outlines are used to detect
     * the motion, so a timer digit or a page color change cannot trigger the touch. */
    private class Features(image: Bitmap) {
        private val w = image.width
        private val h = image.height
        private val ears = BooleanArray(w * h)
        val focused: Boolean

        init {
            var gold = 0
            var fur = 0
            val pixels = IntArray(w * h)
            image.getPixels(pixels, 0, w, 0, 0, w, h)
            for (i in pixels.indices) {
                val x = (i % w) * 100 / w
                val y = (i / w) * 100 / h
                when (pixels[i]) {
                    0xfff2ad60.toInt() -> fur++
                    0xffffc44e.toInt() -> if (x in 66..87 && y in 51..83) gold++
                    0xff4a3029.toInt() -> if (y in 3..25 && (x in 7..32 || x in 55..85)) ears[i] = true
                }
            }
            check(fur > pixels.size / 50) { "Missing original cat frame" }
            focused = gold > pixels.size / 500
            check(!focused || ears.count { it } > 0)
        }

        fun changes(other: Features): Int {
            check(w == other.w && h == other.h)
            return ears.indices.count { ears[it] != other.ears[it] }
        }

        fun moved(other: Features) = changes(other) > w * h / 800
    }

    private fun retain(name: String, image: Bitmap) {
        val file = File(evidence.directory, "$name.png")
        check(file.createNewFile())
        file.outputStream().use { check(image.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        pictures.put(name, nextRequestHash(file.readBytes()))
    }

    private var focus: Features? = null
    private var idle: Features? = null

    suspend fun frame(name: String, running: Boolean) {
        // Settle the current short acknowledgement without fast-forwarding the app clock.
        delay(1_400L)
        verifyFrame(name, running)
    }

    private suspend fun verifyFrame(name: String, running: Boolean) {
        evidence.stage = "frame-$name"
        val image = capture()
        try {
            val actual = Features(image)
            check(actual.focused == running) { "Unexpected timer prop at $name" }
            when (name) {
                "idle" -> idle = actual
                "focus" -> focus = actual
                "stopped" -> check(!actual.moved(requireNotNull(idle))) { "Did not return to idle" }
                "paused" -> check(actual.moved(requireNotNull(idle))) { "Pause did not show the resting pose" }
                else -> check(!actual.moved(requireNotNull(focus))) { "Did not return to the focused pose at $name" }
            }
            retain(name, image)
        } finally {
            image.recycle()
        }
    }

    suspend fun interruptMotion() {
        val original = requireNotNull(focus)
        // The answer precludes any quiet animation. Closing it cannot start the
        // next interval before DOWN, even if UP and recomposition are delayed.
        val close = presses.getJSONObject(presses.length() - 1)
        check(close.getString("event") == "close-start")
        val earliestStart = close.getLong("down_ns") + QUIET_NS
        val earliestEnd = earliestStart + LIFT_NS + RETURN_NS
        val quietSince = SystemClock.elapsedRealtime()
        delay(70_000L)
        requireNormalMotion(owner)
        var lastStill = SystemClock.elapsedRealtimeNanos()
        val still = capture()
        try {
            val observed = Features(still)
            check(observed.focused && !observed.moved(original))
        } finally {
            still.recycle()
        }
        withTimeout(15_000L) {
            // Sample densely only around the first possible motion, over the
            // actual avatar rectangle. No whole-screen captures or forced redraws.
            delay(((earliestStart - SystemClock.elapsedRealtimeNanos()) / 1_000_000L - 500L).coerceAtLeast(0L))
            while (true) {
                val requested = SystemClock.elapsedRealtimeNanos()
                val image = capture()
                try {
                    val observed = Features(image)
                    check(observed.focused)
                    if (original.moved(observed)) {
                        val detected = SystemClock.elapsedRealtimeNanos()
                        // Inject first. File compression must not consume the gesture.
                        val index = presses.length()
                        ask("motion", motionEndNs = earliestEnd)
                        val input = presses.getJSONObject(index)
                        check(input.getString("event") == "ask-motion")
                        val down = input.getLong("down_ns")
                        val elapsed = down - detected
                        val fromStill = down - lastStill
                        check(detected >= earliestStart && down < earliestEnd &&
                            elapsed >= 0L && elapsed < fromStill && fromStill <= LIFT_NS) {
                            "Missing a bounded still-to-motion transition before the touch"
                        }
                        requireNormalMotion(owner)
                        evidence.result.put("motion_at_ms", detected / 1_000_000L - quietSince)
                            .put("motion_pixels", original.changes(observed)).put("motion_to_touch_ns", elapsed)
                            .put("motion_still_to_touch_ns", fromStill)
                        retain("motion", image)
                        break
                    }
                    // Measure from before requesting the last static frame, not
                    // from its completion callback or detection of a moving frame.
                    lastStill = requested
                } finally {
                    image.recycle()
                }
                delay(16L)
            }
        }
    }
}
