package com.dayforge.ui.companion

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.PixelCopy
import android.view.ViewTreeObserver
import androidx.activity.ComponentActivity
import androidx.annotation.RequiresApi
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.json.JSONArray
import org.json.JSONObject

/**
 * A frozen testbed window, not a screenshot of the device. A strip outside the
 * Host is painted in the same traversal as the observed surfaces. Refuse a stale
 * buffer, a missing layer or a different decision during the copy.
 */
@RequiresApi(29)
internal class CompanionStageCapture(
    private val activity: ComponentActivity,
    private val clock: () -> Long,
    private val main: (() -> Unit) -> Unit
) {
    private val decor = activity.window.decorView
    private val stamp = mutableIntStateOf(0)
    private val traces = JSONArray()
    private val samples = JSONArray()
    private val output = directory()
    private var shot: Shot? = null
    private var stripHeight = 0
    private var ending: Any? = null
    private var still: IntArray? = null
    var namedAt: Long? = null
        private set
    private var changedEnding = false

    @Suppress("DEPRECATION")
    private fun directory(): File {
        check(activity.packageName == "com.dayforge.testbed")
        val supplied = InstrumentationRegistry.getArguments().getString("additionalTestOutputDir")
        val base = if (supplied == null) activity.filesDir else File(supplied).canonicalFile.also { target ->
            require(activity.externalMediaDirs.filterNotNull().any {
                target == File(it, "additional_test_output").canonicalFile
            })
        }
        return File(base, "companion-stage/${UUID.randomUUID()}").also { check(it.mkdirs()) }
    }

    private class Shot(val marker: Int, val tick: Long, val required: Set<String>) {
        var traversal = 0
        val seen = mutableMapOf<String, Int>()
        var decision: CompanionStageFrame? = null
        var changed = false
        var committed = 0L
        var commitNumber = 0
        val ready = CountDownLatch(1)
        val cards = mutableMapOf<String, Pair<CompanionAttempt, CompanionPhase>>()
    }

    // The marker is read in each draw callback to force a fresh draw even of
    // cached layers. No call changes the clock, the model, the pose or the strings.
    private fun drawn(part: String): Shot? {
        val marker = stamp.intValue
        val current = shot ?: return null
        if (marker != current.marker) return null
        current.seen[part] = current.traversal
        if (clock() != current.tick) current.changed = true
        return current
    }

    @Composable
    fun Strip() {
        Canvas(Modifier.fillMaxWidth().height(4.dp)) {
            val bits = stamp.intValue
            val width = size.width / 32
            stripHeight = size.height.toInt()
            for (i in 0 until 32) {
                val one = bits ushr i and 1 == 1
                drawRect(if (one) androidx.compose.ui.graphics.Color.White else androidx.compose.ui.graphics.Color.Black,
                    Offset(width * i, 0f), Size(width + 1f, size.height))
            }
            drawn("strip")
        }
    }

    fun timer() { drawn("timer") }

    fun card(key: String, input: CompanionAttempt?) {
        val current = drawn(key) ?: return
        if (input == null) current.changed = true else {
            val snapshot = input to input.phase
            if (current.cards.put(key, snapshot)?.let { it != snapshot } == true) current.changed = true
        }
    }

    private fun source(frame: CompanionStageFrame) = JSONObject()
        .put("owner", frame.owner?.order ?: JSONObject.NULL).put("phase", frame.phase?.name ?: JSONObject.NULL)
        .put("pose", frame.pose).put("operation", frame.operationPose ?: JSONObject.NULL)
        .put("busy", frame.busy).put("timer", frame.timerPose ?: JSONObject.NULL)
        .put("session", frame.timerSession ?: JSONObject.NULL).put("speech", frame.speech.name)
        .put("bubble", JSONArray(frame.bubbleOwners.map { it.order }))
        .put("group", JSONArray(frame.group.map { it.order }))

    val probe = CompanionFrameProbe { part, frame ->
        if (frame.pose == "relief") {
            if (part == "bubble") {
                val actual = requireNotNull(frame.reading?.drawnAt)
                if (namedAt == null) namedAt = actual
                check(namedAt == actual)
            }
            if (ending == null) ending = frame.event else if (ending !== frame.event) changedEnding = true
        }
        traces.put(source(frame).put("part", part).put("clock_ms", clock())
            .put("observed_ns", SystemClock.elapsedRealtimeNanos()))
        drawn(part)?.let {
            if (it.decision == null) it.decision = frame else if (it.decision !== frame) it.changed = true
        }
    }

    fun transition(from: Long, first: CompanionAttempt, second: CompanionAttempt) {
        // At the very first recorded draw back on A, no layer may still speak for B.
        val path = (0 until traces.length()).map { traces.getJSONObject(it) }.filter { it.getLong("clock_ms") >= from }
        val actor = path.filter { it.getString("part") == "actor" }
        check(actor.first().getLong("owner") == second.order)
        val handoff = actor.first { it.optLong("owner") == first.order }.getLong("clock_ms")
        check(path.filter { it.getLong("clock_ms") >= handoff }.all {
            it.optLong("owner") == first.order && it.getJSONArray("bubble").let { names ->
                (0 until names.length()).all { i -> names.getLong(i) == first.order }
            }
        })
    }

    private fun focused() = decor.isShown && decor.isAttachedToWindow && decor.hasWindowFocus() &&
        decor.isHardwareAccelerated && !activity.isFinishing && !activity.isDestroyed

    private fun ink(image: Bitmap, area: Rect): Int {
        require(Rect(0, 0, image.width, image.height).contains(area))
        var light = 0
        var dark = 255
        for (y in area.top until area.bottom step 2) for (x in area.left until area.right step 2) {
            val color = image.getPixel(x, y)
            val intensity = (Color.red(color) + Color.green(color) + Color.blue(color)) / 3
            dark = minOf(dark, intensity)
            light = maxOf(light, intensity)
        }
        return light - dark
    }

    fun copy(name: String, bounds: Rect, areas: Map<String, Rect>, a: CompanionAttempt, b: CompanionAttempt,
        verify: (CompanionStageFrame) -> Unit) {
        val current = Shot(UUID.randomUUID().hashCode(), clock(), areas.keys + "strip")
        val tree = decor.viewTreeObserver
        val listener = ViewTreeObserver.OnPreDrawListener {
            val n = ++current.traversal
            tree.registerFrameCommitCallback {
                if (current.committed == 0L && current.seen.keys == current.required &&
                    current.seen.values.all { it == n }) {
                    current.commitNumber = n
                    current.committed = SystemClock.elapsedRealtimeNanos()
                    current.ready.countDown()
                }
            }
            true
        }
        val focus = ViewTreeObserver.OnWindowFocusChangeListener { if (!it) current.changed = true }
        val image = Bitmap.createBitmap(bounds.width(), bounds.height(), Bitmap.Config.ARGB_8888)
        val copied = CountDownLatch(1)
        var result = -1
        val window = System.identityHashCode(decor)
        try {
            main {
                check(focused() && tree.isAlive && current.marker != stamp.intValue)
                tree.addOnWindowFocusChangeListener(focus)
                tree.addOnPreDrawListener(listener)
                shot = current
                stamp.intValue = current.marker
                Snapshot.sendApplyNotifications()
                decor.postInvalidateOnAnimation()
            }
            check(current.ready.await(5, TimeUnit.SECONDS)) {
                "$name missing a committed draw, expected ${current.required}, saw ${current.seen}"
            }
            val started = SystemClock.elapsedRealtimeNanos()
            main {
                PixelCopy.request(activity.window, Rect(bounds), image, {
                    result = it
                    copied.countDown()
                }, Handler(Looper.getMainLooper()))
            }
            check(copied.await(5, TimeUnit.SECONDS) && result == PixelCopy.SUCCESS) { "$name copy $result" }
            val ended = SystemClock.elapsedRealtimeNanos()
            main {
                check(focused() && activity.window.decorView === decor && !current.changed)
                check(current.cards["a"] == (a to a.phase) && current.cards["b"] == (b to b.phase))
                verify(requireNotNull(current.decision))
            }
            val expected = current.marker
            for (i in 0 until 32) {
                val pixel = image.getPixel(((i + .5f) * image.width / 32).toInt(), stripHeight / 2)
                check((Color.red(pixel) > 127) == (expected ushr i and 1 == 1)) { "$name stale buffer" }
            }
            val regions = JSONObject()
            for ((part, rect) in areas) {
                val contrast = ink(image, rect)
                check(contrast > 30) { "$name blank $part" }
                regions.put(part, JSONObject().put("px", JSONArray(listOf(rect.left, rect.top, rect.right, rect.bottom)))
                    .put("range", contrast))
            }
            if (name == "settled" || name == "last-readable") {
                val actor = areas.getValue("actor")
                val pixels = IntArray(actor.width() * actor.height())
                image.getPixels(pixels, 0, actor.width(), actor.left, actor.top, actor.width(), actor.height())
                if (name == "settled") still = pixels
                else check(pixels.contentEquals(requireNotNull(still))) { "The final still started moving again" }
            }
            val file = File(output, "$name.png")
            file.outputStream().use { check(image.compress(Bitmap.CompressFormat.PNG, 100, it)) }
            val hash = MessageDigest.getInstance("SHA-256").digest(file.readBytes()).joinToString("") { "%02x".format(it) }
            samples.put(source(requireNotNull(current.decision)).put("stage", name).put("sha256", hash)
                .put("window", window).put("strip_height", stripHeight).put("marker", expected).put("traversal", current.commitNumber)
                .put("clock_ms", current.tick).put("committed_ns", current.committed)
                .put("request_ns", started).put("copied_ns", ended).put("regions", regions)
                .put("cards", JSONArray(listOf(a, b).map {
                    JSONObject().put("order", it.order).put("phase", it.phase.name).put("activity", it.activity.name)
                })))
        } finally {
            main {
                if (tree.isAlive) {
                    tree.removeOnPreDrawListener(listener)
                    tree.removeOnWindowFocusChangeListener(focus)
                }
                shot = null
            }
            if (copied.count == 0L) image.recycle()
        }
    }

    fun save(page: String, actor: String, temperament: String) {
        check(ending != null && !changedEnding) { "The group started a second ending" }
        val proof = JSONObject().put("page", page).put("actor", actor).put("temperament", temperament)
            .put("named_at_ms", requireNotNull(namedAt))
            .put("samples", samples).put("draws", traces)
        File(output, "frames.json").writeText(proof.toString(2))
    }
}
