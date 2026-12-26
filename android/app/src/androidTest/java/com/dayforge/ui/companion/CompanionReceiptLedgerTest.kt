package com.dayforge.ui.companion

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.dayforge.data.local.DatabaseEpochPublication
import com.dayforge.data.local.DatabaseObjectSelection
import com.dayforge.data.model.CheckFactChange
import com.dayforge.domain.service.HabitCompletionOutcome
import com.dayforge.domain.service.CompletionReceiptOrigin
import com.dayforge.data.repository.CountCommandReceipt
import com.dayforge.data.repository.CountCommandStore
import com.dayforge.data.repository.TimerTerminalFeedback
import kotlinx.coroutines.runBlocking
import com.dayforge.ui.CountButtonModel
import io.mockk.every
import io.mockk.mockk
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Controlled delivery order, including two terminals before the same render pass. */
@RunWith(AndroidJUnit4::class)
class CompanionReceiptLedgerTest {
    private var now = 100L
    private var live = true
    private var valid = true
    private val publication = DatabaseEpochPublication(Any(), { valid },
        { if (valid) { it(); true } else false }, { valid && it() })
    private val visit = CompanionVisit(clock = { now }) { live }
    private fun source(id: Long) = DatabaseObjectSelection.habit(id, "source-$id", publication)
    private val a = source(1)
    private val b = source(2)

    private fun request(row: DatabaseObjectSelection, activity: CompanionActivity = CompanionActivity.CHECK,
        round: String = "original") = requireNotNull(visit.request(row, "Same name", activity, round) {})

    private fun save(item: CompanionAttempt, fact: Long = item.selection.id) {
        item.check(HabitCompletionOutcome(checkChange = CheckFactChange(CheckFactChange.Kind.ADDED, fact)))
        item.finish()
    }

    private fun count(row: DatabaseObjectSelection, round: String = "original") =
        request(row, CompanionActivity.COUNT, round).also { it.admitted() }

    private fun model(id: String, result: CountButtonModel.Kind = CountButtonModel.Kind.SAVED_ADD) =
        mockk<CountButtonModel> {
            every { commandId } returns id
            every { kind } returns result
        }

    @Test fun delayedAdmissionAndOppositeReturnsLeaveTwoReceiptsButOnlyOneBusinessOwner() {
        val first = request(a)
        val second = request(b)
        second.admitted()
        first.admitted()
        first.localCheck(CheckFactChange(CheckFactChange.Kind.ADDED, a.id))
        assertTrue(visit.receipts().isEmpty())
        save(second)
        assertSame(first, visit.waitingAttempt())
        assertEquals(listOf(second), visit.receipts())
        first.check(HabitCompletionOutcome(checkChange = CheckFactChange(CheckFactChange.Kind.ADDED, a.id)))
        assertEquals(listOf(first, second), visit.receipts())
        first.finish()
        assertSame(second, visit.current)
        assertNull(visit.buttonStatus(a.uuid))
        assertSame(first, visit.cardStatus(a.uuid))
        assertSame(second, visit.cardStatus(b.uuid))
        first.headerClaimed = true
        first.markReceiptDrawn(CompanionReceiptPlace.CARD)
        assertNull(first.deliveredAt)
        now = 500
        first.markReceiptDrawn(CompanionReceiptPlace.HEADER)
        now = 900
        first.markReceiptDrawn(CompanionReceiptPlace.HEADER)
        second.markReceiptDrawn(CompanionReceiptPlace.CARD)
        assertEquals(500L, first.deliveredAt)
        assertEquals(900L, second.deliveredAt)
        visit.expireReceipt(second)
        assertNull(visit.current)
        assertSame(first, visit.cardStatus(a.uuid))
        assertEquals(listOf(first), visit.receipts())
    }

