package com.dayforge.ui.companion

import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalAccessibilityManager
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import com.dayforge.R
import com.dayforge.data.companion.CompanionActor
import com.dayforge.data.companion.CompanionCast
import com.dayforge.data.companion.CompanionMode
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.dayforge.data.companion.CompanionTemperament
import com.dayforge.data.local.DatabaseEpochPublication
import com.dayforge.data.local.DatabaseObjectSelection
import com.dayforge.data.model.CheckFactChange
import com.dayforge.domain.service.HabitCompletionOutcome
import com.dayforge.ui.CountButtonModel
import io.mockk.every
import io.mockk.mockk
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Owner, interruption and deadline invariants independent of the chosen screen layout. */
@RunWith(AndroidJUnit4::class)
class CompanionStageOwnershipTest {
    @get:Rule val compose = createComposeRule()
    private val publication = DatabaseEpochPublication(Any(), { true }, { it(); true }, { it() })
    private val timer = CompanionTimer("reading", "session-1", "Reading", false, publication)
    private val visit = CompanionVisit(clock = { compose.mainClock.currentTime }) { true }
    private val answerOwner = Any()
    private var blocked by mutableStateOf(false)
    private var room by mutableStateOf(true)
    private var bubbleFits = false
    private var asideRoom by mutableStateOf(true)
    private var asideFits = false
    private lateinit var frame: CompanionStageFrame

    private fun mount() {
        visit.updateTimer(timer)
        compose.mainClock.autoAdvance = false
        compose.setContent {
            CompositionLocalProvider(LocalAccessibilityManager provides null) {
                CompanionReceiptSchedule(visit)
                val current = companionStageFrame(visit, visit.current, visit.activeAnswer(),
                    visit.waitingAttempt(), blocked, true, CompanionTemperament.CALM, 1f)
                val readable = current.canOpenBubble(visit, room)
                val withAside = current.canOpenAside(visit, room && asideRoom)
                SideEffect { frame = current; bubbleFits = readable; asideFits = withAside }
            }
        }
        tick()
    }

    private fun tick(ms: Long = 64L) {
        compose.mainClock.advanceTimeBy(ms)
        compose.waitForIdle()
    }

    private fun request(id: Long, kind: CompanionActivity = CompanionActivity.CHECK,
        intent: CompanionIntent = CompanionIntent.ADD, title: String = "Card $id"): CompanionAttempt =
        requireNotNull(visit.request(DatabaseObjectSelection.habit(id, "id-$id", publication), title, kind,
            intent = intent) { fail("No business operation on the stage") }).also { it.latestCompletion = { id } }

    private fun CompanionAttempt.saved() {
        check(HabitCompletionOutcome(checkChange = CheckFactChange(CheckFactChange.Kind.ADDED, selection.id)))
        finish()
    }

    private fun CompanionAttempt.counted(command: String) {
        count(mockk<CountButtonModel> {
            every { commandId } returns command
            every { kind } returns CountButtonModel.Kind.SAVED_ADD
        })
        finish()
    }

    private fun timerOnly(pose: String) {
        assertEquals(pose, frame.pose)
        assertNull(frame.owner)
        assertNull(frame.event)
        assertTrue(frame.bubbleOwners.isEmpty())
    }

    @Test fun samePoseNewOwnerEarlierCommitAndAClosedQuestionInvalidateThePreviousDraw() {
        mount()
        val a = compose.runOnIdle { request(1).also { it.admitted() } }
        tick(224)
        val beforeB = frame
        assertEquals(listOf(a), beforeB.bubbleOwners)
        val b = compose.runOnIdle {
            request(2).also { it.admitted(); assertFalse(beforeB.currentIn(visit)) }
        }
        tick(224)
        assertEquals(beforeB.pose, frame.pose)
        assertSame(b, frame.owner)
        assertEquals(listOf(a, b), frame.bubbleOwners)
        val both = frame
        compose.runOnIdle {
            a.localCheck(CheckFactChange(CheckFactChange.Kind.ADDED, 1))
            assertFalse(both.currentIn(visit))
        }
        tick()
        assertSame(b, frame.owner)
        assertEquals(listOf(b), frame.bubbleOwners)
        compose.runOnIdle { a.saved() }
        tick()
        assertSame(b, frame.owner)
        val oldB = frame
        compose.runOnIdle {
            visit.ask(requireNotNull(visit.subject(timer.uuid)), answerOwner)
            visit.closeAnswer(answerOwner)
            assertFalse(oldB.currentIn(visit))
            b.saved()
        }
        tick()
        timerOnly("timer_focus")
        assertNull(visit.relief)
        assertEquals(listOf(a, b), visit.receipts())
    }

