package com.dayforge.data.repository

import com.dayforge.domain.model.ActiveTimerState
import com.dayforge.domain.model.TimerActionAuthority

internal class TimerTerminalFeedback(val source: TimerActionAuthority?, val legacy: LegacyWidgetTimerClaim?,
    val sessionUuid: String, val sequence: Int, val outcome: Outcome) {
    sealed interface Outcome
    data class Saved(val seconds: Int) : Outcome
    data object Abandoned : Outcome
    data object Unknown : Outcome

    fun matches(active: ActiveTimerState): Boolean {
        val typed = source
        if (typed != null) return typed == active.authority && typed.sessionUuid == sessionUuid && typed.nextSequence == sequence
        val original = legacy ?: return false
        return original == active.legacyClaim && original.sessionUuid == sessionUuid && original.nextSequence == sequence
    }
}
