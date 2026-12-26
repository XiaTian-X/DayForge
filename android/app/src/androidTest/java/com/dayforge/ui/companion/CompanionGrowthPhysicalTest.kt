package com.dayforge.ui.companion

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.dayforge.R
import com.dayforge.data.companion.*
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import com.dayforge.data.local.DatabaseEpochPublication
import com.dayforge.data.local.DatabaseObjectSelection
import com.dayforge.data.repository.TimerTerminalFeedback
import com.dayforge.data.local.entity.HabitEntity
import com.dayforge.data.model.HabitSchedule
import com.dayforge.data.model.HabitType
import com.dayforge.domain.model.*
import com.dayforge.ui.components.ChildHabitRow
import com.dayforge.ui.components.HabitCard
import com.dayforge.ui.components.ParentHabitCard
import com.dayforge.ui.screens.nested.ChildHabitWithStats
import java.time.LocalDate
import java.util.UUID
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CompanionGrowthPhysicalTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val live = mutableStateOf(true)
    private val source = DatabaseEpochPublication(Any(), { live.value },
        { if (live.value) { it(); true } else false }, { live.value && it() })
    private val visit = CompanionVisit { live.value }
    private val mode = mutableStateOf(CompanionMode.FULL)
    private val habit = HabitEntity(id = 17, name = "Reading", habitType = HabitType.CHECK_IN,
        iconResId = 1, colorHex = "#123456", schedule = HabitSchedule.Daily, targetCycles = 4,
        completionPolicy = "recurring", appearance = ObjectAppearance(IconReference.Role("habit.custom"), "#123456", "theme"))
    private val parent = habit.copy(id = 18, name = "Plan", uuid = UUID.randomUUID().toString(),
        habitType = HabitType.GOAL, targetCycles = 7,
        appearance = ObjectAppearance(IconReference.Role("goal.custom"), "#123456", "theme"))
    private fun proof(days: Int, row: HabitEntity = habit) =
        ChallengeGrowth(row, initialChallengeRoundHead(row.uuid), days, false)

    private fun tag(value: String) = compose.onNodeWithTag(value, useUnmergedTree = true)
    private fun row(item: HabitEntity = habit) = tag("growth-${item.uuid}")
    private fun answer(item: HabitEntity = habit) = tag("growth-answer-${item.uuid}")
    private fun text(resource: Int, vararg args: Any) =
        compose.onNodeWithText(compose.activity.getString(resource, *args), useUnmergedTree = true)
    private fun show(content: @Composable () -> Unit) {
        compose.setContent {
            val display = CompanionDisplay(false, { live.value }, mode = mode.value)
            val enabled = mode.value != CompanionMode.OFF && live.value
            CompositionLocalProvider(
                LocalCompanionPresentation provides visit.takeIf { enabled },
                LocalGrowthDisplay provides display.takeIf { enabled },
                LocalCompanionInquiry provides visit.takeIf { enabled && mode.value == CompanionMode.FULL }
            ) {
                MaterialTheme { Column(Modifier.verticalScroll(rememberScrollState())) { content() } }
            }
        }
    }

    @Test fun stagePriorityUsesOnlyPublishedDaysEvenAtIntegerLimits() {
        assertEquals(GrowthStage.REACHED, challengeStage(1, 1))
        assertEquals(GrowthStage.HALF, challengeStage(1, 2))
        assertEquals(listOf(GrowthStage.OPEN, GrowthStage.FIRST, GrowthStage.HALF, GrowthStage.REACHED),
            (0..3).map { challengeStage(it, 3) })
        assertEquals(GrowthStage.FIRST, challengeStage(Int.MAX_VALUE / 2, Int.MAX_VALUE))
        assertEquals(GrowthStage.HALF, challengeStage(Int.MAX_VALUE / 2 + 1, Int.MAX_VALUE))
        assertEquals(GrowthStage.CORRECTED, challengeStage(5, 4, true))
    }

    @Test fun cardUsesOneFactAndNeverAddsInputOnQueryUndoRecrossOrNewHead() {
        val current = mutableStateOf(proof(1))
        var inputs = 0
        show {
            val value = current.value
            HabitCard(habit, { fail("Query opened details") }, {}, {}, targetProgress = value.days,
                onCheckIn = { inputs++ }, sourceEpoch = source, challengeGrowth = value)
        }
        text(R.string.growth_days, 1, 4).assertIsDisplayed()
        text(R.string.habit_target_progress_format, 1, 4).assertDoesNotExist()
        for (count in listOf(2, 1, 2, 5)) {
            compose.runOnIdle { current.value = proof(count) }
            row().assert(SemanticsMatcher.expectValue(SemanticsProperties.ProgressBarRangeInfo,
                ProgressBarRangeInfo((count / 4f).coerceAtMost(1f), 0f..1f)))
            answer().assertDoesNotExist()
            compose.runOnIdle { assertNull(visit.growth); assertNull(visit.current) }
            row().performClick()
            answer().assertIsDisplayed()
            compose.runOnIdle {
                assertTrue(visit.inProgress().isEmpty())
                assertNull(visit.activeAnswer())
                assertEquals(challengeStage(count, 4), visit.growth?.stage)
            }
        }
        text(R.string.growth_target_reached, 5, 4).assertIsDisplayed()
        val next = ChallengeRoundHead(habit.uuid, UUID.randomUUID().toString(), 1)
        compose.runOnIdle { current.value = ChallengeGrowth(habit, next, 5, false) }
        answer().assertDoesNotExist()
        compose.runOnIdle { current.value = ChallengeGrowth(habit, next, 0, false) }
        text(R.string.growth_days, 0, 4).assertIsDisplayed()
        compose.runOnIdle { assertEquals(0, inputs) }
        text(R.string.action_check_in).performClick()
        compose.runOnIdle { assertEquals(1, inputs) }
    }

    @Test fun parentShowsCalendarAndTodaySeparatelyAndNeverConcludesTheGoal() {
        val value = mutableStateOf<TodayGrowth?>(TodayGrowth(parent, 0, 2))
        show {
            val p = value.value
            ParentHabitCard(parent, emptyList(), p?.done ?: 1, p?.total ?: 1,
                dayProgress = 7, isExpanded = false, onExpandToggle = { fail("Expanded") },
                onChildCheckIn = { _, _ -> }, onChildUndo = {}, onChildIncrement = {}, onChildDecrement = {},
                onChildTimerStart = { _, _ -> }, onChildTimerPause = {}, onChildTimerResume = {},
                onChildTimerStop = {}, activeTimer = null, sourceEpoch = source, todayGrowth = p)
        }
        for (done in listOf(0, 1, 2, 1)) {
            compose.runOnIdle { value.value = TodayGrowth(parent, done, 2) }
            text(R.string.component_goal_day_progress, 7, 7).assertIsDisplayed()
            text(R.string.growth_children, done, 2).assertIsDisplayed()
            tag("goal-result-status").assertDoesNotExist()
            row(parent).performClick()
            answer(parent).assertIsDisplayed()
        }
        compose.runOnIdle { value.value = null }
        row(parent).assertDoesNotExist()
        answer(parent).assertDoesNotExist()
        text(R.string.growth_no_children).assertDoesNotExist()
        compose.runOnIdle { value.value = TodayGrowth(parent, 0, 0) }
        text(R.string.growth_no_children).assertIsDisplayed()
        text(R.string.growth_children, 0, 0).assertDoesNotExist()
    }

    @Test fun childWhileFocusingOrPausedOnlyReadsAndNeverReplacesTimerOrStealsReply() {
        val timer = CompanionTimer(UUID.randomUUID().toString(), "session", "Focus", false, source)
        val child = habit.copy(parentHabitId = parent.uuid)
        val stats = ChildHabitWithStats(child, false, 0, null, 0, 0, targetProgress = 2,
            sourceEpoch = source, challengeGrowth = proof(2, child))
        show {
            ChildHabitRow(stats, onCheckIn = { fail("Added") }, onUndo = {}, onIncrement = {},
                onDecrement = {}, onTimerStart = {}, onTimerPause = {}, onTimerResume = {},
                onTimerStop = {}, activeTimer = null)
        }
        for (paused in listOf(false, true)) {
            compose.runOnIdle { visit.updateTimer(timer.copy(paused = paused)) }
            row().performClick()
            answer().assertIsDisplayed()
            compose.runOnIdle {
                assertEquals(false, visit.growth?.perform)
                assertEquals(paused, visit.inProgress().single().paused)
                visit.ask(visit.inProgress().single(), this)
                assertEquals(paused, visit.activeAnswer()?.paused)
            }
            answer().assertDoesNotExist()
        }
        compose.runOnIdle { visit.updateTimer(null) }
        row().performClick()
        compose.runOnIdle { live.value = false }
        row().assertDoesNotExist()
        answer().assertDoesNotExist()
        compose.runOnIdle { assertNull(visit.growth) }
    }

    @Test fun pauseTerminalAndFreshPublicationDoNotDismissAnotherCardsReading() {
        fun uuid() = UUID.randomUUID().toString()
        val timer = CompanionTimer(uuid(), uuid(), "Focus", false, source)
        val epoch = mutableStateOf(source)
        show {
            HabitCard(habit, {}, {}, {}, targetProgress = 2, challengeGrowth = proof(2), sourceEpoch = epoch.value)
        }
        compose.runOnIdle { visit.updateTimer(timer) }
        row().performClick()
        compose.runOnIdle {
            visit.updateTimer(timer.copy(paused = true))
            epoch.value = DatabaseEpochPublication(Any(), { live.value },
                { if (live.value) { it(); true } else false }, { live.value && it() })
        }
        answer().assertIsDisplayed()
        compose.runOnIdle {
            val ticket = TimerActionAuthority(uuid(), uuid(), null, null, null, timer.uuid, timer.session, 2, null)
            val selection = DatabaseObjectSelection.habit(3, timer.uuid, source)
            val attempt = requireNotNull(visit.request(selection, "Focus", CompanionActivity.TIMER) {})
            attempt.terminal(TimerTerminalFeedback(ticket, null, timer.session, 2, TimerTerminalFeedback.Saved(60)))
            assertEquals(CompanionPhase.SAVED, attempt.phase)
            assertEquals(false, visit.growth?.perform)
            assertNull(visit.timerPose)
        }
        answer().assertIsDisplayed()
    }

    @Test fun failedStrictRoundCanHaveMoreDaysThanTheThreshold() {
        val value = ChallengeGrowth(habit, initialChallengeRoundHead(habit.uuid), 5, true)
        show {
            HabitCard(habit, {}, {}, {}, targetProgress = 5, hasFailed = true,
                challengeGrowth = value, sourceEpoch = source)
        }
        row().performClick()
        text(R.string.growth_target_reached, 5, 4).assertIsDisplayed()
        text(R.string.growth_stopped).assertIsDisplayed()
        text(R.string.growth_over).assertDoesNotExist()
        compose.runOnIdle { assertEquals(GrowthStage.CORRECTED, visit.growth?.stage) }
    }

    @Test fun delayedAdmissionOnlyStopsTheGestureWhileANewerInputReplacesTheReading() {
        val selection = DatabaseObjectSelection.habit(42, UUID.randomUUID().toString(), source)
        val older = requireNotNull(visit.request(selection, "Other", CompanionActivity.CHECK) {})
        show { HabitCard(habit, {}, {}, {}, targetProgress = 2, challengeGrowth = proof(2), sourceEpoch = source) }
        row().performClick()
        compose.runOnIdle {
            assertEquals(true, visit.growth?.perform)
            older.admitted()
            assertEquals(false, visit.growth?.perform)
        }
        answer().assertIsDisplayed()
        compose.runOnIdle {
            val newer = DatabaseObjectSelection.habit(43, UUID.randomUUID().toString(), source)
            requireNotNull(visit.request(newer, "New", CompanionActivity.COUNT) {}).admitted()
        }
        answer().assertDoesNotExist()
    }

    @Test fun actualHostPresentsOnlyTheChosenActorsLineAndNeverStartsAnOperation() {
        val access = mockk<CompanionLibraryAccess> { every { isLive() } returns true }
        val files = mockk<CompanionLibrary>()
        coEvery { files.position(access, "habits") } returns null
        val choice = CompanionCast().withActor(CompanionActor.CAT).withTemperament(CompanionTemperament.GENTLE)
        val full = CompanionDisplay(false, { live.value }, access = access, mode = CompanionMode.FULL, cast = choice)
        val state = MutableStateFlow<CompanionDisplay?>(full)
        val model = mockk<CompanionDisplayModel> {
            every { library } returns files
            every { display } returns state
        }
        var active: CompanionVisit? = null
        compose.setContent {
            MaterialTheme {
                CompanionHost(model, "habits", Unit, { true }, Modifier.fillMaxSize()) {
                    val current = currentInquiryVisit()
                    SideEffect { active = current }
                    HabitCard(habit, {}, {}, {}, targetProgress = 2, challengeGrowth = proof(2), sourceEpoch = source)
                }
            }
        }
        compose.waitUntil(5_000) { active != null &&
            compose.onAllNodesWithTag("companion-character", true).fetchSemanticsNodes().size == 1 }
        val line = requireNotNull(growthLine(CompanionActor.CAT, CompanionTemperament.GENTLE, GrowthStage.HALF))
        row().performClick()
        answer().assertIsDisplayed()
        text(line).assertIsDisplayed()
        compose.runOnIdle {
            val host = requireNotNull(active)
            assertEquals(true, host.growth?.onStage)
            assertNull(host.current)
            assertTrue(host.inProgress().isEmpty())
            state.value = full.copy(cast = choice.withTemperament(CompanionTemperament.TACITURN))
        }
        answer().assertDoesNotExist()
        row().performClick()
        answer().assertIsDisplayed()
        text(line).assertDoesNotExist()
        compose.runOnIdle { live.value = false }
        answer().assertDoesNotExist()
    }

    @Test fun compactOffMissingPublicationAndStaleRowsDoNotCreateAnAnswer() {
        val reading = mutableStateOf(proof(2))
        val epoch = mutableStateOf<DatabaseEpochPublication?>(source)
        show {
            HabitCard(habit, {}, {}, {}, targetProgress = 2,
                challengeGrowth = reading.value, sourceEpoch = epoch.value)
        }
        row().performClick()
        compose.runOnIdle { mode.value = CompanionMode.COMPACT }
        row().assertHasNoClickAction()
        answer().assertDoesNotExist()
        compose.runOnIdle { mode.value = CompanionMode.OFF }
        row().assertDoesNotExist()
        text(R.string.habit_target_progress_format, 2, 4).assertIsDisplayed()
        compose.runOnIdle { mode.value = CompanionMode.FULL; epoch.value = null }
        row().assertDoesNotExist()
        val next = habit.copy(uuid = UUID.randomUUID().toString())
        for (stale in listOf(proof(2, next), proof(2, habit.copy(targetCycles = 3)), proof(3),
            ChallengeGrowth(habit, initialChallengeRoundHead(habit.uuid), 2, false, LocalDate.now().minusDays(1)))) {
            compose.runOnIdle { epoch.value = source; reading.value = stale }
            row().assertDoesNotExist()
            text(R.string.habit_target_progress_format, 2, 4).assertIsDisplayed()
        }
    }
}
