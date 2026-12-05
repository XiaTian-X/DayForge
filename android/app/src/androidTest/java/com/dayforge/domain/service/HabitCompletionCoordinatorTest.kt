package com.dayforge.domain.service

import android.content.Context
import com.dayforge.data.local.dao.LinkedMetricSnapshot
import com.dayforge.data.local.entity.HabitEntity
import com.dayforge.data.model.CheckFactChange
import com.dayforge.data.model.CheckInResult
import com.dayforge.data.model.FailMode
import com.dayforge.data.model.HabitSchedule
import com.dayforge.data.model.HabitType
import com.dayforge.data.repository.HabitRepository
import com.dayforge.data.repository.MetricRepository
import com.dayforge.domain.model.CheckActionIdentity
import io.mockk.coEvery
import io.mockk.every
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import androidx.test.ext.junit.runners.AndroidJUnit4

@RunWith(AndroidJUnit4::class)
class HabitCompletionCoordinatorTest {
    @Test fun addOnlyRefusalEscapesBeforeAnyGoalOrMetricAndOneTimeKeepsItsOriginalEntry() = runTest {
        val shown = habit(targetCycles = 1).copy(completionPolicy = "recurring",
            appearance = com.dayforge.domain.model.ObjectAppearance(
                com.dayforge.domain.model.IconReference.Role("habit.custom"), "#123456", "object"))
        val identity = mockk<CheckActionIdentity>()
        val refusal = CheckAlreadyRecorded()
        coEvery { checkInService.toggleCheckIn(context, shown.id, shown.uuid, identity = identity,
            onlyIfIncomplete = true) } throws refusal
        try {
            coordinator.checkIn(shown.id, true, checkIdentity = identity, onlyIfIncomplete = true) { shown }
            org.junit.Assert.fail("A rejected addition has no completion or follow-up to deliver")
        } catch (actual: CheckAlreadyRecorded) {
            assertSame(refusal, actual)
        }
        coVerify(exactly = 1) { checkInService.toggleCheckIn(context, shown.id, shown.uuid, identity = identity,
            onlyIfIncomplete = true) }
        val once = shown.copy(completionPolicy = "one_and_done")
        val authority = mockk<com.dayforge.domain.model.OneTimeActionAuthority>()
        coEvery { checkInService.toggleCheckIn(context, once.id, once.uuid, authority) } returns
            CheckInResult.Success(false, 0, false)
        assertEquals(HabitCompletionOutcome.NONE,
            coordinator.checkIn(once.id, true, oneTimeAuthority = authority, onlyIfIncomplete = true) { once })
        coVerify(exactly = 1) { checkInService.toggleCheckIn(context, once.id, once.uuid, authority) }
        val temporary = temporaryTask()
        coEvery { checkInService.toggleCheckIn(context, temporary.id) } returns CheckInResult.Success(false, 0, false)
        assertEquals(HabitCompletionOutcome.NONE, coordinator.checkIn(temporary.id, true, onlyIfIncomplete = true) { temporary })
        coVerify(exactly = 1) { checkInService.toggleCheckIn(context, temporary.id) }
        io.mockk.confirmVerified(checkInService, habitRepository, metricRepository)
    }

    @Test fun typedFollowUpsUseTheVerifiedPostCommitPlanNotTheOldCard() = runTest {
        val shown = habit(targetCycles = 1).copy(completionPolicy = "recurring",
            appearance = com.dayforge.domain.model.ObjectAppearance(
                com.dayforge.domain.model.IconReference.Role("habit.custom"), "#123456", "object"))
        val current = shown.copy(name = "Verified plan", targetCycles = 2)
        val identity = mockk<com.dayforge.domain.model.CheckActionIdentity>()
        val followUp = mockk<com.dayforge.data.repository.WidgetFactSnapshot>()
        every { followUp.habit } returns current
        every { followUp.completed } returns true
        coEvery { checkInService.toggleCheckIn(context, 7L, shown.uuid, identity = identity) } returns
            CheckInResult.Success(true, 2, true, followUp = followUp)
        val outcome = coordinator.checkIn(7L, finalizeTemporaryTasks = true, checkIdentity = identity) { shown }
        assertEquals(current, outcome.metricPromptHabit)
        assertEquals(2, outcome.goalProgress)
        org.junit.Assert.assertSame(followUp, outcome.followUp)
        coVerify(exactly = 0) { habitRepository.getHabitById(any()) }
    }

