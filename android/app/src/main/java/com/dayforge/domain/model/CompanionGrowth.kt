package com.dayforge.domain.model

import com.dayforge.data.local.entity.HabitEntity
import com.dayforge.data.model.HabitType
import com.dayforge.domain.service.StrictFailureState
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZonedDateTime

// A committed fact may update these two display caches in the same write.
internal fun HabitEntity.sameGrowthPlan(other: HabitEntity): Boolean =
    this == other || copy(activityRate = other.activityRate, activityRateUpdatedAt = other.activityRateUpdatedAt) == other

/** Ephemeral reading of one card, never a completion receipt or an award. */
@ConsistentCopyVisibility
data class ChallengeGrowth internal constructor(
    private val source: HabitEntity,
    val roundHead: ChallengeRoundHead,
    val days: Int,
    val failed: Boolean,
    val today: LocalDate = LocalDate.now(),
    val zoneId: String = ZoneId.systemDefault().id
) {
    val uuid: String get() = source.uuid
    val target: Int = requireNotNull(source.targetCycles)

    fun current(habit: HabitEntity): Boolean = source.sameGrowthPlan(habit) && source.supportsChallenge(roundHead, days) &&
        isCurrentDay(today, zoneId)
}

/** The roster is part of the answer's identity, even if two totals happen to match. */
internal data class TodayMember(val habit: HabitEntity, val roundHead: ChallengeRoundHead?,
    val eligible: Boolean, val completed: Boolean, val countPolicy: CountDayPolicy? = null,
    val timerMillis: Long? = null)

@ConsistentCopyVisibility
data class TodayGrowth internal constructor(
    private val source: HabitEntity,
    val done: Int,
    val total: Int,
    val today: LocalDate = LocalDate.now(),
    val zoneId: String = ZoneId.systemDefault().id,
    private val roster: List<TodayMember> = emptyList()
) {
    val uuid: String get() = source.uuid
    fun current(habit: HabitEntity): Boolean = source.sameGrowthPlan(habit) && source.habitType == HabitType.GOAL &&
        source.appearance != null && done in 0..total && isCurrentDay(today, zoneId)

    /** Both publications must contain exactly the same roster, effects and plans,
     * except that this one eligible child has now completed its business day. */
    internal fun turnedPage(after: TodayGrowth, child: HabitEntity, head: ChallengeRoundHead?,
        timerContribution: Long? = null): Boolean {
        if (!current(source) || !after.current(source) || !source.isActive || source.goalSuccess != null ||
            today != after.today || zoneId != after.zoneId || child.parentHabitId != uuid ||
            done >= total || after.done != done + 1 || after.total != total || roster.size != after.roster.size) return false
        val previous = roster.singleOrNull { it.habit.uuid == child.uuid } ?: return false
        if (!previous.eligible || previous.completed || previous.roundHead != head || !previous.habit.sameGrowthPlan(child) ||
            roster.count { it.eligible } != total || roster.count { it.eligible && it.completed } != done) return false
        val next = after.roster.associateBy { it.habit.uuid }
        val timer = child.habitType == HabitType.TIMER
        if (timer) {
            val prior = previous.timerMillis ?: return false
            val current = next[child.uuid]?.timerMillis ?: return false
            val threshold = child.targetValue.toLong() * 60_000L
            if (prior < 0 || prior >= threshold || current < threshold || current - prior != timerContribution)
                return false
        }
        return next.size == roster.size && roster.distinctBy { it.habit.uuid }.size == roster.size &&
            roster.all { member ->
                val now = next[member.habit.uuid] ?: return@all false
                member.habit.sameGrowthPlan(now.habit) &&
                    now == member.copy(habit = now.habit, completed = member == previous || member.completed,
                        timerMillis = if (timer && member == previous) now.timerMillis else member.timerMillis)
            }
    }
}

private fun isCurrentDay(today: LocalDate, zoneId: String): Boolean {
    val now = ZonedDateTime.now()
    return now.zone.id == zoneId && now.toLocalDate() == today
}

private fun HabitEntity.supportsChallenge(head: ChallengeRoundHead, days: Int) =
    appearance != null && habitType != HabitType.GOAL && completionPolicy == "recurring" &&
        (targetCycles ?: 0) > 0 && head.activityUuid == uuid && days >= 0

private fun HabitEntity.challenge(head: ChallengeRoundHead?, days: Int, failed: Boolean,
    today: LocalDate, zoneId: String): ChallengeGrowth? =
    if (head != null && supportsChallenge(head, days)) ChallengeGrowth(this, head, days, failed, today, zoneId)
    else null

internal fun CountDisplayProjection.challengeFor(row: HabitEntity): ChallengeGrowth? =
    if (row.habitType != HabitType.COUNTING || todayPolicy == null) null
    else row.challenge(roundHead, qualifiedDayCount, hasFailed, today, zoneId)

internal fun CountSummary.challengeFor(row: HabitEntity, zone: ZoneId, failed: Boolean): ChallengeGrowth? =
    if (row.habitType != HabitType.COUNTING || todayPolicy == null) null
    else row.challenge(roundHead, qualifiedDates.size, failed, today, zone.id)

internal fun CheckDisplayProjection.challengeFor(row: HabitEntity): ChallengeGrowth? =
    if (row.habitType != HabitType.CHECK_IN) null
    else row.challenge(roundHead, qualifiedDayCount, hasFailed, today, zoneId)

internal fun CheckHistory.challengeFor(row: HabitEntity, zone: ZoneId, failed: Boolean): ChallengeGrowth? =
    if (row.habitType != HabitType.CHECK_IN) null
    else row.challenge(roundHead, qualifiedDates.size, failed, today, zone.id)

// The active control can belong to a different birth round. Only the settled projection
// supplies the displayed head and the count at the current plan's daily threshold.
internal fun TimerDisplayProjection.challengeFor(row: HabitEntity): ChallengeGrowth? =
    if (row.habitType != HabitType.TIMER || failure == StrictFailureState.AWAITING_TIMER_SETTLEMENT ||
        targetSeconds != row.targetValue.toLong() * 60L) null
    else row.challenge(roundHead, qualifiedDayCount, hasFailed, today, zoneId)
