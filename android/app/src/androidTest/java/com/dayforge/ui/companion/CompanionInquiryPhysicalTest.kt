package com.dayforge.ui.companion

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.ui.unit.dp
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.dayforge.R
import com.dayforge.data.companion.CompanionMode
import com.dayforge.data.local.AuthenticationSession
import com.dayforge.data.local.DatabaseEpochPublication
import com.dayforge.data.local.DatabaseEpochValue
import com.dayforge.data.local.DatabaseObjectSelection
import com.dayforge.data.local.LocalDataSession
import com.dayforge.data.model.CheckFactChange
import com.dayforge.data.repository.TimerTerminalFeedback
import com.dayforge.domain.model.ActiveTimerState
import com.dayforge.domain.model.CountActionIdentity
import com.dayforge.domain.model.TimerActionAuthority
import com.dayforge.domain.service.CountActionGate
import com.dayforge.domain.service.CountLocalFact
import com.dayforge.domain.service.HabitCompletionOutcome
import com.dayforge.ui.CountButtonModel
import io.mockk.every
import io.mockk.mockk
import java.util.UUID
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Drive the real visit and Compose controls with independently timed presentation receipts. */
@RunWith(AndroidJUnit4::class)
class CompanionInquiryPhysicalTest {
    @get:Rule val compose = createComposeRule()
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val live = mutableStateOf(true)
    private val publication = DatabaseEpochPublication(Any(), { live.value },
        { if (live.value) { it(); true } else false }, { live.value && it() })
    private fun uuid() = UUID.randomUUID().toString()
    private val stretch = DatabaseObjectSelection.habit(1, uuid(), publication)
    private val water = DatabaseObjectSelection.habit(2, uuid(), publication)
    private val reading = DatabaseObjectSelection.habit(3, uuid(), publication)
    private val visit = CompanionVisit { true }
    private val added = CheckFactChange(CheckFactChange.Kind.ADDED, 41)
    private fun checkInput() = requireNotNull(visit.request(stretch, "Stretch", CompanionActivity.CHECK) {
        fail("An inquiry must not open the check history")
    })
    private fun countInput() = requireNotNull(visit.request(water, "Water", CompanionActivity.COUNT) {
        fail("An inquiry must not open the count history")
    })
    private fun saved(command: String): CountButtonModel = mockk {
        every { commandId } returns command
        every { kind } returns CountButtonModel.Kind.SAVED_ADD
    }
    private fun tag(value: String) = compose.onNodeWithTag(value, useUnmergedTree = true)
    private fun named(name: String, fact: Int) = "$name · " + context.getString(fact)
    private fun readingTicket(session: String) =
        TimerActionAuthority(uuid(), uuid(), null, null, null, reading.uuid, session, 2, null)

    private fun observeReading(active: State<ActiveTimerState?>): MutableSharedFlow<DatabaseEpochValue<TimerTerminalFeedback>> {
        val results = MutableSharedFlow<DatabaseEpochValue<TimerTerminalFeedback>>(extraBufferCapacity = 1)
        compose.setContent {
            val current = active.value
            // The real page also loses its displayed name and selection when the active row disappears.
            ObserveTimerCompanion(visit, current, current?.let { reading }, current?.let { "Reading" },
                results, publication) { fail("An inquiry must not open the timer") }
        }
        compose.waitUntil(5_000) { results.subscriptionCount.value == 1 }
        return results
    }

    @Test fun reliefRequiresOverlappingVerifiedAdditionsAndNeverQueuesBehindANewAction() = compose.runOnUiThread {
        var latest: Long? = 41L
        fun overlap() {
            val a = checkInput()
            val b = requireNotNull(visit.request(water, "Walk", CompanionActivity.CHECK) {})
            a.latestCompletion = { latest }
            b.latestCompletion = { 42L }
            a.admitted()
            b.admitted()
            b.check(HabitCompletionOutcome(checkChange = added.copy(factId = 42L)))
            b.finish()
            assertNull(visit.relief)
            a.check(HabitCompletionOutcome(checkChange = added))
            a.finish()
            a.finish()
        }
        overlap()
        val group = requireNotNull(visit.relief)
        assertEquals(2, group.size)
        assertTrue(group.all { it.additionStillShown() })
        latest = null
        assertFalse(group.all { it.additionStillShown() })
        countInput()
        assertNull(visit.relief)
        visit.obscure()
        latest = 41L
        overlap()
        visit.interruptPerformance()
        assertNull(visit.relief)
    }