    @Test fun typedPromptUsesCommittedSourceDayRatherThanTheNewDaysCardState() = runTest {
        val shown = habit().copy(completionPolicy = "recurring",
            appearance = com.dayforge.domain.model.ObjectAppearance(
                com.dayforge.domain.model.IconReference.Role("habit.custom"), "#123456", "object"))
        val identity = mockk<com.dayforge.domain.model.CheckActionIdentity>()
        val followUp = mockk<com.dayforge.data.repository.WidgetFactSnapshot>()
        every { followUp.habit } returns shown
        every { followUp.completed } returns true
        coEvery { checkInService.toggleCheckIn(context, 7L, shown.uuid, identity = identity) } returns
            CheckInResult.Success(false, 1, false, followUp = followUp)
        val outcome = coordinator.checkIn(7L, true, checkIdentity = identity) { shown }
        assertEquals(shown, outcome.metricPromptHabit)
        assertNull(outcome.goalProgress)
        every { followUp.completed } returns false
        val undone = coordinator.checkIn(7L, true, checkIdentity = identity) { shown }
        assertNull(undone.metricPromptHabit)
        assertNull(undone.goalProgress)
        coVerify(exactly = 0) { habitRepository.getHabitById(any()) }
    }

    @Test fun anotherCompletionStillQualifyingTheDayCannotCreateAnInvitationForAnUndoOrNoChange() = runTest {
        val shown = habit().copy(completionPolicy = "recurring",
            appearance = com.dayforge.domain.model.ObjectAppearance(
                com.dayforge.domain.model.IconReference.Role("habit.custom"), "#123456", "object"))
        val identity = mockk<CheckActionIdentity>()
        val snapshot = mockk<com.dayforge.data.repository.WidgetFactSnapshot>()
        every { snapshot.habit } returns shown
        every { snapshot.completed } returns true
        for (change in listOf(CheckFactChange(CheckFactChange.Kind.ADDED, 21),
            CheckFactChange(CheckFactChange.Kind.REMOVED, 21), CheckFactChange(CheckFactChange.Kind.NO_CHANGE, null))) {
            coEvery { checkInService.toggleCheckIn(context, 7L, shown.uuid, identity = identity, captureChange = true) } returns
                CheckInResult.Success(true, 1, false, followUp = snapshot, checkChange = change)
            val outcome = coordinator.checkIn(7L, true, checkIdentity = identity, captureChange = true) { shown }
            assertSame(snapshot, outcome.followUp)
            assertSame(change, outcome.checkChange)
            assertEquals(if (change.kind == CheckFactChange.Kind.ADDED) shown else null, outcome.metricPromptHabit)
        }
    }

    @Test fun typedSuccessWithoutOriginalFollowUpCannotFallBackToLegacyPrompt() = runTest {
        val shown = habit().copy(completionPolicy = "recurring",
            appearance = com.dayforge.domain.model.ObjectAppearance(
                com.dayforge.domain.model.IconReference.Role("habit.custom"), "#123456", "object"))
        val identity = mockk<com.dayforge.domain.model.CheckActionIdentity>()
        coEvery { checkInService.toggleCheckIn(context, 7L, shown.uuid, identity = identity) } returns CheckInResult.Success(true, 1, false)
        try {
            coordinator.checkIn(7L, finalizeTemporaryTasks = true, checkIdentity = identity) { shown }
            org.junit.Assert.fail("Typed follow-up cannot reacquire numeric-ID authority")
        } catch (error: CommittedActionRefreshFailed) {
            assertEquals("COMPLETION_FOLLOW_UP_REQUIRED", error.cause?.message)
        }
        coVerify(exactly = 0) { metricRepository.getLinkedMetricSnapshots(any()) }
    }

