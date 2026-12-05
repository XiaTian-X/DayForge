package com.dayforge.domain.service

import android.content.Context
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.dayforge.data.local.entity.CompletionEntity
import com.dayforge.data.local.entity.HabitEntity
import com.dayforge.data.model.*
import com.dayforge.data.repository.*
import com.dayforge.domain.model.*
import io.mockk.*
import java.time.LocalDate
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
@OptIn(ExperimentalCoroutinesApi::class)
class CheckInServiceRefreshTest {
    private val context = mockk<Context>()
    private val repository = mockk<HabitRepository>()
    private val service = CheckInService(repository, mockk(), mockk())
    private val habit = HabitEntity(id = 7, name = "Count", habitType = HabitType.COUNTING,
        iconResId = 1, colorHex = "#123456", schedule = HabitSchedule.Daily, targetValue = 1,
        targetCycles = 1, completionPolicy = "recurring",
        appearance = ObjectAppearance(IconReference.Role("habit.custom"), "#123456", "object"))

    private val originalAuthority = mockk<ObjectEditAuthority>()

    private fun prepare(row: HabitEntity = habit): CompletionActionSnapshot {
        val captured = CompletionActionSnapshot(ObjectEditSnapshot(row, originalAuthority))
        coEvery { repository.prepareCompletion(row.id, any()) } returns captured
        coEvery { repository.getHabitForEditing(row.id) } returns captured.edit
        coEvery { repository.getHabitById(row.id) } returns row
        coEvery { repository.logCompletionWithReceipt(context, row.id, 1, originalAuthority, row.uuid) } returns CountMutationResult(10L, null)
        return captured
    }

    private fun preparedCount(history: CountHistory): RecurringCompletionSnapshot {
        val followUp = WidgetFactSnapshot(habit, mockk(), history.summary, history.completedToday,
            history.qualifiedDates.size)
        return RecurringCompletionSnapshot(habit, originalAuthority, null, history, followUp)
    }

    private fun checkProjection(row: HabitEntity, history: CheckHistory): RecurringCompletionSnapshot {
        val value = projectCheckDisplay(row, history, java.time.ZoneId.systemDefault())
        val followUp = WidgetFactSnapshot(row, mockk(), count = null, completed = value.completedToday,
            targetProgress = value.qualifiedDayCount, hasFailed = value.hasFailed, checkDisplay = value)
        return RecurringCompletionSnapshot(row, originalAuthority, checkHistory = null, countHistory = null,
            followUp = followUp, checkDisplay = value)
    }

    private fun prepareCheck(row: HabitEntity, latest: Long?): CompletionActionSnapshot {
        val today = LocalDate.now()
        val facts = listOfNotNull(latest?.let {
            CompletionEntity(id = it, habitId = row.id, date = System.currentTimeMillis(), recordedLocalDate = today.toString())
        })
        val captured = CompletionActionSnapshot(ObjectEditSnapshot(row, originalAuthority),
            checkProjection(row, CheckHistory(today, facts, null)))
        coEvery { repository.prepareCheckCompletionProjected(row.id, true) } returns captured
        return captured
    }

    private fun countProjection(count: CountHistory, row: HabitEntity = habit): RecurringCompletionSnapshot {
        val value = projectCountDisplay(row, count.summary, java.time.ZoneId.systemDefault())
        val followUp = WidgetFactSnapshot(row, mockk(), count = null,
            completed = value.completedToday, targetProgress = value.qualifiedDayCount,
            hasFailed = value.hasFailed, countDisplay = value)
        return RecurringCompletionSnapshot(row, originalAuthority, checkHistory = null, countHistory = null,
            followUp = followUp, countSummary = null, countDisplay = value)
    }

    private fun completedCount(row: HabitEntity = habit): CountHistory {
        val today = LocalDate.now()
        val policy = CountDayPolicy(row.targetValue, row.isCountdown)
        return CountHistory(today, mapOf(today to policy), mapOf(today to 1L), policy, emptySet(), emptyList())
    }

