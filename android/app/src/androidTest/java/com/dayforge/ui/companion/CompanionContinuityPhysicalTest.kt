package com.dayforge.ui.companion

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.window.Dialog
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.dayforge.R
import com.dayforge.data.companion.CompanionMode
import com.dayforge.data.companion.CompanionTemperament
import com.dayforge.data.local.AuthenticationSession
import com.dayforge.data.local.DatabaseEpochPublication
import com.dayforge.data.local.DatabaseObjectSelection
import com.dayforge.data.local.LocalDataSession
import com.dayforge.data.model.CheckFactChange
import com.dayforge.data.repository.TimerTerminalFeedback
import com.dayforge.domain.model.CountActionIdentity
import com.dayforge.domain.service.CountActionGate
import com.dayforge.domain.service.CountLocalFact
import com.dayforge.domain.service.HabitCompletionOutcome
import com.dayforge.ui.CountButtonModel
import io.mockk.every
import io.mockk.mockk
import java.util.UUID
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Real windows with controlled presentation events. No generated event here authorizes a write. */
@RunWith(AndroidJUnit4::class)
class CompanionContinuityPhysicalTest {
    @get:Rule val compose = createComposeRule()
    private fun uuid() = UUID.randomUUID().toString()
    private val publication = DatabaseEpochPublication(Any(), { true }, { it(); true }, { it() })
    private val check = DatabaseObjectSelection.habit(1, uuid(), publication)
    private val count = DatabaseObjectSelection.habit(2, uuid(), publication)
    private val timer = DatabaseObjectSelection.habit(3, uuid(), publication)
    private val reading = CompanionTimer(timer.uuid, uuid(), "Study", false, publication)
    private val added = CheckFactChange(CheckFactChange.Kind.ADDED, 41)
    private fun start(visit: CompanionVisit, row: DatabaseObjectSelection = check) =
        requireNotNull(visit.request(row, "Note", CompanionActivity.CHECK) { fail() })

    private fun save(attempt: CompanionAttempt) {
        attempt.check(HabitCompletionOutcome(checkChange = added.copy(factId = attempt.selection.id)))
        attempt.finish()
    }

    @Test fun homeDialogKeepsTheOriginalQuestionAvailableButRetiresOldControls() = window("habits")

    @Test fun goalDialogKeepsTheOriginalQuestionAvailableButRetiresOldControls() = window("goals")

