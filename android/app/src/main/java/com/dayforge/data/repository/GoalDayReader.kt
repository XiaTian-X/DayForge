package com.dayforge.data.repository

import com.dayforge.data.local.HabitDatabase
import com.dayforge.data.local.TokenManager
import com.dayforge.data.local.entity.HabitEntity
import com.dayforge.data.model.HabitType
import com.dayforge.domain.model.TodayMember
import com.dayforge.domain.model.CheckDisplayProjection
import com.dayforge.domain.model.CountHistory
import com.dayforge.domain.service.AccountSessionCoordinator
import com.dayforge.domain.service.StrictFailureState
import java.time.ZonedDateTime
import javax.inject.Inject

/** One parent's visible roster and every recurring child's original display input in
 * one account-owned read transaction. Invalidations and equal row counts alone cannot
 * distinguish a replacement, a new round, or an undo that happened between two reads. */
class GoalDayReader @Inject constructor(
    private val database: HabitDatabase,
    private val tokens: TokenManager,
    private val sessions: AccountSessionCoordinator,
    private val replica: ReplicaPresentationRepository,
    private val counts: CountHistoryReader,
    private val checks: CheckHistoryReader,
    private val timers: NextTimerWriter
) {
    internal suspend fun read(parent: HabitEntity, children: List<HabitEntity>): GoalDayFrame? {
        if (parent.habitType != HabitType.GOAL || parent.appearance == null ||
            children.any { it.parentHabitId != parent.uuid || it.appearance == null ||
                it.habitType == HabitType.GOAL || it.completionPolicy !in setOf("recurring", "one_and_done") } ||
            children.distinctBy { it.uuid }.size != children.size) return null
        val recurring = children.filter { it.completionPolicy == "recurring" }
        val timer = recurring.firstOrNull { it.habitType == HabitType.TIMER }
        return sessions.exclusive(AccountSessionCoordinator.Work.FACT_HISTORY_READ) {
            if (!replica.isOpenWhileAccountLocked()) return@exclusive null
            val dao = database.habitDao()
            // As in statusDisplaySnapshot, do not prepare a timer proof for a stale row.
            if (timer != null && dao.getVisibleHabitById(timer.id) != timer) return@exclusive null
            RecurringDisplayReadScope.withSnapshotWhileAccountLocked<GoalDayFrame?>(
                database, tokens, sessions, onMissingAccess = { null },
                prepareCountProof = recurring.isNotEmpty(), prepareTimerProofFor = timer
            ) { scope ->
                val (access, rounds) = scope.borrow(database, tokens)
                val registered = rounds?.access ?: tokens.localSyncAccess()
                check(registered == null || registered.session == access.session &&
                    registered.deviceId == access.capturedDeviceId && registered.capabilities == access.capabilities) {
                    "RECURRING_READ_SESSION_CHANGED"
                }
                if (access.capabilities?.contains("sync.read") == false ||
                    dao.getVisibleHabitById(parent.id) != parent ||
                    dao.getVisibleChildrenByParentUuidOnce(parent.uuid).toSet() != children.toSet())
                    return@withSnapshotWhileAccountLocked null

                val time = ZonedDateTime.now()
                val date = time.toLocalDate()
                val countRows = mutableMapOf<Long, CountHistory>()
                val checkRows = mutableMapOf<Long, CheckDisplayProjection>()
                val timerRows = mutableMapOf<Long, WidgetTimerDisplaySnapshot?>()
                for (row in recurring) when (row.habitType) {
                    HabitType.COUNTING -> countRows[row.id] = counts.readInTransaction(row, date, scope)
                    HabitType.CHECK_IN -> checkRows[row.id] =
                        checks.readProjectionInTransaction(row, date, time.zone, scope, time.toInstant().toEpochMilli())
                    HabitType.TIMER -> timerRows[row.id] = timers.readDisplaySnapshotInTransaction(row, false, scope)
                    HabitType.GOAL -> return@withSnapshotWhileAccountLocked null
                }
                check(tokens.isCurrentDisplayReadAuthority(access, registered)) { "RECURRING_READ_SESSION_CHANGED" }
                GoalDayFrame(time, countRows, checkRows, timerRows, tracksRounds = rounds != null)
            }
        }
    }
}

internal class GoalDayFrame(
    val time: ZonedDateTime,
    val counts: Map<Long, CountHistory>,
    val checks: Map<Long, CheckDisplayProjection>,
    val timers: Map<Long, WidgetTimerDisplaySnapshot?>,
    val tracksRounds: Boolean
) {
    /** Null for an undecidable recurring member. A missing timer or unknown rule must
     * never turn a partial roster into an apparently empty or fully completed one. */
    fun verifiedMember(child: HabitEntity, eligible: Boolean, completed: Boolean): TodayMember? {
        if (child.completionPolicy == "one_and_done") return TodayMember(child, null, false, false)
        val today = time.toLocalDate()
        val head = when (child.habitType) {
            HabitType.COUNTING -> {
                val history = counts[child.id] ?: return null
                if (history.today != today || history.todayPolicy == null || history.completedToday != completed) return null
                history.roundHead
            }
            HabitType.CHECK_IN -> {
                val check = checks[child.id] ?: return null
                if (check.today != today || check.zoneId != time.zone.id || check.completedToday != completed) return null
                check.roundHead
            }
            HabitType.TIMER -> {
                val snapshot = timers[child.id] ?: return null
                val timer = snapshot.projection
                if (snapshot.habit != child || timer.today != today || timer.zoneId != time.zone.id ||
                    timer.failure == StrictFailureState.AWAITING_TIMER_SETTLEMENT || timer.completedToday != completed ||
                    timer.targetSeconds != child.targetValue.toLong() * 60L) return null
                timer.roundHead
            }
            HabitType.GOAL -> return null
        }
        // A verified ordinary replica has no round. Only the snapshot determines this,
        // never a missing activity or an absent head in a challenge-enabled replica.
        if (tracksRounds != (head != null) || head != null && head.activityUuid != child.uuid) return null
        return TodayMember(child, head, eligible, completed, counts[child.id]?.todayPolicy,
            timers[child.id]?.projection?.todayMillis)
    }
}
