package com.dayforge.data.repository

import androidx.room.withTransaction
import com.dayforge.data.local.HabitDatabase
import com.dayforge.data.local.LocalCoreWriteAccess
import com.dayforge.data.local.LocalReplicaIdentity
import com.dayforge.data.local.TokenManager
import com.dayforge.data.local.entity.HabitEntity
import com.dayforge.data.local.entity.TimerCommandEntity
import com.dayforge.data.local.entity.TimerMetricStopEntity
import com.dayforge.data.model.HabitType
import com.dayforge.domain.model.TimerActionAuthority
import com.dayforge.domain.model.TimerStopOrigin
import com.dayforge.domain.service.AccountSessionCoordinator
import kotlinx.coroutines.flow.first
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/** All callers of the transaction functions hold the original writer's account lock. */
internal class TimerMetricStopStore(private val db: HabitDatabase, private val tokens: TokenManager,
    private val sessions: AccountSessionCoordinator, private val history: TimerHistoryReader,
    private val replica: ReplicaPresentationRepository, private val preferences: com.dayforge.data.local.PreferencesManager?) {
    private val dao get() = db.timerMetricStopDao()

    private data class Owner(val session: com.dayforge.data.local.LocalDataSession, val device: String?,
        val append: Boolean, val core: LocalCoreWriteAccess?, val opaque: com.dayforge.data.local.LocalOpaqueMetricAccess?)
    private suspend fun owner(): Owner? {
        tokens.localCoreWriteAccess()?.let { return Owner(it.session, it.capturedDeviceId,
            it.capabilities == null || "facts.append" in it.capabilities, it, null) }
        return tokens.localOpaqueMetricAccess()?.let { Owner(it.facts.session, it.deviceId, it.facts.canAppend, null, it) }
    }

    suspend fun capture(habitId: Long, stop: TimerCommandEntity, source: TimerActionAuthority?,
        widget: LegacyWidgetTimerClaim?, origin: TimerStopOrigin, observeGrowth: Boolean = false): TimerGrowthEvidence? {
        check(db.inTransaction() && stop.commandType == "stop")
        val habit = requireNotNull(db.habitDao().getHabitById(habitId))
        val log = requireNotNull(db.timeLogDao().getTimeLogByUuid(stop.sessionUuid))
        check(log.habitId == habitId && log.endTime == stop.occurredAt && !log.isPaused &&
            log.timerNextCommandSequence == stop.sequence + 1 && habit.habitType == HabitType.TIMER)
        val access = requireNotNull(owner()) { "TIMER_FOLLOW_UP_STALE_ACCOUNT" }
        val storage = LocalReplicaIdentity.readInTransaction(db)
        val legacy = if (source == null) widget?.identity ?: access.core?.let { LegacyWidgetRestartClaim.displayed(habit, it, storage) } else null
        if (source != null) check(source.session() == access.session && source.deviceId == access.device &&
            source.storageId == storage && source.sessionUuid == stop.sessionUuid && source.nextSequence == stop.sequence)
        if (legacy != null) check(legacy.session() == access.session && legacy.deviceId == access.device &&
            legacy.storageId == storage && legacy.habitUuid == habit.uuid)
        val zone = java.time.ZoneId.systemDefault()
        val settled = if (habit.targetCycles != null && source != null) history.completedInTransaction(habit, source) else null
        val goal = if (habit.targetCycles == null) false else {
            val progress = settled?.qualifiedDates?.size
                ?: db.timeLogDao().getTargetMetDayCount(habitId, habit.targetValue * 60)
            progress >= habit.targetCycles
        }
        val pending = db.habitMetricLinkDao().getLinksByHabitSync(habitId).any { it.isActive && it.promptOnComplete }
        val row = TimerMetricStopEntity(stop.sessionUuid, stop.sequence, stop.commandId, stop.occurredAt, habit.uuid,
            access.session.authentication.userId, access.session.authentication.generation, access.session.serverInstanceId,
            access.session.syncEpoch, access.device, storage, source?.let { Json.encodeToString(it) },
            legacy?.encode(), origin.name, if (goal) "pending" else "none",
            when {
                !goal -> null
                source != null -> Json.encodeToString(TimerCompletionFollowUpClaim.displayed(habit, source))
                legacy == null -> legacyGoalPlan(habit)
                else -> null
            },
            if (pending) "pending" else "inactive", null)
        dao.insert(row)
        check(dao.get(stop.sessionUuid) == row && owner() == access)
        if (!observeGrowth || source == null) return null
        return try {
            when {
                settled?.roundHead != null -> TimerGrowthProof.from(habit, source, settled,
                    db.timeLogDao().getDayAllocations(stop.sessionUuid), zone)
                habit.targetCycles == null && habit.parentHabitId != null -> TimerDayContribution.from(
                    habit, source, db.timeLogDao().getDayAllocations(stop.sessionUuid), zone)
                else -> null
            }
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            android.util.Log.w("TimerFeedback", "Optional day attribution unavailable", failure)
            null
        }
    }

    private fun owns(row: TimerMetricStopEntity, access: Owner, storage: String?): Boolean =
        row.accountId == access.session.authentication.userId && row.authenticationGeneration == access.session.authentication.generation &&
            row.serverInstanceId == access.session.serverInstanceId && row.syncEpoch == access.session.syncEpoch &&
            row.deviceId == access.device && row.storageId == storage

    suspend fun outstanding(habitId: Long?): List<TimerMetricStop> = sessions.exclusive {
        outstandingWhileAccountLocked(habitId)
    }

    suspend fun outstandingWhileAccountLocked(habitId: Long?): List<TimerMetricStop> =
        readCatalog(habitId, includeHistorical = false).first

    suspend fun pageCatalog() = sessions.exclusive { readCatalog(null, includeHistorical = true) }

    private suspend fun readCatalog(habitId: Long?, includeHistorical: Boolean):
        Pair<List<TimerMetricStop>, List<HistoricalTimerStop>> = db.withTransaction {
        val empty = emptyList<TimerMetricStop>() to emptyList<HistoricalTimerStop>()
        if (!replica.isOpenWhileAccountLocked()) return@withTransaction empty
        val access = owner() ?: return@withTransaction empty
        val habit = habitId?.let { db.habitDao().getVisibleHabitById(it) ?: return@withTransaction empty }
        val storage = LocalReplicaIdentity.readInTransaction(db)
        val rows = dao.outstanding(habit?.uuid)
        val active = rows.filter { owns(it, access, storage) }.mapNotNull { row ->
            val current = db.habitDao().getVisibleHabitByUuid(row.habitUuid)?.takeIf { it.habitType == HabitType.TIMER }
                ?: return@mapNotNull null
            if (row.goalStage != "pending" && row.metricStage == "pending" &&
                (access.session.supportsHabitPreferences(row.habitUuid) && preferences?.getNeverAskAgain(access.session, row.habitUuid)?.first() == true ||
                    db.habitMetricLinkDao().getLinkedMetricSnapshots(current.id).none { it.promptOnComplete })) return@mapNotNull null
            decode(row, current)
        }
        val historical = if (includeHistorical) historicalStops(rows, access, storage) else emptyList()
        check(owner() == access)
        active to historical
    }

    private suspend fun historicalStops(rows: List<TimerMetricStopEntity>, access: Owner, storage: String?): List<HistoricalTimerStop> {
        val session = access.session
        if (session.serverInstanceId == null || session.syncEpoch == null || access.device == null || storage == null)
            return emptyList()
        val earlier = rows.filter { row ->
            row.accountId == session.authentication.userId && row.authenticationGeneration != session.authentication.generation &&
                row.serverInstanceId == session.serverInstanceId && row.syncEpoch == session.syncEpoch &&
                row.deviceId == access.device && row.storageId == storage
        }
        if (earlier.isEmpty() || !tokens.hasRegisteredTimerReviewCapability(session, access.device, "sync.read"))
            return emptyList()
        val result = earlier.mapNotNull { row ->
            val log = db.timeLogDao().getTimeLogByUuid(row.sessionUuid) ?: return@mapNotNull null
            val habit = db.habitDao().getVisibleHabitById(log.habitId) ?: return@mapNotNull null
            if (habit.habitType != HabitType.TIMER || habit.uuid != row.habitUuid || log.isPaused ||
                log.endTime != row.stoppedAt || log.timerNextCommandSequence != row.stopSequence + 1) return@mapNotNull null
            HistoricalTimerStop(row.sessionUuid, habit.id, habit.uuid, habit.name, row.stoppedAt)
        }
        return result.takeIf { tokens.hasRegisteredTimerReviewCapability(session, access.device, "sync.read") }.orEmpty()
    }

    suspend fun get(habitId: Long, uuid: String): TimerMetricStop? = sessions.exclusive {
        getWhileAccountLocked(habitId, uuid)
    }

    suspend fun getWhileAccountLocked(habitId: Long, uuid: String): TimerMetricStop? = db.withTransaction {
        val row = dao.get(uuid) ?: return@withTransaction null
        val stop = requireCurrent(row, permission = false)
        check(stop.habitId == habitId)
        stop
    }

    suspend fun requireCurrent(row: TimerMetricStopEntity, permission: Boolean,
        goalDecision: TimerCompletionFollowUpClaim? = null, goal: CompanionGoalCapture? = null): TimerMetricStop {
        check(db.inTransaction() && replica.isOpenWhileAccountLocked()) { "TIMER_REPLICA_CHANGED" }
        val access = requireNotNull(owner())
        check(owns(row, access, LocalReplicaIdentity.readInTransaction(db))) { "TIMER_FOLLOW_UP_STALE_ACCOUNT" }
        if (permission) check(access.append) { "TIMER_FOLLOW_UP_DENIED" }
        val actual = requireNotNull(dao.get(row.sessionUuid))
        check(actual.copy(metricStage = row.metricStage, submission = row.submission, goalStage = row.goalStage) == row)
        val habit = requireNotNull(db.habitDao().getVisibleHabitByUuid(row.habitUuid))
        val stop = decode(actual, habit)
        val log = requireNotNull(db.timeLogDao().getTimeLogByUuid(row.sessionUuid))
        check(habit.habitType == HabitType.TIMER && log.habitId == habit.id && log.endTime == row.stoppedAt &&
            !log.isPaused && log.timerNextCommandSequence == row.stopSequence + 1)
        if (goalDecision != null) check(stop.source != null && stop.goalPending) { "TIMER_GOAL_CHANGED" }
        stop.source?.let { source ->
            check(source.session() == access.session && source.deviceId == access.device && source.storageId == row.storageId) {
                "TIMER_FOLLOW_UP_STALE_ACCOUNT"
            }
            val completed = history.completedInTransaction(habit, source)
            if (goalDecision != null) {
                // The exact same verified history already proved the terminal stop above.
                // Evaluate its goal in this transaction before resolving the row or editing the plan.
                val view = TimerCompletionSnapshot(habit, completed.qualifiedDates.size, TimerCompletionFollowUpClaim.displayed(habit, source))
                check(habit.appearance != null && habit.completionPolicy == "recurring" &&
                    view.claim == goalDecision && view.goalReached) { "TIMER_GOAL_CHANGED" }
                goal?.reviewTimer(habit, completed)
            }
        }
        check(owner() == access)
        return stop
    }

    suspend fun reviewLegacyGoal(stop: TimerMetricStop): LegacyTimerGoalReview = sessions.exclusive {
        db.withTransaction { legacyGoalState(requireCurrent(stop.row, permission = false)) }
    }

    private fun legacyGoalPlan(habit: HabitEntity): String? = try {
        SyncV2Mapper.planNode(habit).toString()
    } catch (_: ProtocolNextDataRequiresUpgradeException) {
        // Mixed historical metadata is readable, but cannot witness a plain-plan decision.
        null
    }

    private suspend fun legacyGoalState(stop: TimerMetricStop): LegacyTimerGoalReview {
        check(stop.needsLegacyGoalReview) { "TIMER_GOAL_CHANGED" }
        val habit = stop.habit
        val target = habit.targetCycles
        if (stop.row.goalClaim == null || target == null || !habit.isActive ||
            NextProtocolAdmission.hasNextState(db) || legacyGoalPlan(habit) != stop.row.goalClaim ||
            db.timeLogDao().getTargetMetDayCount(habit.id, habit.targetValue * 60) < target)
            return LegacyTimerGoalReview.ORIGINAL_PLAN_UNAVAILABLE
        return if (tokens.hasRegisteredTimerReviewCapability(stop.ownerSession, stop.row.deviceId, "structure.write"))
            LegacyTimerGoalReview.READY else LegacyTimerGoalReview.EDITOR_REQUIRED
    }

    /** The enclosing habit repository checked the ordinary v4 structural guard before this
     * transaction. Bind its decision to the original stop and recheck live permission here. */
    suspend fun applyReviewedLegacyGoal(stop: TimerMetricStop, complete: Boolean): HabitEntity = sessions.exclusive {
        db.withTransaction {
            val current = requireCurrent(stop.row, permission = false)
            check(legacyGoalState(current) == LegacyTimerGoalReview.READY) { "TIMER_GOAL_CHANGED" }
            val habit = current.habit
            if (complete) db.habitDao().updateIsActive(habit.id, false)
            else if (habit.failMode == com.dayforge.data.model.FailMode.STRICT)
                db.habitDao().updateFailMode(habit.id, com.dayforge.data.model.FailMode.LOOSE)
            val linked = db.habitMetricLinkDao().getLinkedMetricSnapshots(habit.id).any { it.promptOnComplete }
            check(dao.resolveGoal(stop.sessionUuid, linked) == 1)
            check(tokens.hasRegisteredTimerReviewCapability(stop.ownerSession, stop.row.deviceId, "structure.write"))
            habit
        }
    }

    private fun decode(row: TimerMetricStopEntity, habit: HabitEntity): TimerMetricStop {
        val source = row.typedClaim?.let { Json.decodeFromString<TimerActionAuthority>(it).also(TimerActionAuthority::validate) }
        // Plain plans can have opaque historical UUIDs. The receipt binds their exact bytes.
        val legacy = row.legacyClaim?.let { Json.decodeFromString<LegacyWidgetRestartClaim>(it) }
        check((source != null) == (habit.appearance != null) && (source == null || legacy == null))
        source?.let { check(it.sessionUuid == row.sessionUuid && it.nextSequence == row.stopSequence && it.habitUuid == habit.uuid) }
        legacy?.let { check(it.habitId == habit.id && it.habitUuid == habit.uuid) }
        check(row.goalStage in setOf("pending","resolved","none") && row.metricStage in
            setOf("pending","inactive","saved","delivered","skipped") &&
            ((row.metricStage in setOf("saved","delivered")) == (row.submission != null)))
        val claim = row.goalClaim?.takeIf { source != null }?.let { Json.decodeFromString<TimerCompletionFollowUpClaim>(it).also { goal ->
            goal.validate(); check(goal.habitId == habit.id && goal.source == source)
        } }
        return TimerMetricStop(row, habit, source, legacy, claim)
    }
}