    private fun window(page: String) {
        val state = MutableStateFlow<CompanionDisplay?>(CompanionDisplay(false, { true }, mode = CompanionMode.FULL))
        val model = mockk<CompanionDisplayModel> { every { display } returns state }
        val covered = mutableStateOf(false)
        var visit: CompanionVisit? = null
        compose.setContent {
            MaterialTheme {
                CompanionHost(model, page, Unit, { true }, Modifier.fillMaxSize()) {
                    val active = currentInquiryVisit()
                    SideEffect { visit = active }
                    Column {
                        CompanionInquiryHeader { CompanionInProgressButton() }
                        CompanionCardInquiry(check.uuid)
                    }
                    if (covered.value) Dialog(onDismissRequest = {}) { Text("Other decision") }
                }
            }
        }
        compose.waitUntil(5_000) { visit != null }
        val first = requireNotNull(visit)
        val item = compose.runOnIdle { start(first).also { it.admitted() } }
        val ask = compose.onNodeWithTag("companion-ask-${check.uuid}")
        val answer = compose.onNodeWithTag("companion-answer-${check.uuid}", true)
        val stale = requireNotNull(ask.fetchSemanticsNode().config[SemanticsActions.OnClick].action)
        fun hide() {
            val prior = first.inquiryPanel
            compose.runOnIdle { covered.value = true }
            compose.waitUntil(5_000) { visit == null && !first.mayDraw() && first.inquiryPanel !== prior }
            compose.runOnIdle { assertNull(first.question); assertTrue(first.inProgress().isEmpty()) }
        }
        fun show() {
            compose.runOnIdle { covered.value = false }
            compose.waitUntil(5_000) { visit === first && first.mayDraw() }
            answer.assertDoesNotExist()
        }
        ask.performClick()
        answer.assertIsDisplayed()
        hide()
        show()
        compose.runOnIdle {
            stale()
            assertNull(first.question)
            assertSame(item, first.waitingAttempt())
        }
        ask.performClick()
        answer.assertIsDisplayed()
        hide()
        compose.runOnIdle { item.localCheck(added) }
        show()
        ask.performClick()
        val text = InstrumentationRegistry.getInstrumentation().targetContext.getString(R.string.companion_count_saved_reading)
        answer.assertContentDescriptionEquals("Note · $text")
        hide()
        compose.runOnIdle {
            item.check(HabitCompletionOutcome(checkChange = added))
            item.finish()
        }
        show()
        ask.assertDoesNotExist()
        compose.onNodeWithTag("companion-in-progress").assertDoesNotExist()
        compose.runOnIdle {
            assertNull(first.current)
            assertNull(first.relief)
            assertTrue(first.inProgress().isEmpty())
        }

        // The original card requested an undo before focus moved. Its source
        // check can finish behind the dialog, before the actual deletion returns.
        val undo = compose.runOnIdle { start(first) }
        hide()
        compose.runOnIdle {
            undo.admitted()
            undo.removing()
        }
        show()
        compose.runOnIdle {
            assertSame(undo, first.waitingAttempt())
            assertEquals("removing", undo.performancePose())
        }
        ask.performClick()
        val removing = InstrumentationRegistry.getInstrumentation().targetContext.getString(R.string.companion_removing)
        answer.assertContentDescriptionEquals("Note · $removing")
        compose.runOnIdle {
            undo.check(HabitCompletionOutcome(checkChange = CheckFactChange(CheckFactChange.Kind.REMOVED, 41)))
            undo.finish()
            assertEquals(CompanionPhase.UNDONE, undo.phase)
            assertNull(first.relief)
            assertTrue(first.inProgress().isEmpty())
        }
    }

    @Test fun countAdmittedBehindDialogCanBeAskedOnlyUsingTheNewWindowAndOriginalCommand() = compose.runOnUiThread {
        var visible = true
        val visit = CompanionVisit { visible }
        val identity = CountActionIdentity(LocalDataSession(AuthenticationSession(uuid(), uuid()), null, null),
            count.id, count.uuid, null, null, null)
        val gate = mockk<CountActionGate> { every { isCurrent(identity) } returns true }
        val input = requireNotNull(visit.request(count, "Water", CompanionActivity.COUNT) { fail() })
        visit.updateTimer(reading)
        val old = requireNotNull(visit.subject(timer.uuid))
        visible = false
        visit.cover()
        input.admitted()
        val command = uuid()
        val observer = requireNotNull(input.countObserver(identity, gate) { identity })
        observer(mockk<CountLocalFact> {
            every { habitUuid } returns count.uuid
            every { commandId } returns command
            every { undone } returns false
        })
        assertTrue(visit.inProgress().isEmpty())
        visible = true
        visit.uncover()
        visit.ask(old, this)
        assertNull(visit.question)
        val renewed = visit.inProgress()
        assertEquals(listOf(timer.uuid, count.uuid), renewed.map { it.uuid })
        visit.ask(renewed.last(), this)
        assertEquals(CompanionPhase.COUNT_ADD_READING, visit.activeAnswer()?.attempt?.phase)
        assertEquals(command, input.localCommandId)
        input.count(mockk<CountButtonModel> {
            every { commandId } returns command
            every { kind } returns CountButtonModel.Kind.SAVED_ADD
        })
        input.finish()
        assertTrue(requireNotNull(visit.activeAnswer()?.attempt).hasSavedReceipt)
        assertNull(visit.relief)
        assertEquals("timer_focus", visit.timerPose)
        visit.leave()
        assertTrue(visit.inProgress().isEmpty())
    }

