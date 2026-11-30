package com.dayforge.ui.companion

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.dayforge.R
import com.dayforge.data.local.DatabaseEpochPublication
import com.dayforge.data.local.DatabaseObjectSelection
import com.dayforge.data.repository.WidgetFactSnapshot
import com.dayforge.ui.CountButtonModel
import io.mockk.every
import io.mockk.mockk
import java.util.UUID
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Controlled presentation timing; CountButtonCommandPhysicalTest drives the real buttons and Room. */
@RunWith(AndroidJUnit4::class)
class CompanionInteractionPhysicalTest {
    @get:Rule val compose = createComposeRule()
    private var now = 1000L
    private val visit = CompanionVisit(clock = { now }) { true }
    private val publication = DatabaseEpochPublication(Any(), { true }, { it(); true }, { it() })
    private val first = DatabaseObjectSelection.habit(1, UUID.randomUUID().toString(), publication)
    private val second = DatabaseObjectSelection.habit(2, UUID.randomUUID().toString(), publication)

    private fun count(selection: DatabaseObjectSelection = first, round: String = "first") =
        requireNotNull(visit.request(selection, "Water", CompanionActivity.COUNT, round) {}).also { it.admitted() }

    private fun receipt(id: String, status: CountButtonModel.Kind = CountButtonModel.Kind.SAVED_ADD): CountButtonModel = mockk {
        every { commandId } returns id
        every { kind } returns status
    }

    @Test fun onlyDistinctAcceptedAddsForTheSameVisibleHabitAndRoundAreAnnouncedAfterThePause() {
        val a = count()
        a.count(receipt("a"))
        a.finish()
        now += 500
        val b = count()
        b.count(receipt("b"))
        b.count(receipt("b"))
        now += 699
        visit.announceCount(b)
        assertEquals(0, b.summary)
        now++
        visit.announceCount(b)
        assertEquals(0, b.summary) // The second operation has not finished its follow-up.
        b.finish()
        visit.announceCount(b)
        assertEquals(2, b.summary)

        val c = count()
        c.count(receipt("c"))
        c.finish()
        val undo = count()
        undo.count(receipt("undo", CountButtonModel.Kind.SAVED_UNDO))
        undo.finish()
        val afterUndo = count()
        afterUndo.count(receipt("after-undo"))
        afterUndo.finish()
        now += 700
        visit.announceCount(afterUndo)
        assertEquals(1, afterUndo.summary)
        assertEquals(CompanionPhase.UNDONE, undo.phase)
    }

    @Test fun timerSpeechAccompaniesTheAppFactAndNeverJoinsItsAnnouncement() {
        var announce by androidx.compose.runtime.mutableStateOf(false)
        val fact = "Reading · 05:00 saved"
        val aside = "Phew. My pen can take a breather."
        compose.setContent { MaterialTheme { CompanionBubble(fact, aside, announce) } }
        compose.onNodeWithText(fact, useUnmergedTree = true).assertIsDisplayed()
        compose.onNodeWithText(aside, useUnmergedTree = true).assertIsDisplayed()
        compose.onAllNodesWithContentDescription(fact).assertCountEquals(0)
        compose.runOnIdle { announce = true }
        compose.onAllNodesWithContentDescription(fact).assertCountEquals(1)
        compose.onAllNodesWithContentDescription(aside).assertCountEquals(0)
    }

    @Test fun aTerminalReceivedOutsideTheOriginalForegroundVisitIsNotReplayed() {
        var foreground by androidx.compose.runtime.mutableStateOf(true)
        val actualVisit = CompanionVisit { foreground }
        val session = UUID.randomUUID().toString()
        val ticket = mockk<com.dayforge.domain.model.TimerActionAuthority> {
            every { habitUuid } returns first.uuid
            every { sessionUuid } returns session
            every { nextSequence } returns 2
        }
        val active = com.dayforge.domain.model.ActiveTimerState(first.id, 0, false, 1, authority = ticket)
        val frames = kotlinx.coroutines.flow.MutableSharedFlow<com.dayforge.data.local.DatabaseEpochValue<com.dayforge.data.repository.TimerTerminalFeedback>>(extraBufferCapacity = 1)
        compose.setContent { ObserveTimerCompanion(actualVisit, active, first, "Focus", frames) {} }
        compose.waitUntil(5_000) { frames.subscriptionCount.value == 1 }
        compose.runOnIdle {
            foreground = false
            val terminal = com.dayforge.data.repository.TimerTerminalFeedback(ticket, null, session, 2,
                com.dayforge.data.repository.TimerTerminalFeedback.Saved(60))
            assertTrue(frames.tryEmit(com.dayforge.data.local.DatabaseEpochValue(terminal, publication)))
        }
        compose.waitForIdle()
        compose.runOnIdle { assertNull(actualVisit.current); foreground = true }
        compose.runOnIdle { assertNull(actualVisit.current) }
    }

