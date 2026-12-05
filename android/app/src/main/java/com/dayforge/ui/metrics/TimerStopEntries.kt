package com.dayforge.ui.metrics

import android.content.Context
import com.dayforge.data.local.DatabaseEpochPublication
import com.dayforge.data.local.DatabaseEpochValue
import com.dayforge.data.local.DatabaseRuntimeHost
import com.dayforge.data.repository.HistoricalTimerStop
import com.dayforge.data.repository.LegacyTimerGoalReview
import com.dayforge.data.repository.LegacyTimerReminder
import com.dayforge.data.repository.TimerMetricStop
import com.dayforge.domain.model.TimerStopOrigin
import com.dayforge.ui.VisibleScreenSharing
import com.dayforge.ui.epochPublishedState
import com.dayforge.widget.checkin.GoalCompletionActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map

internal sealed class PageTimerStop(val habitId: Long, val habitUuid: String, val name: String, val stoppedAt: Long?,
    val publication: DatabaseEpochPublication) {
    class Active(val stop: TimerMetricStop, publication: DatabaseEpochPublication) :
        PageTimerStop(stop.habitId, stop.habitUuid, stop.habit.name, stop.stoppedAt, publication)
    class Earlier(val history: HistoricalTimerStop, publication: DatabaseEpochPublication) :
        PageTimerStop(history.habitId, history.habitUuid, history.name, history.stoppedAt, publication)
    class LegacyReminder(val reminder: LegacyTimerReminder, publication: DatabaseEpochPublication) :
        PageTimerStop(reminder.habitId, reminder.habitUuid, reminder.name, null, publication)

    fun matches(other: PageTimerStop): Boolean = when (this) {
        is Active -> other is Active && stop.row == other.stop.row
        is Earlier -> other is Earlier && history == other.history
        is LegacyReminder -> other is LegacyReminder && reminder == other.reminder
    }
}

/** Required decisions survive a failed background Activity launch. Each row carries its original STOP. */
internal class TimerStopEntries(private val context: Context, scope: CoroutineScope,
    private val host: DatabaseRuntimeHost?, private val metrics: LinkedMetricCoordinator) {
    val entries: StateFlow<List<PageTimerStop>> = if (host == null) MutableStateFlow(emptyList())
    else epochPublishedState(scope, host, VisibleScreenSharing, emptyList(), host.observe { graph ->
        val receipts = graph.nextTimerWriter.pendingStopChanges.map {
            graph.nextTimerWriter.pageStopCatalog()
        }
        combine(receipts, graph.habitPreferenceRepository.pendingTimerReminders) { catalog, reminders -> catalog to reminders }
    }.map { frame ->
        val (catalog, reminders) = frame.value
        val (active, historical) = catalog
        val entries = active.map { PageTimerStop.Active(it, frame.publication) } +
            historical.map { PageTimerStop.Earlier(it, frame.publication) }
        DatabaseEpochValue(entries.sortedBy { it.stoppedAt } + reminders.map { PageTimerStop.LegacyReminder(it, frame.publication) },
            frame.publication)
    })

    suspend fun open(entry: PageTimerStop, complete: Boolean? = null): LegacyTimerGoalReview? =
        requireNotNull(host).withSourceGraph(entry.publication) { graph ->
            val writer = graph.nextTimerWriter
            val selected = when (entry) {
                is PageTimerStop.LegacyReminder -> {
                    if (complete == null) metrics.showLegacyTimerReminder(entry.reminder)
                    return@withSourceGraph null
                }
                is PageTimerStop.Active -> entry.stop
                is PageTimerStop.Earlier -> return@withSourceGraph LegacyTimerGoalReview.PREVIOUS_LOGIN.takeIf {
                    complete == null && entry.history in writer.pageStopCatalog().second
                }
            }
            val current = writer.pendingMetricStops(selected.habitId).singleOrNull { it.row == selected.row } ?: return@withSourceGraph null
            if (current.needsLegacyGoalReview) {
                val review = writer.reviewLegacyStopGoal(current)
                if (complete == null || review != LegacyTimerGoalReview.READY) return@withSourceGraph review
                graph.habitRepository.applyReviewedLegacyTimerGoal(context, current, complete)
                return@withSourceGraph null
            }
            if (complete != null) return@withSourceGraph null
            if (!current.goalPending) {
                metrics.showTimerStopEntry(current.habitId, current.sessionUuid)
                return@withSourceGraph null
            }
            val claim = current.goal
            val legacy = current.legacy
            val progress = if (claim != null) writer.goalDisplay(claim).progress
                else graph.legacyWidgetFactWorkflow.goalDisplay(requireNotNull(legacy)).progress
            val intent = GoalCompletionActivity.createIntent(context, current.habitId, current.habit.name, progress,
                requireNotNull(current.habit.targetCycles), legacyIdentity = legacy, timerCompletion = claim,
                timerOrigin = TimerStopOrigin.valueOf(current.origin), stopSessionUuid = current.sessionUuid)
            if (entry.publication.isCurrentInMemory()) context.startActivity(intent)
            null
        }
}