    @Test fun lateApprovalAfterTheUserAskedAndClosedCannotStartOrCompleteAnOldGesture() {
        mount()
        val a = compose.runOnIdle {
            val pending = request(1)
            visit.ask(requireNotNull(visit.subject(timer.uuid)), answerOwner)
            visit.closeAnswer(answerOwner)
            pending.admitted()
            pending
        }
        tick(384)
        assertSame(a, frame.owner)
        assertNull(frame.event)
        assertTrue(frame.bubbleOwners.isEmpty())
        compose.runOnIdle { a.saved() }
        tick()
        timerOnly("timer_focus")
        val fresh = compose.runOnIdle { request(2).also { it.admitted() } }
        tick(224)
        assertSame(fresh, frame.event)
        assertEquals(listOf(fresh), frame.bubbleOwners)
    }

    @Test fun waitingDoesNotRepeatItsCueWhenAnOlderOperationJoinsOrWhenPlacementReturns() {
        mount()
        val late = compose.runOnIdle { request(1) }
        val newest = compose.runOnIdle { request(2).also { it.admitted() } }
        tick(208)
        assertTrue(frame.allowAside)
        compose.runOnIdle { requireNotNull(frame.utterance).drawn(frame.busy); late.admitted() }
        tick()
        assertTrue(frame.busy)
        assertEquals(listOf(late, newest), frame.bubbleOwners)
        assertFalse(frame.allowAside)
        compose.runOnIdle { late.rejectBeforeWrite(); late.finish() }
        tick()
        assertFalse(frame.busy)
        assertFalse(frame.allowAside)
        compose.runOnIdle { blocked = true }
        tick()
        assertTrue(frame.bubbleOwners.isEmpty())
        compose.runOnIdle { blocked = false }
        tick()
        assertSame(newest, frame.owner)
        assertNull(frame.event)
        assertFalse(frame.allowAside)
        tick(4_096)
        assertTrue(frame.bubbleOwners.isEmpty())
        assertSame(newest, visit.waitingAttempt())
        compose.runOnIdle { visit.ask(requireNotNull(visit.subject(newest.selection.uuid)), answerOwner) }
        tick()
        assertSame(newest, frame.owner)
        assertEquals("listening", frame.pose)
        assertTrue(frame.bubbleOwners.isEmpty())
    }

    @Test fun onlyProvenAddDirectionsCanCombineAndUndoNeverDrawsAnAddition() {
        mount()
        val a = compose.runOnIdle { request(1).also { it.admitted() } }
        val b = compose.runOnIdle { request(2, CompanionActivity.COUNT, CompanionIntent.REMOVE).also { it.admitted() } }
        tick(256)
        assertSame(b, frame.owner)
        assertEquals("removing", frame.pose)
        assertFalse(frame.allowAside)
        assertEquals(listOf(b), frame.bubbleOwners)
        assertTrue(visit.writingPair().isEmpty())
        compose.runOnIdle {
            b.count(mockk<CountButtonModel> {
                every { commandId } returns "undo"
                every { kind } returns CountButtonModel.Kind.SAVED_UNDO
            })
            b.finish()
        }
        tick()
        assertEquals("undone", frame.pose)
        assertFalse(b.hasSavedReceipt)
        tick(832)
        assertSame(a, frame.owner)
        assertNull(frame.event)
        compose.runOnIdle { a.saved() }
        tick(928)
        assertNull(visit.relief)
        timerOnly("timer_focus")
    }

    @Test fun lateSpaceNeverFlashesTheLastFractionOfAWaitOrExtendsItsDeadline() {
        mount()
        val row = compose.runOnIdle { request(1).also { it.admitted() } }
        // No unsolicited line before the 150 ms lead. Allow the frame
        // applying the resumed effect to draw before checking its visibility.
        tick(144)
        assertFalse(bubbleFits)
        repeat(3) { tick(16) }
        assertTrue(bubbleFits)
        tick(2_848)
        assertTrue(bubbleFits)
        compose.runOnIdle { room = false }
        tick(64)
        compose.runOnIdle { room = true }
        tick(64)
        assertFalse(bubbleFits)
        tick(1_000)
        assertTrue(frame.bubbleOwners.isEmpty())
        assertSame(row, visit.waitingAttempt())
        assertSame(row, visit.subject(row.selection.uuid)?.attempt)
    }