    @Test fun answeringOneSourceOwnsItsResultAndOutlivesTheTransientDeadline() {
        val first = request(a)
        val second = request(b)
        first.admitted()
        second.admitted()
        val owner = Any()
        visit.ask(requireNotNull(visit.subject(a.uuid)), owner)
        save(second)
        save(first)
        first.markReceiptDrawn(CompanionReceiptPlace.CARD)
        first.markReceiptDrawn(CompanionReceiptPlace.HEADER)
        assertNull(first.deliveredAt)
        first.markReceiptDrawn(CompanionReceiptPlace.ANSWER)
        second.markReceiptDrawn(CompanionReceiptPlace.CARD)
        assertEquals(CompanionReceiptPlace.ANSWER, first.receiptPlace)
        assertNull(visit.cardStatus(a.uuid))
        visit.expireReceipt(first)
        assertSame(first, visit.answerFor(owner)?.attempt)
        assertSame(second, visit.current)
        visit.closeAnswer(owner)
        assertEquals(listOf(second), visit.receipts())
    }

    @Test fun concurrentGroupsHaveSeparateQuietPeriodsAndOnlyConsumeTheirOwnCompleteDraw() {
        val a1 = count(a)
        a1.count(model("a1"))
        a1.finish()
        val b1 = count(b)
        b1.count(model("b1"))
        b1.finish()
        now += 300
        val a2 = count(a)
        val accepted = model("a2")
        a2.countButtonDrawn(accepted)
        a2.count(accepted)
        a2.count(accepted)
        assertNull(visit.summaryDelayMillis(a2))
        a2.finish()
        now += 200
        val b2 = count(b)
        b2.count(model("b2"))
        b2.finish()
        assertSame(a1.group, a2.group)
        assertSame(b1.group, b2.group)
        assertNotSame(a2.group, b2.group)
        assertEquals(500L, visit.summaryDelayMillis(a2))
        assertEquals(700L, visit.summaryDelayMillis(b2))
        assertNull(visit.summaryDelayMillis(a1))
        now += 500
        visit.announceCount(a2)
        visit.announceCount(b2)
        assertEquals(2, a2.summary)
        assertNull(visit.summaryDelayMillis(a2))
        assertEquals(0, b2.summary)
        assertSame(b2, visit.current)
        assertEquals(CompanionReceiptPlace.CARD, a2.receiptPlace)
        assertNull(a2.summaryDeliveredAt)
        a2.summaryHeaderClaimed = true
        a2.markSummaryDrawn(CompanionReceiptPlace.BUBBLE)
        assertNull(a2.summaryPlace)
        now += 200
        visit.announceCount(b2)
        assertEquals(2, b2.summary)
        a2.markSummaryDrawn(CompanionReceiptPlace.HEADER)
        b2.markSummaryDrawn(CompanionReceiptPlace.BUBBLE)
        now += 150
        b2.markSummaryDrawn(CompanionReceiptPlace.CARD)
        assertEquals(CompanionReceiptPlace.HEADER, a2.summaryPlace)
        assertEquals(CompanionReceiptPlace.BUBBLE, b2.summaryPlace)
        assertEquals(1_300L, b2.summaryDeliveredAt)
        visit.expireReceipt(a2)
        assertSame(b2, visit.current)
        assertEquals(listOf(b2), visit.receipts())
    }

    @Test fun oldSameCardUndoCannotStrandTheNewlyConfirmedSingleReceipt() {
        val old = count(a)
        val current = count(a)
        current.count(model("fresh"))
        current.finish()
        old.count(model("undo", CountButtonModel.Kind.SAVED_UNDO))
        old.finish()
        now += 700
        visit.announceCount(current)
        assertEquals(1, current.summary)
        assertNull(visit.summaryDelayMillis(current))
        assertSame(current, visit.cardStatus(a.uuid))
        assertEquals(listOf(current), visit.receipts())
    }