    @Test fun checkObserverReachesTheOriginalWriterAndFollowUpFailureRetainsItsChange() = runTest {
        val shown = habit().copy(completionPolicy = "recurring", appearance = com.dayforge.domain.model.ObjectAppearance(
            com.dayforge.domain.model.IconReference.Role("habit.custom"), "#123456", "object"))
        val identity = mockk<CheckActionIdentity>()
        val change = CheckFactChange(CheckFactChange.Kind.REMOVED, 11L)
        val observed = mutableListOf<CheckFactChange>()
        val observer: (CheckFactChange) -> Unit = { observed.add(it) }
        coEvery { checkInService.toggleCheckIn(context, 7L, shown.uuid, identity = identity,
            captureChange = true, onLocalCheck = observer) } coAnswers {
            observer(change)
            CheckInResult.Success(false, 0, false, checkChange = change)
        }
        try {
            coordinator.checkIn(7L, true, checkIdentity = identity, captureChange = true, onLocalCheck = observer) { shown }
            org.junit.Assert.fail("Missing typed follow-up must still fail")
        } catch (error: CommittedActionRefreshFailed) {
            assertEquals("COMPLETION_FOLLOW_UP_REQUIRED", error.cause?.message)
            assertSame(change, error.checkChange)
        }
        assertSame(change, observed.single())
        coVerify(exactly = 1) { checkInService.toggleCheckIn(context, 7L, shown.uuid, identity = identity,
            captureChange = true, onLocalCheck = observer) }
    }

    @Test fun explicitCheckUndoKeepsTheRenderedIdentityAndRejectsOtherKindsBeforeLookup() = runTest {
        val shown = habit().copy(completionPolicy = "recurring", appearance = com.dayforge.domain.model.ObjectAppearance(
            com.dayforge.domain.model.IconReference.Role("habit.custom"), "#123456", "object"))
        val identity = mockk<CheckActionIdentity>()
        every { identity.habitId } returns shown.id
        every { identity.habitUuid } returns shown.uuid
        val change = CheckFactChange(CheckFactChange.Kind.REMOVED, 11L)
        coEvery { habitRepository.applyCheckChange(context, shown, null, identity, 11L) } returns change
        assertSame(change, coordinator.undoCheck(shown, 11L, identity))
        for ((row, ticket) in listOf(shown to null, shown.copy(uuid = "other") to identity,
            habit(HabitType.COUNTING) to null, habit(HabitType.TIMER) to null, temporaryTask() to null,
            habit().copy(completionPolicy = "one_and_done") to null, habit() to identity)) {
            try {
                coordinator.undoCheck(row, 11L, ticket)
                org.junit.Assert.fail("This control cannot authorize a recurring CHECK undo")
            } catch (error: IllegalArgumentException) {
                assertEquals(if (row == shown) "CHECK_ACTION_REQUIRED" else "CHECK_ACTION_EXPIRED", error.message)
            }
        }
        coVerify(exactly = 1) { habitRepository.applyCheckChange(context, shown, null, identity, 11L) }
        io.mockk.confirmVerified(habitRepository, checkInService)
    }

    @Test fun typedClickWithoutDisplayedIdentityDoesNotWriteOrCaptureNewAuthority() = runTest {
        val shown = habit().copy(completionPolicy = "recurring",
            appearance = com.dayforge.domain.model.ObjectAppearance(
                com.dayforge.domain.model.IconReference.Role("habit.custom"), "#123456", "object"))
        try {
            coordinator.checkIn(7L, finalizeTemporaryTasks = true) { shown }
            org.junit.Assert.fail("A stale card cannot adopt the current owner")
        } catch (error: IllegalArgumentException) { assertEquals("CHECK_ACTION_REQUIRED", error.message) }
        coVerify(exactly = 0) { checkInService.toggleCheckIn(any(), any(), any(), any(), any()) }
    }

    @Test fun visibleProjectionCanDisappearDuringIncrementWithoutLosingFollowUps() = runTest {
        val original = habit(targetCycles = 1)
        var displayed: HabitEntity? = original
        coEvery { checkInService.incrementCount(context, 7L) } coAnswers {
            displayed = null
            CheckInResult.Success(true, 1, true)
        }
        val outcome = coordinator.incrementCount(7L) { displayed }
        assertEquals(1, outcome.goalProgress)
        assertEquals(original, outcome.metricPromptHabit)
    }

    @Test fun ignoredCountdownClicksDoNotRepeatGoalOrMetricPrompts() = runTest {
        coEvery { checkInService.incrementCount(context, 7L) } returns CheckInResult.Success(true, 1, false, recorded = false)
        assertEquals(HabitCompletionOutcome.NONE, coordinator.incrementCount(7L) { habit(targetCycles = 1) })
    }

