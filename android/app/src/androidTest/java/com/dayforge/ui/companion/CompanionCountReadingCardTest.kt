package com.dayforge.ui.companion

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.dayforge.R
import com.dayforge.data.local.AuthenticationSession
import com.dayforge.data.local.DatabaseEpochPublication
import com.dayforge.data.local.DatabaseObjectSelection
import com.dayforge.data.local.LocalDataSession
import com.dayforge.domain.model.CountActionIdentity
import com.dayforge.domain.service.CommittedActionRefreshFailed
import com.dayforge.domain.service.CountActionGate
import com.dayforge.domain.service.CountLocalFact
import com.dayforge.ui.CountButtonModel
import io.mockk.every
import io.mockk.mockk
import java.util.UUID
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CompanionCountReadingCardTest {
    @get:Rule val compose = createComposeRule()
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val visit = CompanionVisit { true }
    private val epoch = mutableStateOf(true)
    private val publication = DatabaseEpochPublication(Any(), { epoch.value },
        { if (epoch.value) { it(); true } else false }, { epoch.value && it() })
    private val session = LocalDataSession(AuthenticationSession(uuid(), uuid()), null, null)
    private val gate = mockk<CountActionGate> { every { isCurrent(any()) } returns true }
    private val a = CountActionIdentity(session, 1, uuid(), null, null, null)
    private val b = CountActionIdentity(session, 2, uuid(), null, null, null)
    private fun uuid() = UUID.randomUUID().toString()
    private fun attempt(id: CountActionIdentity) = requireNotNull(visit.request(
        DatabaseObjectSelection.habit(id.habitId, id.habitUuid, publication), "Card ${id.habitId}", CompanionActivity.COUNT) {}).also { it.admitted() }
    private fun proof(id: CountActionIdentity, command: String, undo: Boolean = false) = mockk<CountLocalFact> {
        every { habitUuid } returns id.habitUuid
        every { commandId } returns command
        every { undone } returns undo
    }
    private fun accepted(command: String, undo: Boolean = false) = mockk<CountButtonModel> {
        every { commandId } returns command
        every { kind } returns if (undo) CountButtonModel.Kind.SAVED_UNDO else CountButtonModel.Kind.SAVED_ADD
    }
    private fun node(id: CountActionIdentity) = compose.onNodeWithTag("companion-count-local-${id.habitUuid}", useUnmergedTree = true)

    @Test fun overlappingCardsKeepTheirOwnOriginalReceiptWithoutMovingTheNextControlOrCountingEarly() {
        compose.setContent {
            val density = Density(LocalDensity.current.density, 2f)
            CompositionLocalProvider(LocalCompanionPresentation provides visit, LocalDensity provides density) {
                MaterialTheme { Column(Modifier.width(210.dp)) {
                    CompanionCardStatus(a.habitUuid)
                    Text("Second control", Modifier.testTag("second-control"))
                    CompanionCardStatus(b.habitUuid)
                } }
            }
        }
        val first = compose.runOnIdle { attempt(a) }
        val firstReader = compose.runOnIdle { requireNotNull(first.countObserver(a, gate) { a }) }
        val firstCommand = uuid()
        val secondCommand = uuid()
        val control = compose.onNodeWithTag("second-control")
        fun top() = control.fetchSemanticsNode().boundsInRoot.top
        val before = top()
        val second = compose.runOnIdle { attempt(b) }
        val secondReader = compose.runOnIdle { requireNotNull(second.countObserver(b, gate) { b }) }
        assertEquals(before, top(), 0f)
        compose.runOnIdle {
            firstReader(proof(b, secondCommand))
            assertEquals(CompanionPhase.WRITING, first.phase)
            firstReader(proof(a, firstCommand))
            firstReader(proof(a, firstCommand))
            assertSame(second, visit.current)
            assertEquals(CompanionPhase.WRITING, second.phase)
        }
        val addition = context.getString(R.string.companion_count_saved_reading)
        node(a).assertIsDisplayed().assertTextEquals(addition).assertContentDescriptionEquals("Card 1 · $addition")
        assertEquals(before, top(), 0f)
        node(b).assertDoesNotExist()
        compose.runOnIdle {
            secondReader(proof(b, firstCommand, undo = true))
            assertEquals(CompanionPhase.WRITING, second.phase)
            secondReader(proof(b, secondCommand, undo = true))
            assertEquals(firstCommand, first.localCommandId)
            assertEquals(secondCommand, second.localCommandId)
            assertEquals(0, first.group!!.additions)
            assertEquals(0, second.group!!.additions)
            assertEquals(0, first.summary)
            assertNull(first.targetProgress)
            assertNull(second.remainingDays)
        }
        val removal = context.getString(R.string.companion_count_undone_reading)
        node(b).assertIsDisplayed().assertTextEquals(removal)
        val announcement = SemanticsMatcher.keyIsDefined(SemanticsProperties.LiveRegion)
        compose.onAllNodes(announcement and hasContentDescription("Card 1 · $addition"), useUnmergedTree = true).assertCountEquals(1)
        compose.onAllNodes(announcement and hasContentDescription("Card 2 · $removal"), useUnmergedTree = true).assertCountEquals(1)
        compose.runOnIdle {
            first.count(accepted(firstCommand))
            first.finish()
            assertEquals(1, first.group!!.additions)
            assertEquals(CompanionPhase.COUNT_SAVED, first.phase)
            assertEquals(CompanionPhase.COUNT_UNDO_READING, second.phase)
            second.count(accepted(secondCommand, undo = true))
            second.finish()
            assertEquals(CompanionPhase.UNDONE, second.phase)
            val replay = attempt(a)
            requireNotNull(replay.countObserver(a, gate) { a })(proof(a, firstCommand))
            assertEquals(CompanionPhase.WRITING, replay.phase)
            replay.finish()
        }
        node(a).assertDoesNotExist()
        node(b).assertDoesNotExist()
    }

    @Test fun hiddenExpiredReplacedAndCancelledInputsDiscardTheirLocalStatusAndReadFailureUsesTheOriginalProblem() = compose.runOnUiThread {
        var displayed: CountActionIdentity? = a
        val old = attempt(a)
        val oldReader = requireNotNull(old.countObserver(a, gate) { displayed })
        val replacement = attempt(a)
        oldReader(proof(a, uuid()))
        assertEquals(CompanionPhase.WRITING, old.phase)
        val read = requireNotNull(replacement.countObserver(a, gate) { displayed })
        displayed = b
        read(proof(a, uuid()))
        assertEquals(CompanionPhase.WRITING, replacement.phase)
        displayed = a
        epoch.value = false
        read(proof(a, uuid()))
        assertNull(visit.cardStatus(a.habitUuid))
        epoch.value = true
        read(proof(a, uuid()))
        assertSame(replacement, visit.cardStatus(a.habitUuid))
        replacement.failed(CommittedActionRefreshFailed(IllegalStateException("Progress unavailable")))
        assertEquals(CompanionPhase.REFRESH_FAILED, replacement.phase)
        assertEquals(listOf(replacement), visit.problems)
        replacement.finish()
        // Same-command local proof survives failure before the final button model is accepted.
        for (undo in listOf(false, true)) {
            val issued = attempt(a)
            val original = CompletionFailureFeedback(CompletionFeedbackPage.Standalone, publication, issued)
            original.admit()
            val command = uuid()
            requireNotNull(issued.countObserver(a, gate) { a })(proof(a, command, undo))
            assertEquals(command, issued.localCommandId)
            original.failed(context, IllegalStateException("unexpected read failure")) { fail("Duplicate original Toast: $it") }
            issued.finish()
            assertEquals(if (undo) CompanionPhase.UNDO_REFRESH_FAILED else CompanionPhase.REFRESH_FAILED, issued.phase)
            assertTrue(issued in visit.problems)
            assertTrue(visit.canInspect(issued))
        }
        val conflicting = attempt(a)
        val otherCommand = uuid()
        requireNotNull(conflicting.countObserver(a, gate) { a })(proof(a, uuid(), undo = true))
        conflicting.count(accepted(otherCommand))
        conflicting.failed(CommittedActionRefreshFailed(IllegalStateException("different command")))
        assertEquals(CompanionPhase.UNKNOWN, conflicting.phase)
        conflicting.finish()
        val cancelled = attempt(a)
        val late = requireNotNull(cancelled.countObserver(a, gate) { a })
        late(proof(a, uuid()))
        cancelled.finish()
        assertNull(visit.cardStatus(a.habitUuid))
        late(proof(a, uuid()))
        assertNull(visit.cardStatus(a.habitUuid))
        for (leave in listOf(false, true)) {
            val next = attempt(a)
            val hidden = requireNotNull(next.countObserver(a, gate) { a })
            if (leave) visit.leave() else visit.obscure()
            hidden(proof(a, uuid()))
            assertEquals(CompanionPhase.WRITING, next.phase)
            assertNull(visit.cardStatus(a.habitUuid))
            next.finish()
        }
    }
}
