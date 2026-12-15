package com.dayforge.ui.companion

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.dayforge.R
import com.dayforge.data.local.DatabaseEpochPublication
import com.dayforge.data.local.DatabaseObjectSelection
import com.dayforge.data.model.CheckFactChange
import com.dayforge.domain.service.HabitCompletionOutcome
import com.dayforge.ui.components.CompletionButton
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CompanionCheckButtonTest {
    @get:Rule val compose = createComposeRule()
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val visit = CompanionVisit { true }
    private val publication = DatabaseEpochPublication(Any(), { true }, { it(); true }, { it() })
    private val selection = DatabaseObjectSelection.habit(1, "original", publication)
    private val completed = mutableStateOf(false)
    private var adds = 0
    private var undos = 0
    private var opens = 0
    private val add get() = compose.onNodeWithText(context.getString(R.string.action_check_in))
    private val undo get() = compose.onNodeWithText(context.getString(R.string.habit_card_status_completed))

    private fun show(companion: Boolean) {
        compose.setContent {
            MaterialTheme {
                CompositionLocalProvider(LocalCompanionPresentation provides if (companion) visit else null) {
                    Column(Modifier.width(240.dp).testTag("card").clickable { opens++ }) {
                        CompletionButton(completed.value, completed.value, countHabitUuid = selection.uuid,
                            onCheckIn = { adds++ }, onUndo = { undos++ })
                        CompanionCardStatus(selection.uuid)
                    }
                }
            }
        }
    }

    @Test fun confirmedAdditionReplacesTheOldButtonUntilTheProjectionCanOfferExactUndo() {
        show(true)
        val original = add.assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        add.performTouchInput { click(center) }
        val change = CheckFactChange(CheckFactChange.Kind.ADDED, 17)
        val action = compose.runOnIdle {
            requireNotNull(visit.request(selection, "Reading", CompanionActivity.CHECK) {}).also {
                it.admitted()
                it.localCheck(change)
            }
        }
        val waiting = compose.onNodeWithContentDescription(context.getString(R.string.companion_check_waiting_for_card),
            useUnmergedTree = true)
        waiting.assertIsDisplayed().assertIsNotEnabled()
        val bounds = waiting.fetchSemanticsNode().boundsInRoot
        assertTrue(bounds.contains(original.center))
        add.assertDoesNotExist()
        undo.assertDoesNotExist()
        waiting.performTouchInput { click(center) }
        compose.runOnIdle {
            action.check(HabitCompletionOutcome(checkChange = change))
            action.finish()
        }
        waiting.assertIsDisplayed().performTouchInput { click(center) }
        compose.runOnIdle {
            assertEquals(1, adds)
            assertEquals(0, undos)
            assertEquals(0, opens)
            completed.value = true
        }
        waiting.assertDoesNotExist()
        add.assertDoesNotExist()
        undo.assertIsDisplayed().assertIsEnabled().performTouchInput { click(center) }
        compose.runOnIdle {
            assertEquals(1, undos)
            assertEquals(0, opens)
        }
    }

    @Test fun anOngoingFingerCannotSwitchFromAddToUndoWhenTheListChangesWithCompanionOff() {
        show(false)
        val card = compose.onNodeWithTag("card")
        val at = add.fetchSemanticsNode().boundsInRoot.center - card.fetchSemanticsNode().boundsInRoot.topLeft
        card.performTouchInput { down(at) }
        compose.runOnIdle { completed.value = true }
        add.assertDoesNotExist()
        undo.assertIsDisplayed().assertIsEnabled()
        card.performTouchInput { up() }
        compose.runOnIdle {
            assertEquals(0, adds)
            assertEquals(0, undos)
            assertEquals(0, opens)
        }
        undo.performTouchInput { click(center) }
        compose.runOnIdle { assertEquals(1, undos) }
    }
}