    private fun assertOutcome(result: CheckInResult, completed: Boolean, progress: Int, goalReached: Boolean,
        expected: RecurringCompletionSnapshot, recorded: Boolean = true) {
        assertTrue(result is CheckInResult.Success)
        result as CheckInResult.Success
        assertEquals(completed, result.completed)
        assertEquals(progress, result.progress)
        assertEquals(goalReached, result.goalReached)
        assertEquals(recorded, result.recorded)
        assertSame(expected.followUp, result.followUp)
        assertNull(result.command) // This service fixture supplies no durable END evidence.
    }

    @Test fun postCommitRaceRetriesOnlyFreshReadsAndWritesExactlyOnce() = runTest {
        val captured = prepare()
        val after = countProjection(completedCount())
        var reads = 0
        coEvery { repository.readCompletionAfterProjected(captured, true, 10L) } coAnswers {
            if (reads++ < 2) throw HabitReadSnapshotChanged("COUNT_ACTIVITY_CHANGED")
            after
        }
        assertOutcome(service.incrementCount(context, habit.id), true, 1, true, after)
        assertEquals(3, reads)
        coVerify(exactly = 1) { repository.logCompletionWithReceipt(context, habit.id, 1, originalAuthority, habit.uuid) }
        coVerify(exactly = 1) { repository.getHabitById(habit.id) }
        coVerify(exactly = 0) { repository.getCountHistory(any()) }
        coVerify(exactly = 0) { repository.getCountSummary(any()) }
    }

    @Test fun persistentRaceAndSecurityFailureAreReportedAsCommittedWithoutInventingProgress() = runTest {
        for (race in listOf(true, false)) {
            clearMocks(repository)
            val captured = prepare()
            var reads = 0
            coEvery { repository.readCompletionAfterProjected(captured, true, 10L) } coAnswers {
                reads++
                if (race) throw HabitReadSnapshotChanged("COUNT_ACTIVITY_CHANGED")
                else throw IllegalStateException("COUNT_SESSION_CHANGED")
            }
            try {
                service.incrementCount(context, habit.id)
                fail("A failed projection must not become a success with invented progress")
            } catch (error: CommittedActionRefreshFailed) {
                assertEquals(if (race) "COUNT_ACTIVITY_CHANGED" else "COUNT_SESSION_CHANGED", error.cause?.message)
            }
            assertEquals(if (race) 4 else 1, reads)
            coVerify(exactly = 1) { repository.logCompletionWithReceipt(context, habit.id, 1, originalAuthority, habit.uuid) }
        }
    }

    @Test fun writeFailureIsNotMisclassifiedAsCommitted() = runTest {
        prepare()
        coEvery { repository.logCompletionWithReceipt(context, habit.id, 1, originalAuthority, habit.uuid) } throws IllegalStateException("WRITE_DENIED")
        try { service.incrementCount(context, habit.id); fail("Write must fail") }
        catch (error: IllegalStateException) { assertEquals("WRITE_DENIED", error.message) }
        coVerify(exactly = 1) { repository.logCompletionWithReceipt(context, habit.id, 1, originalAuthority, habit.uuid) }
        coVerify(exactly = 0) { repository.readCompletionAfter(any(), any(), any()) }
        coVerify(exactly = 0) { repository.readCompletionAfterProjected(any(), any(), any()) }
        coVerify(exactly = 0) { repository.getCountHistory(any()) }
        coVerify(exactly = 0) { repository.getCountSummary(any()) }
    }

    @Test fun cancellationIsNeverWrappedOrRetried() = runTest {
        val captured = prepare()
        coEvery { repository.readCompletionAfterProjected(captured, true, 10L) } throws CancellationException("cancelled")
        try { service.incrementCount(context, habit.id); fail("Cancellation must escape") }
        catch (expected: CancellationException) { assertEquals("cancelled", expected.message) }
        coVerify(exactly = 1) { repository.readCompletionAfterProjected(captured, true, 10L) }
        coVerify(exactly = 1) { repository.logCompletionWithReceipt(context, habit.id, 1, originalAuthority, habit.uuid) }
    }

