package com.dayforge.ui.screens.nested

import com.dayforge.data.local.dao.CompletionDao
import com.dayforge.data.local.businessDate
import com.dayforge.data.local.dao.HabitDao
import com.dayforge.data.local.dao.TimeLogDao
import com.dayforge.data.local.entity.CompletionEntity
import com.dayforge.data.local.entity.HabitEntity
import com.dayforge.data.model.HabitType
import com.dayforge.data.repository.GoalDayFrame
import com.dayforge.data.repository.GoalDayReader
import com.dayforge.domain.model.TodayGrowth
import com.dayforge.domain.model.challengeFor
import com.dayforge.domain.service.FailureChecker
import com.dayforge.domain.service.ScheduleValidator
import com.dayforge.domain.service.StreakCalculator
import com.dayforge.util.DateTimeUtils
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.temporal.ChronoUnit
import javax.inject.Inject

/**
 * Builds the nested-screen read model from persisted habits and completion facts.
 *
 * Keeping this projection outside the ViewModel makes its database reads and business-stat
 * calculations one replaceable boundary while preserving the existing observable UI model.
 */
class NestedHabitTreeBuilder @Inject constructor(
    private val habitDao: HabitDao,
    private val completionDao: CompletionDao,
    private val timeLogDao: TimeLogDao,
    private val failureChecker: FailureChecker,
    private val oneTimeRepository: com.dayforge.data.repository.OneTimeRepository? = null,
    private val timerWriter: com.dayforge.data.repository.NextTimerWriter? = null,
    private val countHistoryReader: com.dayforge.data.repository.CountHistoryReader? = null,
    private val checkHistoryReader: com.dayforge.data.repository.CheckHistoryReader? = null,
    private val countActions: com.dayforge.data.repository.CountActionReader? = null,
    private val goalDayReader: GoalDayReader? = null
) {

    suspend fun build(
        topLevelHabits: List<HabitEntity>,
        completions: List<CompletionEntity>
    ): List<ParentHabitWithChildren> = topLevelHabits.map { parentHabit ->
        val children = withContext(Dispatchers.IO) {
            habitDao.getChildrenByParentUuid(parentHabit.uuid).first()
        }
        val frame = goalDayReader?.read(parentHabit, children)
        val childrenWithStats = children.map { child ->
            calculateChildStats(child, completions, frame)
        }
        val sortedChildren = childrenWithStats.sortedByDescending {
            it.habit.isActive && it.isCheckInAllowed
        }
        val checkInAllowedChildren = sortedChildren.filter {
            it.habit.completionPolicy != "one_and_done" && it.isCheckInAllowed && !it.isGoalCompleted && !it.hasFailed
        }
        val parentIsCheckInAllowed = ScheduleValidator.isCheckInAllowedToday(
            parentHabit.schedule,
            parentHabit.createdAt
        )
        val parentNextCheckInDate = if (parentIsCheckInAllowed) {
            null
        } else {
            ScheduleValidator.getNextCheckInDate(parentHabit.schedule, parentHabit.createdAt)
        }
        val dayProgress = if (parentHabit.habitType == HabitType.GOAL) {
            val creationDate = Instant.ofEpochMilli(parentHabit.createdAt)
                .atZone(ZoneId.systemDefault())
                .toLocalDate()
            ChronoUnit.DAYS.between(creationDate, LocalDate.now()).toInt() + 1
        } else {
            0
        }

        val completed = checkInAllowedChildren.count { it.completedToday }
        ParentHabitWithChildren(
            habit = parentHabit,
            children = sortedChildren,
            completedChildren = completed,
            totalChildren = checkInAllowedChildren.size,
            totalChildrenIncludingNonCheckInDays = sortedChildren.size,
            isCheckInAllowed = parentIsCheckInAllowed,
            nextCheckInDate = parentNextCheckInDate,
            dayProgress = dayProgress,
            todayGrowth = frame?.workPage(parentHabit, sortedChildren, checkInAllowedChildren, completed)
        )
    }
        .filter { it.habit.habitType == HabitType.GOAL || it.totalChildren > 0 }
        .sortedByDescending { it.habit.isActive && it.isCheckInAllowed }

    private fun GoalDayFrame.workPage(parent: HabitEntity, children: List<ChildHabitWithStats>,
        eligible: List<ChildHabitWithStats>, done: Int): TodayGrowth? {
        val eligibleIds = eligible.mapTo(hashSetOf()) { it.habit.uuid }
        val roster = children.map { stats ->
            val child = stats.habit
            if (child.completionPolicy != "one_and_done") {
                // The card's original schedule calculation samples today's clock. Only
                // combine results when it agrees with this parent snapshot's date and zone.
                if (stats.isCheckInAllowed != ScheduleValidator.isCheckInAllowedOnDate(
                        child.schedule, child.createdAt, time.toLocalDate(), time.zone)) return null
            }
            verifiedMember(child, child.uuid in eligibleIds, stats.completedToday) ?: return null
        }
        return TodayGrowth(parent, done, eligible.size, time.toLocalDate(), time.zone.id, roster)
            .takeIf { it.current(parent) }
    }

    private suspend fun calculateChildStats(
        child: HabitEntity,
        completions: List<CompletionEntity>,
        frame: GoalDayFrame?
    ): ChildHabitWithStats {
        if (child.completionPolicy == "one_and_done") {
            val status = requireNotNull(oneTimeRepository).read(child.id, child.uuid)
            return ChildHabitWithStats(child, completedToday = false, todayCount = 0,
                lastCompletionId = status.completionId, currentStreak = 0, bestStreak = 0,
                isCheckInAllowed = true, oneTimeStatus = status)
        }
        if (child.habitType == HabitType.COUNTING && child.appearance != null) {
            val zone = frame?.time?.zone ?: ZoneId.systemDefault()
            val history = frame?.counts?.getValue(child.id)
                ?: requireNotNull(countHistoryReader) { "COUNT_READER_REQUIRED" }.read(child)
            val allowed = ScheduleValidator.isCheckInAllowedToday(child.schedule, child.createdAt)
            val failed = com.dayforge.domain.service.FailureCheckerUtils.countHasFailed(child, history)
            return ChildHabitWithStats(child, history.completedToday,
                history.todayQuantity.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
                history.completions.filter { it.recordedLocalDate == history.today.toString() }.maxByOrNull { it.id }?.id,
                StreakCalculator.currentFromBusinessDates(history.qualifiedDates, history.today),
                StreakCalculator.bestFromBusinessDates(history.qualifiedDates),
                activityRate = com.dayforge.domain.service.ActivityRateCalculator.calculate(child.schedule, child.createdAt,
                    history.completions.map { it.businessDate }),
                isCheckInAllowed = allowed && history.todayPolicy != null,
                nextCheckInDate = if (allowed) null else ScheduleValidator.getNextCheckInDate(child.schedule, child.createdAt),
                targetProgress = if (child.targetCycles == null) 0 else history.qualifiedDates.size,
                hasFailed = failed, countHistory = history,
                challengeGrowth = history.summary.challengeFor(child, zone, failed))
        }
        if (child.habitType == HabitType.CHECK_IN && child.appearance != null) {
            val reader = requireNotNull(checkHistoryReader) { "CHECK_READER_REQUIRED" }
            val time = java.time.ZonedDateTime.now()
            val projection = frame?.checks?.getValue(child.id)
                ?: reader.readProjection(child, time.toLocalDate(), time.zone, time.toInstant().toEpochMilli())
            // The old activity-rate helper samples its current day/zone after the read. Its window
            // depends on that day, not the sub-day instant; crossing that boundary retains the full path.
            if (projection.today == DateTimeUtils.today() && projection.zoneId == ZoneId.systemDefault().id) {
                val card = requireNotNull(projection.card)
                val allowed = ScheduleValidator.isCheckInAllowedToday(child.schedule, child.createdAt)
                return ChildHabitWithStats(child, projection.completedToday,
                    projection.todayQuantity.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(), projection.todayLatestCompletionId,
                    card.currentStreak, card.bestStreak, activityRate = card.activityRate, isCheckInAllowed = allowed,
                    nextCheckInDate = if (allowed) null else ScheduleValidator.getNextCheckInDate(child.schedule, child.createdAt),
                    targetProgress = if (child.targetCycles == null) 0 else projection.qualifiedDayCount,
                    hasFailed = projection.hasFailed, checkActionIdentity = projection.actionIdentity,
                    challengeGrowth = projection.challengeFor(child))
            }
            val history = reader.read(child, projection.today)
            val allowed = ScheduleValidator.isCheckInAllowedToday(child.schedule, child.createdAt)
            return ChildHabitWithStats(child, history.completedToday,
                history.todayQuantity.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
                history.todayCompletions.maxByOrNull { it.id }?.id,
                StreakCalculator.currentFromBusinessDates(history.qualifiedDates, history.today),
                StreakCalculator.bestFromBusinessDates(history.qualifiedDates),
                activityRate = com.dayforge.domain.service.ActivityRateCalculator.calculate(child.schedule, child.createdAt,
                    history.qualifiedDates.toList()), isCheckInAllowed = allowed,
                nextCheckInDate = if (allowed) null else ScheduleValidator.getNextCheckInDate(child.schedule, child.createdAt),
                targetProgress = if (child.targetCycles == null) 0 else history.qualifiedDates.size,
                hasFailed = com.dayforge.domain.service.FailureCheckerUtils.checkHasFailed(child, history),
                checkActionIdentity = history.actionIdentity)
        }
        if (child.habitType == HabitType.TIMER && child.appearance != null) {
            val writer = requireNotNull(timerWriter)
            val display = (if (frame == null) writer.statusDisplaySnapshot(child) else frame.timers.getValue(child.id))
                ?: return ChildHabitWithStats(child, false, 0, null, 0, 0, isCheckInAllowed = false)
            val projection = display.projection
            if (projection.today == DateTimeUtils.today() && projection.zoneId == ZoneId.systemDefault().id) {
                val allowed = ScheduleValidator.isCheckInAllowedToday(child.schedule, child.createdAt)
                return ChildHabitWithStats(child, projection.completedToday,
                    projection.todaySeconds.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(), null,
                    projection.currentStreak, projection.bestStreak, activityRate = projection.activityRate,
                    isCheckInAllowed = allowed,
                    nextCheckInDate = if (allowed) null else ScheduleValidator.getNextCheckInDate(child.schedule, child.createdAt),
                    targetProgress = if (child.targetCycles == null) 0 else projection.qualifiedDayCount,
                    hasFailed = projection.hasFailed, timerAuthority = display.authority,
                    challengeGrowth = projection.challengeFor(child))
            }
            // Preserve the original complete calculation if the read crossed a day/zone boundary.
            val snapshot = writer.statusSnapshot(child)
                ?: return ChildHabitWithStats(child, false, 0, null, 0, 0, isCheckInAllowed = false)
            val history = snapshot.history
            val allowed = ScheduleValidator.isCheckInAllowedToday(child.schedule, child.createdAt)
            return ChildHabitWithStats(child, history.completedToday,
                history.todaySeconds.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(), null,
                StreakCalculator.currentFromBusinessDates(history.qualifiedDates, history.today),
                StreakCalculator.bestFromBusinessDates(history.qualifiedDates),
                activityRate = com.dayforge.domain.service.ActivityRateCalculator.calculate(child.schedule, child.createdAt, history.qualifiedDates.toList()),
                isCheckInAllowed = allowed,
                nextCheckInDate = if (allowed) null else ScheduleValidator.getNextCheckInDate(child.schedule, child.createdAt),
                targetProgress = if (child.targetCycles == null) 0 else history.qualifiedDates.size,
                hasFailed = com.dayforge.domain.service.FailureCheckerUtils.timerFailure(child, history) == com.dayforge.domain.service.StrictFailureState.FAILED,
                timerAuthority = snapshot.authority)
        }
        val habitCompletions = completions.filter { it.habitId == child.id }
        val today = DateTimeUtils.today().toString()
        val todayCompletions = habitCompletions.filter { it.recordedLocalDate == today }

        val (todayCount, currentStreak, bestStreak) = if (child.habitType == HabitType.TIMER) {
            val allTimeLogs = withContext(Dispatchers.IO) {
                timeLogDao.getAllTimeLogsForHabit(child.id)
            }
            val todayStart = DateTimeUtils.startOfDayMillis()
            val todayEnd = DateTimeUtils.startOfNextDayMillis(todayStart)
            val todayLogs = allTimeLogs.filter { it.date in todayStart until todayEnd }
            val targetSeconds = child.targetValue * 60
            val completedDates = allTimeLogs
                .groupBy { it.date }
                .filter { (_, logs) -> logs.sumOf { it.durationSeconds } >= targetSeconds }
                .keys
                .toList()

            Triple(
                todayLogs.sumOf { it.durationSeconds },
                StreakCalculator.calculateCurrentStreakFromDates(completedDates),
                StreakCalculator.calculateBestStreakFromDates(completedDates)
            )
        } else {
            Triple(
                todayCompletions.sumOf { it.value },
                StreakCalculator.calculateCurrentStreak(habitCompletions),
                StreakCalculator.calculateBestStreak(habitCompletions)
            )
        }

        val isCheckInAllowed = ScheduleValidator.isCheckInAllowedToday(
            child.schedule,
            child.createdAt
        )
        val targetProgress = if (child.targetCycles == null) {
            0
        } else {
            withContext(Dispatchers.IO) {
                if (child.habitType == HabitType.TIMER) {
                    timeLogDao.getDistinctDayCount(child.id)
                } else {
                    completionDao.getDistinctDayCount(child.id)
                }
            }
        }
        val hasFailed = if (child.targetCycles == null) {
            false
        } else {
            withContext(Dispatchers.IO) {
                val firstCompletionDate = if (child.habitType == HabitType.TIMER) {
                    timeLogDao.getFirstTimeLogDate(child.id)?.let {
                        Instant.ofEpochMilli(it).atZone(ZoneId.systemDefault()).toLocalDate()
                    }
                } else {
                    completionDao.getFirstCompletionDate(child.id)
                }
                failureChecker.hasFailed(child, firstCompletionDate)
            }
        }

        return ChildHabitWithStats(
            habit = child,
            completedToday = when (child.habitType) {
                HabitType.CHECK_IN -> todayCount > 0
                HabitType.COUNTING -> todayCount >= child.targetValue
                HabitType.TIMER -> todayCount >= child.targetValue * 60
                HabitType.GOAL -> false
            },
            todayCount = todayCount,
            lastCompletionId = todayCompletions.maxByOrNull { it.id }?.id,
            currentStreak = currentStreak,
            bestStreak = bestStreak,
            activityRate = child.activityRate,
            isCheckInAllowed = isCheckInAllowed,
            nextCheckInDate = if (isCheckInAllowed) {
                null
            } else {
                ScheduleValidator.getNextCheckInDate(child.schedule, child.createdAt)
            },
            targetProgress = targetProgress,
            hasFailed = hasFailed,
            countActionIdentity = if (child.habitType == HabitType.COUNTING && child.appearance == null)
                countActions?.legacy(child) else null,
            timerAuthority = if (child.habitType == HabitType.TIMER && child.appearance != null)
                requireNotNull(timerWriter).capture(child.id, child) else null
        )
    }
}
