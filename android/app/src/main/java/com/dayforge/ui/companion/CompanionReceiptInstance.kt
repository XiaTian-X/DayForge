package com.dayforge.ui.companion

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import com.dayforge.data.model.HabitType
import com.dayforge.data.model.HabitWithStats

internal val LocalKanbanReceipt = compositionLocalOf<CompanionReceiptInstance?> { null }

/** One slot per kind of delivery, independent of the number of past operations. */
internal class CompanionReceiptSlot {
    var clippedFor by mutableLongStateOf(-1L)
}

internal class CompanionReceiptInstance(
    val card: CompanionCardInstance,
    private val habitId: Long,
    private val round: String?,
    private val timer: Boolean = false
) {
    private val single = CompanionReceiptSlot()
    private val combined = CompanionReceiptSlot()

    fun slot(summary: Boolean) = if (summary) combined else single
    fun matches(attempt: CompanionAttempt) = card.matches(attempt) &&
        habitId == attempt.selection.id && when (attempt.activity) {
            CompanionActivity.TIMER -> timer
            CompanionActivity.CHECK, CompanionActivity.COUNT -> !timer && round == attempt.round
            CompanionActivity.METRIC -> false
        }

    /** The dashboard creates the attempt synchronously, before launching the original write.
     * Only that request captures this card's opaque token. Nothing waits for admission. */
    fun input(visit: CompanionVisit?, action: () -> Unit) {
        if (visit == null) return action()
        val prior = visit.inputCard
        visit.inputCard = card
        try { action() } finally { visit.inputCard = prior }
    }
}

@Composable
internal fun KanbanReceiptSource(row: HabitWithStats, content: @Composable ((() -> Unit) -> Unit) -> Unit) {
    val visit = currentCompanionInput()
    val places = LocalCompanionPlaces.current
    val habit = row.habit
    val card = remember(places, habit.uuid, row.sourceEpoch) { CompanionCardInstance(habit.uuid, row.sourceEpoch) }
    val timer = habit.habitType == HabitType.TIMER
    val round = if (timer) null else (row.countActionIdentity?.roundHead ?: row.checkActionIdentity?.roundHead)?.roundUuid
    val source = remember(card, habit.id, round, timer) { CompanionReceiptInstance(card, habit.id, round, timer) }
    DisposableEffect(source) {
        card.receiptInstance = source
        onDispose { if (card.receiptInstance === source) card.receiptInstance = null }
    }
    CompositionLocalProvider(LocalKanbanReceipt provides source) {
        content { action -> source.input(visit, action) }
    }
}

@Composable
internal fun ownsCompanionReceipt(attempt: CompanionAttempt, summary: Boolean = false): Boolean {
    val instance = LocalKanbanReceipt.current ?: return true
    val places = LocalCompanionPlaces.current ?: return true
    if (!instance.matches(attempt)) return false
    val place = if (summary) attempt.summaryPlace else attempt.receiptPlace
    if (place == CompanionReceiptPlace.CARD) {
        // A delivered result stays attached to that instance. Removing it cannot
        // make a second column announce a duplicate.
        return (if (summary) attempt.deliveredSummaryCard else attempt.deliveredCard) === instance.card.receiptToken
    }
    return places.receiptOwner(attempt, summary) === instance
}

/** The existing visible-draw hook remains authoritative. A card that only exposes
 * its title yields the still-unread result to a different copy, at most once. */
@Composable
internal fun Modifier.companionReceiptSlot(attempt: CompanionAttempt, summary: Boolean = false): Modifier {
    val instance = LocalKanbanReceipt.current ?: return this
    val places = LocalCompanionPlaces.current ?: return this
    val slot = instance.slot(summary)
    var region by remember(instance) { mutableStateOf<Rect?>(null) }
    fun delivered() = (if (summary) attempt.summaryPlace else attempt.receiptPlace) != null
    return onGloballyPositioned { coordinates ->
        val visible = coordinates.boundsInRoot()
        region = if (!visible.isEmpty && visible.width >= coordinates.size.width - 1f &&
            visible.height >= coordinates.size.height - 1f) visible else Rect.Zero
        if (region?.isEmpty == true && attempt.hasDirectReceipt && !delivered()) slot.clippedFor = attempt.order
    }.drawWithContent {
        // A header or FAB may move while the receipt itself stays in place.
        val full = region
        val complete = full != null && places.cardReceiptClear(full)
        if (full != null && !complete && attempt.hasDirectReceipt && !delivered()) slot.clippedFor = attempt.order
        // The inner draw hook verifies the original command, then commits the
        // delivery place. Keep only an opaque instance identity on the input.
        if (complete && !delivered()) {
            if (summary) attempt.deliveredSummaryCard = instance.card.receiptToken
            else attempt.deliveredCard = instance.card.receiptToken
        }
        drawContent()
    }
}