    @Test fun anotherHabitRoundOrHiddenVisitCannotContributeToTheNextCount() {
        val original = count()
        original.count(receipt("first"))
        original.finish()
        val other = count(second)
        other.count(receipt("second"))
        other.finish()
        val newRound = count(second, round = "next")
        newRound.count(receipt("third"))
        newRound.finish()
        now += 700
        visit.announceCount(newRound)
        assertEquals(1, newRound.summary)
        assertEquals(0, original.summary)
        assertEquals(0, other.summary)

        val late = count()
        visit.obscure()
        late.count(receipt("late"))
        late.finish()
        assertNull(visit.current)
        val fresh = count()
        fresh.count(receipt("fresh"))
        fresh.finish()
        now += 700
        visit.announceCount(fresh)
        assertEquals(1, fresh.summary)
    }

    @Test fun outgoingNavigationContentCannotAcquireTheNewVisitOrDrawASecondQuietCharacter() {
        val outgoing = mockk<androidx.navigation.NavBackStackEntry>(relaxed = true)
        val incoming = mockk<androidx.navigation.NavBackStackEntry>(relaxed = true)
        val active = CompanionDisplay(false, { true }, mode = com.dayforge.data.companion.CompanionMode.FULL)
        val selected = mutableListOf<CompanionVisit?>()
        compose.setContent {
            CompositionLocalProvider(LocalCompanionEntry provides incoming, LocalQuietCompanion provides active,
                LocalCompanionPresentation provides visit) {
                for (owner in listOf(outgoing, incoming)) {
                    CompositionLocalProvider(androidx.lifecycle.compose.LocalLifecycleOwner provides owner) {
                        val candidate = currentCompanionVisit()
                        androidx.compose.runtime.SideEffect { selected.add(candidate) }
                        QuietCompanion()
                    }
                }
            }
        }
        compose.onAllNodesWithTag("companion-quiet", useUnmergedTree = true).assertCountEquals(1)
        compose.runOnIdle {
            assertTrue(selected.isNotEmpty())
            assertEquals(listOf(null, visit), selected.takeLast(2))
        }
    }

    @Test fun onlyTheSavedSourcesMatchingRoundAndGoalCanShowRemainingDaysOnItsCard() {
        val round = com.dayforge.domain.model.initialChallengeRoundUuid(first.uuid)
        val head = com.dayforge.domain.model.ChallengeRoundHead(first.uuid, round, 0)
        val action = count(round = round)
        val snapshot = mockk<WidgetFactSnapshot> {
            every { habit.id } returns first.id
            every { habit.uuid } returns first.uuid
            every { habit.targetCycles } returns 7
            every { claim.habitUuid } returns first.uuid
            every { claim.roundHead } returns head
            every { targetProgress } returns 3
        }
        compose.setContent {
            CompositionLocalProvider(LocalCompanionPresentation provides visit) {
                MaterialTheme { CompanionCardStatus(first.uuid) }
            }
        }
        val line = InstrumentationRegistry.getInstrumentation().targetContext.resources.getQuantityString(
            R.plurals.companion_remaining_days, 4, 4)
        compose.runOnIdle { action.progress(snapshot) }
        compose.onNodeWithText(line).assertDoesNotExist()
        compose.runOnIdle {
            action.count(receipt("saved"))
            every { snapshot.claim.roundHead } returns com.dayforge.domain.model.ChallengeRoundHead(first.uuid, UUID.randomUUID().toString(), 1)
            action.progress(snapshot)
        }
        compose.onNodeWithText(line).assertDoesNotExist()
        compose.runOnIdle {
            every { snapshot.claim.roundHead } returns head
            action.progress(snapshot)
            action.finish()
        }
        compose.onNodeWithText(line).assertIsDisplayed()
        compose.runOnIdle { visit.leave() }
        compose.onNodeWithText(line).assertDoesNotExist()
    }
}