    @Test fun twoLateAdmissionsCannotReplayReliefOverOrAfterGrowth() = compose.runOnUiThread {
        for (closed in listOf(false, true)) {
            val a = checkInput()
            val b = requireNotNull(visit.request(water, "Water", CompanionActivity.CHECK) {})
            val owner = Any()
            visit.readGrowth(owner, GrowthStage.HALF) { true }
            a.latestCompletion = { 41L }
            b.latestCompletion = { 42L }
            a.admitted()
            b.admitted()
            assertSame(owner, visit.growth?.owner)
            assertEquals(false, visit.growth?.perform)
            if (closed) visit.closeGrowth(owner)
            b.check(HabitCompletionOutcome(checkChange = added.copy(factId = 42L)))
            b.finish()
            a.check(HabitCompletionOutcome(checkChange = added))
            a.finish()
            assertTrue(a.hasSavedReceipt && b.hasSavedReceipt)
            assertNull(visit.relief)
            assertEquals(!closed, visit.growth != null)
            visit.obscure()
        }
    }

    @Test fun groupNeverCelebratesUndoUncertainResultsOrRollingInput() = compose.runOnUiThread {
        for (kind in listOf(CheckFactChange.Kind.REMOVED, CheckFactChange.Kind.NO_CHANGE, null)) {
            val a = checkInput()
            val b = countInput()
            a.admitted()
            b.admitted()
            if (kind == null) a.failed(IllegalStateException("no receipt"))
            else a.check(HabitCompletionOutcome(checkChange = CheckFactChange(kind, if (kind == CheckFactChange.Kind.NO_CHANGE) null else 45L)))
            a.finish()
            b.count(saved(uuid()))
            b.finish()
            assertNull(visit.relief)
            assertEquals(CompanionPhase.COUNT_SAVED, b.phase)
        }
        val held = checkInput()
        held.admitted()
        repeat(40) {
            val row = DatabaseObjectSelection.habit(100L + it, uuid(), publication)
            val next = requireNotNull(visit.request(row, "Task $it", CompanionActivity.CHECK) {})
            next.admitted()
            next.check(HabitCompletionOutcome(checkChange = added.copy(factId = 100L + it)))
            next.finish()
            assertSame(held, visit.waitingAttempt())
        }
        held.check(HabitCompletionOutcome(checkChange = added))
        held.finish()
        assertTrue(visit.inProgress().isEmpty())
        assertNull(visit.relief)
    }

    @Test fun alreadyRecordedSettlesTheAskedEarlierCheckWithoutTakingTheNewerTurn() = compose.runOnUiThread {
        val first = checkInput()
        val second = countInput()
        first.admitted()
        second.admitted()
        val owner = Any()
        visit.ask(requireNotNull(visit.subject(stretch.uuid)), owner)
        assertTrue(first.alreadyRecorded())
        first.finish()
        assertEquals(CompanionPhase.ALREADY_RECORDED, visit.answerFor(owner)?.attempt?.phase)
        assertFalse(first.hasSavedReceipt)
        assertTrue(visit.problems.isEmpty())
        assertSame(second, visit.current)
        assertSame(second, visit.waitingAttempt())
        second.count(saved(uuid()))
        second.finish()
        assertNull(visit.relief)
    }