    @Test fun fittingTheFactDoesNotLetAnAsideJoinAtTheEndOfASingleOrGroupWindow() {
        mount()
        val a = compose.runOnIdle {
            asideRoom = false
            request(1).also { it.admitted() }
        }
        tick(3_888)
        assertTrue(bubbleFits)
        assertFalse(asideFits)
        compose.runOnIdle { asideRoom = true }
        tick(48)
        assertTrue(bubbleFits)
        assertFalse(asideFits)
        compose.runOnIdle {
            asideRoom = false
            val b = request(2).also { it.admitted() }
            b.saved()
            a.saved()
        }
        tick(896)
        assertEquals("relief", frame.pose)
        assertTrue(bubbleFits)
        assertFalse(asideFits)
        compose.runOnIdle { requireNotNull(frame.reading).drew(visit.nowMillis()) }
        tick(1_328)
        compose.runOnIdle { asideRoom = true }
        tick(64)
        assertTrue(bubbleFits)
        assertFalse(asideFits)
        tick(384)
        timerOnly("timer_focus")
    }

    @Test fun soloCountStillKeepsTheSameOriginWithoutAnotherBeadWhenTheWindowOpensLate() {
        mount()
        val count = compose.runOnIdle {
            visit.updateTimer(null)
            request(1, CompanionActivity.COUNT).also { it.admitted(); it.counted("solo") }
        }
        tick(736)
        assertEquals("count_mark", frame.pose)
        assertEquals(listOf(count), frame.bubbleOwners)
        assertTrue(frame.allowAside)
        assertSame(count, frame.event)
        tick(1_360)
        assertEquals("count_mark", frame.pose)
        assertSame(count, frame.owner)
        assertTrue(frame.allowAside)
        assertNull(frame.event)
        tick(1_744)
        assertTrue(visit.nowMillis() > frame.latestStartAt)
        tick(448)
        assertTrue(frame.bubbleOwners.isEmpty())
    }

    @Test fun countSummaryAtSevenHundredMillisCannotFlashBeforeTheHandoffOrOwnTheTimer() {
        mount()
        val item = compose.runOnIdle {
            request(1, CompanionActivity.COUNT).also { it.admitted(); it.counted("one") }
            request(1, CompanionActivity.COUNT).also { it.admitted(); it.counted("two") }
        }
        tick(736)
        assertEquals(2, item.summary)
        assertEquals("count_mark", frame.pose)
        assertTrue(frame.bubbleOwners.isEmpty())
        tick(80)
        timerOnly("timer_focus")
        compose.runOnIdle { visit.updateTimer(timer.copy(paused = true)) }
        tick()
        timerOnly("timer_pause")
        compose.runOnIdle { visit.updateTimer(null) }
        tick()
        timerOnly("idle")
        assertSame(item, visit.cardStatus(item.selection.uuid))
        compose.runOnIdle { visit.updateTimer(timer.copy(session = "session-2")) }
        tick()
        timerOnly("timer_focus")
        assertEquals("session-2", frame.timerSession)
    }

