package com.dayforge.ui.companion

import androidx.compose.material3.MaterialTheme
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

    @Test fun onlyTheSavedSourcesMatchingRoundAndGoalCanShowRemainingDaysOnItsCard() {
        val round = UUID.randomUUID().toString()
        val action = count(round = round)
        val snapshot = mockk<WidgetFactSnapshot> {
            every { habit.id } returns first.id
            every { habit.uuid } returns first.uuid
            every { habit.targetCycles } returns 7
            every { claim.habitUuid } returns first.uuid
            every { claim.roundHead?.roundUuid } returns round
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
            every { snapshot.claim.roundHead?.roundUuid } returns UUID.randomUUID().toString()
            action.progress(snapshot)
        }
        compose.onNodeWithText(line).assertDoesNotExist()
        compose.runOnIdle {
            every { snapshot.claim.roundHead?.roundUuid } returns round
            action.progress(snapshot)
            action.finish()
        }
        compose.onNodeWithText(line).assertIsDisplayed()
        compose.runOnIdle { visit.leave() }
        compose.onNodeWithText(line).assertDoesNotExist()
    }
}
