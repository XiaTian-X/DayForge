package com.dayforge.data.repository

import com.dayforge.data.local.entity.HabitEntity
import com.dayforge.data.local.entity.TimeLogDayAllocationEntity
import com.dayforge.domain.model.ChallengeGrowth
import com.dayforge.domain.model.TimerHistory
import com.dayforge.domain.service.FailureCheckerUtils
import com.dayforge.domain.service.StrictFailureState
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.concurrent.atomic.AtomicBoolean
import com.dayforge.domain.model.ActiveTimerState
import com.dayforge.domain.model.TimerActionAuthority

internal class TimerTerminalFeedback(val source: TimerActionAuthority?, val legacy: LegacyWidgetTimerClaim?,
    val sessionUuid: String, val sequence: Int, val outcome: Outcome, val growth: TimerGrowthEvidence? = null) {
    // The terminal is multicast. Its receipt belongs to every observer, its optional gesture to one.
    private val growthTaken = AtomicBoolean()
    fun claimGrowth(): Boolean = growth != null && outcome is Saved && growthTaken.compareAndSet(false, true)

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

internal sealed interface TimerGrowthEvidence

// DurationDayAllocator persists the instant at the start of the business day
// in the recorded zone. An epoch-day count is not an allocation timestamp.
private fun TimeLogDayAllocationEntity.verifiedDay(): LocalDate? {
    val recorded = try { ZoneId.of(timezone) } catch (_: java.time.DateTimeException) { return null }
    val start = Instant.ofEpochMilli(localDateEpoch)
    val day = start.atZone(recorded).toLocalDate()
    return day.takeIf { it.toString() == localDate && it.atStartOfDay(recorded).toInstant() == start }
}

/** Only this session's day allocation. It cannot claim a milestone until both
 * published parent rosters corroborate the exact change in settled millis. */
internal class TimerDayContribution private constructor(
    val habit: HabitEntity, val today: LocalDate, val zone: ZoneId, val millis: Long
) : TimerGrowthEvidence {
    companion object {
        fun from(habit: HabitEntity, source: TimerActionAuthority,
            allocations: List<TimeLogDayAllocationEntity>, zone: ZoneId): TimerDayContribution? {
            if (!habit.isActive || habit.habitType != com.dayforge.data.model.HabitType.TIMER ||
                habit.appearance == null || habit.completionPolicy != "recurring" ||
                habit.parentHabitId == null || habit.targetCycles != null || habit.targetValue <= 0 ||
                habit.uuid != source.habitUuid || source.sessionUuid == null ||
                zone != ZoneId.systemDefault()) return null
            val today = LocalDate.now(zone)
            val part = allocations.singleOrNull { it.localDate == today.toString() } ?: return null
            if (part.sessionUuid != source.sessionUuid || part.habitId != habit.id ||
                part.timezone != zone.id || part.verifiedDay() != today || part.durationMillis <= 0) return null
            return TimerDayContribution(habit, today, zone, part.durationMillis)
        }
    }
}

/** Derived from the very same audited Stop and daily totals used by the goal check.
 * Never let the total seconds in a Stop stand in for a qualified day. */
internal data class TimerGrowthProof(val after: ChallengeGrowth, val contributedDays: Int, val qualifiedToday: Boolean,
    val todayContribution: Long? = null) : TimerGrowthEvidence {
    companion object {
        fun from(habit: HabitEntity, source: TimerActionAuthority, history: TimerHistory,
            allocations: List<TimeLogDayAllocationEntity>, zone: ZoneId): TimerGrowthProof? {
            val head = history.roundHead ?: return null
            if (head != source.challengeHead || head.activityUuid != habit.uuid || source.habitUuid != habit.uuid ||
                source.challengeContract != 1 || source.sessionUuid == null || !habit.isActive ||
                habit.habitType != com.dayforge.data.model.HabitType.TIMER ||
                (habit.targetCycles ?: 0) <= 0 || history.targetSeconds != habit.targetValue.toLong() * 60 ||
                history.targetSeconds <= 0 || zone != ZoneId.systemDefault() || history.today != LocalDate.now(zone) ||
                FailureCheckerUtils.timerFailure(habit, history) != StrictFailureState.NOT_FAILED) return null
            val days = mutableSetOf<LocalDate>()
            var crossed = 0
            var todayContribution: Long? = null
            for (part in allocations) {
                val date = part.verifiedDay() ?: return null
                val total = history.completedMillis[date] ?: return null
                if (part.sessionUuid != source.sessionUuid || part.habitId != habit.id ||
                    part.durationMillis !in 1..total || !days.add(date)) return null
                if (total / 1_000 >= history.targetSeconds && (total - part.durationMillis) / 1_000 < history.targetSeconds) {
                    crossed++
                    if (date == history.today) todayContribution = part.durationMillis
                }
            }
            if (crossed == 0) return null
            val after = ChallengeGrowth(habit, head, history.qualifiedDates.size, false, history.today, zone.id)
            return if (after.current(habit)) TimerGrowthProof(after, crossed, todayContribution != null, todayContribution) else null
        }
    }
}
