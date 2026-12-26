package com.dayforge.ui.companion

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.unit.Dp

internal enum class CompanionReceiptPlace { CARD, HEADER, ANSWER, BUBBLE }

internal fun CompanionPlaces.receiptObscured(visible: Rect, inHeader: Boolean) =
    !cardReceiptClear(visible, inHeader)

/** A parent can clip a row, or the page's own top bar or floating button can cover it. */
@Composable
internal fun Modifier.onVisibleReceiptDraw(onCard: Boolean = true, onDrawn: () -> Unit): Modifier {
    val places = LocalCompanionPlaces.current
    var complete by remember(places) { mutableStateOf<Rect?>(null) }
    return onGloballyPositioned { node ->
        complete = node.boundsInRoot().takeIf {
            !it.isEmpty && it.width >= node.size.width - 1f && it.height >= node.size.height - 1f
        }
    }.drawWithContent {
        drawContent()
        val rect = complete
        if (rect != null && (!onCard || places?.cardReceiptClear(rect) != false)) onDrawn()
    }
}

@Composable
internal fun CompanionReceiptTopBar(actions: @Composable () -> Unit) {
    val visit = currentCompanionVisit()
    val places = LocalCompanionPlaces.current
    val edge = Modifier.fillMaxWidth().companionHeaderEdge()
    Column(if (visit != null) edge.stableFeedbackHeight(visit, "header") else edge) {
        CompanionInquiryHeader(actions = actions, results = { sharedHeight ->
            if (visit != null && places != null && visit.mayDraw()) key(visit) {
                ReceiptFallback(visit, places, sharedHeight)
            }
        })
    }
}

/** A merged count supersedes the individual header line. Its original button remains independent. */
internal val CompanionAttempt.resultPlace: CompanionReceiptPlace?
    get() = if (summary > 1) summaryPlace else receiptPlace

private val CompanionAttempt.claimedByHeader: Boolean
    get() = if (summary > 1) summaryHeaderClaimed else headerClaimed

private fun CompanionAttempt.needsHeader(bubble: CountBubble?): Boolean {
    if (claimedByHeader) return false
    // The bubble can disappear between its first draw and applying the announcing semantics.
    // Wait for the original card to take the still-unclaimed announcement before falling back.
    return resultPlace == null || (summary > 1 && summaryPlace == CompanionReceiptPlace.BUBBLE &&
        bubble?.drawn !== this && summaryAnnouncementOwner == null)
}

@Composable
private fun ReceiptFallback(visit: CompanionVisit, places: CompanionPlaces, sharedHeight: Dp?) {
    val answer = visit.activeAnswer()
    val receipts = visit.receipts().filter { it !== answer?.attempt }
    // Undo and no-effect count commands never become additions to a summary.
    val eligible = receipts.filter { it.phase != CompanionPhase.COUNT_SAVED || it.summary > 0 }
    val bubble = LocalCountBubble.current
    val pending = eligible.filter { it.needsHeader(bubble) }
    // The card may have a visible edge with its entire receipt clipped off-screen.
    // Allow the answer, bubble and original card (including another column) to draw first.
    LaunchedEffect(visit, bubble, pending, visit.touching) {
        if (pending.isEmpty() || visit.touching) return@LaunchedEffect
        repeat(3) { withFrameNanos { } }
        if (!visit.mayDraw() || visit.touching) return@LaunchedEffect
        for (attempt in pending) {
            if (!visit.ownsReceipt(attempt) || visit.answered(attempt) || !attempt.needsHeader(bubble)) continue
            if (attempt.summary > 1) attempt.summaryHeaderClaimed = true else attempt.headerClaimed = true
        }
    }

    // A delivered receipt never follows a scrolled-away card into the header.
    val offscreen = visit.current?.takeIf {
        it in eligible && it.resultPlace == CompanionReceiptPlace.CARD && !places.hasVisibleCard(it.selection.uuid)
    }
    LaunchedEffect(visit, offscreen) {
        if (offscreen == null) return@LaunchedEffect
        withFrameNanos { }
        if (visit.current === offscreen && visit.mayDraw() && !visit.answered(offscreen) &&
            !places.hasVisibleCard(offscreen.selection.uuid)) visit.dismiss(offscreen)
    }

    val rows = eligible.filter { it.claimedByHeader && (it.resultPlace == null ||
        it.resultPlace == CompanionReceiptPlace.HEADER || it.resultPlace == CompanionReceiptPlace.BUBBLE) }
    val onCard = answer?.takeUnless { visit.question?.owner === visit.inquiryPanel }
    // A different input may have been requested but not admitted yet. Establish the
    // direct answer's slot when the user asks, before any such admission can arrive.
    val reserve = remember(onCard?.key) {
        onCard != null && (visit.awaitingSource || onCard.attempt?.activity == CompanionActivity.CHECK ||
            onCard.attempt?.activity == CompanionActivity.COUNT || rows.isNotEmpty() ||
            receipts.any { it.resultPlace == null } ||
            visit.inProgress().any { it.attempt != null && it.key != onCard.key })
    }
    CompanionResultRows(visit, rows, reserve, sharedHeight)
}