    @Test fun coveredCountStartsAFreshSummaryWithoutIncludingPreDialogAdditions() = compose.runOnUiThread {
        var now = 1L
        var visible = true
        val visit = CompanionVisit(clock = { now }) { visible }
        fun input() = requireNotNull(visit.request(count, "Water", CompanionActivity.COUNT) {}).also { it.admitted() }
        fun saveCount(item: CompanionAttempt) {
            val id = uuid()
            item.count(mockk<CountButtonModel> {
                every { commandId } returns id
                every { kind } returns CountButtonModel.Kind.SAVED_ADD
            })
            item.finish()
        }
        val old = input()
        saveCount(old)
        val original = input()
        assertSame(old.group, original.group)
        visible = false
        visit.cover()
        assertNull(visit.current)
        visible = true
        visit.uncover()
        assertSame(original, visit.current)
        assertNotSame(old.group, original.group)
        saveCount(original)
        now += 750
        visit.announceCount(original)
        assertEquals(1, original.summary)
        assertEquals(0, old.summary)
        assertNull(visit.relief)
    }

    @Test fun secondAdmissionDuringDialogRestoresTheLatestWaitingCardAndBusyPoseOnly() = compose.runOnUiThread {
        var visible = true
        val visit = CompanionVisit { visible }
        val early = start(visit)
        early.admitted()
        val later = start(visit, count)
        visible = false
        visit.cover()
        later.admitted()
        visible = true
        visit.uncover()
        assertSame(later, visit.current)
        assertTrue(visit.busy)
        assertEquals(listOf(early, later), visit.inProgress().map { it.attempt })
        visible = false
        visit.cover()
        save(later)
        visible = true
        visit.uncover()
        assertSame(early, visit.current)
        assertFalse(visit.busy)
        assertSame(early, visit.inProgress().single().attempt)
        save(early)
        assertNull(visit.relief)
    }

    @Test fun laterCountCanBeAskedAfterItsOriginalLazyRowHasLeftAndReturned() {
        val visit = CompanionVisit { true }
        val panel = compose.onNodeWithTag("companion-in-progress")
        val ask = compose.onNodeWithTag("companion-ask-${count.uuid}")
        val list = compose.onNode(hasScrollToIndexAction())
        compose.setContent {
            MaterialTheme {
                CompositionLocalProvider(LocalCompanionInquiry provides visit) {
                    Column {
                        CompanionReceiptTopBar { CompanionInProgressButton() }
                        LazyColumn(Modifier.height(192.dp)) {
                            item(key = check.uuid) {
                                Column(Modifier.height(128.dp)) {
                                    Text("Pages")
                                    CompanionCardInquiry(check.uuid)
                                }
                            }
                            items(10) { Spacer(Modifier.height(192.dp)) }
                            item(key = count.uuid) {
                                Column(Modifier.height(128.dp)) {
                                    Text("Water")
                                    CompanionCardInquiry(count.uuid)
                                }
                            }
                        }
                    }
                }
            }
        }
        val a = compose.runOnIdle { requireNotNull(visit.request(check, "Pages", CompanionActivity.COUNT) {}) }
        list.performScrollToKey(count.uuid)
        compose.onNodeWithText("Water").assertIsDisplayed()
        val b = compose.runOnIdle { requireNotNull(visit.request(count, "Water", CompanionActivity.COUNT) {}) }
        list.performScrollToKey(check.uuid)
        compose.onNodeWithText("Water").assertDoesNotExist()
        compose.runOnIdle { b.admitted() }
        panel.assertIsDisplayed()
        ask.assertDoesNotExist()
        compose.runOnIdle {
            a.admitted()
            assertEquals(listOf(a, b), visit.inProgress().map { it.attempt })
        }
        list.performScrollToKey(count.uuid)
        ask.assertIsDisplayed().assertIsEnabled().performClick()
        compose.onNodeWithTag("companion-answer-${count.uuid}", true).assertIsDisplayed()
        compose.runOnIdle {
            assertSame(b, visit.activeAnswer()?.attempt)
            assertSame(b, visit.waitingAttempt())
            visit.leave()
        }
    }

