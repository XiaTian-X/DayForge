package com.dayforge.ui.companion

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.ui.platform.testTag
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.vector.PathParser
import com.dayforge.data.companion.CompanionActor
import com.dayforge.data.companion.CompanionTemperament

/** One drawing surface for the live stage and the fictional fitting room.
 * The host owns the clock and receipts. Only the two explicit add poses can leave a mark. */
@Composable
internal fun CompanionPerformer(
    actor: CompanionActor,
    temperament: CompanionTemperament,
    pose: String,
    modifier: Modifier,
    busy: Boolean,
    timerPose: String?,
    operationPose: String?,
    motion: Float,
    progress: Float,
    leaf: Boolean = false,
    stage: GrowthStage? = null
) {
    // Constant outlines only. Nothing from cards, downloaded packs or users enters the path parser.
    val paths = remember { mutableMapOf<String, Path>() }
    Box(modifier) {
        val surface = if (stage == null) Modifier.matchParentSize() else
            Modifier.matchParentSize().testTag("companion-growth-${stage.name}")
        Canvas(surface) {
            val unit = size.minDimension / 110f
            withTransform({
                translate(center.x - 52f * unit, center.y - 52f * unit)
                scale(unit, unit, Offset.Zero)
            }) {
                val frame = CastFrame(this, paths, actor, temperament, pose, busy, timerPose, operationPose,
                    motion.coerceIn(0f, 1f), progress.coerceIn(0f, 1f))
                frame.draw()
                if (leaf) frame.wornBookmark()
                if (stage != null) frame.markNode(stage)
            }
        }
    }
}

/** Coordinates use a shared 104-unit stage. Each joint turns around its own attachment. */
internal class CastFrame(
    private val canvas: DrawScope,
    private val paths: MutableMap<String, Path>,
    actor: CompanionActor,
    temperament: CompanionTemperament,
    val pose: String,
    busy: Boolean,
    val timerPose: String?,
    operationPose: String?,
    val motion: Float,
    val progress: Float
) {
    val cat = actor == CompanionActor.CAT
    val calm = temperament == CompanionTemperament.CALM
    val hurried = temperament == CompanionTemperament.HURRIED
    val playful = temperament == CompanionTemperament.PLAYFUL
    val gentle = temperament == CompanionTemperament.GENTLE
    val terse = temperament == CompanionTemperament.TACITURN
    val shy = temperament == CompanionTemperament.SHY

    val asking = pose == "listening"
    val settling = pose == "relief"
    val concern = pose == "concerned"
    val reading = pose == "waiting"
    val context = if (asking || reading) operationPose else pose
    val undo = context == "removing" || pose == "undone"
    val writing = pose == "writing"
    val added = pose == "celebrate"
    val counted = pose == "count_mark"
    val counting = context == "counting" || counted
    val paused = context == "timer_pause"
    val focused = context == "timer_focus"
    val working = context == "writing" || counting || added
    val juggling = busy && working
    val flustered = juggling && hurried
    val pleased = settling || (!juggling && (added || counted || pose == "timer_saved" || pose == "metric_saved"))

    // The same held endpoint must read without movement. Only the route into it changes.
    fun beat(start: Float, end: Float): Float {
        val t = ((progress - start) / (end - start)).coerceIn(0f, 1f)
        return t * t * (3f - 2f * t)
    }
    val turn = when {
        hurried -> beat(0f, .38f)
        shy -> beat(.34f, .97f)
        terse -> beat(.08f, .55f)
        playful -> beat(.02f, .72f)
        gentle -> beat(.06f, 1f)
        else -> beat(0f, .85f)
    }
    val lift = 4f * turn * (1f - turn)

    val ink = Color(0xff4a3029)
    val fur = if (cat) Color(0xfff2ad60) else Color(0xffcf613d)
    val shade = if (cat) Color(0xffc87b42) else Color(0xffa04630)
    val cream = Color(0xffffe6b9)
    val pawColor = if (cat) cream else Color(0xff754232)
    val armColor = if (cat) fur else Color(0xff925039)
    val coral = Color(0xffee8976)
    val teal = Color(0xff36887a)
    val pine = Color(0xff215c55)
    val mint = Color(0xffb0dfb4)
    val gold = Color(0xffffc44e)
    val light = Color(0xfffff5d9)

    private fun outline(data: String) = paths.getOrPut(data) { PathParser().parsePathString(data).toPath() }
    private fun stroke(width: Float) = Stroke(width, cap = StrokeCap.Round, join = StrokeJoin.Round)

    fun region(data: String, color: Color, edge: Float = 2.2f) {
        val path = outline(data)
        canvas.drawPath(path, color)
        if (edge > 0f) canvas.drawPath(path, ink, style = stroke(edge))
    }

    fun line(data: String, color: Color = ink, width: Float = 2f) {
        canvas.drawPath(outline(data), color, style = stroke(width))
    }

    fun oval(x: Float, y: Float, rx: Float, ry: Float, color: Color, edge: Float = 0f) {
        val top = Offset(x - rx, y - ry)
        val size = Size(rx * 2f, ry * 2f)
        canvas.drawOval(color, top, size)
        if (edge > 0f) canvas.drawOval(ink, top, size, style = stroke(edge))
    }

    fun bar(x: Float, y: Float, endX: Float, endY: Float, color: Color, width: Float) {
        canvas.drawLine(color, Offset(x, y), Offset(endX, endY), width, StrokeCap.Round)
    }

    fun joint(x: Float = 0f, y: Float = 0f, angle: Float = 0f,
        px: Float = 52f, py: Float = 52f, zoom: Float = 1f, draw: () -> Unit) {
        canvas.withTransform({
            translate(x, y)
            val pivot = Offset(px, py)
            if (angle != 0f) rotate(angle, pivot)
            if (zoom != 1f) scale(zoom, zoom, pivot)
        }) { draw() }
    }

    fun draw() {
        oval(51f, 94f, 40f, 4.3f, Color(0x29322125))
        if (paused) {
            resting()
        } else {
            val desk = when {
                cat && focused -> -7f
                !cat && focused -> -3f
                timerPose != null -> -5f
                else -> 0f
            }
            joint(x = desk) {
                seated()
                head()
                handsAndProps()
            }
            if (cat && focused) hourglass(81f, 70f, 1f)
        }
        // While recording, a running timer remains in the scene. Its sand never advances here.
        if (cat && !paused && !focused && timerPose == "timer_focus") hourglass(92f, 79f, .58f)
        if (cat && !paused && !focused && timerPose == "timer_pause") {
            oval(90f, 89f, 10f, 5f, teal, 1.8f)
            line("M85 90 Q90 93 95 90", mint, 1.35f)
        }
    }
}