    @Test fun supersededIdentityCannotDrawOrRemoveItsReplacementAndNegativeResultsDoNotInheritAdds() {
        val delayed = request(a)
        val earlier = request(a)
        earlier.admitted()
        save(earlier)
        val next = request(a)
        next.admitted()
        save(next, 3)
        delayed.admitted()
        save(delayed, 4)
        earlier.markReceiptDrawn(CompanionReceiptPlace.CARD)
        assertNull(earlier.deliveredAt)
        visit.expireReceipt(earlier)
        assertEquals(listOf(next), visit.receipts())
        assertSame(next, visit.cardStatus(a.uuid))
        val undo = request(a)
        undo.admitted()
        undo.removing()
        undo.check(HabitCompletionOutcome(checkChange = CheckFactChange(CheckFactChange.Kind.REMOVED, 3)))
        undo.finish()
        assertEquals(listOf(undo), visit.receipts())
        assertFalse(undo.hasSavedReceipt)
        assertFalse(next in visit.receipts())
        assertEquals(CompanionPhase.UNDONE, visit.cardStatus(a.uuid)?.phase)
        val old = count(b)
        old.count(model("old"))
        old.finish()
        val changed = count(b, "new")
        changed.count(model("new"))
        changed.finish()
        now += 700
        visit.announceCount(old)
        visit.announceCount(changed)
        assertEquals(0, old.summary)
        assertEquals(1, changed.summary)
        val noChange = count(b, "new")
        noChange.count(model("none", CountButtonModel.Kind.NO_EFFECT))
        noChange.finish()
        assertEquals(listOf(undo, noChange), visit.receipts())
        assertFalse(noChange.hasSavedReceipt)
        assertFalse(changed in visit.receipts())
        assertEquals(CompanionPhase.NO_CHANGE, visit.cardStatus(b.uuid)?.phase)
    }

    @Test fun onlyConfirmedDirectionsSurviveInterleavingWithoutCountingAsNewAdditions() {
        val unproven = request(a)
        unproven.admitted()
        unproven.result(CompanionPhase.UNDONE)
        unproven.finish()
        assertFalse(unproven.hasDirectReceipt)
        assertTrue(visit.receipts().isEmpty())

        val unchanged = CheckFactChange(CheckFactChange.Kind.NO_CHANGE, null)
        val single = request(a)
        single.admitted()
        single.check(HabitCompletionOutcome(checkChange = unchanged))
        single.finish()
        assertTrue(single.hasDirectReceipt)
        assertSame(single, visit.cardStatus(a.uuid))
        assertTrue(visit.receipts().isEmpty())

        val earlier = request(a)
        earlier.admitted()
        val latest = request(b)
        latest.admitted()
        earlier.localCheck(unchanged)
        assertFalse(earlier.hasDirectReceipt)
        earlier.check(HabitCompletionOutcome(checkChange = unchanged))
        earlier.finish()
        latest.check(HabitCompletionOutcome(checkChange = unchanged))
        latest.finish()
        assertSame(latest, visit.current)
        assertSame(earlier, visit.cardStatus(a.uuid))
        assertEquals(listOf(earlier, latest), visit.receipts())
        assertTrue(visit.receipts().none { it.hasSavedReceipt || it.autoGrowth != null })
        assertNull(visit.relief)
        assertNull(visit.buttonGuard)
    }

    @Test fun originalCountButtonProofBindsBothNegativeDirectionsWithoutASummary() {
        val undo = count(a)
        val noEffect = count(b)
        val removed = model("remove", CountButtonModel.Kind.SAVED_UNDO)
        val unchanged = model("noop", CountButtonModel.Kind.NO_EFFECT)
        undo.countButtonDrawn(removed)
        undo.count(removed)
        undo.finish()
        noEffect.count(unchanged)
        noEffect.finish()
        noEffect.countButtonDrawn(removed)
        assertNull(noEffect.deliveredAt)
        noEffect.countButtonDrawn(unchanged)
        assertEquals(listOf(undo, noEffect), visit.receipts())
        assertNull(visit.relief)
        now += 1_000
        for (item in listOf(undo, noEffect)) {
            assertEquals(CompanionReceiptPlace.CARD, item.receiptPlace)
            assertTrue(item.hasDirectReceipt)
            assertFalse(item.hasSavedReceipt)
            assertNull(visit.summaryDelayMillis(item))
            visit.announceCount(item)
            assertEquals(0, item.summary)
            assertNull(item.summaryPlace)
        }
    }