    @Test fun delayedAdmissionCannotOvertakeTheNewerInputOrItsQuestion() = compose.runOnUiThread {
        val first = checkInput()
        val second = countInput()
        assertTrue(visit.inProgress().isEmpty())
        second.admitted()
        val owner = Any()
        visit.ask(requireNotNull(visit.subject(water.uuid)), owner)
        first.admitted()
        assertSame(second, visit.current)
        assertSame(second, visit.waitingAttempt())
        assertSame(second, visit.answerFor(owner)?.attempt)
        assertEquals(setOf(stretch.uuid, water.uuid), visit.inProgress().map { it.uuid }.toSet())

        second.count(saved(uuid()))
        second.finish()
        assertSame(first, visit.waitingAttempt())
        assertEquals(stretch.uuid, visit.inProgress().single().uuid)
        assertSame(second, visit.answerFor(owner)?.attempt)
        assertEquals(CompanionPhase.COUNT_SAVED, second.phase)

        first.check(HabitCompletionOutcome(checkChange = added))
        first.finish()
        assertTrue(visit.inProgress().isEmpty())
        assertSame(second, visit.answerFor(owner)?.attempt)
        val next = countInput()
        assertSame(second, visit.answerFor(owner)?.attempt)
        next.admitted()
        assertNull(visit.answerFor(owner))
        assertSame(next, visit.waitingAttempt())
        next.finish()
        assertNull(visit.waitingAttempt())
    }