    @Test fun promptReadFailureDoesNotMisreportTheCommittedCheckIn() = runTest {
        val habit = temporaryTask()
        coEvery { checkInService.toggleCheckIn(context, 7L) } returns CheckInResult.Success(true, 1, true)
        coEvery { metricRepository.getLinkedMetricSnapshots(7L) } throws IllegalStateException("PROMPT_READ_FAILED")
        try {
            coordinator.checkIn(7L, finalizeTemporaryTasks = true) { habit }
            org.junit.Assert.fail("Prompt failure must remain visible")
        } catch (error: CommittedActionRefreshFailed) {
            assertEquals("PROMPT_READ_FAILED", error.cause?.message)
        }
        coVerify(exactly = 1) { checkInService.toggleCheckIn(context, 7L) }
    }

    private lateinit var context: Context
    private lateinit var checkInService: CheckInService
    private lateinit var habitRepository: HabitRepository
    private lateinit var metricRepository: MetricRepository
    private lateinit var coordinator: HabitCompletionCoordinator

    @Before
    fun setUp() {
        context = mockk(relaxed = true)
        checkInService = mockk()
        habitRepository = mockk()
        metricRepository = mockk()
        coordinator = HabitCompletionCoordinator(
            context,
            checkInService,
            habitRepository,
            metricRepository
        )
    }

    @Test
    fun normal_successful_check_in_requests_goal_and_metric_follow_ups() = runTest {
        val habit = habit(targetCycles = 2)
        coEvery { checkInService.toggleCheckIn(context, 7L) } returns
            CheckInResult.Success(completed = true, progress = 2, goalReached = true)

        val outcome = coordinator.checkIn(7L, finalizeTemporaryTasks = true) { habit }

        assertEquals(2, outcome.goalProgress)
        assertEquals(habit, outcome.metricPromptHabit)
        assertFalse(outcome.shouldDeleteTemporaryTask)
        coVerify(exactly = 0) { metricRepository.getLinkedMetricSnapshots(any()) }
    }

    @Test
    fun temporary_task_without_prompt_metrics_requests_deletion_only() = runTest {
        val habit = temporaryTask()
        coEvery { checkInService.toggleCheckIn(context, 7L) } returns
            CheckInResult.Success(completed = true, progress = 1, goalReached = true)
        coEvery { metricRepository.getLinkedMetricSnapshots(7L) } returns emptyList()

        val outcome = coordinator.checkIn(7L, finalizeTemporaryTasks = true) { habit }

        assertNull(outcome.goalProgress)
        assertNull(outcome.metricPromptHabit)
        assertTrue(outcome.shouldDeleteTemporaryTask)
        coVerify(exactly = 1) { metricRepository.getLinkedMetricSnapshots(7L) }
    }

    @Test
    fun temporary_task_with_prompt_metric_is_retained_for_prompt() = runTest {
        val habit = temporaryTask()
        coEvery { checkInService.toggleCheckIn(context, 7L) } returns
            CheckInResult.Success(completed = true, progress = 1, goalReached = true)
        coEvery { metricRepository.getLinkedMetricSnapshots(7L) } returns listOf(promptMetric())

        val outcome = coordinator.checkIn(7L, finalizeTemporaryTasks = true) { habit }

        assertNull(outcome.goalProgress)
        assertEquals(habit, outcome.metricPromptHabit)
        assertFalse(outcome.shouldDeleteTemporaryTask)
        coVerify(exactly = 1) { metricRepository.getLinkedMetricSnapshots(7L) }
    }

    @Test
    fun screen_without_temporary_task_finalization_treats_task_as_a_normal_habit() = runTest {
        val habit = temporaryTask()
        coEvery { checkInService.toggleCheckIn(context, 7L) } returns
            CheckInResult.Success(completed = true, progress = 1, goalReached = true)

        val outcome = coordinator.checkIn(7L, finalizeTemporaryTasks = false) { habit }

        assertEquals(1, outcome.goalProgress)
        assertEquals(habit, outcome.metricPromptHabit)
        assertFalse(outcome.shouldDeleteTemporaryTask)
        coVerify(exactly = 0) { metricRepository.getLinkedMetricSnapshots(any()) }
    }

    @Test fun thePageCanReportAKnownPreWriteRefusalWithoutEnablingFactChangeCapture() = runTest {
        coEvery { checkInService.toggleCheckIn(context, 7L) } returns CheckInResult.Error("Habit changed", rejectedBeforeWrite = true)
        assertEquals(HabitCompletionOutcome.NONE, coordinator.checkIn(7L, true) { habit() })
        assertTrue(coordinator.checkIn(7L, true, reportWriteRefusal = true) { habit() }.rejectedBeforeWrite)
        assertTrue(coordinator.checkIn(7L, true, reportWriteRefusal = true) { null }.rejectedBeforeWrite)
        coVerify(exactly = 2) { checkInService.toggleCheckIn(context, 7L) }
        coVerify(exactly = 0) { metricRepository.getLinkedMetricSnapshots(any()) }
    }

