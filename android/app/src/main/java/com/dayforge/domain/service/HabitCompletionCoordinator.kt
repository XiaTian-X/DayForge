package com.dayforge.domain.service

import android.content.Context
import com.dayforge.data.local.entity.HabitEntity
import com.dayforge.data.model.CheckFactChange
import com.dayforge.data.model.CheckInResult
import com.dayforge.data.model.FailMode
import com.dayforge.data.model.HabitType
import com.dayforge.data.repository.HabitRepository
import com.dayforge.data.repository.MetricRepository
import com.dayforge.domain.model.CheckActionIdentity
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject

/** Coordinates completion mutations and returns the follow-up actions required by habit screens. */
class HabitCompletionCoordinator private constructor(
    private val context: Context,
    private val fixedCheckInService: CheckInService?,
    private val fixedHabitRepository: HabitRepository?,
    private val fixedMetricRepository: MetricRepository?,
    private val databases: com.dayforge.data.local.DatabaseRuntimeHost?
) {
    constructor(context: Context, checkInService: CheckInService, habitRepository: HabitRepository,
        metricRepository: MetricRepository) : this(context, checkInService, habitRepository, metricRepository, null)
    @Inject internal constructor(@ApplicationContext context: Context,
        databases: com.dayforge.data.local.DatabaseRuntimeHost) : this(context, null, null, null, databases)
    // Public production operations are composed inside the caller's original source-bound
    // Host lease. There is no method-level lookup of the latest database/DAO.
    private val checkInService get() = fixedCheckInService ?: requireNotNull(databases).boundGraph().checkInService
    private val habitRepository get() = fixedHabitRepository ?: requireNotNull(databases).boundGraph().habitRepository
    private val metricRepository get() = fixedMetricRepository ?: requireNotNull(databases).boundGraph().metricRepository

    suspend fun checkIn(
        habitId: Long,
        finalizeTemporaryTasks: Boolean,
        oneTimeAuthority: com.dayforge.domain.model.OneTimeActionAuthority? = null,
        checkIdentity: CheckActionIdentity? = null,
        captureChange: Boolean = false,
        reportWriteRefusal: Boolean = false,
        onlyIfIncomplete: Boolean = false,
        onLocalCheck: ((CheckFactChange) -> Unit)? = null,
        displayedHabit: () -> HabitEntity?
    ): HabitCompletionOutcome {
        val displayed = displayedHabit() ?: return if (captureChange || reportWriteRefusal) HabitCompletionOutcome(rejectedBeforeWrite = true) else HabitCompletionOutcome.NONE
        check(displayed.id == habitId) { "CHECK_ACTION_EXPIRED" }
        val addOnly = onlyIfIncomplete && displayed.habitType == HabitType.CHECK_IN && !displayed.isLegacyTemporaryTask()
        val result = if (displayed.completionPolicy == "one_and_done")
            checkInService.toggleCheckIn(context, habitId, displayed.uuid, oneTimeAuthority)
        else if (displayed.appearance != null && displayed.completionPolicy == "recurring") {
            requireNotNull(checkIdentity) { "CHECK_ACTION_REQUIRED" }
            checkInService.toggleCheckIn(context, habitId, displayed.uuid, identity = checkIdentity,
                captureChange = captureChange, onlyIfIncomplete = addOnly, onLocalCheck = onLocalCheck)
        }
        else checkInService.toggleCheckIn(context, habitId, expectedHabitUuid = if (addOnly) displayed.uuid else null,
            captureChange = captureChange, onlyIfIncomplete = addOnly, onLocalCheck = onLocalCheck)
        if ((captureChange || reportWriteRefusal) && result is CheckInResult.Error && result.rejectedBeforeWrite) {
            return HabitCompletionOutcome(rejectedBeforeWrite = true)
        }
        val success = result as? CheckInResult.Success ?: return HabitCompletionOutcome.NONE
        return afterCommittedAction(success.checkChange) {
        val habit = success.followUp?.habit ?: displayed
        if (habit.appearance != null && habit.completionPolicy == "recurring")
            requireNotNull(success.followUp) { "COMPLETION_FOLLOW_UP_REQUIRED" }
        val isTemporaryTask = finalizeTemporaryTasks && habit.isLegacyTemporaryTask()

        val temporaryTaskHasPromptMetrics = if (success.goalReached && isTemporaryTask) {
            hasPromptMetrics(habitId)
        } else {
            null
        }
        val shouldDeleteTemporaryTask = success.goalReached &&
            isTemporaryTask &&
            temporaryTaskHasPromptMetrics == false

        val goalProgress = success.progress.takeIf { success.goalReached && !isTemporaryTask }
        // Another entry can still qualify the day after an undo. Its existence does not
        // authorize a new invitation from this button.
        val canPrompt = success.checkChange?.let { it.kind == CheckFactChange.Kind.ADDED } ?: true
        val promptHabit = habit.takeIf {
            canPrompt && (success.followUp?.completed ?: success.completed) &&
                (!isTemporaryTask || temporaryTaskHasPromptMetrics ?: hasPromptMetrics(habitId))
        }

        HabitCompletionOutcome(
            goalProgress = goalProgress,
            metricPromptHabit = promptHabit,
            shouldDeleteTemporaryTask = shouldDeleteTemporaryTask,
            followUp = success.followUp, command = success.command, checkChange = success.checkChange
        )
        }
    }

    suspend fun recordCompletion(habitId: Long, value: Int,
        identity: com.dayforge.domain.model.CountActionIdentity? = null): com.dayforge.data.repository.CountCommandReceipt? =
        habitRepository.logCompletionWithReceipt(context, habitId, value, countIdentity = identity).command.also {
            if (identity != null) CompletionReceiptOrigin.count(habitId, identity.habitUuid, it)
        }

    /** The completed control selected this exact row. A disappearing target is a no-op,
     * even if another completion has since become today's latest one. */
    internal suspend fun undoCheck(habit: HabitEntity, completionId: Long, identity: CheckActionIdentity?): CheckFactChange {
        require(habit.habitType == HabitType.CHECK_IN && !habit.isLegacyTemporaryTask()) { "CHECK_ACTION_EXPIRED" }
        if (habit.appearance != null) {
            require(habit.completionPolicy == "recurring") { "CHECK_ACTION_EXPIRED" }
            requireNotNull(identity) { "CHECK_ACTION_REQUIRED" }
            require(identity.habitId == habit.id && identity.habitUuid == habit.uuid) { "CHECK_ACTION_EXPIRED" }
        } else {
            require((habit.completionPolicy == null || habit.completionPolicy == "recurring") && identity == null) {
                "CHECK_ACTION_EXPIRED"
            }
        }
        return habitRepository.applyCheckChange(context, habit, null, identity, completionId).also {
            CompletionReceiptOrigin.check(habit.id, habit.uuid, it)
        }
    }

    suspend fun undoCompletion(completionId: Long, oneTimeAuthority: com.dayforge.domain.model.OneTimeActionAuthority? = null,
        identity: com.dayforge.domain.model.CountActionIdentity? = null,
        checkIdentity: CheckActionIdentity? = null): com.dayforge.data.repository.CountCommandReceipt? =
        habitRepository.undoCompletionWithReceipt(context, completionId, oneTimeAuthority, countIdentity = identity, checkIdentity = checkIdentity).command

    internal suspend fun acknowledgeCountResultDelivery(receipt: com.dayforge.data.repository.CountCommandReceipt) =
        habitRepository.acknowledgeCountResultDelivery(receipt)

    suspend fun incrementCount(
        habitId: Long,
        identity: com.dayforge.domain.model.CountActionIdentity? = null,
        displayedHabit: () -> HabitEntity?
    ): HabitCompletionOutcome = incrementCount(habitId, identity, null, displayedHabit)

    internal suspend fun incrementCount(habitId: Long, identity: com.dayforge.domain.model.CountActionIdentity?,
        onLocal: ((CountLocalFact) -> Unit)?, displayedHabit: () -> HabitEntity?): HabitCompletionOutcome {
        // The visible projection can expire while the accepted write is in flight.
        val habit = displayedHabit()
        val result = checkInService.incrementCount(context, habitId, identity, onLocal)
        // Rejected actions must not open metric forms or announce reached goals.
        // Exceptions/cancellation still propagate to the caller without retrying the write.
        val success = result as? CheckInResult.Success ?: return HabitCompletionOutcome.NONE
        if (!success.recorded) return HabitCompletionOutcome(command = success.command)
        val currentHabit = success.followUp?.habit ?: habit
        if (currentHabit?.appearance != null && currentHabit.completionPolicy == "recurring")
            requireNotNull(success.followUp) { "COMPLETION_FOLLOW_UP_REQUIRED" }
        val goalProgress = success
            .takeIf(CheckInResult.Success::goalReached)
            ?.progress
        return HabitCompletionOutcome(
            goalProgress = goalProgress,
            metricPromptHabit = currentHabit,
            followUp = success.followUp, command = success.command, recordedCountId = success.recordedCountId
        )
    }

    suspend fun decrementCount(habitId: Long, identity: com.dayforge.domain.model.CountActionIdentity? = null,
        onLocal: ((CountLocalFact) -> Unit)? = null): HabitCompletionOutcome {
        val result = checkInService.decrementCount(context, habitId, identity, onLocal)
        val goalProgress = (result as? CheckInResult.Success)
            ?.takeIf(CheckInResult.Success::goalReached)
            ?.progress
        return HabitCompletionOutcome(goalProgress = goalProgress, followUp = (result as? CheckInResult.Success)?.followUp, command = (result as? CheckInResult.Success)?.command)
    }

    private suspend fun hasPromptMetrics(habitId: Long): Boolean =
        metricRepository.getLinkedMetricSnapshots(habitId).any { it.promptOnComplete }

}

private const val TEMPORARY_TASK_ICON_ID = 53

/** The legacy one-visit task workflow precedes explicit one_and_done plans. */
internal fun HabitEntity.isLegacyTemporaryTask(): Boolean =
    completionPolicy == null && targetCycles == 1 && failMode == FailMode.LOOSE &&
        habitType == HabitType.CHECK_IN && iconResId == TEMPORARY_TASK_ICON_ID

data class HabitCompletionOutcome(
    val goalProgress: Int? = null,
    val metricPromptHabit: HabitEntity? = null,
    val shouldDeleteTemporaryTask: Boolean = false,
    val followUp: com.dayforge.data.repository.WidgetFactSnapshot? = null,
    val command: com.dayforge.data.repository.CountCommandReceipt? = null,
    val checkChange: CheckFactChange? = null,
    val rejectedBeforeWrite: Boolean = false,
    val recordedCountId: Long? = null
) {
    companion object {
        val NONE = HabitCompletionOutcome()
    }
}
