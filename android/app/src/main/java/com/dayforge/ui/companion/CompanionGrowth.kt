package com.dayforge.ui.companion

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.dp
import com.dayforge.R
import com.dayforge.data.companion.CompanionMode
import com.dayforge.data.local.DatabaseEpochPublication
import com.dayforge.data.local.entity.HabitEntity
import com.dayforge.domain.model.ChallengeGrowth
import com.dayforge.domain.model.TodayGrowth

internal val LocalGrowthDisplay = compositionLocalOf<CompanionDisplay?> { null }

private class ReadingOwner { var attached = true }

internal class GrowthReading(val owner: Any, val stage: GrowthStage,
    val currentSource: () -> Boolean, mayPerform: Boolean) {
    var perform by mutableStateOf(mayPerform)
        private set
    fun stopActing() { perform = false }
    var onStage by mutableStateOf(false)
    var started = false
}

internal fun challengeStage(days: Int, target: Int, failed: Boolean = false): GrowthStage {
    require(days >= 0 && target > 0)
    return when {
        failed -> GrowthStage.CORRECTED
        days >= target -> GrowthStage.REACHED
        days >= target / 2 + target % 2 -> GrowthStage.HALF
        days > 0 -> GrowthStage.FIRST
        else -> GrowthStage.OPEN
    }
}

@Composable
internal fun ChallengeBookmark(habit: HabitEntity, source: DatabaseEpochPublication?,
    proof: ChallengeGrowth?, days: Int, failed: Boolean, color: Color,
    fallback: @Composable () -> Unit = {}) {
    val display = LocalGrowthDisplay.current
    val visit = currentCompanionVisit()
    if (display == null || visit == null || source == null || proof == null ||
        !source.isCurrentInMemory() || !visit.mayDraw() || !display.live() ||
        proof.days != days || proof.failed != failed || !proof.current(habit)) {
        fallback()
        return
    }
    val stage = challengeStage(days, proof.target, failed)
    val fact = stringResource(if (days >= proof.target) R.string.growth_target_reached else R.string.growth_days,
        days, proof.target)
    val detail = when {
        failed -> stringResource(R.string.growth_stopped)
        days < proof.target -> stringResource(R.string.growth_remaining, proof.target - days)
        else -> stringResource(R.string.growth_over)
    }
    GrowthRow(habit, visit, display, proof, source, stage, fact, detail, color,
        days.toFloat() / proof.target) { proof.current(habit) }
}

@Composable
internal fun TodayWorksheet(habit: HabitEntity, source: DatabaseEpochPublication?,
    proof: TodayGrowth?, done: Int, total: Int, color: Color) {
    val display = LocalGrowthDisplay.current ?: return
    val visit = currentCompanionVisit() ?: return
    if (source == null || !source.isCurrentInMemory() || !visit.mayDraw() || !display.live() ||
        proof == null || proof.done != done || proof.total != total || !proof.current(habit)) return
    val stage = when {
        done == 0 -> GrowthStage.TODAY_EMPTY
        done == total -> GrowthStage.TODAY_ALL
        else -> GrowthStage.TODAY_PART
    }
    val fact = if (total == 0) stringResource(R.string.growth_no_children)
        else stringResource(R.string.growth_children, done, total)
    val detail = stringResource(when {
        total == 0 -> R.string.growth_scope_empty
        done == total -> R.string.growth_scope_full
        else -> R.string.growth_scope
    })
    GrowthRow(habit, visit, display, proof, source, stage, fact, detail, color,
        if (total > 0) done.toFloat() / total else null) { proof.current(habit) }
}

/** Only an explicit request opens this card. New evidence invalidates the old reply,
 * even if the name and both numbers happen to match a previous round. */
