package com.dayforge.data.repository

import com.dayforge.data.local.entity.HabitEntity
import com.dayforge.data.local.entity.TimerMetricStopEntity
import com.dayforge.domain.model.TimerActionAuthority
import kotlinx.serialization.Serializable

/** Read from a specific local STOP under the current owner. Rechecked before every write. */
class TimerMetricStop internal constructor(
    internal val row: TimerMetricStopEntity,
    val habit: HabitEntity,
    val source: TimerActionAuthority?,
    val legacy: LegacyWidgetRestartClaim?,
    val goal: TimerCompletionFollowUpClaim?
) {
    internal val ownerSession get() = com.dayforge.data.local.LocalDataSession(
        com.dayforge.data.local.AuthenticationSession(row.accountId, row.authenticationGeneration), row.serverInstanceId, row.syncEpoch)
    internal val supportsNeverAsk get() = ownerSession.supportsHabitPreferences(habitUuid)
    val sessionUuid get() = row.sessionUuid
    val habitId get() = habit.id
    val habitUuid get() = row.habitUuid
    val stopSequence get() = row.stopSequence
    val stoppedAt get() = row.stoppedAt
    val goalPending get() = row.goalStage == "pending"
    internal val needsLegacyGoalReview get() = goalPending && goal == null && legacy == null && source == null
    val origin get() = row.origin
    val metricStage get() = row.metricStage
}

@Serializable
internal data class StopMetricSubmission(val entries: List<Entry>, val neverAskAgain: Boolean) {
    @Serializable
    data class Entry(val metricUuid: String, val observationUuid: String, val name: String,
        val value: Double, val unit: String, val note: String)
}

internal enum class LegacyTimerGoalReview { READY, ORIGINAL_PLAN_UNAVAILABLE, EDITOR_REQUIRED, PREVIOUS_LOGIN }

/** Read-only history. It carries neither the prior writer's token nor its submitted metrics. */
internal data class HistoricalTimerStop(val sessionUuid: String, val habitId: Long, val habitUuid: String,
    val name: String, val stoppedAt: Long)
