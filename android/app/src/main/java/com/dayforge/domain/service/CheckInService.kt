package com.dayforge.domain.service

import android.content.Context
import com.dayforge.data.local.dao.CompletionDao
import com.dayforge.data.local.dao.TimeLogDao
import com.dayforge.data.model.CheckFactChange
import com.dayforge.data.model.CheckInResult
import com.dayforge.data.repository.HabitRepository
import com.dayforge.data.repository.CountCommandOutcome
import com.dayforge.data.repository.CountCommandReceipt
import com.dayforge.data.repository.CountCommandRecords
import com.dayforge.data.repository.CountCommandStore
import com.dayforge.data.repository.CompletionActionSnapshot
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** An add-only control encountered an existing completion before this request wrote anything. */
internal class CheckAlreadyRecorded : IllegalStateException("CHECK_ALREADY_RECORDED")

/** Transient evidence from the original T1 writer, before the ordinary progress read. */
class CountLocalFact private constructor(internal val commandId: String, internal val habitUuid: String,
    internal val undone: Boolean) {
    internal companion object {
        fun observe(observer: ((CountLocalFact) -> Unit)?, receipt: CountCommandReceipt?, habitUuid: String,
            action: CountCommandRecords.Action) {
            if (observer == null) return
            val end = receipt?.committed as? CountCommandStore.Committed ?: return
            val outcome = end.outcome
            if (outcome.kind != CountCommandOutcome.Kind.APPLIED || outcome.action != action ||
                outcome.commandId != end.reference.commandId || outcome.inputHash != end.reference.inputHash ||
                outcome.namespaceHash != end.reference.namespaceHash) return
            val effect = outcome.effects.singleOrNull() ?: return
            if (effect.objectUuid != habitUuid || effect.factUuid != outcome.primaryFactUuid) return
            val undone = when (action) {
                CountCommandRecords.Action.COUNT_ADD -> if (effect.factKind == CountCommandOutcome.FactKind.COUNT_ADD) false else return
                CountCommandRecords.Action.COUNT_UNDO -> if (effect.factKind == CountCommandOutcome.FactKind.COUNT_REVERT ||
                    effect.factKind == CountCommandOutcome.FactKind.LOCAL_COUNT_DELETE) true else return
                else -> return
            }
            try {
                observer(CountLocalFact(outcome.commandId, habitUuid, undone))
            } catch (error: Exception) {
                // An optional display listener must not interrupt the original read or delivery.
                android.util.Log.w("CountLocalFact", "Transient count feedback unavailable (${error.javaClass.simpleName})")
            }
        }
    }
}

/** Current result retains original Widget math. Historical source is a separate product
 * used only when this command actually created a completion; it never replaces current day.
 */
internal data class WidgetCountCommandResult(val current: CheckInResult.Success,
    val completionSource: com.dayforge.data.repository.WidgetFactSnapshot?)

/**
 * Domain service for check-in operations.
 * Single source of truth for both App (Compose) and Widget (Glance) consumers.
 *
 * Supports three habit types:
 * - CHECK_IN: Tap to complete, tap again to undo
 * - COUNTING: Increment/decrement with target-based completion
 * - TIMER: Progress queries for completed timer sessions
 */