    @Test fun unreadHeaderSurvivesCoverAndRejectedNewInputButNotTheNextVerifiedFact() {
        val old = request(a)
        old.admitted()
        save(old)
        old.headerClaimed = true
        val other = request(b)
        other.admitted()
        save(other)
        other.headerClaimed = true
        other.markReceiptDrawn(CompanionReceiptPlace.HEADER)
        live = false
        visit.cover()
        assertTrue(visit.receipts().isEmpty())
        live = true
        visit.uncover()
        assertEquals(listOf(old), visit.receipts())
        assertNull(visit.current)
        assertNull(visit.buttonGuard)
        val refused = request(a)
        refused.admitted()
        assertEquals(listOf(old), visit.receipts())
        assertSame(refused, visit.cardStatus(a.uuid))
        assertTrue(refused.rejectBeforeWrite())
        refused.finish()
        assertEquals(listOf(old), visit.receipts())
        assertTrue(visit.canInspect(refused))
        val replacement = request(a)
        replacement.admitted()
        assertEquals(listOf(old), visit.receipts())
        val removed = CheckFactChange(CheckFactChange.Kind.REMOVED, a.id)
        replacement.localCheck(removed)
        assertTrue(visit.receipts().isEmpty())
        old.markReceiptDrawn(CompanionReceiptPlace.HEADER)
        assertNull(old.deliveredAt)
        replacement.check(HabitCompletionOutcome(checkChange = removed))
        replacement.finish()
        assertEquals(listOf(replacement), visit.receipts())
        assertTrue(visit.canInspect(refused))
    }

    @Test fun unreadSummarySurvivesOnlyItsOwnVisitAndValidSource() {
        val first = count(a)
        first.count(model("first"))
        first.finish()
        val last = count(a)
        val lastModel = model("last")
        last.count(lastModel)
        last.countButtonDrawn(lastModel)
        last.finish()
        now += 700
        visit.announceCount(last)
        assertEquals(2, last.summary)
        last.summaryHeaderClaimed = true
        visit.cover()
        visit.uncover()
        assertEquals(listOf(last), visit.receipts())
        assertNull(last.summaryDeliveredAt)
        assertNull(visit.current)
        val next = count(a, "different")
        assertTrue(visit.receipts().isEmpty())
        next.count(model("different"))
        next.finish()
        next.headerClaimed = true
        visit.obscure()
        visit.uncover()
        assertTrue(visit.receipts().isEmpty())
    }

    @Test fun refusalReleasesOnlyItsOwnLayoutHintEvenWithoutAnOperationBody() {
        val denied = request(a, CompanionActivity.COUNT)
        val later = request(b)
        val feedback = CompletionFailureFeedback(CompletionFeedbackPage.Standalone, publication, denied)
        var original = false
        feedback.publish { original = true }
        assertTrue(original)
        denied.finish()
        assertTrue(visit.awaitingSource)
        assertTrue(visit.inProgress().isEmpty())
        later.admitted()
        assertFalse(visit.awaitingSource)
        assertSame(later, visit.waitingAttempt())
        val busy = request(a, CompanionActivity.COUNT)
        CompletionFailureFeedback(CompletionFeedbackPage.Standalone, publication, busy).publish { }
        assertFalse(visit.awaitingSource)
        assertSame(later, visit.waitingAttempt())
        assertTrue(visit.receipts().isEmpty())
    }

    @Test fun publicationGuardExpiresIndependentlyOfReadingAndCannotReleaseAnotherSource() {
        val saved = request(a)
        saved.admitted()
        val added = CheckFactChange(CheckFactChange.Kind.ADDED, a.id)
        saved.localCheck(added)
        visit.endButtonGuard(saved)
        assertNull(visit.buttonGuard)
        assertSame(saved, visit.buttonStatus(a.uuid))
        now = 200
        save(saved)
        assertEquals(200L, saved.buttonGuardAt)
        saved.headerClaimed = true
        assertSame(saved, visit.buttonGuard)
        visit.expireReceipt(saved)
        assertNull(visit.current)
        assertTrue(visit.receipts().isEmpty())
        assertSame(saved, visit.buttonStatus(a.uuid))
        assertNull(visit.cardStatus(a.uuid))
        val already = request(b)
        already.admitted()
        assertNull(visit.buttonStatus(a.uuid))
        now = 400
        assertTrue(already.alreadyRecorded())
        already.finish()
        already.headerClaimed = true
        visit.endButtonGuard(saved)
        assertSame(already, visit.buttonGuard)
        assertSame(already, visit.buttonStatus(b.uuid))
        assertEquals(400L, already.buttonGuardAt)
        assertTrue(already.hasDirectReceipt)
        assertFalse(already.hasSavedReceipt)
        now += 4_000
        visit.endButtonGuard(already)
        assertNull(visit.buttonGuard)
        assertNull(visit.buttonStatus(b.uuid))
        assertSame(already, visit.cardStatus(b.uuid))
        assertEquals(listOf(already), visit.receipts())
        assertNull(already.deliveredAt)
        already.markReceiptDrawn(CompanionReceiptPlace.HEADER)
        assertEquals(4_400L, already.deliveredAt)
        assertNull(visit.buttonStatus(b.uuid))
    }