    @Test fun askingOneKanbanInstanceSurvivesAnEarlyAndFinalReceiptWithoutChangingButtonOwnership() {
        val first = checkInput()
        val second = countInput()
        val original = CompletionFailureFeedback(CompletionFeedbackPage.Standalone, publication, first)
        compose.setContent {
            CompositionLocalProvider(LocalCompanionInquiry provides visit, LocalCompanionPresentation provides visit) {
                MaterialTheme {
                    Column {
                        CompanionCardStatus(stretch.uuid)
                        Column(Modifier.testTag("all")) { CompanionCardInquiry(stretch.uuid) }
                        Column(Modifier.testTag("daily")) { CompanionCardInquiry(stretch.uuid) }
                        CompanionCardInquiry(water.uuid)
                    }
                }
            }
        }
        compose.runOnIdle { original.admit(); second.admitted() }
        val ask = compose.onNode(hasTestTag("companion-ask-${stretch.uuid}") and
            hasAnyAncestor(hasTestTag("daily")), useUnmergedTree = true)
        val answer = tag("companion-answer-${stretch.uuid}")
        val buttonId = ask.fetchSemanticsNode().id
        ask.performClick()
        answer.assertIsDisplayed().assert(hasAnyAncestor(hasTestTag("daily")))
            .assertContentDescriptionEquals(named("Stretch", R.string.companion_recording))
        val firstAnswer = answer.fetchSemanticsNode().id
        ask.performClick()
        assertEquals(buttonId, ask.fetchSemanticsNode().id)
        assertNotEquals(firstAnswer, answer.fetchSemanticsNode().id)

        compose.runOnIdle { original.checkReturned(added) }
        val early = named("Stretch", R.string.companion_count_saved_reading)
        answer.assertContentDescriptionEquals(early)
        compose.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.LiveRegion) and
            hasContentDescription(early), useUnmergedTree = true).assertCountEquals(1)
        compose.runOnIdle {
            assertFalse(first.hasSavedReceipt)
            first.check(HabitCompletionOutcome(checkChange = added))
            first.finish()
            assertNull(visit.cardStatus(stretch.uuid))
            assertSame(second, visit.current)
            assertTrue(visit.answered(first))
        }
        val result = named("Stretch", R.string.companion_confirmed)
        answer.assertContentDescriptionEquals(result)
        compose.runOnIdle { second.count(saved(uuid())); second.finish() }
        answer.assertContentDescriptionEquals(result)
        tag("companion-close-${stretch.uuid}").performClick()
        answer.assertDoesNotExist()
        compose.runOnIdle { assertFalse(visit.answered(first)) }
    }

    @Test fun countProofAndFinalModelMustAgreeEvenWhenNoExceptionFollows() = compose.runOnUiThread {
        val session = LocalDataSession(AuthenticationSession(uuid(), uuid()), null, null)
        val identity = CountActionIdentity(session, water.id, water.uuid, null, null, null)
        var leased = true
        val gate = mockk<CountActionGate> { every { isCurrent(identity) } answers { leased } }
        for (conflict in listOf(false, true)) {
            val input = countInput()
            input.admitted()
            val owner = Any()
            visit.ask(requireNotNull(visit.subject(water.uuid)), owner)
            val command = uuid()
            val local = mockk<CountLocalFact> {
                every { habitUuid } returns water.uuid
                every { commandId } returns command
                every { undone } returns false
            }
            leased = true
            requireNotNull(input.countObserver(identity, gate) { identity })(local)
            assertEquals(CompanionPhase.COUNT_ADD_READING, input.phase)
            assertFalse(input.hasSavedReceipt)
            input.count(saved(if (conflict) uuid() else command))
            input.finish()
            leased = false
            assertTrue(visit.inProgress().isEmpty())
            if (conflict) {
                assertEquals(CompanionPhase.UNKNOWN, input.phase)
                assertFalse(input.hasSavedReceipt)
                assertTrue(visit.canInspect(input))
                assertEquals(listOf(input), visit.problems.toList())
            } else {
                assertEquals(CompanionPhase.COUNT_SAVED, input.phase)
                assertTrue(input.hasSavedReceipt)
                assertSame(input, visit.answerFor(owner)?.attempt)
                assertTrue(visit.problems.isEmpty())
            }
            visit.closeAnswer(owner)
        }
    }

    @Test fun missingTerminalClosesTheWaitWithoutLosingTheDirectionAlreadyPublished() = compose.runOnUiThread {
        val owner = Any()
        val cases = listOf(
            null to CompanionPhase.UNKNOWN,
            added to CompanionPhase.REFRESH_FAILED,
            CheckFactChange(CheckFactChange.Kind.REMOVED, 42) to CompanionPhase.UNDO_REFRESH_FAILED,
            CheckFactChange(CheckFactChange.Kind.NO_CHANGE, null) to CompanionPhase.UNCHANGED_REFRESH_FAILED
        )
        for ((early, expected) in cases) {
            val input = checkInput()
            input.admitted()
            visit.ask(requireNotNull(visit.subject(stretch.uuid)), owner)
            if (early != null) input.localCheck(early)
            assertTrue(input.phase.pending)
            input.finish()
            assertNull(visit.waitingAttempt())
            assertEquals(expected, input.phase)
            assertSame(input, visit.answerFor(owner)?.attempt)
            assertTrue(visit.canInspect(input))
            assertFalse(input.hasSavedReceipt)
            visit.closeAnswer(owner)
        }
    }

    @Test fun hiddenCardCanBeAskedFromThePageAndPauseUpdatesTheSameSession() {
        val session = uuid()
        val timer = CompanionTimer(reading.uuid, session, "Reading", false, publication)
        compose.setContent {
            CompositionLocalProvider(LocalCompanionInquiry provides visit) {
                MaterialTheme { CompanionReceiptTopBar { CompanionInProgressButton() } }
            }
        }
        compose.runOnIdle { visit.updateTimer(timer) }
        tag("companion-in-progress").assertIsDisplayed().performClick()
        tag("companion-list-ask-${reading.uuid}").performClick()
        val answer = tag("companion-list-answer-${reading.uuid}")
        answer.assertContentDescriptionEquals(named("Reading", R.string.companion_focusing))
        compose.runOnIdle {
            assertEquals("timer_focus", visit.timerPose)
            visit.updateTimer(CompanionTimer(reading.uuid, session, "Reading", true, publication))
        }
        answer.assertContentDescriptionEquals(named("Reading", R.string.companion_resting))
        compose.runOnIdle { assertEquals("timer_pause", visit.timerPose) }
        tag("companion-list-close-${reading.uuid}").performClick()
        answer.assertDoesNotExist()
        compose.runOnIdle { visit.updateTimer(null) }
        tag("companion-list-ask-${reading.uuid}").assertDoesNotExist()
        compose.runOnIdle { assertNull(visit.timerPose) }
    }

    @Test fun filteringAnAnsweredCardTransfersItsReplyToTheHeaderWhileAnotherInputWaits() {
        val first = checkInput()
        val second = countInput()
        val showFirst = mutableStateOf(true)
        compose.setContent {
            CompositionLocalProvider(LocalCompanionInquiry provides visit) {
                MaterialTheme {
                    Column(Modifier.height(300.dp)) {
                        CompanionReceiptTopBar { CompanionInProgressButton() }
                        if (showFirst.value) CompanionCardInquiry(stretch.uuid)
                        CompanionCardInquiry(water.uuid)
                    }
                }
            }
        }
        compose.runOnIdle { first.admitted(); second.admitted() }
        tag("companion-ask-${stretch.uuid}").performClick()
        val original = tag("companion-answer-${stretch.uuid}")
        original.assertContentDescriptionEquals(named("Stretch", R.string.companion_recording))
        compose.runOnIdle { showFirst.value = false }
        original.assertDoesNotExist()
        val header = tag("companion-list-answer-${stretch.uuid}")
        header.assertContentDescriptionEquals(named("Stretch", R.string.companion_recording))
        compose.runOnIdle {
            assertSame(first, visit.answerFor(visit.inquiryPanel)?.attempt)
            first.check(HabitCompletionOutcome(checkChange = added))
            first.finish()
            assertSame(second, visit.waitingAttempt())
            assertEquals(water.uuid, visit.inProgress().single().uuid)
        }
        header.assertIsDisplayed().assertContentDescriptionEquals(named("Stretch", R.string.companion_confirmed))
        tag("companion-list-close-${stretch.uuid}").performScrollTo().performClick()
        header.assertDoesNotExist()
        tag("companion-list-ask-${water.uuid}").performClick()
        tag("companion-list-answer-${water.uuid}").assertContentDescriptionEquals(named("Water", R.string.companion_recording))
        compose.runOnIdle { assertSame(second, visit.answerFor(visit.inquiryPanel)?.attempt) }
    }

    @Test fun cardFeedbackKeepsTheSecondControlUnderTheFingerUntilRelease() {
        val a = checkInput()
        val b = countInput()
        compose.setContent {
            CompositionLocalProvider(LocalCompanionInquiry provides visit, LocalCompanionPresentation provides visit) {
                MaterialTheme {
                    Column(Modifier.fillMaxSize().watchCompanionTouches(visit).testTag("cards")) {
                        for (row in listOf(stretch, water)) CompanionCardFeedback(row.uuid, false, MaterialTheme.colorScheme.onSurface)
                    }
                }
            }
        }
        compose.runOnIdle { a.admitted(); b.admitted() }
        val cards = tag("cards")
        val ask = tag("companion-ask-${water.uuid}")
        val start = ask.fetchSemanticsNode().boundsInRoot.center
        val local = start - cards.fetchSemanticsNode().boundsInRoot.topLeft
        cards.performTouchInput { down(local) }
        compose.runOnIdle {
            assertTrue(visit.touching)
            a.check(HabitCompletionOutcome(checkChange = added))
            a.finish()
        }
        assertEquals(start, ask.fetchSemanticsNode().boundsInRoot.center)
        cards.performTouchInput { up() }
        compose.runOnIdle {
            assertFalse(visit.touching)
            assertSame(b, visit.activeAnswer()?.attempt)
        }
        assertTrue(ask.fetchSemanticsNode().boundsInRoot.center.y < start.y)
    }

    @Test fun liftingAfterTheFirstRowSettlesNeverAsksTheRowThatMovedUnderTheFinger() {
        val first = checkInput()
        val second = countInput()
        compose.setContent {
            CompositionLocalProvider(LocalCompanionInquiry provides visit) {
                MaterialTheme {
                    Column(Modifier.fillMaxSize().testTag("rows")) {
                        CompanionCardInquiry(stretch.uuid)
                        CompanionCardInquiry(water.uuid)
                        CompanionCardInquiry(reading.uuid)
                    }
                }
            }
        }
        compose.runOnIdle {
            first.admitted()
            second.admitted()
            visit.updateTimer(CompanionTimer(reading.uuid, uuid(), "Reading", false, publication))
        }
        val rows = tag("rows")
        val downAt = tag("companion-ask-${water.uuid}").fetchSemanticsNode().boundsInRoot.center
        val position = downAt - rows.fetchSemanticsNode().boundsInRoot.topLeft
        rows.performTouchInput { down(position) }
        compose.runOnIdle {
            first.check(HabitCompletionOutcome(checkChange = added))
            first.finish()
        }
        tag("companion-ask-${stretch.uuid}").assertDoesNotExist()
        val third = tag("companion-ask-${reading.uuid}")
        assertTrue(third.fetchSemanticsNode().boundsInRoot.contains(downAt))
        rows.performTouchInput { up() }
        compose.runOnIdle {
            // The original tap may be cancelled when its target leaves the pointer.
            val reply = visit.activeAnswer()
            assertTrue(reply == null || reply.attempt === second)
            assertSame(second, visit.waitingAttempt())
        }
        third.performTouchInput { click(center) }
        tag("companion-answer-${reading.uuid}").assertContentDescriptionEquals(named("Reading", R.string.companion_focusing))
    }

    @Test fun filteredTimerUsesTheCurrentFrameAndOldSessionCannotAnswerForItsReplacement() {
        val session = uuid()
        val ticket = readingTicket(session)
        val active = mutableStateOf(ActiveTimerState(reading.id, 1, false, 25, authority = ticket))
        val results = MutableSharedFlow<DatabaseEpochValue<TimerTerminalFeedback>>()
        compose.setContent {
            val frame = DatabaseEpochValue<ActiveTimerState?>(active.value, publication)
            ObserveTimerCompanion(visit, frame.value, frame.timerSelection(), null, results, frame.publication) {
                fail("No card was available for navigation")
            }
        }
        val owner = Any()
        val original = compose.runOnIdle {
            val subject = visit.inProgress().single()
            assertEquals(reading.uuid, subject.uuid)
            assertEquals(session, subject.key)
            assertNull(subject.name)
            assertFalse(subject.paused)
            visit.ask(subject, owner)
            active.value = active.value.copy(elapsedSeconds = 12, isPaused = true)
            subject
        }
        val replacement = uuid()
        compose.runOnIdle {
            assertTrue(requireNotNull(visit.answerFor(owner)).paused)
            active.value = ActiveTimerState(reading.id, 0, false, 25, authority = ticket.copy(sessionUuid = replacement))
        }
        compose.runOnIdle {
            assertNull(visit.answerFor(owner))
            visit.ask(original, owner)
            assertNull(visit.answerFor(owner))
            assertEquals(replacement, visit.inProgress().single().key)
            live.value = false
        }
        compose.runOnIdle {
            assertTrue(visit.inProgress().isEmpty())
            assertNull(DatabaseEpochValue<ActiveTimerState?>(active.value, publication).timerSelection())
        }
    }

    @Test fun activeRowCanDisappearBeforeTheMatchingStopReachesItsOpenAnswer() {
        val session = uuid()
        val ticket = readingTicket(session)
        val active = mutableStateOf<ActiveTimerState?>(ActiveTimerState(reading.id, 60, false, 1, authority = ticket))
        val results = observeReading(active)
        val owner = Any()
        compose.runOnIdle {
            visit.ask(requireNotNull(visit.subject(reading.uuid)), owner)
            assertEquals(session, visit.answerFor(owner)?.key)
            active.value = null
        }
        compose.runOnIdle {
            assertNull(visit.timerPose)
            assertTrue(visit.inProgress().isEmpty())
            assertTrue(requireNotNull(visit.answerFor(owner)).verifyingTimer)
            assertNull(visit.answerFor(owner)?.attempt)
            val terminal = TimerTerminalFeedback(ticket, null, session, 2, TimerTerminalFeedback.Saved(60))
            assertTrue(results.tryEmit(DatabaseEpochValue(terminal, publication)))
        }
        compose.waitUntil(5_000) { visit.answerFor(owner)?.attempt != null }
        compose.runOnIdle {
            val answer = requireNotNull(visit.answerFor(owner))
            assertEquals(session, answer.key)
            assertFalse(answer.verifyingTimer)
            val receipt = requireNotNull(answer.attempt)
            assertEquals(CompanionPhase.SAVED, receipt.phase)
            assertEquals(60, receipt.durationSeconds)
            assertTrue(receipt.hasSavedReceipt)
            assertNull(visit.timerPose)
            active.value = ActiveTimerState(reading.id, 61, false, 1, authority = ticket)
        }
        val replacement = uuid()
        compose.runOnIdle {
            assertNull(visit.timerPose)
            assertTrue(visit.inProgress().isEmpty())
            assertEquals(CompanionPhase.SAVED, visit.answerFor(owner)?.attempt?.phase)
            active.value = ActiveTimerState(reading.id, 0, false, 1, authority = ticket.copy(sessionUuid = replacement))
        }
        compose.runOnIdle {
            assertNull(visit.answerFor(owner))
            assertEquals("timer_focus", visit.timerPose)
            assertEquals(replacement, visit.inProgress().single().key)
            visit.ask(requireNotNull(visit.subject(reading.uuid)), owner)
            assertEquals(replacement, visit.answerFor(owner)?.key)
            visit.closeAnswer(owner)
            assertNull(visit.answerFor(owner))
        }
    }

    @Test fun anUnknownStopKeepsTheOriginalLiveSessionQueryableAcrossPauseAndResume() {
        val session = uuid()
        val ticket = readingTicket(session)
        val running = ActiveTimerState(reading.id, 40, false, 25, authority = ticket)
        val active = mutableStateOf<ActiveTimerState?>(running)
        val results = observeReading(active)
        val owner = Any()
        compose.runOnIdle {
            visit.ask(visit.inProgress().single(), owner)
            val unknown = TimerTerminalFeedback(ticket, null, session, 2, TimerTerminalFeedback.Unknown)
            assertTrue(results.tryEmit(DatabaseEpochValue(unknown, publication)))
        }
        compose.waitUntil(5_000) { visit.problems.size == 1 }
        compose.runOnIdle {
            val answer = requireNotNull(visit.answerFor(owner))
            assertEquals(session, answer.key)
            assertFalse(answer.paused)
            assertFalse(answer.verifyingTimer)
            assertNull(answer.attempt)
            assertEquals(CompanionPhase.UNKNOWN, visit.problems.single().phase)
            active.value = running.copy(isPaused = true, authority = ticket.copy(nextSequence = 3))
        }
        compose.runOnIdle {
            assertTrue(requireNotNull(visit.answerFor(owner)).paused)
            assertEquals("timer_pause", visit.timerPose)
            active.value = running.copy(elapsedSeconds = 41, authority = ticket.copy(nextSequence = 4))
        }
        compose.runOnIdle {
            val answer = requireNotNull(visit.answerFor(owner))
            assertFalse(answer.paused)
            assertEquals(session, answer.key)
            assertEquals("timer_focus", visit.timerPose)
            assertFalse(visit.problems.single().hasSavedReceipt)
            visit.closeAnswer(owner)
            visit.ask(visit.inProgress().single(), owner)
            assertEquals(session, visit.answerFor(owner)?.key)
        }
    }

    @Test fun resolvingTheReadingStopDoesNotStealAQuestionAboutAnotherCard() {
        val session = uuid()
        val ticket = readingTicket(session)
        val active = mutableStateOf<ActiveTimerState?>(ActiveTimerState(reading.id, 60, false, 1, authority = ticket))
        val results = observeReading(active)
        val owner = Any()
        val input = checkInput()
        compose.runOnIdle {
            input.admitted()
            visit.ask(requireNotNull(visit.subject(stretch.uuid)), owner)
            active.value = null
        }
        fun publish(outcome: TimerTerminalFeedback.Outcome) {
            val feedback = TimerTerminalFeedback(ticket, null, session, 2, outcome)
            assertTrue(results.tryEmit(DatabaseEpochValue(feedback, publication)))
        }
        compose.runOnIdle { publish(TimerTerminalFeedback.Unknown) }
        compose.waitUntil(5_000) { visit.problems.size == 1 }
        compose.runOnIdle {
            assertEquals(reading.uuid, visit.problems.single().selection.uuid)
            assertSame(input, visit.answerFor(owner)?.attempt)
            publish(TimerTerminalFeedback.Saved(60))
        }
        compose.waitUntil(5_000) { visit.problems.isEmpty() }
        compose.runOnIdle {
            assertSame(input, visit.answerFor(owner)?.attempt)
            assertSame(input, visit.waitingAttempt())
            input.check(HabitCompletionOutcome(checkChange = added))
            input.finish()
            assertTrue(visit.answerFor(owner)?.attempt?.hasSavedReceipt == true)
            assertNull(visit.timerPose)
            assertNull(visit.waitingAttempt())
        }
    }

    @Test fun obscuringOrReplacingASourceRetiresItsAnswerAndRejectsOldClicks() = compose.runOnUiThread {
        val owner = Any()
        val first = checkInput()
        first.admitted()
        val stale = requireNotNull(visit.subject(stretch.uuid))
        visit.ask(stale, owner)
        assertSame(first, visit.answerFor(owner)?.attempt)
        visit.obscure()
        assertNull(visit.answerFor(owner))
        first.check(HabitCompletionOutcome(checkChange = added))
        first.finish()
        val fresh = checkInput()
        fresh.admitted()
        visit.ask(stale, owner)
        assertNull(visit.answerFor(owner))
        assertSame(fresh, visit.waitingAttempt())
        visit.ask(requireNotNull(visit.subject(stretch.uuid)), owner)
        live.value = false
        assertNull(visit.answerFor(owner))
        assertTrue(visit.inProgress().isEmpty())
        visit.leave()
        assertNull(visit.subject(stretch.uuid))
    }

    @Test fun productionHostOffersQuestionsOnlyForTheFullInteractivePage() {
        val full = CompanionDisplay(false, { true }, mode = CompanionMode.FULL)
        val state = MutableStateFlow<CompanionDisplay?>(full)
        val model = mockk<CompanionDisplayModel> { every { display } returns state }
        val page = mutableStateOf("habits")
        var inquiry: CompanionVisit? = null
        var presentation: CompanionVisit? = null
        compose.setContent {
            MaterialTheme {
                CompanionHost(model, page.value, Unit, { true }, Modifier.fillMaxSize()) {
                    val current = currentInquiryVisit()
                    val original = currentCompanionVisit()
                    SideEffect { inquiry = current; presentation = original }
                }
            }
        }
        compose.waitUntil(5_000) { inquiry != null }
        compose.runOnIdle {
            assertSame(presentation, inquiry)
            state.value = full.copy(mode = CompanionMode.COMPACT)
        }
        compose.runOnIdle {
            assertNotNull(presentation)
            assertNull(inquiry)
            state.value = full.copy(mode = CompanionMode.OFF)
        }
        compose.runOnIdle {
            assertNull(inquiry)
            assertNull(presentation)
            state.value = full
            page.value = "goals"
        }
        compose.waitUntil(5_000) { inquiry != null }
        compose.runOnIdle { page.value = "settings" }
        compose.runOnIdle { assertNull(inquiry) }
    }
}
