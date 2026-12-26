package com.dayforge.ui.companion

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion

/** Claim automatic speech only when the announcing semantics are applied.
 * Losing an already drawn surface before that frame leaves the replacement eligible. */
@Composable
internal fun rememberReceiptAnnouncement(item: CompanionAttempt, summary: Boolean, ready: Boolean): Boolean {
    val token = remember(item, summary) { Any() }
    if (!ready) return false
    val owner = if (summary) item.summaryAnnouncementOwner else item.announcementOwner
    if (owner != null) return owner === token
    SideEffect {
        if (item.visible()) {
            if (summary) {
                if (item.summaryAnnouncementOwner == null) item.summaryAnnouncementOwner = token
            } else if (item.announcementOwner == null) item.announcementOwner = token
        }
    }
    return true
}

/** The overlay has one physical slot. A measured candidate does not own it until the fact is drawn. */
internal class CountBubble {
    var drawn by mutableStateOf<CompanionAttempt?>(null)
}

internal val LocalCountBubble = compositionLocalOf<CountBubble?> { null }

@Composable
internal fun CountSummaryBubble(visit: CompanionVisit, item: CompanionAttempt, named: String, modifier: Modifier) {
    val slot = LocalCountBubble.current ?: return
    val announce = rememberReceiptAnnouncement(item, summary = true, ready = item.summaryPlace == CompanionReceiptPlace.BUBBLE)
    DisposableEffect(slot, item) {
        onDispose { if (slot.drawn === item) slot.drawn = null }
    }
    CompanionBubble(named, null, announce = announce,
        modifier = modifier.onVisibleReceiptDraw(onCard = false) {
            if (visit.current === item && item.visible() && visit.activeAnswer() == null && !item.summaryHeaderClaimed &&
                (item.summaryPlace == null || item.summaryPlace == CompanionReceiptPlace.BUBBLE)) {
                item.markSummaryDrawn(CompanionReceiptPlace.BUBBLE)
                slot.drawn = item
            }
        })
}

/** A new question or an unavailable overlay must not swallow an older source's grouped count. */
@Composable
internal fun CountSummaryRow(visit: CompanionVisit, item: CompanionAttempt) {
    if (visit.answered(item) || item.summaryHeaderClaimed ||
        item.summaryPlace == CompanionReceiptPlace.HEADER || item.summaryPlace == CompanionReceiptPlace.ANSWER) return
    val slot = LocalCountBubble.current
    if (slot?.drawn === item) return
    // Give the actual overlay a draw before falling back. This never reserves the slot or starts a timeout.
    if (slot != null && item.summaryPlace == null && visit.current === item && visit.activeAnswer() == null) {
        var ready by remember(item) { mutableStateOf(false) }
        LaunchedEffect(item) { withFrameNanos { }; ready = true }
        if (!ready) return
    }
    if (!ownsCompanionReceipt(item, summary = true)) return
    var drawnHere by remember(item) { mutableStateOf(false) }
    val announce = rememberReceiptAnnouncement(item, summary = true, ready = drawnHere &&
        (item.summaryPlace == CompanionReceiptPlace.CARD || item.summaryPlace == CompanionReceiptPlace.BUBBLE))
    var clipped by remember { mutableStateOf(false) }
    val fact = factText(item)
    val named = "${item.name} · $fact"
    Text(named, style = MaterialTheme.typography.labelMedium, onTextLayout = { clipped = it.hasVisualOverflow },
        modifier = Modifier.testTag("companion-count-summary-${item.selection.uuid}")
            .companionReceiptSlot(item, summary = true).companionBounds().onVisibleReceiptDraw {
                if (!clipped && visit.cardStatus(item.selection.uuid) === item && !item.summaryHeaderClaimed &&
                    !visit.answered(item) && slot?.drawn !== item) {
                    item.markSummaryDrawn(CompanionReceiptPlace.CARD)
                    drawnHere = true
                }
            }.clearAndSetSemantics {
                contentDescription = named
                if (announce) liveRegion = LiveRegionMode.Polite
            })
}