@Singleton
class CheckInService @Inject constructor(
    private val habitRepository: HabitRepository,
    private val completionDao: CompletionDao,
    private val timeLogDao: TimeLogDao,
    private val countActions: CountActionGate? = null
) {
    // Shared across screen coordinators. No global account lock is held across repository calls.
    private val actionLocks = Array(64) { Mutex() }
    private fun actionLock(id: Long) = actionLocks[(id.hashCode() and Int.MAX_VALUE) % actionLocks.size]

    private suspend fun withHabitAction(id: Long, includeHistory: Boolean = false, projectChecks: Boolean = false,
        block: suspend (CompletionActionSnapshot) -> CheckInResult): CheckInResult {
        val lock = actionLock(id)
        // No suspension before tryLock: an uncontended operation can capture editor + history
        // together inside the same action lock. A queued operation retains its ORIGINAL ticket.
        if (lock.tryLock()) {
            return try {
                val captured = CompletionActionTiming.measure(CompletionActionTiming.Stage.PREPARE) {
                    if (projectChecks) habitRepository.prepareCheckCompletionProjected(id, includeHistory)
                    else habitRepository.prepareCompletion(id, includeHistory)
                }
                if (captured.edit.value == null) CheckInResult.Error("Habit not found", rejectedBeforeWrite = true) else block(captured)
            } finally { lock.unlock() }
        }
        val snapshot = CompletionActionTiming.measure(CompletionActionTiming.Stage.PREPARE) {
            habitRepository.getHabitForEditing(id)
        }
        if (snapshot.value == null) return CheckInResult.Error("Habit not found", rejectedBeforeWrite = true)
        return lock.withLock { block(CompletionActionSnapshot(snapshot, null)) }
    }

    /** Typed widget operations reuse the normal repository and target-progress rules. */
    suspend fun widgetInteraction(context: Context, claim: com.dayforge.data.repository.WidgetFactClaim,
        action: String): CheckInResult {
        if (claim.countPolicy == null) return widgetAction(context, claim, action)
        val gate = requireNotNull(countActions)
        val lease = gate.tryAcquire(claim.session(), claim.habitUuid, claim.habitId) ?: return CheckInResult.Ignored
        return try { widgetAction(context, claim, action) } finally { gate.release(lease) }
    }

    /** Command API; interaction admission is owned by the screen or widget entry. */
    suspend fun widgetAction(context: Context, claim: com.dayforge.data.repository.WidgetFactClaim,
        action: String): CheckInResult.Success {
        val committed = habitRepository.performWidgetFact(context, claim, action)
        val habit = committed.habit
        if (habit.completionPolicy == "one_and_done") return CheckInResult.Success(committed.completed, 0, false)
        val progress = committed.targetProgress
        val added = action == "increment" || (action == "toggle" && claim.completionUuid == null)
        return CheckInResult.Success(committed.completed, progress, added && habit.targetCycles != null && progress >= habit.targetCycles)
    }

    /** Stable-ID top entry used only after the Widget's first interaction admission.
     * The result comes from the same original post-commit read; receipt alone is historical.
     */
    internal suspend fun widgetCountActionWithReceipt(context: Context,
        claim: com.dayforge.data.repository.WidgetFactClaim, action: String, commandId: String): WidgetCountCommandResult {
        val mutation = habitRepository.performWidgetCountWithReceipt(context, claim, action, commandId)
        val current = mutation.value.current
        val receipt = requireNotNull(mutation.command)
        val added = action == "increment" // Preserve the original widgetAction goal predicate, including no-effect.
        return WidgetCountCommandResult(CheckInResult.Success(current.completed, current.targetProgress,
            added && current.habit.targetCycles?.let { current.targetProgress >= it } == true,
            recorded = receipt.recorded, followUp = current, command = receipt), mutation.value.completionSource)
    }

    internal suspend fun resumeWidgetCountCommand(context: Context,
        claim: com.dayforge.data.repository.WidgetFactClaim, action: String, commandId: String) =
        habitRepository.resumeWidgetCountCommand(context, claim, action, commandId)

    /**
     * Gets the distinct day count for target progress calculation.
     * TIMER habits use timelogs table, other types use completions table.
     * Per TARGET-06: Progress is calculated from distinct days with completions.
     *
     * For COUNTING habits, only counts days where target was met (sum >= targetValue).
     * For TIMER habits, only counts days where duration target was met.
     * For CHECK_IN habits, any completion counts.
     *
     * @param habit The habit entity
     * @return Number of distinct days meeting the target criteria
     */
    private suspend fun getDistinctDayCountForTarget(habit: com.dayforge.data.local.entity.HabitEntity): Int {
        return when (habit.habitType) {
            com.dayforge.data.model.HabitType.TIMER -> {
                if (habit.appearance != null) {
                    return habitRepository.getTimerHistory(habit).qualifiedDates.size
                }
                // TIMER: count days where duration >= targetSeconds
                val targetSeconds = habit.targetValue * 60
                timeLogDao.getTargetMetDayCount(habit.id, targetSeconds)
            }
            com.dayforge.data.model.HabitType.COUNTING -> {
                if (habit.appearance != null) return habitRepository.getCountSummary(habit).qualifiedDates.size
                // COUNTING: count days where sum >= targetValue
                completionDao.getTargetMetDayCount(habit.id, habit.targetValue)
            }
            else -> {
                // CHECK_IN: any completion counts
                if (habit.habitType == com.dayforge.data.model.HabitType.CHECK_IN && habit.appearance != null) {
                    return habitRepository.getCheckHistory(habit).qualifiedDates.size
                }
                completionDao.getDistinctDayCount(habit.id)
            }
        }
    }

    /**
     * Checks if check-in is allowed today for the given habit.
     * Uses ScheduleValidator to validate against habit's schedule type.
     *
     * @param habitId The ID of the habit
     * @return true if check-in is allowed today, false otherwise
     */
    suspend fun isCheckInAllowedToday(habitId: Long): Boolean {
        val habit = habitRepository.getHabitById(habitId) ?: return false
        if (habit.completionPolicy == "one_and_done") return habitRepository.getOneTimeStatus(habitId).canChange
        return ScheduleValidator.isCheckInAllowedToday(habit.schedule, habit.createdAt)
    }

    /**
     * Toggles check-in status for a CHECK_IN habit.
     * Per TARGET-03/08: Undo operations do NOT trigger goalReached.
     * @param context Context for scheduling widget refresh
     * @param habitId The ID of the habit
     * @param onlyIfIncomplete Preserve an ordinary CHECK button's add intent when its display is stale.
     * @param onLocalCheck Optional observer of the original captured CHECK result, before
     * progress is read. It receives no milestone, goal, or permission to write again.
     * @return CheckInResult.Success with completed, progress, goalReached; or CheckInResult.Error
     */
    suspend fun toggleCheckIn(context: Context, habitId: Long, expectedHabitUuid: String? = null,
        oneTimeAuthority: com.dayforge.domain.model.OneTimeActionAuthority? = null,
        identity: com.dayforge.domain.model.CheckActionIdentity? = null, captureChange: Boolean = false,
        onlyIfIncomplete: Boolean = false,
        onLocalCheck: ((CheckFactChange) -> Unit)? = null): CheckInResult =
        withHabitAction(habitId, includeHistory = true, projectChecks = true) {
            toggleCheckInLocked(context, habitId, expectedHabitUuid, oneTimeAuthority, it, identity,
                captureChange, onlyIfIncomplete, onLocalCheck)
        }

    private fun observeCheck(change: CheckFactChange?, observer: ((CheckFactChange) -> Unit)?) {
        if (change == null || observer == null) return
        try {
            observer(change)
        } catch (error: Exception) {
            if (error is CancellationException) throw error
            // Keep the original progress and follow-up reads available if optional feedback fails.
            android.util.Log.w("CheckInService", "Transient check feedback unavailable (${error.javaClass.simpleName})")
        }
    }

    private suspend fun toggleCheckInLocked(context: Context, habitId: Long, expectedHabitUuid: String?,
        oneTimeAuthority: com.dayforge.domain.model.OneTimeActionAuthority?, captured: CompletionActionSnapshot,
        identity: com.dayforge.domain.model.CheckActionIdentity?, captureChange: Boolean, onlyIfIncomplete: Boolean,
        onLocalCheck: ((CheckFactChange) -> Unit)?): CheckInResult {
        val habit = captured.evidence?.habit ?: currentHabit(requireNotNull(captured.edit.value))
        if (expectedHabitUuid != null && habit.uuid != expectedHabitUuid) return CheckInResult.Error("Habit changed", rejectedBeforeWrite = true)
        identity?.let {
            check(habit.id == it.habitId && habit.uuid == it.habitUuid &&
                habit.habitType == com.dayforge.data.model.HabitType.CHECK_IN) { "CHECK_ACTION_EXPIRED" }
            it.requireAuthority(requireNotNull(captured.edit.authority))
        }

        // A captured add intent cannot turn into a toggle if the plan changed while queued.
        check(!onlyIfIncomplete || (habit.habitType == com.dayforge.data.model.HabitType.CHECK_IN &&
            habit.completionPolicy != "one_and_done" && !habit.isLegacyTemporaryTask())) { "CHECK_ACTION_EXPIRED" }
        if (habit.completionPolicy == "one_and_done") {
            return CheckInResult.Success(habitRepository.toggleOneTime(context, habitId, habit.uuid, oneTimeAuthority), 0, false)
        }
        check(oneTimeAuthority == null) { "ONE_TIME_ACTION_EXPIRED" }

        if (habit.appearance != null && habit.habitType == com.dayforge.data.model.HabitType.CHECK_IN) {
            val projection = captured.evidence?.checkDisplay
            val lastId = when {
                projection != null -> projection.todayLatestCompletionId // Null is a proven empty day, not a cache miss.
                captured.evidence?.checkHistory != null -> captured.evidence.checkHistory.todayCompletions.maxByOrNull { it.id }?.id
                else -> readCurrentHabitSnapshot { habitRepository.getCheckProjection(habit).todayLatestCompletionId }
            }
            if (onlyIfIncomplete && lastId != null) throw CheckAlreadyRecorded()
            var change: CheckFactChange? = null
            val recordedId = CompletionActionTiming.measure(CompletionActionTiming.Stage.WRITE_CALL) {
                if (captureChange) {
                    change = habitRepository.applyCheckChange(context, habit, captured.edit.authority, identity, lastId)
                    change.factId?.takeIf { lastId == null }
                } else if (lastId != null) {
                    habitRepository.undoCompletion(context, lastId, authority = captured.edit.authority, checkIdentity = identity)
                    null
                }
                else habitRepository.logCompletion(context, habitId, 1, captured.edit.authority, habit.uuid,
                    checkIdentity = identity)
            }
            // Undo may legitimately become a no-op if an independent entry already removed it.
            if (lastId == null) CompletionActionTiming.mark(CompletionActionTiming.Stage.COMMIT_OBSERVED)
            CompletionReceiptOrigin.check(habit.id, habit.uuid, change)
            observeCheck(change, onLocalCheck)
            return afterCommittedAction(change) { readCurrentHabitSnapshot {
                val view = CompletionActionTiming.measure(CompletionActionTiming.Stage.AFTER_READ) {
                    habitRepository.readCompletionAfterProjected(captured, allowActivation = lastId == null,
                        recordedCompletionId = recordedId)
                }
                val current = view.habit
                val after = view.checkDisplay
                val original = view.checkHistory
                check(after != null || original != null) { "CHECK_READ_REQUIRED" }
                val progress = after?.qualifiedDayCount ?: requireNotNull(original).qualifiedDates.size
                val completed = after?.completedToday ?: requireNotNull(original).completedToday
                val originalChange = change
                val before = captured.evidence?.followUp
                val checkedChange = if (originalChange?.kind == CheckFactChange.Kind.ADDED &&
                    before != null && projection?.sixDaysBeforeToday == true && !projection.completedToday &&
                    projection.todayQuantity == 0L && after?.sixDaysBeforeToday == true && after.todayQuantity == 1L &&
                    after.todayLatestCompletionId == originalChange.factId && after.today == projection.today &&
                    after.zoneId == projection.zoneId && before.claim.completionUuid == null &&
                    view.followUp.claim.completionUuid != null && view.followUp.claim.date == after.today.toString() &&
                    view.followUp.claim.timezone == after.zoneId &&
                    before.claim.copy(completionUuid = view.followUp.claim.completionUuid) == view.followUp.claim)
                    originalChange.copy(reachedFirstWeek = true) else originalChange
                CheckInResult.Success(completed, progress,
                    lastId == null && current.targetCycles != null && progress >= current.targetCycles, followUp = view.followUp, checkChange = checkedChange)
            } }
        }

        val todayCount = readCurrentHabitSnapshot { habitRepository.getTodayCompletionCount(habitId) }
        if (onlyIfIncomplete && todayCount > 0) throw CheckAlreadyRecorded()
        val removeId = if (todayCount > 0) readCurrentHabitSnapshot { habitRepository.getTodayCompletionId(habitId) } else null
        val change = if (captureChange) {
            // An undo whose target disappeared must never turn into an addition.
            if (todayCount > 0 && removeId == null) CheckFactChange(CheckFactChange.Kind.NO_CHANGE, null)
            else habitRepository.applyCheckChange(context, habit, captured.edit.authority, identity, removeId)
        } else {
            if (removeId != null) habitRepository.undoCompletion(context, removeId, authority = captured.edit.authority)
            else if (todayCount <= 0) habitRepository.logCompletion(context, habitId, 1, captured.edit.authority, habit.uuid)
            null
        }
        CompletionReceiptOrigin.check(habit.id, habit.uuid, change)
        observeCheck(change, onLocalCheck)
        return afterCommittedAction(change) {
            val completed = removeId == null || readCurrentHabitSnapshot { habitRepository.getTodayCompletionCount(habitId) > 0 }
            readCurrentHabitSnapshot {
                val current = currentHabit(habit)
                val progress = getDistinctDayCountForTarget(current)
                // Undo never triggers goalReached; do not combine a new history with an old target.
                CheckInResult.Success(completed, progress, removeId == null && change?.kind != CheckFactChange.Kind.NO_CHANGE &&
                    current.targetCycles != null && progress >= current.targetCycles, checkChange = change)
            }
        }
    }

    /**
     * Increments count for a COUNTING habit.
     * @param context Context for scheduling widget refresh
     * @param habitId The ID of the habit
     * @return CheckInResult.Success with completed (today count status), progress, goalReached
     */
    suspend fun incrementCount(context: Context, habitId: Long,
        identity: com.dayforge.domain.model.CountActionIdentity? = null, onLocal: ((CountLocalFact) -> Unit)? = null): CheckInResult =
        withHabitAction(habitId) { incrementCountLocked(context, habitId, it, identity, onLocal) }

    private suspend fun incrementCountLocked(context: Context, habitId: Long, captured: CompletionActionSnapshot,
        identity: com.dayforge.domain.model.CountActionIdentity?, onLocal: ((CountLocalFact) -> Unit)?): CheckInResult {
        val habit = currentHabit(requireNotNull(captured.edit.value))

        val mutation = CompletionActionTiming.measure(CompletionActionTiming.Stage.WRITE_CALL) {
            habitRepository.logCompletionWithReceipt(context, habitId, 1, captured.edit.authority, habit.uuid, countIdentity = identity)
        }
        CompletionReceiptOrigin.count(habit.id, habit.uuid, mutation.command)
        val id = mutation.value
        if (id == 0L) return countResult(captured, allowGoal = false, identity).copy(recorded = false, command = mutation.command)
        CompletionActionTiming.mark(CompletionActionTiming.Stage.COMMIT_OBSERVED)
        if (id > 0) CountLocalFact.observe(onLocal, mutation.command, habit.uuid, CountCommandRecords.Action.COUNT_ADD)
        return afterCommittedAction { countResult(captured, allowGoal = true, identity, allowActivation = true,
            recordedCompletionId = id).copy(command = mutation.command, recordedCountId = id) }
    }

    /**
     * Decrements count for a COUNTING habit.
     * Minimum value is 0.
     * Per TARGET-03: Decrement does NOT trigger goalReached (undo operation).
     * @param context Context for scheduling widget refresh
     * @param habitId The ID of the habit
     * @return CheckInResult.Success with completed (today count status), progress, goalReached=false
     */
    suspend fun decrementCount(context: Context, habitId: Long,
        identity: com.dayforge.domain.model.CountActionIdentity? = null, onLocal: ((CountLocalFact) -> Unit)? = null): CheckInResult =
        withHabitAction(habitId, includeHistory = true) { decrementCountLocked(context, habitId, it, identity, onLocal) }

    private suspend fun decrementCountLocked(context: Context, habitId: Long, captured: CompletionActionSnapshot,
        identity: com.dayforge.domain.model.CountActionIdentity?, onLocal: ((CountLocalFact) -> Unit)?): CheckInResult {
        val habit = captured.evidence?.habit ?: currentHabit(requireNotNull(captured.edit.value))

        val before = if (habit.appearance != null) captured.evidence?.countSummary
            ?: readCurrentHabitSnapshot { habitRepository.getCountSummary(habit) } else null
        val legacyIdentity = if (before == null && (identity != null || habitRepository.hasCountCommandRecovery))
            habitRepository.legacyCountIdentity(habit) else null
        identity?.let { requireCountScope(it, before?.actionIdentity ?: legacyIdentity) }
        val legacyQuantity = if (before == null) habitRepository.captureLegacyCountQuantity(habit) else null
        val hasCounts = before?.let { it.todayQuantity > 0 } ?: (requireNotNull(legacyQuantity).quantity > 0)
        var legacyLatest: com.dayforge.data.repository.LegacyCountLatestSelection? = null

        var command: com.dayforge.data.repository.CountCommandReceipt? = null
        var committed = false
        if (hasCounts) {
            // Delete the most recent completion
            val completionId = if (before != null) before.todayLatestCompletionId
                else readCurrentHabitSnapshot { habitRepository.captureLegacyCountLatest(habit).also { legacyLatest = it }.completionId }
            if (completionId != null) {
                CompletionActionTiming.measure(CompletionActionTiming.Stage.WRITE_CALL) {
                    command = habitRepository.undoCompletionWithReceipt(context, completionId, authority = captured.edit.authority, countIdentity = identity).command
                }
                CompletionReceiptOrigin.count(habit.id, habit.uuid, command)
                CountLocalFact.observe(onLocal, command, habit.uuid, CountCommandRecords.Action.COUNT_UNDO)
                committed = true
            }
        }

        if (!committed) command = if (before != null) habitRepository.recordNoCurrentCount(captured, before)
            else if (habitRepository.hasCountCommandRecovery) habitRepository.recordLegacyNoCurrentCount(habit, requireNotNull(legacyIdentity),
                com.dayforge.data.repository.LegacyCountNoTarget.from(requireNotNull(legacyQuantity), legacyLatest))
            else null
        if (!committed) CompletionReceiptOrigin.count(habit.id, habit.uuid, command)
        return if (committed) afterCommittedAction { countResult(captured, allowGoal = false, identity).copy(command = command) }
            else countResult(captured, allowGoal = false, identity).copy(recorded = false, command = command)
    }

    private suspend fun countResult(captured: CompletionActionSnapshot, allowGoal: Boolean,
        identity: com.dayforge.domain.model.CountActionIdentity? = null, allowActivation: Boolean = false,
        recordedCompletionId: Long? = null): CheckInResult.Success =
        readCurrentHabitSnapshot {
            val expected = requireNotNull(captured.edit.value)
            val view = if (expected.appearance != null) CompletionActionTiming.measure(CompletionActionTiming.Stage.AFTER_READ) {
                habitRepository.readCompletionAfterProjected(captured, allowActivation, recordedCompletionId)
            } else null
            val current = view?.habit ?: currentHabit(expected)
            val summary = view?.countSummary
            val projection = view?.countDisplay
            if (current.appearance != null) require(summary != null || projection != null) { "COUNT_READ_REQUIRED" }
            identity?.let { requireCountScope(it, projection?.actionIdentity ?: summary?.actionIdentity ?: habitRepository.legacyCountIdentity(current)) }
            val progress = projection?.qualifiedDayCount ?: summary?.qualifiedDates?.size ?: getDistinctDayCountForTarget(current)
            val completed = projection?.completedToday ?: summary?.completedToday ?: (habitRepository.getTodayCompletionCount(current.id) >= current.targetValue)
            CheckInResult.Success(completed, progress,
                allowGoal && current.targetCycles != null && progress >= current.targetCycles, followUp = view?.followUp)
        }

    private suspend fun currentHabit(expected: com.dayforge.data.local.entity.HabitEntity): com.dayforge.data.local.entity.HabitEntity {
        val current = requireNotNull(habitRepository.getHabitById(expected.id)) { "HABIT_NOT_FOUND" }
        check(current.uuid == expected.uuid && current.habitType == expected.habitType &&
            current.completionPolicy == expected.completionPolicy) { "HABIT_IDENTITY_CHANGED" }
        return current
    }

    /**
     * Computes completion state for any habit type.
     * @param habitId The ID of the habit
     * @param targetValue The target value to reach
     * @return true if count >= target
     */
    suspend fun isCompleted(habitId: Long, targetValue: Int): Boolean {
        val habit = habitRepository.getHabitById(habitId)
        if (habit?.completionPolicy == "one_and_done") {
            return habitRepository.getOneTimeStatus(habitId).completed
        }
        if (habit?.habitType == com.dayforge.data.model.HabitType.COUNTING && habit.appearance != null)
            return habitRepository.getCountSummary(habit).completedToday
        val todayCount = habitRepository.getTodayCompletionCount(habitId)
        return todayCount >= targetValue
    }

    private fun requireCountScope(expected: com.dayforge.domain.model.CountActionIdentity,
        current: com.dayforge.domain.model.CountActionIdentity?) {
        // The write can legitimately reactivate a plan/update its rate. Never adopt another
        // account, device or round while constructing the post-commit outcome.
        check(current != null && expected.session == current.session && expected.deviceId == current.deviceId &&
            expected.habitId == current.habitId && expected.habitUuid == current.habitUuid &&
            expected.roundHead == current.roundHead) { "COUNT_ACTION_EXPIRED" }
    }
}