    @Test fun decrementUsesPreparedAndPostCommitSnapshotsWithoutRereadingLatestId() = runTest {
        prepare()
        val today = LocalDate.now()
        val policy = CountDayPolicy(1, false)
        val fact = com.dayforge.data.local.entity.CompletionEntity(id = 10, habitId = habit.id,
            date = System.currentTimeMillis(), recordedLocalDate = today.toString())
        val before = CountHistory(today, mapOf(today to policy), mapOf(today to 1L), policy, emptySet(), listOf(fact))
        val captured = CompletionActionSnapshot(ObjectEditSnapshot(habit, originalAuthority), preparedCount(before))
        val after = countProjection(before.copy(quantities = emptyMap(), completions = emptyList()))
        coEvery { repository.prepareCompletion(habit.id, true) } returns captured
        coEvery { repository.readCompletionAfterProjected(captured, false, null) } returns after
        coEvery { repository.undoCompletionWithReceipt(context, 10, authority = originalAuthority) } returns CountMutationResult(Unit, null)
        assertOutcome(service.decrementCount(context, habit.id), false, 0, false, after)
        coVerify(exactly = 1) { repository.prepareCompletion(habit.id, true) }
        coVerify(exactly = 1) { repository.readCompletionAfterProjected(captured, false, null) }
        coVerify(exactly = 0) { repository.getCountHistory(habit) }
        coVerify(exactly = 0) { repository.getCountSummary(habit) }
        coVerify(exactly = 0) { repository.getTodayCompletionId(any()) }
        coVerify(exactly = 0) { repository.getTodayCompletionCount(any()) }
        coVerify(exactly = 1) { repository.undoCompletionWithReceipt(context, 10, authority = originalAuthority) }
    }

    @Test fun projectedCheckReportsOnlyTheReturnedChangeBeforeItsFirstReadEvenAcrossReadRetries() = runTest {
        val row = habit.copy(habitType = HabitType.CHECK_IN)
        for (change in listOf(CheckFactChange(CheckFactChange.Kind.ADDED, 10L),
            CheckFactChange(CheckFactChange.Kind.REMOVED, 10L), CheckFactChange(CheckFactChange.Kind.NO_CHANGE, null))) {
            clearMocks(repository)
            val added = change.kind == CheckFactChange.Kind.ADDED
            val removeId = if (added) null else 10L
            val captured = prepareCheck(row, removeId)
            val changes = mutableListOf<CheckFactChange>()
            coEvery { repository.applyCheckChange(context, row, originalAuthority, null, removeId) } coAnswers {
                assertTrue(changes.isEmpty())
                change
            }
            val failure = IllegalStateException("CHECK_REFRESH_FAILED")
            var reads = 0
            coEvery { repository.readCompletionAfterProjected(captured, added, if (added) 10L else null) } coAnswers {
                assertSame(change, changes.single())
                if (reads++ == 0) throw HabitReadSnapshotChanged("CHECK_CHANGED")
                throw failure
            }
            try {
                service.toggleCheckIn(context, row.id, captureChange = true, onLocalCheck = { changes.add(it) })
                fail("The failed read cannot supply progress")
            } catch (error: CommittedActionRefreshFailed) {
                assertSame(failure, error.cause)
                assertSame(change, error.checkChange)
            }
            assertEquals(2, reads)
            assertEquals(listOf(change), changes)
            coVerify(exactly = 1) { repository.applyCheckChange(context, row, originalAuthority, null, removeId) }
        }
    }

