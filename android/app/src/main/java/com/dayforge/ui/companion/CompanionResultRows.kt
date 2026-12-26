package com.dayforge.ui.companion

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import com.dayforge.R

/** Preserve the existing control through a press, never the obsolete names or fact text. */
private class ResultButton {
    var orders: Set<Long> = emptySet()
}

/** The same-window result list never consumes a receipt by showing only its count. */
@Composable
internal fun CompanionResultRows(visit: CompanionVisit, rows: List<CompanionAttempt>, reserve: Boolean,
    sharedHeight: Dp?) {
    val button = remember(visit) { ResultButton() }
    val held = visit.touching && button.orders.isNotEmpty()
    if (rows.isEmpty() && !held) {
        SideEffect { button.orders = emptySet() }
        if (reserve) Spacer(Modifier.height(48.dp))
        return
    }
    var expanded by remember(visit) { mutableStateOf(false) }
    val labels = rows.map { "${it.name} · ${factText(it)}" }
    val measure = rememberTextMeasurer()
    val style = MaterialTheme.typography.labelMedium
    val density = LocalDensity.current
    BoxWithConstraints(Modifier.fillMaxWidth().heightIn(min = if (reserve) 48.dp else 0.dp).companionBounds()) {
        val limit = if (reserve || sharedHeight != null) 48.dp else (maxHeight * .20f).coerceIn(48.dp, 120.dp)
        val panelHeight = sharedHeight ?: (maxHeight * .45f).coerceIn(48.dp, 224.dp)
        val width = with(density) { Constraints(maxWidth = (constraints.maxWidth - 2 * 16.dp.roundToPx()).coerceAtLeast(1)) }
        val fits = rows.size <= 2 && with(density) {
            val lines = labels.map { measure.measure(it, style, maxLines = 2, constraints = width) }
            lines.none { it.hasVisualOverflow } &&
                lines.sumOf { it.size.height + 2 * 2.dp.roundToPx() } <= limit.roundToPx()
        }
        val showButton = expanded || !fits || held
        val orders = when {
            held -> button.orders
            showButton -> rows.mapTo(mutableSetOf<Long>()) { it.order }
            else -> emptySet()
        }
        if (!visit.touching) SideEffect { button.orders = orders }
        Column {
            if (showButton) {
                val title = if (rows.isEmpty()) "" else stringResource(
                    if (expanded) R.string.companion_results_hide else R.string.companion_results_view, rows.size)
                val narrow = measure.measure(title, MaterialTheme.typography.labelLarge, maxLines = 1,
                    constraints = width).hasVisualOverflow
                fun close() {
                    // A short window can show just the toggle. Keep unseen facts available.
                    rows.filter { it.order in orders && visit.ownsReceipt(it) &&
                        (sharedHeight == null || it.resultPlace != null) }.forEach(visit::expireReceipt)
                    expanded = false
                }
                BackHandler(enabled = expanded) { close() }
                TextButton(
                    onClick = {
                        if (rows.any { it.order in orders && visit.ownsReceipt(it) }) {
                            if (expanded) close() else expanded = true
                        }
                    },
                    modifier = Modifier.fillMaxWidth().height(48.dp).testTag("companion-results")
                        .semantics { if (title.isNotEmpty()) contentDescription = title }
                ) {
                    if (narrow) Icon(if (expanded) Icons.Default.KeyboardArrowUp else Icons.Default.KeyboardArrowDown,
                        contentDescription = null)
                    Text(if (narrow) rows.size.toString() else title, Modifier.clearAndSetSemantics { }, maxLines = 1)
                }
            }
            if (expanded || !showButton) {
                val scroll = rememberScrollState()
                val panel = if (expanded && sharedHeight == null)
                    Modifier.heightIn(max = panelHeight).verticalScroll(scroll)
                    else Modifier
                Column(panel) {
                    rows.forEachIndexed { index, attempt ->
                        key(attempt) {
                            ResultLine(visit, attempt, labels[index], with(density) { panelHeight.roundToPx() })
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ResultLine(visit: CompanionVisit, attempt: CompanionAttempt, label: String, viewportHeight: Int) {
    val summary = attempt.summary
    var layout by remember { mutableStateOf<TextLayoutResult?>(null) }
    var readable by remember(attempt, summary, label) { mutableStateOf(false) }
    val announce = rememberReceiptAnnouncement(attempt, summary > 1, readable)
    Text(label, Modifier.fillMaxWidth().testTag("companion-header-receipt")
        .drawWithContent {
            if (visit.ownsReceipt(attempt) && !visit.answered(attempt) &&
                attempt.summary == summary) drawContent()
        }
        .clearAndSetSemantics {
            contentDescription = label
            if (announce) liveRegion = LiveRegionMode.Polite
        }
        .padding(horizontal = 16.dp, vertical = 2.dp)
        .onReadableReceipt(attempt, label, inHeader = true, layout = { layout }) { covered, height ->
            if (covered) {
                // A transferred bubble keeps its original delivery time.
                if (summary > 1) {
                    if (attempt.summaryPlace == null) attempt.markSummaryDrawn(CompanionReceiptPlace.HEADER)
                } else attempt.markReceiptDrawn(CompanionReceiptPlace.HEADER)
            }
            if (covered || height > viewportHeight) readable = true
        },
        style = MaterialTheme.typography.labelMedium, onTextLayout = { layout = it })
}

private data class ReadFrame(val size: IntSize, val originY: Float, val visible: Rect)

/** Keep one continuous prefix, never just the greatest scroll offset. A jump over a
 * section leaves it unread until a later pass connects that section to the start. */
private class ReceiptCoverage {
    private var size = IntSize.Zero
    private var through = 0f

    fun include(frame: ReadFrame, top: Float, bottom: Float): Boolean {
        if (frame.size != size) {
            size = frame.size
            through = 0f
        }
        if (top > through + 1f) return false
        through = maxOf(through, bottom)
        return bottom >= size.height - 1f
    }
}

/** A tall fact can be heard once its first line is visible. Its reading clock only
 * starts after actual unobstructed draws cover the whole text, including the end. */
@Composable
internal fun Modifier.onReadableReceipt(
    item: CompanionAttempt,
    label: String,
    inHeader: Boolean,
    layout: () -> TextLayoutResult?,
    onRead: (covered: Boolean, height: Int) -> Unit
): Modifier {
    val places = LocalCompanionPlaces.current
    val coverage = remember(item, item.phase, item.summary, label, LocalDensity.current,
        LocalConfiguration.current.locales[0]) { ReceiptCoverage() }
    var frame by remember { mutableStateOf<ReadFrame?>(null) }
    return onGloballyPositioned {
        frame = ReadFrame(it.size, it.localToRoot(Offset.Zero).y, it.boundsInRoot())
    }.drawWithContent {
        drawContent()
        val text = layout() ?: return@drawWithContent
        if (text.hasVisualOverflow || text.layoutInput.text.text != label || text.lineCount == 0) return@drawWithContent
        val part = frame ?: return@drawWithContent
        val visible = part.visible
        if (visible.isEmpty || visible.width < part.size.width - 1f ||
            places?.receiptObscured(visible, inHeader) == true) return@drawWithContent
        val top = visible.top - part.originY
        val bottom = visible.bottom - part.originY
        val covered = coverage.include(part, top, bottom)
        if (covered || top <= 1f && bottom >= text.getLineBottom(0) - 1f) onRead(covered, part.size.height)
    }
}