    @Test fun replacementSourceDuringCoverCannotRestoreAPreviousWrite() = compose.runOnUiThread {
        var matches = true
        var visible = true
        val visit = CompanionVisit { visible }
        val first = start(visit)
        first.bindCheck { matches }
        first.admitted()
        val stale = requireNotNull(visit.subject(check.uuid))
        visible = false
        visit.cover()
        matches = false
        first.localCheck(added)
        assertEquals(CompanionPhase.WRITING, first.phase)
        visible = true
        visit.uncover()
        assertNull(visit.waitingAttempt())
        val fresh = start(visit)
        fresh.admitted()
        visit.ask(stale, this)
        assertNull(visit.question)
        first.finish()
        assertSame(fresh, visit.waitingAttempt())
        visit.leave()
        fresh.localCheck(added)
        assertEquals(CompanionPhase.WRITING, fresh.phase)
    }

    @Test fun twoLateAdmissionsCannotReviveAnEndingAfterATimerQuestionButANewPairCan() = compose.runOnUiThread {
        val visit = CompanionVisit { true }
        visit.updateTimer(reading)
        for (interrupt in listOf(true, false)) {
            val a = start(visit, DatabaseObjectSelection.habit(4, uuid(), publication))
            val b = start(visit, DatabaseObjectSelection.habit(5, uuid(), publication))
            a.latestCompletion = { 4L }
            b.latestCompletion = { 5L }
            if (interrupt) {
                visit.ask(requireNotNull(visit.subject(timer.uuid)), this)
                assertNotNull(visit.question)
                visit.closeAnswer(this)
            }
            b.admitted()
            a.admitted()
            assertSame(b, visit.current)
            save(b)
            save(a)
            assertTrue(a.hasSavedReceipt && b.hasSavedReceipt)
            assertEquals(!interrupt, visit.relief != null)
            if (interrupt) {
                // A distinct visit is not required to admit another pair.
                visit.updateTimer(reading.copy(paused = true))
            }
        }
    }

    @Test fun terminalCannotInheritTheOldGroupsPoseOrItsAside() {
        val visit = CompanionVisit { true }
        var pose = ""
        var endings = 0
        compose.mainClock.autoAdvance = false
        compose.setContent {
            val shown = companionStageFrame(visit, visit.current, null, visit.waitingAttempt(),
                false, true, CompanionTemperament.HURRIED, 1f).pose
            SideEffect {
                if (shown == "relief" && shown != pose) endings++
                pose = shown
            }
        }
        fun advance(ms: Long) {
            compose.mainClock.advanceTimeBy(ms)
            compose.waitForIdle()
        }
        val outcomes = listOf(TimerTerminalFeedback.Saved(60), TimerTerminalFeedback.Unknown, TimerTerminalFeedback.Abandoned)
        for ((i, outcome) in outcomes.withIndex()) {
            val active = reading.copy(session = uuid())
            compose.runOnUiThread {
                visit.updateTimer(active)
                val a = start(visit, DatabaseObjectSelection.habit(10L + 2 * i, uuid(), publication))
                val b = start(visit, DatabaseObjectSelection.habit(11L + 2 * i, uuid(), publication))
                a.latestCompletion = { a.selection.id }
                b.latestCompletion = { b.selection.id }
                a.admitted()
                b.admitted()
                save(a)
                save(b)
                assertNotNull(visit.relief)
            }
            advance(350)
            compose.runOnUiThread {
                val input = requireNotNull(visit.request(timer, "Study", CompanionActivity.TIMER) { fail() })
                val group = requireNotNull(visit.relief)
                assertTrue(allowsCompanionAside("relief", group.last(), group))
                assertFalse(allowsCompanionAside("relief", input, group))
                input.terminal(TimerTerminalFeedback(null, null, active.session, 2, outcome))
                assertFalse(allowsCompanionAside("relief", input, visit.relief))
                assertTrue(allowsCompanionAside("timer_saved", input, visit.relief))
                assertSame(input, visit.current)
                assertNull(visit.relief)
            }
            advance(120)
            assertEquals(listOf("timer_saved", "concerned", "abandoned")[i], pose)
            advance(1_200)
            assertEquals(0, endings)
        }
    }
}
