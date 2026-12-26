package com.dayforge.ui.companion

import android.text.format.DateUtils
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.dayforge.R
import com.dayforge.data.local.DatabaseEpochPublication
import com.dayforge.data.local.DatabaseEpochValue
import com.dayforge.data.local.DatabaseObjectSelection
import com.dayforge.data.model.CheckFactChange
import com.dayforge.data.repository.CompanionTimerProof
import com.dayforge.data.repository.TimerTerminalFeedback
import com.dayforge.domain.model.ActiveTimerState
import com.dayforge.domain.model.ChallengeRoundHead
import com.dayforge.domain.model.TimerActionAuthority
import com.dayforge.domain.model.initialChallengeRoundHead
import com.dayforge.domain.service.HabitCompletionOutcome
import java.util.UUID
import kotlinx.coroutines.flow.MutableSharedFlow
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CompanionTimerReceiptTest {
    @get:Rule val compose = createComposeRule()
    private fun id() = UUID.randomUUID().toString()
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val live = mutableStateOf(true)
    private val publication = DatabaseEpochPublication(Any(), { true }, { it(); true }, { it() })
    private val reading = DatabaseObjectSelection.habit(1, id(), publication)
    private val other = DatabaseObjectSelection.habit(2, id(), publication)
    private val timer = CompanionTimer(reading.uuid, id(), "Reading", false, publication)
    private val visit = CompanionVisit { live.value }
    private val places = CompanionPlaces()
    private val label = "Reading · " + context.getString(
        R.string.companion_timer_duration, DateUtils.formatElapsedTime(60L))
    private fun tag(value: String) = compose.onNodeWithTag(value, useUnmergedTree = true)
    private fun announcements() = compose.onAllNodes(
        SemanticsMatcher.keyIsDefined(SemanticsProperties.LiveRegion) and hasContentDescription(label),
        useUnmergedTree = true)

    private fun begin(row: DatabaseObjectSelection = other) =
        requireNotNull(visit.request(row, "Task ${row.id}", CompanionActivity.CHECK) {}).also { it.admitted() }

    private fun stop(session: String = timer.session) =
        requireNotNull(visit.request(reading, "Reading", CompanionActivity.TIMER) {}).also {
            it.terminal(TimerTerminalFeedback(null, null, session, 2, TimerTerminalFeedback.Saved(60)))
        }

    @Test fun lateUnknownAfterTheFrameLeavesKeepsTheOriginalQuestionAndPeerAudit() {
        val head = ChallengeRoundHead(reading.uuid, id(), 1)
        val source = TimerActionAuthority(id(), id(), id(), id(), id(), reading.uuid, timer.session, 2, null, 1, head)
        val active = mutableStateOf<ActiveTimerState?>(ActiveTimerState(reading.id, 60, false, 1, authority = source))
        val events = MutableSharedFlow<DatabaseEpochValue<TimerTerminalFeedback>>(extraBufferCapacity = 1)
        val proof = kotlinx.coroutines.flow.MutableStateFlow(CompanionTimerProof.PENDING)
        val owner = Any()
        compose.setContent {
            val row = active.value
            ObserveTimerCompanion(visit, row, row?.let { reading }, "Reading", events, publication,
                rounds = mapOf(reading.id to initialChallengeRoundHead(reading.uuid)),
                remoteEnd = { _, ticket -> assertEquals(source, ticket); proof }) {}
        }
        compose.waitUntil(5_000) { events.subscriptionCount.value == 1 }
        val requested = compose.runOnIdle {
            // The active publication can be ahead of the list, too.
            assertEquals(timer.session, visit.timerSession)
            visit.ask(visit.inProgress().single(), owner)
            active.value = null
            requireNotNull(visit.question)
        }
        compose.waitUntil(5_000) { proof.subscriptionCount.value == 1 }
        compose.runOnIdle {
            val unknown = TimerTerminalFeedback(source, null, timer.session, 2, TimerTerminalFeedback.Unknown)
            assertTrue(events.tryEmit(DatabaseEpochValue(unknown, publication)))
        }
        compose.waitUntil(5_000) { visit.problems.size == 1 }
        val issue = compose.runOnIdle {
            assertSame(requested, visit.question)
            assertFalse(CompanionCardInstance(reading.uuid, publication).matches(visit.problems.single()))
            assertTrue(requireNotNull(visit.answerFor(owner)).verifyingTimer)
            proof.value = CompanionTimerProof.ENDED_ELSEWHERE
            visit.problems.single()
        }
        compose.waitUntil(5_000) { visit.answerFor(owner)?.endedElsewhere == true }
        compose.runOnIdle {
            assertEquals(requested.input, visit.question?.input)
            assertSame(issue, visit.problems.single())
            assertFalse(issue.hasSavedReceipt)
            assertNull(visit.timerPose)
            proof.value = CompanionTimerProof.RETIRED
        }
        compose.waitUntil(5_000) { visit.question == null }
        compose.runOnIdle {
            assertFalse(visit.canInspect(issue))
            assertTrue(visit.problems.isEmpty())
            assertNotSame(issue, visit.current)
        }
    }

    @Test fun newTimerReceiptWhileCardStillShowsOldRoundBelongsOnlyToHeader() {
        val head = ChallengeRoundHead(reading.uuid, id(), 1)
        val source = TimerActionAuthority(id(), id(), id(), id(), id(), reading.uuid, timer.session, 2, null, 1, head)
        val active = mutableStateOf<ActiveTimerState?>(ActiveTimerState(reading.id, 60, false, 1, authority = source))
        val events = MutableSharedFlow<DatabaseEpochValue<TimerTerminalFeedback>>(extraBufferCapacity = 1)
        compose.setContent {
            val row = active.value
            ObserveTimerCompanion(visit, row, row?.let { reading }, "Reading without interruptions ".repeat(4),
                events, publication, card = reading, rounds = mapOf(reading.id to initialChallengeRoundHead(reading.uuid))) {}
            MaterialTheme {
                CompositionLocalProvider(LocalCompanionPresentation provides visit,
                    LocalCompanionInquiry provides visit, LocalCompanionPlaces provides places) {
                    Column(Modifier.width(200.dp).fillMaxHeight()) {
                        CompanionReceiptTopBar { CompanionInProgressButton() }
                    }
                }
            }
        }
        compose.waitUntil(5_000) { events.subscriptionCount.value == 1 }
        compose.runOnIdle { active.value = null }
        compose.runOnIdle {
            val stop = TimerTerminalFeedback(source, null, timer.session, 2, TimerTerminalFeedback.Saved(60))
            assertTrue(events.tryEmit(DatabaseEpochValue(stop, publication)))
        }
        tag("companion-results").assertIsDisplayed()
        compose.runOnIdle {
            val row = visit.receipts().single()
            assertTrue(row.headerClaimed)
            assertNull(visit.cardStatus(reading.uuid))
            assertFalse(CompanionCardInstance(reading.uuid, publication).matches(row))
            assertEquals(head.roundUuid, row.round)
            assertEquals(60, row.durationSeconds)
        }
    }

    @Test fun aRestartWithoutAnotherTimerRetiresOnlyThePreviousRoundsUnreadHeader() {
        val head = initialChallengeRoundHead(reading.uuid)
        val source = TimerActionAuthority(id(), id(), id(), id(), id(), reading.uuid, timer.session, 2, null, 1, head)
        val active = mutableStateOf<ActiveTimerState?>(ActiveTimerState(reading.id, 60, false, 1, authority = source))
        val control = mutableStateOf<TimerActionAuthority?>(source)
        val events = MutableSharedFlow<DatabaseEpochValue<TimerTerminalFeedback>>(extraBufferCapacity = 1)
        val title = "Reading without interruptions ".repeat(4)
        compose.setContent {
            val row = active.value
            val rounds = control.value?.challengeHead?.let { mapOf(reading.id to it) }.orEmpty()
            ObserveTimerCompanion(visit, row, row?.let { reading }, title, events, publication,
                card = control.value?.let { reading }, rounds = rounds) {}
            androidx.compose.runtime.LaunchedEffect(visit, rounds) { visit.discardExpiredChecks() }
            MaterialTheme {
                CompositionLocalProvider(LocalCompanionPresentation provides visit,
                    LocalCompanionInquiry provides visit, LocalCompanionPlaces provides places) {
                    Column(Modifier.width(200.dp).fillMaxHeight()) {
                        CompanionReceiptTopBar { CompanionInProgressButton() }
                    }
                }
            }
        }
        compose.waitUntil(5_000) { events.subscriptionCount.value == 1 }
        val idle = source.copy(sessionUuid = null, nextSequence = null, originalPlan = "{}")
        compose.runOnIdle { active.value = null; control.value = idle }
        compose.runOnIdle {
            val stop = TimerTerminalFeedback(source, null, timer.session, 2, TimerTerminalFeedback.Saved(60))
            assertTrue(events.tryEmit(DatabaseEpochValue(stop, publication)))
        }
        val results = tag("companion-results")
        results.assertIsDisplayed()
        val receipt = compose.runOnIdle {
            val item = visit.receipts().single()
            assertEquals(head.roundUuid, item.round)
            assertTrue(item.headerClaimed)
            assertNull(item.deliveredAt)
            control.value = null
            item
        }
        results.assertIsDisplayed()
        compose.runOnIdle { control.value = idle }
        results.assertIsDisplayed()
        compose.runOnIdle {
            assertTrue(visit.ownsReceipt(receipt))
            assertNull(visit.timerPose)
            control.value = idle.copy(challengeHead = ChallengeRoundHead(reading.uuid, id(), 1))
        }
        results.assertDoesNotExist()
        compose.runOnIdle {
            assertNull(active.value)
            assertNull(visit.current)
            assertFalse(visit.ownsReceipt(receipt))
            assertTrue(visit.receipts().isEmpty())
            control.value = null
        }
        results.assertDoesNotExist()
        compose.runOnIdle {
            receipt.markReceiptDrawn(CompanionReceiptPlace.HEADER)
            assertNull(receipt.deliveredAt)
        }
    }

    @Test fun matchedAutoStopUpdatesAndAnnouncesTheAskedTimerOnceWhileAnotherCardKeepsItsTurn() {
        val source = TimerActionAuthority(id(), id(), null, null, null, reading.uuid, timer.session, 2, null)
        val active = mutableStateOf<ActiveTimerState?>(ActiveTimerState(reading.id, 60, false, 1, authority = source))
        val results = MutableSharedFlow<DatabaseEpochValue<TimerTerminalFeedback>>(extraBufferCapacity = 1)
        compose.setContent {
            val row = active.value
            ObserveTimerCompanion(visit, row, row?.let { reading }, row?.let { "Reading" }, results,
                publication) { fail("A reply must not open the timer") }
            MaterialTheme {
                CompositionLocalProvider(LocalCompanionPresentation provides visit,
                    LocalCompanionInquiry provides visit, LocalCompanionPlaces provides places) {
                    Column(Modifier.width(320.dp).fillMaxHeight()) {
                        CompanionReceiptTopBar { CompanionInProgressButton() }
                        CompanionCardStatus(reading.uuid)
                        CompanionCardInquiry(reading.uuid)
                    }
                }
            }
        }
        compose.waitUntil(5_000) { results.subscriptionCount.value == 1 }
        val input = compose.runOnIdle { begin() }
        val ask = tag("companion-ask-${reading.uuid}")
        ask.performClick()
        val answer = tag("companion-answer-${reading.uuid}")
        val anchor = answer.fetchSemanticsNode().id
        compose.runOnIdle { active.value = null }
        compose.runOnIdle {
            assertTrue(requireNotNull(visit.activeAnswer()).verifyingTimer)
            val stop = TimerTerminalFeedback(source, null, timer.session, 2, TimerTerminalFeedback.Saved(60))
            assertTrue(results.tryEmit(DatabaseEpochValue(stop, publication)))
        }
        compose.waitUntil(5_000) { visit.activeAnswer()?.attempt?.announcementOwner != null }
        answer.assertIsDisplayed().assertContentDescriptionEquals(label)
        assertEquals(anchor, answer.fetchSemanticsNode().id)
        announcements().assertCountEquals(1)
        tag("companion-header-receipt").assertDoesNotExist()
        val once = compose.runOnIdle {
            val receipt = requireNotNull(visit.activeAnswer()?.attempt)
            assertEquals(CompanionReceiptPlace.ANSWER, receipt.receiptPlace)
            assertSame(input, visit.current)
            assertSame(input, visit.waitingAttempt())
            assertFalse(visit.busy)
            assertNull(visit.relief)
            assertNull(visit.timerPose)
            requireNotNull(receipt.announcementOwner)
        }
        ask.performClick()
        announcements().assertCountEquals(1)
        compose.runOnIdle { assertSame(once, visit.activeAnswer()?.attempt?.announcementOwner) }
        tag("companion-close-${reading.uuid}").performClick()
        announcements().assertCountEquals(0)
        tag("companion-header-receipt").assertDoesNotExist()
        compose.runOnIdle {
            input.finish()
            assertTrue(visit.receipts().isEmpty())
        }
    }

    @Test fun collapsedTimerKeepsItsHeaderWhenInterruptedByANewGestureAndATemporaryCover() {
        compose.setContent {
            MaterialTheme {
                CompositionLocalProvider(LocalCompanionPresentation provides visit,
                    LocalCompanionInquiry provides visit, LocalCompanionPlaces provides places) {
                    Column(Modifier.width(320.dp).fillMaxHeight()) {
                        CompanionReceiptTopBar { CompanionInProgressButton() }
                    }
                }
            }
        }
        val receipt = compose.runOnIdle {
            visit.updateTimer(timer)
            val inputs = listOf(begin(), begin(DatabaseObjectSelection.habit(3, id(), publication)))
            for (item in inputs) {
                item.check(HabitCompletionOutcome(checkChange =
                    CheckFactChange(CheckFactChange.Kind.ADDED, item.selection.id)))
                item.finish()
            }
            stop()
        }
        val results = tag("companion-results")
        results.assertIsDisplayed()
        announcements().assertCountEquals(0)
        val next = compose.runOnIdle {
            assertSame(receipt, visit.current)
            assertTrue(receipt.headerClaimed)
            assertNull(receipt.deliveredAt)
            begin(DatabaseObjectSelection.habit(4, id(), publication))
        }
        results.assertIsDisplayed()
        compose.runOnIdle {
            assertSame(next, visit.current)
            assertTrue(visit.ownsReceipt(receipt))
            live.value = false
            visit.cover()
        }
        results.assertDoesNotExist()
        compose.runOnIdle { live.value = true; visit.uncover() }
        results.assertIsDisplayed().performClick()
        compose.onNode(hasTestTag("companion-header-receipt") and hasContentDescription(label),
            useUnmergedTree = true).assertIsDisplayed()
        announcements().assertCountEquals(1)
        compose.runOnIdle {
            assertEquals(CompanionReceiptPlace.HEADER, receipt.receiptPlace)
            assertSame(next, visit.current)
            assertEquals(listOf(next), visit.inProgress().map { it.attempt })
            assertFalse(visit.busy)
            assertNull(visit.relief)
        }
        results.performClick()
        compose.runOnIdle {
            assertFalse(visit.ownsReceipt(receipt))
            assertSame(next, visit.current)
            next.finish()
        }
    }

    @Test fun askedTerminalWithoutACurrentGestureOnlyBelongsToItsOriginalAnswer() = compose.runOnUiThread {
        visit.updateTimer(timer)
        val owner = Any()
        visit.ask(requireNotNull(visit.subject(reading.uuid)), owner)
        val receipt = stop()
        assertNull(visit.current)
        assertSame(receipt, visit.answerFor(owner)?.attempt)
        receipt.markReceiptDrawn(CompanionReceiptPlace.CARD)
        assertNull(receipt.deliveredAt)
        receipt.markReceiptDrawn(CompanionReceiptPlace.ANSWER)
        assertEquals(CompanionReceiptPlace.ANSWER, receipt.receiptPlace)
        visit.closeAnswer(owner)
        assertFalse(visit.ownsReceipt(receipt))
        assertTrue(visit.receipts().isEmpty())
    }

    @Test fun anotherQuestionOrAnUnseenTerminalCannotQueueALaterTimerPresentation() = compose.runOnUiThread {
        visit.updateTimer(timer)
        val input = begin()
        val owner = Any()
        visit.ask(requireNotNull(visit.subject(other.uuid)), owner)
        val ignored = stop()
        assertSame(input, visit.answerFor(owner)?.attempt)
        visit.closeAnswer(owner)
        input.finish()
        assertFalse(visit.ownsReceipt(ignored))
        assertTrue(visit.receipts().isEmpty())
        val active = timer.copy(session = id())
        visit.updateTimer(active)
        val fresh = stop(active.session)
        assertTrue(visit.ownsReceipt(fresh))
        begin()
        assertFalse(visit.ownsReceipt(fresh))
        assertTrue(visit.receipts().isEmpty())
    }

    @Test fun aNewSameHabitSessionRetiresThePreviousHeaderAndRejectsLateOrRevokedFrames() = compose.runOnUiThread {
        visit.updateTimer(timer)
        val old = stop()
        old.headerClaimed = true
        val switched = timer.copy(session = id())
        visit.updateTimer(switched)
        assertFalse(visit.ownsReceipt(old))
        assertNull(visit.current)
        val fresh = timer.copy(session = id())
        visit.updateTimer(fresh)
        visit.updateTimer(switched)
        assertEquals(fresh.session, visit.inProgress().single().key)
        visit.updateTimer(null)
        val late = stop(switched.session)
        assertFalse(visit.ownsReceipt(late))
        assertNull(visit.current)
        var current = true
        val expiring = DatabaseEpochPublication(Any(), { current },
            { if (current) { it(); true } else false }, { current && it() })
        val retired = timer.copy(session = id(), publication = expiring)
        visit.updateTimer(retired)
        visit.updateTimer(null)
        current = false
        val obsolete = stop(retired.session)
        assertFalse(visit.ownsReceipt(obsolete))
        val revokedBeforeRegistration = retired.copy(session = id())
        visit.updateTimer(revokedBeforeRegistration)
        assertFalse(visit.ownsReceipt(stop(revokedBeforeRegistration.session)))
        assertNull(visit.current)
        assertTrue(visit.receipts().isEmpty())
    }
}