@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
private fun GrowthRow(habit: HabitEntity, visit: CompanionVisit, display: CompanionDisplay,
    proof: Any, source: DatabaseEpochPublication, stage: GrowthStage, fact: String, detail: String,
    color: Color, fraction: Float?, current: () -> Boolean) {
    val uuid = habit.uuid
    val owner = remember(visit, proof, habit.name, display.cast, display.mode) { ReadingOwner() }
    val valid = { owner.attached && source.isCurrentInMemory() && display.live() && visit.mayDraw() && current() }
    DisposableEffect(visit, owner) {
        onDispose {
            owner.attached = false
            visit.closeGrowth(owner)
        }
    }
    val full = display.mode == CompanionMode.FULL
    val reading = visit.growth?.takeIf { full && it.owner === owner && it.currentSource() }
    val expanded = reading != null
    val label = stringResource(if (expanded) R.string.companion_close_answer else R.string.growth_view, habit.name)
    StableFeedbackHeight(visit, uuid) {
        val trigger = if (full) Modifier.padding(end = 56.dp).heightIn(min = 48.dp)
            .clickable(onClickLabel = label) { visit.readGrowth(owner, stage, valid) }
            else Modifier.padding(vertical = 4.dp)
        Row(Modifier.fillMaxWidth().drawWithContent { if (valid()) drawContent() }.then(trigger)
            .companionBounds().testTag("growth-$uuid")
            .semantics(mergeDescendants = true) {
                if (fraction != null) progressBarRangeInfo = ProgressBarRangeInfo(fraction.coerceIn(0f, 1f), 0f..1f)
            }, verticalAlignment = Alignment.CenterVertically) {
            if (full) {
                PageMark(stage, color)
                Spacer(Modifier.width(6.dp))
            }
            Text(fact, style = MaterialTheme.typography.labelMedium, color = color, modifier = Modifier.weight(1f))
            if (full) {
                Spacer(Modifier.width(4.dp))
                Text(stringResource(if (expanded) R.string.growth_fold else R.string.growth_read),
                    style = MaterialTheme.typography.labelMedium, color = color, modifier = Modifier.clearAndSetSemantics { })
            }
        }
        if (reading != null) {
            BackHandler { visit.closeGrowth(owner) }
            val reveal = remember { BringIntoViewRequester() }
            LaunchedEffect(reading) {
                withFrameNanos { }
                if (valid() && visit.growth === reading) reveal.bringIntoView()
            }
            val actor = display.actor
            val temperament = display.temperament
            val aside = if (reading.onStage && actor != null && temperament != null && display.knownCast &&
                !display.loadingAppearance && !display.loadingPersonality && !display.appearanceUnavailable)
                growthLine(actor, temperament, stage) else null
            Column(Modifier.fillMaxWidth().padding(end = 56.dp, bottom = 8.dp).companionBounds()
                .bringIntoViewRequester(reveal).testTag("growth-answer-$uuid")
                .drawWithContent { if (valid()) drawContent() }
                .clearAndSetSemantics {
                    contentDescription = "${habit.name} · $fact · $detail"
                    liveRegion = LiveRegionMode.Polite
                }) {
                Text(detail, style = MaterialTheme.typography.bodyMedium, color = color)
                if (aside != null) Text(stringResource(aside), style = MaterialTheme.typography.bodySmall, color = color)
            }
        }
    }
}

/** The current tab moves with progress and has no leaf-shaped award. */
@Composable
private fun PageMark(stage: GrowthStage, ink: Color) {
    Canvas(Modifier.size(24.dp)) {
        val u = size.minDimension / 24f
        val stroke = Stroke(1.5f * u)
        val radius = CornerRadius(2f * u)
        val sheet = Size(17f * u, 13f * u)
        if (stage == GrowthStage.TODAY_ALL || stage == GrowthStage.REACHED)
            drawRoundRect(ink, Offset(5f * u, 8f * u), sheet, radius, style = stroke)
        drawRoundRect(ink, Offset(2f * u, 5f * u), sheet, radius, style = stroke)
        val tab = when (stage) {
            GrowthStage.TODAY_EMPTY, GrowthStage.OPEN, GrowthStage.CORRECTED -> null
            GrowthStage.FIRST -> 5
            GrowthStage.HALF, GrowthStage.TODAY_PART -> 9
            GrowthStage.REACHED, GrowthStage.TODAY_ALL -> 14
        }
        if (tab != null) drawRect(ink, Offset(tab * u, 2f * u), Size(4f * u, 8f * u))
        drawLine(ink, Offset(5f * u, 14f * u), Offset(15f * u, 14f * u), stroke.width)
    }
}
