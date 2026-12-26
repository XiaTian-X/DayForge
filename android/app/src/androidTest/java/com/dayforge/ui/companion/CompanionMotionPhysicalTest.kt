package com.dayforge.ui.companion

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.dayforge.R
import com.dayforge.data.companion.CompanionLibrary
import com.dayforge.data.companion.CompanionLibraryAccess
import com.dayforge.data.companion.CompanionMode
import com.dayforge.data.local.DatabaseEpochPublication
import com.dayforge.data.local.DatabaseObjectSelection
import com.dayforge.data.model.CheckFactChange
import com.dayforge.data.model.HabitType
import com.dayforge.ui.components.CompletionButton
import com.dayforge.ui.components.TimerState
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import java.util.UUID
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CompanionMotionPhysicalTest {
    @get:Rule val compose = createComposeRule()
    private val live = mutableStateOf(true)
    private val visit = CompanionVisit { live.value }
    private val publication = DatabaseEpochPublication(Any(), { live.value },
        { if (live.value) { it(); true } else false }, { live.value && it() })
    private val book = UUID.randomUUID().toString()
    private val row = DatabaseObjectSelection.habit(1, UUID.randomUUID().toString(), publication)
    private val original = CompanionTimer(book, UUID.randomUUID().toString(), "Read", false, publication)
    private val full = CompanionDisplay(false, { live.value }, mode = CompanionMode.FULL, autonomousMotion = true)
    private val display = mutableStateOf(full)
    private val blocked = mutableStateOf(false)
    private val scale = mutableStateOf(1f)
    private var motion = 0f

    private fun start() {
        compose.mainClock.autoAdvance = false
        compose.setContent {
            val waiting = visit.waitingAttempt()
            val pose = when {
                waiting == null -> visit.timerPose ?: "idle"
                waiting.phase != CompanionPhase.WRITING -> "waiting"
                waiting.activity == CompanionActivity.COUNT -> "counting"
                else -> "writing"
            }
            val amount = quietMotion(visit, display.value, pose, blocked.value, scale.value)
            SideEffect { motion = amount }
            MaterialTheme {
                CompositionLocalProvider(LocalCompanionInquiry provides visit) {
                    Column(Modifier.watchCompanionTouches(visit)) {
                        CompanionArt(pose, null, 64.dp, Modifier.testTag("panda"), motion = amount)
                        CompanionCardInquiry(book)
                        CompanionCardInquiry(row.uuid)
                    }
                }
            }
        }
        advance(48)
    }

    private fun advance(ms: Long) {
        compose.mainClock.advanceTimeBy(ms)
        compose.waitForIdle()
    }
    private fun change(action: () -> Unit) {
        compose.runOnUiThread(action)
        advance(48)
    }
    private fun still() = compose.runOnIdle { assertEquals(0f, motion, 0f) }
    private fun moving() = compose.runOnIdle { assertTrue("Expected an active motion, got $motion", motion > 0f) }
    private fun waitForInput(kind: CompanionActivity): CompanionAttempt =
        requireNotNull(visit.request(row, "Walk", kind) { fail("Motion cannot navigate") }).also { it.admitted() }

    @Test fun samePoseNewSessionStartsFreshButANameUpdateDoesNotRestartTheInterval() {
        visit.updateTimer(original)
        start()
        advance(74_000)
        still()
        val next = original.copy(session = UUID.randomUUID().toString())
        change { visit.updateTimer(next) }
        advance(1_300)
        still()
        advance(72_700)
        change { visit.updateTimer(next.copy(name = "Study")) }
        advance(1_300)
        moving()
        change { visit.updateTimer(next.copy(paused = true)) }
        still()
        assertEquals("timer_pause", visit.timerPose)
        advance(75_300)
        moving()
        advance(1_200)
        still()
        change { visit.updateTimer(null) }
        advance(76_000)
        still()
        assertTrue(visit.inProgress().isEmpty())
    }

    @Test fun touchQuestionAndReceiptPreemptMotionAndNeverPublishAnotherFact() {
        val check = waitForInput(CompanionActivity.CHECK)
        start()
        advance(12_300)
        moving()
        compose.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.LiveRegion), true).assertCountEquals(0)
        compose.onNodeWithTag("companion-ask-${row.uuid}").performTouchInput { click(center) }
        advance(64)
        still()
        assertSame(check, visit.activeAnswer()?.attempt)
        assertEquals(CompanionPhase.WRITING, check.phase)
        advance(13_000)
        still()
        compose.onNodeWithTag("companion-close-${row.uuid}").performClick()
        advance(12_320)
        moving()
        change { check.localCheck(CheckFactChange(CheckFactChange.Kind.ADDED, 7)) }
        still()
        assertEquals(CompanionPhase.CHECK_ADD_READING, check.phase)
        assertFalse(check.hasSavedReceipt)
        advance(12_320)
        still()
        assertSame(check, visit.waitingAttempt())
    }

    @Test fun sameFrameTouchAndEveryLossOfEligibilityCancelAndRequireAnotherFullWait() {
        val count = waitForInput(CompanionActivity.COUNT)
        start()
        advance(11_500)
        change { visit.touch(true); visit.touch(false) }
        advance(900)
        still()
        advance(11_400)
        moving()
        fun interrupt(stop: () -> Unit, resume: () -> Unit) {
            change(stop)
            still()
            advance(12_320)
            still()
            change(resume)
            advance(11_200)
            still()
            advance(1_100)
            moving()
        }
        interrupt({ scale.value = 0f }, { scale.value = 1f })
        interrupt({ blocked.value = true }, { blocked.value = false })
        interrupt({ visit.inquiryPanel.expanded = true }, { visit.inquiryPanel.expanded = false })
        interrupt({ display.value = full.copy(autonomousMotion = false) }, { display.value = full })
        interrupt({ display.value = full.copy(mode = CompanionMode.COMPACT) }, { display.value = full })
        interrupt({ display.value = full.copy(mode = CompanionMode.OFF) }, { display.value = full })
        interrupt({ display.value = full.copy(loadingAppearance = true) }, { display.value = full })
        interrupt({ display.value = full.copy(builtinAppearance = false) }, { display.value = full })
        change { visit.obscure() }
        still()
        assertNull(visit.waitingAttempt())
        assertFalse(count.hasSavedReceipt)
        advance(12_300)
        still()
    }

    @Test fun realHostCancelsOnAccessibleTimerAndPlacementActionsEvenWithoutTouchOrAReceipt() {
        val access = mockk<CompanionLibraryAccess> { every { isLive() } returns true }
        val files = mockk<CompanionLibrary>()
        coEvery { files.position(access, "habits") } returns null
        coEvery { files.savePosition(access, "habits", any()) } returns Unit
        val model = mockk<CompanionDisplayModel> {
            every { library } returns files
            every { display } returns MutableStateFlow(full.copy(access = access))
        }
        var host: CompanionVisit? = null
        var pauses = 0
        compose.setContent {
            MaterialTheme {
                CompanionHost(model, "habits", Unit, { true }, Modifier.fillMaxSize()) {
                    val current = currentInquiryVisit()
                    SideEffect { host = current }
                    Box(Modifier.fillMaxSize()) {
                        CompletionButton(false, false, Modifier.align(Alignment.BottomCenter).companionBounds(),
                            habitType = HabitType.TIMER, timerState = TimerState.RUNNING,
                            onCheckIn = { fail() }, onUndo = { fail() }, onTimerPause = { pauses++ })
                    }
                }
            }
        }
        val avatar = compose.onNodeWithTag("companion-character", useUnmergedTree = true)
        compose.waitUntil(5_000) { host != null && compose.onAllNodesWithTag("companion-character", true)
            .fetchSemanticsNodes().size == 1 }
        val page = requireNotNull(host)
        fun snapshot(): IntArray {
            val pixels = avatar.captureToImage().toPixelMap()
            return IntArray(pixels.width * pixels.height) { pixels[it % pixels.width, it / pixels.width].toArgb() }
        }
        compose.mainClock.autoAdvance = false
        change { page.updateTimer(original) }
        val idle = snapshot()
        advance(75_300)
        assertFalse(idle.contentEquals(snapshot()))
        val pause = InstrumentationRegistry.getInstrumentation().targetContext.getString(R.string.action_pause)
        compose.onNodeWithContentDescription(pause).performSemanticsAction(SemanticsActions.OnClick)
        advance(64)
        assertEquals(1, pauses)
        assertEquals("timer_focus", page.timerPose)
        assertArrayEquals(idle, snapshot())
        advance(75_300)
        assertFalse(idle.contentEquals(snapshot()))
        val move = avatar.fetchSemanticsNode().config[SemanticsActions.CustomActions].first()
        val previous = page.quietTarget("timer_focus")
        change { assertTrue(move.action()) }
        assertNotEquals(previous, page.quietTarget("timer_focus"))
        val moved = snapshot()
        advance(74_000)
        assertArrayEquals(moved, snapshot())
        advance(1_300)
        assertFalse(moved.contentEquals(snapshot()))
        assertEquals(1, pauses)
        assertEquals(original.session, page.inProgress().single().key)
    }

    @Test fun longReadingSurvivesRepeatedQuestionsAndAConcurrentCountWithoutReplayingOldMotion() {
        visit.updateTimer(original)
        start()
        val owner = Any()
        fun ask() {
            change { visit.ask(requireNotNull(visit.subject(book)), owner) }
            assertEquals(original.session, visit.answerFor(owner)?.key)
            still()
            change { visit.closeAnswer(owner) }
        }
        ask()
        advance(75_300)
        moving()
        lateinit var count: CompanionAttempt
        change { count = waitForInput(CompanionActivity.COUNT) }
        still()
        assertEquals(2, visit.inProgress().size)
        advance(12_300)
        moving()
        change { count.rejectBeforeWrite(); count.finish() }
        still()
        assertEquals(CompanionPhase.NOT_RECORDED, count.phase)
        assertEquals(original.session, visit.inProgress().single().key)
        advance(662_000)
        ask()
        change { live.value = false; visit.obscure() }
        advance(120_000)
        still()
        change { live.value = true; visit.updateTimer(original) }
        advance(74_500)
        still()
        advance(800)
        moving()
        advance(553_000)
        ask()
        assertEquals("timer_focus", visit.timerPose)
        assertEquals(listOf(count), visit.problems.toList())
    }
}