    @Test
    fun check_in_undo_has_no_follow_up_action() = runTest {
        coEvery { checkInService.toggleCheckIn(context, 7L) } returns
            CheckInResult.Success(completed = false, progress = 0, goalReached = false)

        val outcome = coordinator.checkIn(7L, finalizeTemporaryTasks = true) { habit() }

        assertEquals(HabitCompletionOutcome.NONE, outcome)
    }

    @Test
    fun failed_count_increment_has_no_success_follow_ups() = runTest {
        val habit = habit(type = HabitType.COUNTING)
        coEvery { checkInService.incrementCount(context, 7L) } returns
            CheckInResult.Error("failed")

        val outcome = coordinator.incrementCount(7L) { habit }

        assertEquals(HabitCompletionOutcome.NONE, outcome)
        coVerify(exactly = 1) { checkInService.incrementCount(context, 7L) }
        coVerify(exactly = 0) { metricRepository.getLinkedMetricSnapshots(any()) }
    }

    @Test
    fun successful_count_increment_below_target_still_requests_metric_prompt() = runTest {
        val habit = habit(type = HabitType.COUNTING, targetCycles = 2)
        coEvery { checkInService.incrementCount(context, 7L) } returns
            CheckInResult.Success(completed = false, progress = 0, goalReached = false)

        val outcome = coordinator.incrementCount(7L) { habit }

        assertNull(outcome.goalProgress)
        assertEquals(habit, outcome.metricPromptHabit)
        assertFalse(outcome.shouldDeleteTemporaryTask)
        coVerify(exactly = 1) { checkInService.incrementCount(context, 7L) }
    }

    @Test
    fun increment_failure_cancellation_and_committed_refresh_failure_are_not_retried() = runTest {
        val failures = listOf(
            IllegalStateException("WRITE_FAILED"),
            kotlinx.coroutines.CancellationException("CANCELLED"),
            CommittedActionRefreshFailed(IllegalStateException("REFRESH_FAILED"))
        )
        for (failure in failures) {
            coEvery { checkInService.incrementCount(context, 7L) } throws failure
            try {
                coordinator.incrementCount(7L) { habit(type = HabitType.COUNTING) }
                org.junit.Assert.fail("Must propagate the original failure")
            } catch (actual: Exception) {
                org.junit.Assert.assertSame(failure, actual)
            }
        }
        coVerify(exactly = failures.size) { checkInService.incrementCount(context, 7L) }
        coVerify(exactly = 0) { metricRepository.getLinkedMetricSnapshots(any()) }
    }

    @Test
    fun record_and_undo_delegate_to_repository() = runTest {
        coEvery { habitRepository.logCompletionWithReceipt(context, 7L, 3) } returns com.dayforge.data.repository.CountMutationResult(11L, null)
        coEvery { habitRepository.undoCompletionWithReceipt(context, 11L) } returns com.dayforge.data.repository.CountMutationResult(Unit, null)

        org.junit.Assert.assertNull(coordinator.recordCompletion(7L, 3))
        org.junit.Assert.assertNull(coordinator.undoCompletion(11L))

        coVerify(exactly = 1) { habitRepository.logCompletionWithReceipt(context, 7L, 3) }
        coVerify(exactly = 1) { habitRepository.undoCompletionWithReceipt(context, 11L) }
    }

    private fun temporaryTask() = habit(
        targetCycles = 1,
        failMode = FailMode.LOOSE,
        iconResId = 53
    )

    private fun habit(
        type: HabitType = HabitType.CHECK_IN,
        targetCycles: Int? = null,
        failMode: FailMode = FailMode.STRICT,
        iconResId: Int = 1
    ) = HabitEntity(
        id = 7L,
        name = "Habit",
        habitType = type,
        iconResId = iconResId,
        colorHex = "#2196F3",
        schedule = HabitSchedule.Daily,
        targetValue = 1,
        targetCycles = targetCycles,
        failMode = failMode
    )

    private fun promptMetric() = LinkedMetricSnapshot(
        habitId = 7L,
        metricId = 3L,
        metricName = "Weight",
        latestValue = null,
        unit = "kg",
        decimalPlaces = 1,
        showInHabitDetail = true,
        promptOnComplete = true
    )
}