    @Test fun lostCheckReturnNeverPublishesAndReadCancellationKeepsTheAlreadyReturnedFact() = runTest {
        val row = habit.copy(habitType = HabitType.CHECK_IN)
        val captured = prepareCheck(row, null)
        val changes = mutableListOf<CheckFactChange>()
        val original = CheckFactChange(CheckFactChange.Kind.ADDED, 10L)
        val lost = IllegalStateException("RETURN_LOST")
        coEvery { repository.applyCheckChange(context, row, originalAuthority, null, null) } throws lost
        try {
            service.toggleCheckIn(context, row.id, captureChange = true, onLocalCheck = { changes.add(it) })
            fail("A missing return cannot prove this operation")
        } catch (error: IllegalStateException) { assertSame(lost, error) }
        assertTrue(changes.isEmpty())
        coVerify(exactly = 0) { repository.readCompletionAfterProjected(any(), any(), any()) }

        coEvery { repository.applyCheckChange(context, row, originalAuthority, null, null) } returns original
        val cancelled = CancellationException("CHECK_CANCELLED")
        coEvery { repository.readCompletionAfterProjected(captured, true, 10L) } throws cancelled
        try {
            service.toggleCheckIn(context, row.id, captureChange = true, onLocalCheck = { changes.add(it) })
            fail("A cancelled caller cannot be given a projected result")
        } catch (error: CancellationException) { assertSame(cancelled, error) }
        assertSame(original, changes.single())
        coVerify(exactly = 2) { repository.applyCheckChange(context, row, originalAuthority, null, null) }
        coVerify(exactly = 1) { repository.readCompletionAfterProjected(captured, true, 10L) }
    }

    @Test fun optionalCheckObserverFailureDoesNotDropTheOriginalFollowUp() = runTest {
        val row = habit.copy(habitType = HabitType.CHECK_IN)
        val captured = prepareCheck(row, 10L)
        val change = CheckFactChange(CheckFactChange.Kind.REMOVED, 10L)
        val after = checkProjection(row, CheckHistory(LocalDate.now(), emptyList(), null))
        coEvery { repository.applyCheckChange(context, row, originalAuthority, null, 10L) } returns change
        coEvery { repository.readCompletionAfterProjected(captured, false, null) } returns after
        var calls = 0
        val outcome = service.toggleCheckIn(context, row.id, captureChange = true, onLocalCheck = {
            assertSame(change, it)
            calls++
            error("DISPLAY_UNAVAILABLE")
        }) as CheckInResult.Success
        assertEquals(1, calls)
        assertSame(change, outcome.checkChange)
        assertOutcome(outcome, false, 0, false, after)
        coVerify(exactly = 1) { repository.applyCheckChange(context, row, originalAuthority, null, 10L) }
        coVerify(exactly = 1) { repository.readCompletionAfterProjected(captured, false, null) }
    }

    @Test fun legacyUndoKeepsItsOriginalRemovalOnFirstReadFailureAndNeverReplacesAMissingTarget() = runTest {
        val row = habit.copy(habitType = HabitType.CHECK_IN, appearance = null, completionPolicy = null)
        val captured = CompletionActionSnapshot(ObjectEditSnapshot(row, null))
        coEvery { repository.prepareCheckCompletionProjected(row.id, true) } returns captured
        val removed = CheckFactChange(CheckFactChange.Kind.REMOVED, 10L)
        val changes = mutableListOf<CheckFactChange>()
        val failure = IllegalStateException("LEGACY_READ_FAILED")
        coEvery { repository.getHabitById(row.id) } returns row
        coEvery { repository.getTodayCompletionCount(row.id) } coAnswers {
            if (changes.isNotEmpty()) throw failure
            1
        }
        coEvery { repository.getTodayCompletionId(row.id) } returns 10L
        coEvery { repository.applyCheckChange(context, row, null, null, 10L) } returns removed
        try {
            service.toggleCheckIn(context, row.id, captureChange = true, onLocalCheck = { changes.add(it) })
            fail("The first post-undo read failed")
        } catch (error: CommittedActionRefreshFailed) {
            assertSame(failure, error.cause)
            assertSame(removed, error.checkChange)
        }
        assertSame(removed, changes.single())
        changes.clear()
        coEvery { repository.getTodayCompletionId(row.id) } returns null
        coEvery { repository.getHabitById(row.id) } coAnswers { if (changes.isEmpty()) row else throw failure }
        try {
            service.toggleCheckIn(context, row.id, captureChange = true, onLocalCheck = { changes.add(it) })
            fail("A missing target still has a fallible progress read")
        } catch (error: CommittedActionRefreshFailed) {
            assertSame(failure, error.cause)
            assertSame(changes.single(), error.checkChange)
            assertEquals(CheckFactChange(CheckFactChange.Kind.NO_CHANGE, null), error.checkChange)
        }
        coVerify(exactly = 1) { repository.applyCheckChange(context, row, null, null, 10L) }
        coVerify(exactly = 0) { repository.applyCheckChange(context, row, null, null, null) }
    }