    @Test fun failedProgressRetainsTheOriginalProblemWithoutATimedGuard() {
        val item = request(a)
        item.admitted()
        item.localCheck(CheckFactChange(CheckFactChange.Kind.ADDED, a.id))
        assertTrue(item.failed(IllegalStateException("Follow-up unavailable")))
        item.finish()
        assertNull(visit.buttonGuard)
        visit.endButtonGuard(item)
        assertTrue(visit.receipts().isEmpty())
        assertSame(item, visit.buttonStatus(a.uuid))
        assertTrue(item.awaitingCheckRow)
        assertTrue(visit.canInspect(item))
    }

    @Test fun expiredSourcesAndAClosedVisitNeverReceiveLateDraws() {
        val first = request(a)
        var sameRound = true
        first.bindCheck { sameRound }
        first.admitted()
        save(first)
        sameRound = false
        assertTrue(visit.receipts().isEmpty())
        visit.discardExpiredChecks()
        sameRound = true
        first.markReceiptDrawn(CompanionReceiptPlace.CARD)
        assertNull(first.receiptPlace)
        val second = request(b)
        second.admitted()
        save(second)
        valid = false
        visit.discardExpiredChecks()
        valid = true
        assertTrue(visit.receipts().isEmpty())
        val third = request(a)
        third.admitted()
        save(third, 4)
        live = false
        visit.cover()
        live = true
        visit.uncover()
        assertTrue(visit.receipts().isEmpty())
        third.markReceiptDrawn(CompanionReceiptPlace.HEADER)
        assertNull(third.deliveredAt)
        val last = request(a)
        last.admitted()
        save(last, 5)
        visit.leave()
        last.markReceiptDrawn(CompanionReceiptPlace.CARD)
        assertNull(last.deliveredAt)
        assertTrue(visit.receipts().isEmpty())
    }

