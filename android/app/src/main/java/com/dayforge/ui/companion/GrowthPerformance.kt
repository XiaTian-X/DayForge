package com.dayforge.ui.companion

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.unit.Dp
import com.dayforge.data.companion.CompanionActor
import com.dayforge.data.companion.CompanionTemperament

internal enum class GrowthStage { OPEN, FIRST, HALF, REACHED, TODAY_EMPTY, TODAY_PART, TODAY_ALL, CORRECTED }

/** The caller keys the scene by the user's question. Only that first request can move.
 * A refreshed projection or a change of accessibility settings settles the page in place. */
@Composable
internal fun GrowthActor(
    actor: CompanionActor, temperament: CompanionTemperament, stage: GrowthStage, size: Dp,
    modifier: Modifier = Modifier, motion: Boolean = false, leaf: Boolean = false
) {
    val scale = rememberCoroutineScope().coroutineContext[MotionDurationScale]
    val initial = remember { Triple(actor, temperament, stage) }
    val animate = motion && stage != GrowthStage.CORRECTED && (scale?.scaleFactor ?: 1f) > 0f &&
        initial.first == actor && initial.second == temperament && initial.third == stage
    val beat = remember { if (animate) Animatable(0f) else null }
    if (beat != null) {
        LaunchedEffect(animate) {
            if (!animate) beat.snapTo(1f)
            else if (beat.value < 1f) beat.animateTo(1f, tween(temperament.beatMillis, easing = LinearEasing))
        }
    }
    GrowthIllustration(actor, temperament, stage, modifier.size(size), leaf,
        if (animate && beat != null) beat.value else 1f)
}

@Composable
internal fun GrowthIllustration(
    actor: CompanionActor, temperament: CompanionTemperament, stage: GrowthStage, modifier: Modifier,
    leaf: Boolean, progress: Float
) {
    val paths = remember { mutableMapOf<String, Path>() }
    Canvas(modifier) {
        val unit = size.minDimension / 110f
        withTransform({
            translate(center.x - 52f * unit, center.y - 52f * unit)
            scale(unit, unit, Offset.Zero)
        }) {
            val neutral = stage == GrowthStage.CORRECTED
            val frame = CastFrame(this, paths, actor, temperament, if (neutral) "concerned" else "listening",
                false, null, null, 0f, if (neutral) 1f else progress.coerceIn(0f, 1f))
            frame.showPage(stage, leaf)
        }
    }
}

private fun CastFrame.showPage(stage: GrowthStage, leaf: Boolean) {
    oval(51f, 94f, 40f, 4.3f, Color(0x29322125))
    seated()
    head()
    if (concern) {
        cover()
        paw(true, 29f, 78f)
        paw(false, 75f, 78f)
        if (leaf) keepsake()
        return
    }

    // The paws move with the paper. The hurried clerk catches a slipping corner,
    // the shy one lowers the book only after looking up from behind it.
    val angle = when {
        hurried -> (if (cat) 1f else -1f) * (14f - 11f * turn - 4f * lift)
        playful -> (if (cat) -1f else 1f) * (4f + 4f * lift)
        gentle -> -4f * turn
        shy -> -5f * (1f - turn)
        calm -> 5f * (1f - turn)
        else -> 0f
    }
    val y = when {
        shy -> (if (cat) -20f else -15f) * (1f - turn) - 4f
        gentle -> -4f * turn - 1.5f * lift
        hurried -> 2f - 3f * turn
        terse -> -2f * lift
        else -> -lift
    }
    joint(y = y, angle = angle, px = 52f, py = 79f) {
        val today = stage == GrowthStage.TODAY_EMPTY || stage == GrowthStage.TODAY_PART ||
            stage == GrowthStage.TODAY_ALL
        if (cat) folio() else notebook()
        if (today) workCards(stage)
        // A gold tab belongs to this round only. Keep it clear of the optional green leaf.
        val anchor = when (stage) {
            GrowthStage.FIRST -> 41f
            GrowthStage.HALF -> 52f
            GrowthStage.REACHED -> if (cat) 65f else 64f
            GrowthStage.TODAY_PART -> 65f
            else -> null
        }
        val top = if (today) 69f else if (cat) 68f else 64f
        if (anchor != null) {
            joint(anchor, top, angle = if (playful) -12f * lift else 0f, px = 0f, py = 0f) {
                if (today) {
                    region("M-6 -4 H5 V8 L-6 2 Z", coral, 1.6f)
                } else {
                    region("M-5 -7 H5 V12 L0 8 L-5 12 Z", gold, 1.9f)
                    bar(-2f, -3f, 2f, -3f, light, 1.6f)
                }
            }
        }
        holdPage(anchor, top)
        if (leaf) keepsake()
    }
}