    @Test fun addOnlyRejectsBothPreparedSourcesBeforeChoosingAnUndoOrPublishingAReceipt() = runTest {
        val row = habit.copy(habitType = HabitType.CHECK_IN)
        val today = LocalDate.now()
        val fact = CompletionEntity(id = 10L, habitId = row.id, date = System.currentTimeMillis(),
            recordedLocalDate = today.toString())
        val history = CheckHistory(today, listOf(fact), null)
        val projected = checkProjection(row, history)
        val complete = RecurringCompletionSnapshot(row, originalAuthority, history, null, projected.followUp)
        for (before in listOf(projected, complete)) {
            val captured = CompletionActionSnapshot(ObjectEditSnapshot(row, originalAuthority), before)
            coEvery { repository.prepareCheckCompletionProjected(row.id, true) } returns captured
            try {
                service.toggleCheckIn(context, row.id, captureChange = true, onlyIfIncomplete = true,
                    onLocalCheck = { fail("The existing fact does not belong to the stale click") })
                fail("A stale add cannot become a toggle")
            } catch (expected: CheckAlreadyRecorded) {
                assertEquals("CHECK_ALREADY_RECORDED", expected.message)
            }
        }
        coVerify(exactly = 2) { repository.prepareCheckCompletionProjected(row.id, true) }
        confirmVerified(repository)
    }

    @Test fun legacyAddOnlyStopsAtThePositiveDayCountWithoutLookingForARowToDelete() = runTest {
        val row = habit.copy(habitType = HabitType.CHECK_IN, appearance = null, completionPolicy = null)
        coEvery { repository.prepareCheckCompletionProjected(row.id, true) } returns
            CompletionActionSnapshot(ObjectEditSnapshot(row, null))
        coEvery { repository.getHabitById(row.id) } returns row
        coEvery { repository.getTodayCompletionCount(row.id) } returns 2
        try {
            service.toggleCheckIn(context, row.id, onlyIfIncomplete = true)
            fail("The add-only boundary must also hold without a companion receipt")
        } catch (expected: CheckAlreadyRecorded) {
            assertEquals("CHECK_ALREADY_RECORDED", expected.message)
        }
        coVerify(exactly = 1) { repository.prepareCheckCompletionProjected(row.id, true) }
        coVerify(exactly = 1) { repository.getHabitById(row.id) }
        coVerify(exactly = 1) { repository.getTodayCompletionCount(row.id) }
        confirmVerified(repository)
    }

    @Test fun aChangedPlanCannotDowngradeTheOriginalAddToAnotherKindsToggle() = runTest {
        val row = habit.copy(habitType = HabitType.CHECK_IN, appearance = null, completionPolicy = null)
        for (changed in listOf(row.copy(failMode = FailMode.LOOSE, targetCycles = 1, iconResId = 53),
            row.copy(completionPolicy = "one_and_done"), row.copy(habitType = HabitType.COUNTING))) {
            coEvery { repository.prepareCheckCompletionProjected(row.id, true) } returns
                CompletionActionSnapshot(ObjectEditSnapshot(changed, null))
            coEvery { repository.getHabitById(row.id) } returns changed
            try {
                service.toggleCheckIn(context, row.id, row.uuid, onlyIfIncomplete = true)
                fail("An ordinary add cannot adopt the new plan's operation")
            } catch (error: IllegalStateException) {
                assertEquals("CHECK_ACTION_EXPIRED", error.message)
            }
        }
        coVerify(exactly = 3) { repository.prepareCheckCompletionProjected(row.id, true) }
        coVerify(exactly = 3) { repository.getHabitById(row.id) }
        confirmVerified(repository)
    }