    @Test fun aLongVisitKeepsAnOpenQuestionAndFreshReceiptsButNeverReadmitsAnOldDelivery() = runBlocking<Unit> {
        val first = request(a)
        first.admitted()
        val owner = Any()
        val problem = request(source(3))
        problem.admitted()
        assertTrue(problem.rejectBeforeWrite())
        problem.finish()
        val old = request(b)
        // These gestures precede the question. Later genuine gestures should
        // interrupt it, unlike late admission of already issued requests.
        val queued = List(CompanionReplayGuard.CAPACITY + 8) { request(b) }
        val replay = request(b)
        val latest = request(b)
        visit.ask(requireNotNull(visit.subject(a.uuid)), owner)
        old.admitted()
        val add = CheckFactChange(CheckFactChange.Kind.ADDED, 4000)
        withCompletionOrigin(old, null) {
            CompletionReceiptOrigin.check(b.id, b.uuid, add)
            old.localCheck(add)
            assertEquals(CompanionPhase.CHECK_ADD_READING, old.phase)
            assertTrue(old.failed(IllegalStateException("after local receipt")))
        }
        old.finish()
        assertEquals(CompanionPhase.REFRESH_FAILED, old.phase)
        assertNull(old.origin)
        queued.forEachIndexed { index, row ->
            row.admitted()
            // Deliberately reverse IDs. A high-water mark would swallow valid removals.
            val change = CheckFactChange(CheckFactChange.Kind.REMOVED, 3000L - index)
            withCompletionOrigin(row, null) {
                CompletionReceiptOrigin.check(b.id, b.uuid, change)
                row.localCheck(change)
                assertEquals(CompanionPhase.CHECK_UNDO_READING, row.phase)
                row.check(HabitCompletionOutcome(checkChange = change))
            }
            row.finish()
            assertEquals(CompanionPhase.UNDONE, row.phase)
            assertNull(row.origin)
            assertSame(first, visit.answerFor(owner)?.attempt)
        }
        assertEquals(CompanionReplayGuard.CAPACITY, visit.unboundKeys)
        replay.admitted()
        replay.localCheck(add)
        replay.check(HabitCompletionOutcome(checkChange = add))
        replay.finish()
        assertFalse(replay.hasSavedReceipt)
        assertFalse(old.hasSavedReceipt)
        latest.admitted()
        withCompletionOrigin(latest, null) {
            val fresh = add.copy(factId = 9000)
            CompletionReceiptOrigin.check(b.id, b.uuid, fresh)
            latest.localCheck(add)
            latest.check(HabitCompletionOutcome(checkChange = add))
            assertSame(latest, visit.waitingAttempt())
            assertEquals(CompanionPhase.WRITING, latest.phase)
            latest.localCheck(fresh)
            assertEquals(CompanionPhase.CHECK_ADD_READING, latest.phase)
            latest.check(HabitCompletionOutcome(checkChange = fresh.copy(reachedFirstWeek = true)))
            latest.check(HabitCompletionOutcome(checkChange = add))
        }
        latest.finish()
        assertTrue(latest.hasSavedReceipt)
        assertSame(first, visit.answerFor(owner)?.attempt)
        assertTrue(visit.canInspect(problem))
        assertEquals(1, visit.pendingTurns().size)
        assertNull(visit.relief)
        first.finish()
        visit.leave()
        assertEquals(0, visit.unboundKeys)
        assertTrue(visit.pendingTurns().isEmpty())
    }

    @Test fun fullReplayGuardCannotSwallowANewCountOrAuthorizeARecoveredCommand() = runBlocking<Unit> {
        repeat(CompanionReplayGuard.CAPACITY) { assertTrue(visit.firstResult("count/$it", false)) }
        val recovered = count(a)
        withCompletionOrigin(recovered, null) {
            // Nothing from the original writer was observed in this invocation.
            recovered.count(model("outside"))
        }
        recovered.finish()
        assertFalse(recovered.hasSavedReceipt)
        val row = count(a)
        val receipt = mockk<CountCommandReceipt> {
            every { commandId } returns "fresh"
            every { committed } returns mockk<CountCommandStore.Committed>()
        }
        withCompletionOrigin(row, null) {
            CompletionReceiptOrigin.count(b.id, b.uuid, receipt)
            assertFalse(requireNotNull(row.origin).matches("fresh"))
            CompletionReceiptOrigin.count(a.id, a.uuid, receipt)
            row.count(model("outside"))
            assertSame(row, visit.waitingAttempt())
            row.count(model("fresh"))
            row.count(model("outside"))
            row.count(model("fresh"))
        }
        row.finish()
        assertEquals(1, requireNotNull(row.group).additions)
        assertTrue(row.hasSavedReceipt)
        assertEquals(CompanionReplayGuard.CAPACITY, visit.unboundKeys)
        assertNull(row.origin)

        val page = com.dayforge.ui.CountCompanionPage().also { it.enter() }
        val legacy = requireNotNull(page.request(a)).also { it.admitted() }
        withCompletionOrigin(null, legacy) {
            CompletionReceiptOrigin.count(a.id, a.uuid, receipt)
            val current = model("fresh")
            legacy.committed(model("outside"))
            assertEquals(com.dayforge.R.drawable.count_companion_recording, legacy.drawable(a.uuid, current))
            legacy.committed(current)
            assertEquals(com.dayforge.R.drawable.count_companion_saved, legacy.drawable(a.uuid, current))
        }
        legacy.finished()
        page.leave()
    }

