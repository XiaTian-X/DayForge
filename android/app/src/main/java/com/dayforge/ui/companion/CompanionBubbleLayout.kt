package com.dayforge.ui.companion

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import kotlin.math.ceil
import kotlin.math.floor

internal val bubbleHorizontal = 8.dp
internal val bubbleVertical = 4.dp
internal const val BubbleLines = 2

/** All layout decisions are local physical pixels. A clipped edge cannot yield a usable pixel. */
internal data class BubblePlan(val offset: IntOffset, val size: IntSize, val withAside: Boolean)

internal fun TextLayoutResult.completeBubbleText(): Boolean =
    !hasVisualOverflow && lineCount in 1..BubbleLines &&
        (0 until lineCount).all { !isLineEllipsized(it) && getLineLeft(it) >= -.5f && getLineRight(it) <= size.width + .5f } &&
        getLineEnd(lineCount - 1) == layoutInput.text.length

private fun Rect.localBlock(view: Rect) = IntRect(
    floor(left - view.left).toInt(), floor(top - view.top).toInt(),
    ceil(right - view.left).toInt(), ceil(bottom - view.top).toInt())

/** For each possible top edge, find the free horizontal runs between actual obstacles.
 * This also finds a narrow space requiring movement on both axes. */
private class BubbleSpace(view: Rect, actor: Rect?, occupied: List<Rect>) {
    val width = floor(view.width).toInt()
    private val height = floor(view.height).toInt()
    private val anchor = actor?.localBlock(view) ?: IntRect(width / 2, 0, width / 2, 0)
    private val blocks = (occupied + listOfNotNull(actor)).filter { it.overlaps(view) }
        .map { it.localBlock(view) }.sortedBy { it.left }
    private val runs = mutableMapOf<Int, List<IntRect>>()

    private fun available(h: Int): List<IntRect> = runs.getOrPut(h) {
        if (h > height) return@getOrPut emptyList()
        val rows = sortedSetOf(0, height - h, anchor.top, anchor.bottom, anchor.top - h,
            anchor.bottom - h, anchor.center.y - h / 2)
        for (b in blocks) {
            rows += b.bottom
            rows += b.top - h
        }
        buildList {
            for (top in rows) {
                if (top !in 0..height - h) continue
                var x = 0
                for (b in blocks) {
                    if (b.top >= top + h || b.bottom <= top) continue
                    if (b.left > x) add(IntRect(x, top, b.left, top + h))
                    x = maxOf(x, b.right)
                    if (x >= width) break
                }
                if (x < width) add(IntRect(x, top, width, top + h))
            }
        }
    }

    fun widest(h: Int) = available(h).maxOfOrNull { it.width } ?: 0

    fun place(size: IntSize, withAside: Boolean): BubblePlan? {
        val w = size.width
        val h = size.height
        val cx = anchor.center.x - w / 2
        val cy = anchor.center.y - h / 2
        val preferred = listOf(IntOffset(anchor.left - w, anchor.top), IntOffset(anchor.right, anchor.top),
            IntOffset(cx, anchor.bottom), IntOffset(cx, anchor.top - h),
            IntOffset(anchor.left - w, cy), IntOffset(anchor.right, cy))
        var best: IntOffset? = null
        var distance = Long.MAX_VALUE
        val slots = available(h)
        for (p in preferred) {
            for (run in slots) {
                if (run.width < w) continue
                val x = p.x.coerceIn(run.left, run.right - w)
                val dx = (x - p.x).toLong()
                val dy = (run.top - p.y).toLong()
                val cost = dx * dx + dy * dy
                if (cost < distance) {
                    distance = cost
                    best = IntOffset(x, run.top)
                }
            }
        }
        return best?.let { BubblePlan(it, size, withAside) }
    }
}

/** Measure the same styles, padding and max lines as CompanionBubble. Never truncate a name,
 * a result or the end of an aside to make it fit. No receipt or clock is consumed here. */
@Composable
internal fun rememberBubblePlan(fact: String, aside: String?, viewport: Rect, actor: Rect?,
    exclusions: List<Rect>): BubblePlan? {
    val density = LocalDensity.current
    val direction = LocalLayoutDirection.current
    val factStyle = MaterialTheme.typography.labelMedium
    val asideStyle = MaterialTheme.typography.labelSmall
    val measurer = rememberTextMeasurer(cacheSize = 24)
    return remember(fact, aside, viewport, actor, exclusions, density, direction, factStyle, asideStyle, measurer) {
        val space = BubbleSpace(viewport, actor, exclusions)
        val horizontal = with(density) { 2 * bubbleHorizontal.roundToPx() }
        val vertical = with(density) { 2 * bubbleVertical.roundToPx() }
        val widths = listOf(180, 200, 220, 240, 260, 160).map {
            with(density) { it.dp.roundToPx() }.coerceAtMost(space.width)
        }.distinct()
        fun measure(text: String, style: TextStyle, width: Int, fixed: Boolean = false) =
            measurer.measure(text, style = style, maxLines = BubbleLines, overflow = TextOverflow.Clip,
                constraints = if (fixed) Constraints.fixedWidth(width) else Constraints(maxWidth = width))
                .takeIf { it.completeBubbleText() }

        fun fit(line: String?): BubblePlan? {
            val tried = mutableSetOf<Int>()
            for (candidate in widths) {
                var width = candidate
                while (width > horizontal && tried.add(width)) {
                    val limit = width - horizontal
                    val body = measure(fact, factStyle, limit) ?: break
                    val extra = if (line != null) measure(line, asideStyle, limit) ?: break else null
                    // Constrain both paragraphs to the same final pixel width, including the
                    // shorter one. Do not rely on a second text node's intrinsic rounding.
                    val inner = maxOf(body.size.width, extra?.size?.width ?: 0)
                    val main = measure(fact, factStyle, inner, fixed = true) ?: break
                    val detail = if (line != null) measure(line, asideStyle, inner, fixed = true) ?: break else null
                    val size = IntSize(horizontal + inner, vertical + main.size.height + (detail?.size?.height ?: 0))
                    space.place(size, extra != null)?.let { return it }
                    // Reflow at the actual available width, including widths below 160dp.
                    width = space.widest(size.height)
                }
            }
            return null
        }
        if (aside == null) fit(null) else fit(aside) ?: fit(null)
    }
}

/** The actual text nodes report before draw. A move need not cause a new text layout. */
internal class BubbleTextProof {
    var main: TextLayoutResult? = null
    var detail: TextLayoutResult? = null

    private fun matches(layout: TextLayoutResult?, value: String, width: Int) =
        layout != null && layout.layoutInput.text.text == value &&
            layout.size.width == width && layout.completeBubbleText()

    fun ready(fact: String, aside: String?, width: Int, height: Int): Boolean {
        val body = main ?: return false
        if (!matches(body, fact, width)) return false
        if (aside == null) return body.size.height <= height
        val line = detail ?: return false
        return matches(line, aside, width) && body.size.height + line.size.height <= height
    }
}

internal fun BubblePlan.stillSafe(view: Rect, actor: Rect?, obstacles: List<Rect>): Boolean {
    val box = IntRect(offset, size)
    return box.left >= 0 && box.top >= 0 && box.right <= view.width && box.bottom <= view.height &&
        (actor == null || !box.overlaps(actor.localBlock(view))) &&
        obstacles.none { box.overlaps(it.localBlock(view)) }
}