/** The tabby presents a spread with a visible cloth cover. */
private fun CastFrame.folio() {
    region("M16 69 Q37 64 52 71 Q66 64 88 69 V97 Q70 94 52 99 Q35 94 16 97 Z", pine)
    region("M19 66 Q35 62 52 70 Q69 62 85 66 V90 Q69 87 52 94 Q36 87 19 90 Z", light, 1.8f)
    region("M46 69 L52 71 L58 69 V90 L52 93 L46 90 Z", cream, 0f)
    line("M52 70 V93", ink, 1.7f)
}

/** The red panda turns a narrow, ring-bound notebook towards the reader. */
private fun CastFrame.notebook() {
    region("M28 63 Q28 60 32 60 H72 Q77 60 77 65 V92 Q77 97 72 97 H32 Q28 97 28 93 Z", teal)
    region("M32 63 H73 V89 Q73 93 69 93 H32 Z", light, 1.6f)
    for (y in 67..88 step 7) {
        bar(26f, y.toFloat(), 36f, y.toFloat(), ink, 4.4f)
        bar(26f, y.toFloat(), 36f, y.toFloat(), cream, 1.6f)
    }
}

/** Today's flat sheet, corner clip and tidy stack never borrow a success mark. */
private fun CastFrame.workCards(stage: GrowthStage) {
    val aligned = stage == GrowthStage.TODAY_ALL
    if (aligned) {
        region("M33 74 H71 V93 H33 Z", teal, 1.6f)
        region("M33 71 H71 V90 H33 Z", mint, 1.6f)
    }
    joint(angle = if (aligned) 0f else -7f, px = 52f, py = 78f) {
        region("M33 68 H71 V87 H33 Z", cream, 1.8f)
        line("M40 75 H58 M40 81 H49", pine, 2.1f)
    }
}

private fun CastFrame.holdPage(anchor: Float?, top: Float) {
    val left = if (cat) 19f else 29f
    val right = if (cat) 85f else 75f
    val target = anchor ?: 63f
    val grip = when {
        shy -> 69f
        gentle -> 89f
        hurried -> 76f - 6f * lift
        else -> 80f
    }
    if (cat) {
        // A capped pencil points across the paper. It never draws a check or a count.
        val capX = if (terse) 40f + 9f * turn else 36f
        val capY = if (gentle) 89f else grip + 4f
        val tilt = when {
            playful -> 23f + 12f * lift
            hurried -> 14f - 10f * lift
            terse -> 6f - 11f * turn
            gentle -> 0f
            else -> 7f * (1f - turn)
        }
        joint(angle = tilt, px = capX, py = capY) {
            bar(capX - 31f, capY, capX, capY, ink, 8f)
            bar(capX - 31f, capY, capX, capY, gold, 4.5f)
            bar(capX - 5f, capY, capX, capY, pine, 5f)
            paw(true, capX - 15f, capY)
        }
    } else {
        paw(true, left + if (gentle) 9f else 0f, grip)
    }
    when {
        playful -> paw(false, right - (right - target) * lift, top - 9f * lift)
        terse && !cat -> paw(false, right - 13f * turn, 83f - 2f * lift)
        gentle -> paw(false, right - 8f, 90f - 3f * lift)
        hurried -> paw(false, right + 5f * (1f - turn), 84f - 12f * turn)
        calm -> paw(false, right - 4f * (1f - turn), 84f - 4f * turn)
        else -> paw(false, right, grip)
    }
}

/** The leaf is pinned to the cat's cover or tied to the side of the panda's notebook. */
private fun CastFrame.keepsake() {
    if (!cat) {
        line("M76 82 Q88 78 89 87", ink, 4.6f)
        line("M76 82 Q88 78 89 87", gold, 2f)
    }
    joint(if (cat) 56f else 85f, if (cat) 91f else 89f, if (cat) -8f else 85f, 0f, 0f) {
        region("M-9 4 Q-11 -8 10 -7 Q8 9 -9 4 Z", mint, 2.1f)
        line("M-11 6 L4 -3", pine, 2f)
    }
}