    @Test fun aFullPanelKeepsTheAskedLineEvenWhenTheActorHasNoSafePosition() {
        val cast = CompanionCast().withActor(CompanionActor.CAT).withTemperament(CompanionTemperament.CALM)
        val display = CompanionDisplay(false, { true }, mode = CompanionMode.FULL, cast = cast)
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val panel = visit.inquiryPanel
        var space by mutableStateOf(false)
        compose.setContent {
            val current = companionStageFrame(visit, visit.current, visit.activeAnswer(), visit.waitingAttempt(),
                blocked, true, CompanionTemperament.CALM, hasActorSpace = space)
            SideEffect { frame = current }
            CompositionLocalProvider(LocalCompanionInquiry provides visit, LocalInquiryCast provides display,
                LocalCompanionStage provides current) {
                CompanionInquiryHeader { }
            }
        }
        val a = compose.runOnIdle {
            val check = request(1).also { it.admitted() }
            val count = request(2, CompanionActivity.COUNT).also { it.admitted() }
            panel.expanded = true
            visit.ask(requireNotNull(visit.subject(count.selection.uuid)), panel)
            check
        }
        fun answer(id: Int, fact: Int, aside: Int?) {
            val row = hasTestTag("companion-list-answer-id-$id")
            compose.onNode(row, true).assertIsDisplayed().assertContentDescriptionEquals("Card $id · ${context.getString(fact)}")
            if (aside != null) compose.onNode(hasText(context.getString(aside)) and hasAnyAncestor(row), true).assertIsDisplayed()
            else {
                assertNull(frame.response)
                val named = "Card $id · ${context.getString(fact)}"
                val words = SemanticsMatcher.keyIsDefined(androidx.compose.ui.semantics.SemanticsProperties.Text)
                compose.onAllNodes(words and !hasText(named) and hasAnyAncestor(row), true).assertCountEquals(0)
            }
            assertEquals("id-$id", frame.owner?.selection?.uuid)
            assertNull(frame.event)
            assertTrue(frame.bubbleOwners.isEmpty())
        }
        answer(2, R.string.companion_recording, R.string.cast_ask_count_calm_cat)
        compose.runOnIdle { visit.ask(requireNotNull(visit.subject(a.selection.uuid)), panel) }
        answer(1, R.string.companion_recording, R.string.cast_ask_write_calm_cat)
        compose.onNodeWithTag("companion-list-answer-id-2", true).assertDoesNotExist()
        compose.runOnIdle { space = true }
        answer(1, R.string.companion_recording, R.string.cast_ask_write_calm_cat)
        compose.runOnIdle {
            space = false
            a.localCheck(CheckFactChange(CheckFactChange.Kind.ADDED, 1))
        }
        answer(1, R.string.companion_count_saved_reading, R.string.cast_waiting_calm_cat)
        compose.runOnIdle { a.saved() }
        answer(1, R.string.companion_confirmed, null)
        compose.runOnIdle { space = true }
        answer(1, R.string.companion_confirmed, null)
    }

    @Test fun askedResultNeverPicksUpTheOtherCardsOperationAndTimerVerificationIsNotSuccess() {
        mount()
        val asked = compose.runOnIdle {
            val a = request(1).also { it.admitted() }
            request(2, CompanionActivity.COUNT).admitted()
            visit.ask(requireNotNull(visit.subject(a.selection.uuid)), answerOwner)
            a
        }
        tick()
        assertSame(asked, frame.owner)
        compose.runOnIdle { asked.saved() }
        tick()
        assertEquals("idle", frame.pose)
        assertSame(asked, frame.owner)
        assertNull(frame.response)
        assertTrue(frame.bubbleOwners.isEmpty())
        compose.runOnIdle {
            visit.ask(requireNotNull(visit.subject(timer.uuid)), answerOwner)
            visit.updateTimer(null)
        }
        tick()
        assertEquals("concerned", frame.pose)
        assertEquals("concerned", frame.response)
        assertNull(frame.operationPose)
        assertTrue(frame.bubbleOwners.isEmpty())
    }

    @Test fun aThirdUnsettledSourceAndAnUncertainResultCancelThePairedEnding() {
        mount()
        val rows = compose.runOnIdle {
            (1L..3L).map { id -> request(id).also { it.admitted() } }
        }
        tick(192)
        assertEquals(CompanionSpeech.PENDING_COUNT, frame.speech)
        assertEquals(rows, frame.bubbleOwners)
        assertTrue(frame.group.isEmpty())
        compose.runOnIdle {
            rows.first().failed(IllegalStateException("No receipt"))
            rows.first().finish()
            rows.last().saved()
            rows[1].saved()
        }
        tick(960)
        timerOnly("timer_focus")
        assertTrue(visit.canInspect(rows.first()))
        assertNull(visit.relief)
    }

    @Test fun aTimerChangeWhileReadingAnEndingImmediatelyRetiresTheWholeGroup() {
        mount()
        compose.runOnIdle {
            val a = request(1).also { it.admitted() }
            val b = request(2).also { it.admitted() }
            b.saved()
            a.saved()
        }
        tick(912)
        assertEquals("relief", frame.pose)
        assertEquals(2, frame.bubbleOwners.size)
        val previous = frame
        compose.runOnIdle {
            requireNotNull(previous.reading).drew(visit.nowMillis())
            visit.updateTimer(timer.copy(paused = true))
            assertFalse(previous.currentIn(visit))
        }
        tick()
        timerOnly("timer_pause")
        compose.runOnIdle { visit.updateTimer(timer) }
        tick()
        timerOnly("timer_focus")
    }
}
