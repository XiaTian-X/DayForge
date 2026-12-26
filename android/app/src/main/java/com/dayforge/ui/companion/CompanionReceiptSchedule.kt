package com.dayforge.ui.companion

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.ui.platform.LocalAccessibilityManager
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first

/** A single wake-up for the page. Replacing the speaking actor never restarts a card's clock. */
private data class ReceiptDeadline(val source: CompanionAttempt, val at: Long, val action: Action) {
    enum class Action { GROUP_READY, END_GUARD, EXPIRE, END_PERFORMANCE }
}

@Composable
private fun receiptDeadlines(visit: CompanionVisit, item: CompanionAttempt, retained: Boolean): List<ReceiptDeadline> {
    val phase = item.phase
    if (phase.pending || phase.refreshFailed || phase == CompanionPhase.NOT_RECORDED ||
        phase == CompanionPhase.UNKNOWN) return emptyList()
    if (phase == CompanionPhase.COUNT_SAVED && item.summary == 0) {
        val remaining = visit.summaryDelayMillis(item) ?: return emptyList()
        val ready = remember(item.group, item.group?.lastAdmission) { visit.nowMillis() + remaining }
        return listOf(ReceiptDeadline(item, ready, ReceiptDeadline.Action.GROUP_READY))
    }

    val grouped = item.summary > 1
    val start = when {
        !retained && item === visit.current -> remember(phase, item.weekShown) { visit.nowMillis() }
        !retained -> null
        grouped -> item.summaryDeliveredAt
        else -> item.deliveredAt
    }
    val guardedAt = if (item === visit.buttonGuard) item.buttonGuardAt else null
    if (start == null && guardedAt == null) return emptyList()
    val base = if (item.targetProgress != null || item.remainingDays != null || item.weekShown == true || grouped)
        5_000L else 4_000L
    val accessibility = LocalAccessibilityManager.current
    val duration = remember(accessibility, base) {
        accessibility?.calculateRecommendedTimeoutMillis(base, containsText = true) ?: base
    }
    return buildList {
        if (guardedAt != null) add(ReceiptDeadline(item, guardedAt + duration, ReceiptDeadline.Action.END_GUARD))
        // A held control cannot disappear between DOWN and UP/CANCEL. Use
        // the original absolute deadline on release. Never extend the button guard.
        if (start != null && !visit.touching) {
            val action = if (retained) ReceiptDeadline.Action.EXPIRE else ReceiptDeadline.Action.END_PERFORMANCE
            add(ReceiptDeadline(item, start + duration, action))
        }
    }
}

@Composable
internal fun CompanionReceiptSchedule(visit: CompanionVisit) {
    val receipts = visit.receipts().toSet()
    val current = visit.current?.takeIf { it.visible() }
    val items = receipts + listOfNotNull(current, visit.buttonGuard)
    val deadlines = mutableListOf<ReceiptDeadline>()
    for (item in items) key(item) {
        deadlines.addAll(receiptDeadlines(visit, item, item in receipts))
    }
    val next = deadlines.minByOrNull { it.at } ?: return
    // A completed delay also counts toward concurrent receipts. Avoid paying
    // the same interval twice if two deadlines fall on consecutive frames.
    val elapsedThrough = remember(visit) { mutableLongStateOf(0L) }
    LaunchedEffect(visit, next) {
        val from = maxOf(visit.nowMillis(), elapsedThrough.longValue)
        delay((next.at - from).coerceAtLeast(0L))
        if (!visit.mayDraw()) return@LaunchedEffect
        elapsedThrough.longValue = maxOf(next.at, elapsedThrough.longValue)
        when (next.action) {
            ReceiptDeadline.Action.END_GUARD -> visit.endButtonGuard(next.source)
            ReceiptDeadline.Action.GROUP_READY -> {
                // A frame clock can resume a delay just before the admission clock's quiet boundary.
                while (visit.mayDraw()) {
                    val remaining = visit.summaryDelayMillis(next.source) ?: break
                    if (remaining == 0L) {
                        visit.announceCount(next.source)
                        break
                    }
                    delay(remaining)
                }
            }
            ReceiptDeadline.Action.EXPIRE, ReceiptDeadline.Action.END_PERFORMANCE -> {
                // DOWN, expiry and UP can share one frame. Observe release even
                // if no intervening recomposition ever removes this effect.
                if (visit.touching) snapshotFlow { visit.touching }.first { !it }
                if (!visit.mayDraw()) return@LaunchedEffect
                if (next.action == ReceiptDeadline.Action.EXPIRE) visit.expireReceipt(next.source)
                else visit.dismiss(next.source)
            }
        }
    }
}