    @Test fun queuedAddReadsAfterTheFirstWriterAndCannotUndoItsNewCompletion() = runTest {
        val row = habit.copy(habitType = HabitType.CHECK_IN)
        val captured = prepareCheck(row, null)
        val today = LocalDate.now()
        val fact = CompletionEntity(id = 10L, habitId = row.id, date = System.currentTimeMillis(),
            recordedLocalDate = today.toString())
        val after = checkProjection(row, CheckHistory(today, listOf(fact), null))
        val change = CheckFactChange(CheckFactChange.Kind.ADDED, fact.id)
        val observed = mutableListOf<CheckFactChange>()
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        coEvery { repository.applyCheckChange(context, row, originalAuthority, null, null) } coAnswers {
            entered.complete(Unit)
            release.await()
            change
        }
        coEvery { repository.readCompletionAfterProjected(captured, true, fact.id) } returns after
        coEvery { repository.getHabitForEditing(row.id) } returns captured.edit
        coEvery { repository.getHabitById(row.id) } returns row
        coEvery { repository.getCheckProjection(row) } coAnswers {
            assertEquals(listOf(change), observed)
            requireNotNull(after.checkDisplay)
        }
        suspend fun add() = service.toggleCheckIn(context, row.id, captureChange = true, onlyIfIncomplete = true,
            onLocalCheck = { observed.add(it) })
        val first = async { add() }
        runCurrent()
        assertTrue(entered.isCompleted)
        val queued = async { runCatching { add() } }
        runCurrent()
        assertFalse(queued.isCompleted)
        coVerify(exactly = 1) { repository.getHabitForEditing(row.id) }
        release.complete(Unit)
        assertSame(change, (first.await() as CheckInResult.Success).checkChange)
        assertTrue(queued.await().exceptionOrNull() is CheckAlreadyRecorded)
        assertEquals(listOf(change), observed)
        coVerify(exactly = 1) { repository.prepareCheckCompletionProjected(row.id, true) }
        coVerify(exactly = 1) { repository.applyCheckChange(context, row, originalAuthority, null, null) }
        coVerify(exactly = 1) { repository.readCompletionAfterProjected(captured, true, fact.id) }
        coVerify(exactly = 1) { repository.getHabitById(row.id) }
        coVerify(exactly = 1) { repository.getCheckProjection(row) }
        confirmVerified(repository)
    }

    @Test fun checkUndoUsesTwoSnapshotsAndRetainsOtherSameDayFacts() = runTest {
        val check = habit.copy(habitType = HabitType.CHECK_IN)
        coEvery { repository.getHabitForEditing(check.id) } returns ObjectEditSnapshot(check, originalAuthority)
        coEvery { repository.getHabitById(check.id) } returns check
        val today = LocalDate.now()
        val first = com.dayforge.data.local.entity.CompletionEntity(id = 10, habitId = check.id,
            date = System.currentTimeMillis(), recordedLocalDate = today.toString())
        val latest = first.copy(id = 11)
        val captured = CompletionActionSnapshot(ObjectEditSnapshot(check, originalAuthority),
            checkProjection(check, CheckHistory(today, listOf(first, latest), null)))
        val after = checkProjection(check, CheckHistory(today, listOf(first), null))
        coEvery { repository.prepareCheckCompletionProjected(check.id, true) } returns captured
        coEvery { repository.readCompletionAfterProjected(captured, false, null) } returns after
        coEvery { repository.undoCompletion(context, 11, authority = originalAuthority) } just Runs
        assertOutcome(service.toggleCheckIn(context, check.id, onLocalCheck = { fail("Capture is disabled") }), true, 1, false, after)
        coVerify(exactly = 1) { repository.prepareCheckCompletionProjected(check.id, true) }
        coVerify(exactly = 1) { repository.readCompletionAfterProjected(captured, false, null) }
        coVerify(exactly = 0) { repository.getCheckHistory(check) }
        coVerify(exactly = 0) { repository.getCheckProjection(check) }
        coVerify(exactly = 0) { repository.getTodayCompletionCount(any()) }
        coVerify(exactly = 0) { repository.getTodayCompletionId(any()) }
        coVerify(exactly = 1) { repository.undoCompletion(context, 11, authority = originalAuthority) }
    }

