package com.dayforge.ui.metrics

import android.content.Context
import com.dayforge.data.local.DatabaseEpochPublication
import com.dayforge.data.local.DatabaseEpochValue
import com.dayforge.data.local.DatabaseRuntimeHost
import com.dayforge.data.repository.TimerMetricStop
import com.dayforge.domain.model.TimerStopOrigin
import com.dayforge.ui.VisibleScreenSharing
import com.dayforge.ui.epochPublishedState
import com.dayforge.widget.checkin.GoalCompletionActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map

internal class PageTimerStop(val stop: TimerMetricStop, val publication: DatabaseEpochPublication)

/** Required decisions survive a failed background Activity launch. Each row carries its original STOP. */
internal class TimerStopEntries(private val context: Context, scope: CoroutineScope,
    private val host: DatabaseRuntimeHost?, private val metrics: LinkedMetricCoordinator) {
    val entries: StateFlow<List<PageTimerStop>> = if (host == null) MutableStateFlow(emptyList())
    else epochPublishedState(scope, host, VisibleScreenSharing, emptyList(), host.observe { graph ->
        graph.nextTimerWriter.pendingStopChanges.map {
            graph.nextTimerWriter.pendingMetricStops().filter { stop ->
                if (stop.goalPending) stop.goal != null || stop.legacy != null
                else stop.metricStage == "pending" || stop.metricStage == "saved"
            }
        }
    }.map { frame ->
        DatabaseEpochValue(frame.value.map { PageTimerStop(it, frame.publication) }, frame.publication)
    })

    suspend fun open(entry: PageTimerStop) {
        requireNotNull(host).withSourceGraph(entry.publication) { graph ->
            val selected = entry.stop
            val writer = graph.nextTimerWriter
            val current = writer.pendingMetricStops(selected.habitId).singleOrNull { it.sessionUuid == selected.sessionUuid &&
                it.habitUuid == selected.habitUuid && it.stopSequence == selected.stopSequence &&
                it.goalPending == selected.goalPending && it.metricStage == selected.metricStage } ?: return@withSourceGraph
            if (!current.goalPending) {
                metrics.showTimerStopEntry(current.habitId, current.sessionUuid)
                return@withSourceGraph
            }
            val claim = current.goal
            val legacy = current.legacy
            val progress = if (claim != null) writer.goalDisplay(claim).progress
                else graph.legacyWidgetFactWorkflow.goalDisplay(requireNotNull(legacy)).progress
            val intent = GoalCompletionActivity.createIntent(context, current.habitId, current.habit.name, progress,
                requireNotNull(current.habit.targetCycles), legacyIdentity = legacy, timerCompletion = claim,
                timerOrigin = TimerStopOrigin.valueOf(current.origin), stopSessionUuid = current.sessionUuid)
            if (entry.publication.isCurrentInMemory()) context.startActivity(intent)
        }
    }
}
