package com.dayforge.ui.companion

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.dayforge.R
import com.dayforge.data.companion.CompanionCandidate
import com.dayforge.data.companion.CompanionLibrary
import com.dayforge.data.companion.CompanionLibraryAccess
import com.dayforge.data.companion.CompanionMode
import com.dayforge.data.local.DatabaseEpochPublication
import com.dayforge.data.local.DatabaseObjectSelection
import com.dayforge.data.model.CheckFactChange
import com.dayforge.domain.service.HabitCompletionOutcome
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CompanionBubbleGestureTest {
    @get:Rule val compose = createComposeRule()
    private val source = DatabaseObjectSelection.habit(4, "reading",
        DatabaseEpochPublication(Any(), { true }, { it(); true }, { it() }))
    private val display = MutableStateFlow<CompanionDisplay?>(null)
    private var width by mutableIntStateOf(320)
    private var occluded by mutableStateOf(false)
    private var actions = 0
    private var drops = 0
    private lateinit var visit: CompanionVisit
    private val draws = mutableListOf<String>()
    private val root get() = compose.onNodeWithTag("gesture-page", useUnmergedTree = true)
    private val actor get() = compose.onNodeWithTag("companion-character", useUnmergedTree = true)
    private val bubble get() = compose.onNodeWithTag("companion-bubble", useUnmergedTree = true)
    private val button get() = compose.onNodeWithTag("business-action", useUnmergedTree = true)

    // Every call returns a different line, so a duplicate selection cannot pass by chance.
    private fun pack(name: String) = mockk<CompanionCandidate> {
        every { line("check_saved", any(), any()) } answers {
            val line = "$name-${if (thirdArg<Boolean>()) "goal" else "save"}-${draws.size + 1}"
            draws.add(line)
            line
        }
        every { voice(any()) } returns null
    }

    private fun open() {
        val access = mockk<CompanionLibraryAccess> { every { isLive() } returns true }
        val library = mockk<CompanionLibrary>()
        coEvery { library.position(access, "habits") } returns null
        coEvery { library.savePosition(access, "habits", any()) } answers { drops++; Unit }
        val model = mockk<CompanionDisplayModel>()
        every { model.library } returns library
        every { model.display } returns display
        display.value = CompanionDisplay(false, { true }, access, CompanionMode.FULL, personality = pack("A"))
        compose.setContent {
            MaterialTheme {
                CompanionHost(model, "habits", Unit, { true }, Modifier.size(width.dp, 320.dp).testTag("gesture-page")) {
                    val current = currentCompanionVisit()
                    SideEffect { if (current != null) visit = current }
                    if (occluded) Box(Modifier.fillMaxSize().companionReceiptCover())
                    Box(Modifier.fillMaxSize().companionBounds(cardUuid = source.uuid)) {
                        Box(Modifier.align(Alignment.CenterStart)) { CompanionCardStatus(source.uuid) }
                        Button(onClick = { actions++ }, modifier = Modifier.align(Alignment.BottomEnd).padding(8.dp)
                            .companionBounds().testTag("business-action")) { Text("Next") }
                    }
                }
            }
        }
        compose.waitUntil(5_000) { compose.onAllNodesWithTag("companion-character", useUnmergedTree = true).fetchSemanticsNodes().size == 1 }
        compose.mainClock.autoAdvance = false
    }

    private fun frame() {
        compose.mainClock.advanceTimeByFrame()
        compose.mainClock.advanceTimeByFrame()
        compose.waitForIdle()
    }

    private fun save(id: Long, finish: Boolean = true): CompanionAttempt {
        val attempt = compose.runOnIdle {
            requireNotNull(visit.request(source, "Read", CompanionActivity.CHECK) {}).also {
                it.admitted()
                it.check(HabitCompletionOutcome(checkChange = CheckFactChange(CheckFactChange.Kind.ADDED, id)))
                if (finish) it.finish()
            }
        }
        frame()
        return attempt
    }

    private fun assertLine(line: String) {
        bubble.assertIsDisplayed()
        compose.onNodeWithText(line, useUnmergedTree = true).assertIsDisplayed()
        compose.runOnIdle { assertEquals(line, draws.last()) }
    }

    private fun holdOverButton() {
        val page = root.fetchSemanticsNode().boundsInRoot
        val start = actor.fetchSemanticsNode().boundsInRoot.center - page.topLeft
        val end = button.fetchSemanticsNode().boundsInRoot.center - page.topLeft
        root.performTouchInput { down(start); moveTo(end, delayMillis = 32L) }
        frame()
        bubble.assertDoesNotExist()
        button.assertIsDisplayed().assertIsEnabled()
    }

    @Test fun fingerDragHidesOnlyTheBubbleAndReleaseNeverClicksTheCoveredControl() {
        open()
        save(1)
        assertLine("A-save-1")
        holdOverButton()
        val saved = InstrumentationRegistry.getInstrumentation().targetContext.getString(R.string.companion_confirmed)
        compose.onNodeWithContentDescription("Read · $saved", useUnmergedTree = true).assertIsDisplayed()
        root.performTouchInput { cancel() }
        frame()
        assertLine("A-save-1")
        compose.runOnIdle { assertEquals(0, drops); assertEquals(0, actions); assertEquals(1, draws.size) }

        holdOverButton()
        save(2)
        bubble.assertDoesNotExist()
        compose.runOnIdle { assertEquals(1, draws.size) }
        root.performTouchInput { up() }
        frame()
        assertLine("A-save-2")
        compose.runOnIdle { assertEquals(1, drops); assertEquals(0, actions); assertEquals(2, draws.size) }
        button.performTouchInput { click(center) }
        compose.runOnIdle { assertEquals(1, actions) }
    }

    @Test fun menuAndNarrowWindowReuseTheChosenLineAndRetiredEventsDoNotReplayForAnotherPack() {
        open()
        // Keep this same input open until its progress has been presented.
        val original = save(1, finish = false)
        assertLine("A-save-1")
        actor.performClick()
        frame()
        bubble.assertDoesNotExist()
        val cancel = InstrumentationRegistry.getInstrumentation().targetContext.getString(R.string.action_cancel)
        compose.onNodeWithText(cancel).performClick()
        frame()
        assertLine("A-save-1")
        // Width alone no longer forbids a short complete line. An actual foreground
        // cover must still retire the bubble without consuming another author line.
        compose.runOnIdle { width = 120; occluded = true }
        frame()
        bubble.assertDoesNotExist()
        compose.runOnIdle { width = 320; occluded = false }
        frame()
        assertLine("A-save-1")
        compose.runOnIdle { original.result(CompanionPhase.SAVED, progress = 3) }
        frame()
        assertLine("A-goal-2")
        compose.runOnIdle {
            original.finish()
            // An obsolete callback cannot turn the committed milestone back
            // into an ordinary save or draw another line after the input closes.
            original.result(CompanionPhase.SAVED)
            assertEquals(3, original.targetProgress)
        }
        frame()
        assertLine("A-goal-2")
        compose.runOnIdle { assertEquals(listOf("A-save-1", "A-goal-2"), draws) }

        compose.runOnIdle { display.value = requireNotNull(display.value).copy(personality = pack("B")) }
        frame()
        bubble.assertDoesNotExist()
        compose.runOnIdle { assertEquals(listOf("A-save-1", "A-goal-2"), draws) }
        save(2)
        assertLine("B-save-3")
        compose.runOnIdle { assertEquals(listOf("A-save-1", "A-goal-2", "B-save-3"), draws) }
    }
}