    @Test fun noOpCountDoesNotAnnounceGoalOrClaimANewRecord() = runTest {
        val countdown = habit.copy(isCountdown = true)
        val captured = prepare(countdown)
        val after = countProjection(completedCount(countdown), countdown)
        coEvery { repository.logCompletionWithReceipt(context, habit.id, 1, originalAuthority, habit.uuid) } returns CountMutationResult(0L, null)
        coEvery { repository.readCompletionAfterProjected(captured, false, null) } returns after
        assertOutcome(service.incrementCount(context, habit.id), true, 1, false, after, recorded = false)
        coVerify(exactly = 1) { repository.logCompletionWithReceipt(context, habit.id, 1, originalAuthority, habit.uuid) }
        coVerify(exactly = 1) { repository.readCompletionAfterProjected(captured, false, null) }
        coVerify(exactly = 0) { repository.readCompletionAfter(any(), true, any()) }
        coVerify(exactly = 0) { repository.readCompletionAfterProjected(any(), true, any()) }
    }

    @Test fun queuedActionCapturesOriginalTicketBeforeWaitingAndDoesNotPrepareAgain() = runTest {
        val captured = prepare()
        val firstWriteEntered = CompletableDeferred<Unit>()
        val releaseFirstWrite = CompletableDeferred<Unit>()
        val queuedCaptured = CompletableDeferred<Unit>()
        val queuedAuthority = mockk<ObjectEditAuthority>()
        val queued = ObjectEditSnapshot(habit, queuedAuthority)
        coEvery { repository.getHabitForEditing(habit.id) } coAnswers {
            queuedCaptured.complete(Unit)
            queued
        }
        coEvery { repository.logCompletionWithReceipt(context, habit.id, 1, originalAuthority, habit.uuid) } coAnswers {
            firstWriteEntered.complete(Unit)
            releaseFirstWrite.await()
            CountMutationResult(10L, null)
        }
        coEvery { repository.logCompletionWithReceipt(context, habit.id, 1, queuedAuthority, habit.uuid) } throws
            IllegalStateException("ORIGINAL_TICKET_EXPIRED")
        val after = countProjection(completedCount())
        coEvery { repository.readCompletionAfterProjected(captured, true, 10L) } returns after
        val first = async { service.incrementCount(context, habit.id) }
        runCurrent()
        assertTrue(firstWriteEntered.isCompleted)
        val second = async { runCatching { service.incrementCount(context, habit.id) } }
        runCurrent()
        assertTrue(queuedCaptured.isCompleted)
        assertFalse(second.isCompleted)
        // A new plan is visible by the time the queued action obtains its lock. The repository
        // must still receive the original captured ticket and reject it, never a fresh ticket.
        coEvery { repository.getHabitById(habit.id) } returns habit.copy(targetCycles = 2)
        releaseFirstWrite.complete(Unit)
        assertOutcome(first.await(), true, 1, true, after)
        assertEquals("ORIGINAL_TICKET_EXPIRED", second.await().exceptionOrNull()?.message)
        coVerify(exactly = 1) { repository.prepareCompletion(habit.id, false) }
        coVerify(exactly = 1) { repository.getHabitForEditing(habit.id) }
        coVerify(exactly = 1) { repository.logCompletionWithReceipt(context, habit.id, 1, queuedAuthority, habit.uuid) }
    }