    @Test fun growthBudgetRejectsOnlyNewOptionalScopesAndPreservesAnExistingRoundsNextStage() {
        repeat(CompanionReceiptLedger.MAX_SOURCES) { index ->
            val row = request(a, round = "round-$index")
            row.admitted()
            assertTrue(visit.claimNode(row, GrowthNode(a.uuid, "round-$index", GrowthStage.FIRST), null))
            row.finish()
        }
        assertEquals(CompanionReceiptLedger.MAX_SOURCES, visit.growthScopes)
        val next = request(a, round = "next")
        next.admitted()
        assertFalse(visit.claimNode(next, GrowthNode(a.uuid, "next", GrowthStage.FIRST), null))
        save(next, 42)
        assertTrue(next.hasSavedReceipt)
        val again = request(a, round = "round-0")
        again.admitted()
        assertFalse(visit.claimNode(again, GrowthNode(a.uuid, "round-0", GrowthStage.FIRST), null))
        assertTrue(visit.claimNode(again, GrowthNode(a.uuid, "round-0", GrowthStage.HALF), null))
        again.finish()
        visit.leave()
        assertEquals(0, visit.growthScopes)
    }

    @Test fun sameUnknownSurvivesTimerRefreshOnceAndMetricDeliveryCannotTransferBetweenRequests() {
        val timer = CompanionTimer(a.uuid, "reading", "Reading", false, publication)
        fun stop(outcome: TimerTerminalFeedback.Outcome) = request(a, CompanionActivity.TIMER).also {
            it.terminal(TimerTerminalFeedback(null, null, timer.session, 3, outcome))
        }
        visit.updateTimer(timer)
        val unknown = stop(TimerTerminalFeedback.Unknown)
        assertEquals(CompanionPhase.UNKNOWN, unknown.phase)
        visit.updateTimer(timer)
        stop(TimerTerminalFeedback.Unknown)
        assertEquals(1, visit.problems.size)
        val saved = stop(TimerTerminalFeedback.Saved(65))
        assertTrue(saved.hasSavedReceipt)
        assertTrue(visit.problems.isEmpty())
        assertFalse(stop(TimerTerminalFeedback.Saved(65)).hasSavedReceipt)
        repeat(2) { index ->
            val source = source(12L + index)
            val session = "session-$index"
            visit.updateTimer(CompanionTimer(source.uuid, session, "Other", false, publication))
            request(source, CompanionActivity.TIMER).terminal(TimerTerminalFeedback(null, null, session,
                2, TimerTerminalFeedback.Saved(75)))
        }
        assertFalse(stop(TimerTerminalFeedback.Saved(65)).hasSavedReceipt)
        val delivery = MetricPresentation(b)
        assertTrue(delivery.confirm("observation"))
        assertFalse(delivery.confirm("new"))
        assertNull(delivery.take(a))
        val first = request(b, CompanionActivity.METRIC)
        first.metricSaved(delivery)
        val replay = request(b, CompanionActivity.METRIC)
        replay.metricSaved(delivery)
        assertSame(first, visit.current)
        assertEquals(CompanionPhase.SAVED, first.phase)
        assertFalse(replay.hasSavedReceipt)
    }

    @Test fun pressureRetiresDrawnRowsBeforeUnreadOnesAndNeverDropsAnOpenQuestionOrAProblem() {
        val pending = request(a)
        pending.admitted()
        val problem = request(b)
        problem.admitted()
        assertTrue(problem.rejectBeforeWrite())
        problem.finish()
        val rows = List(CompanionReceiptLedger.MAX_SOURCES + 1) { request(source(10L + it)) }
        val owner = Any()
        visit.ask(requireNotNull(visit.subject(a.uuid)), owner)
        rows.forEachIndexed { index, row ->
            row.admitted()
            save(row)
            if (index == 39) {
                assertEquals(rows.take(40), visit.receipts())
                row.markReceiptDrawn(CompanionReceiptPlace.CARD)
            }
        }
        assertEquals(CompanionReceiptLedger.MAX_SOURCES, visit.receipts().size)
        assertFalse(rows[39] in visit.receipts())
        assertSame(rows.first(), visit.receipts().first())
        assertSame(pending, visit.waitingAttempt())
        assertSame(pending, visit.answerFor(owner)?.attempt)
        assertTrue(visit.canInspect(problem))
    }
}