    @Test fun failedPreparationReleasesActionLockForTheNextFastPath() = runTest {
        val captured = prepare()
        var prepares = 0
        coEvery { repository.prepareCompletion(habit.id, false) } coAnswers {
            if (prepares++ == 0) throw IllegalStateException("PREPARE_FAILED")
            captured
        }
        val after = countProjection(completedCount())
        coEvery { repository.readCompletionAfterProjected(captured, true, 10L) } returns after
        try { service.incrementCount(context, habit.id); fail("Preparation must fail") }
        catch (error: IllegalStateException) { assertEquals("PREPARE_FAILED", error.message) }
        assertOutcome(service.incrementCount(context, habit.id), true, 1, true, after)
        assertEquals(2, prepares)
        coVerify(exactly = 0) { repository.getHabitForEditing(any()) }
        coVerify(exactly = 1) { repository.logCompletionWithReceipt(context, habit.id, 1, originalAuthority, habit.uuid) }
    }

    @Test fun cancelledPreparationReleasesActionLockWithoutWritingOrReplaying() = runTest {
        val captured = prepare()
        val entered = CompletableDeferred<Unit>()
        val never = CompletableDeferred<Unit>()
        var prepares = 0
        coEvery { repository.prepareCompletion(habit.id, false) } coAnswers {
            if (prepares++ == 0) {
                entered.complete(Unit)
                never.await()
            }
            captured
        }
        val after = countProjection(completedCount())
        coEvery { repository.readCompletionAfterProjected(captured, true, 10L) } returns after
        val cancelled = async { service.incrementCount(context, habit.id) }
        runCurrent()
        assertTrue(entered.isCompleted)
        cancelled.cancelAndJoin()
        coVerify(exactly = 0) { repository.logCompletionWithReceipt(context, habit.id, 1, originalAuthority, habit.uuid) }
        assertOutcome(service.incrementCount(context, habit.id), true, 1, true, after)
        assertEquals(2, prepares)
        coVerify(exactly = 0) { repository.getHabitForEditing(any()) }
        coVerify(exactly = 1) { repository.logCompletionWithReceipt(context, habit.id, 1, originalAuthority, habit.uuid) }
    }

    @Test fun checkIdentityFromAnotherAccountIsRejectedBeforeAnyFactWrite() = runTest {
        val check = habit.copy(habitType = HabitType.CHECK_IN)
        val account = com.dayforge.data.local.LocalDataSession(
            com.dayforge.data.local.AuthenticationSession("account", "generation"), null, null)
        val other = account.copy(authentication = account.authentication.copy(userId = "other-account"))
        val plan = kotlinx.serialization.json.JsonObject(emptyMap())
        val authority = ObjectEditAuthority(account, check.uuid, "plan_node", plan,
            capturedDeviceId = "device", completionDeviceCaptured = true)
        val captured = CompletionActionSnapshot(ObjectEditSnapshot(check, authority))
        val stale = CheckActionIdentity(other, check.id, check.uuid, "device", plan, null)
        coEvery { repository.prepareCheckCompletionProjected(check.id, true) } returns captured
        coEvery { repository.getHabitById(check.id) } returns check
        try {
            service.toggleCheckIn(context, check.id, check.uuid, identity = stale)
            fail("An old display must not adopt the freshly captured account ticket")
        } catch (error: IllegalStateException) {
            assertEquals("CHECK_ACTION_EXPIRED", error.message)
        }
        coVerify(exactly = 1) { repository.prepareCheckCompletionProjected(check.id, true) }
        coVerify(exactly = 1) { repository.getHabitById(check.id) }
        coVerify(exactly = 0) { repository.getCheckHistory(any()) }
        coVerify(exactly = 0) { repository.readCompletionAfter(any(), any(), any()) }
        coVerify(exactly = 0) {
            repository.logCompletion(any(), any(), any(), any(), any(), any(), any(), any())
        }
        coVerify(exactly = 0) { repository.undoCompletion(any(), any(), any(), any(), any(), any(), any()) }
        confirmVerified(repository) // The original scope rejection must precede all write and read-after paths.
    }
}
