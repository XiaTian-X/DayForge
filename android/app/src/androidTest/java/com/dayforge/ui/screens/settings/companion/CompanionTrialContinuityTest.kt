package com.dayforge.ui.screens.settings.companion

import android.content.res.Configuration
import android.content.res.Resources
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.LocalAccessibilityManager
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.dayforge.R
import com.dayforge.data.companion.CompanionActor
import com.dayforge.data.companion.CompanionCast
import com.dayforge.data.companion.CompanionMode
import com.dayforge.data.companion.CompanionTemperament
import com.dayforge.ui.companion.CompanionActorArt
import com.dayforge.ui.companion.LocalCompanionStageClock
import com.dayforge.ui.companion.companionLine
import com.dayforge.ui.companion.saveCompanionFit
import java.util.Locale
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Drive the public sample controls. The comparison actor is the renderer used by
 * the live page, independently given the expected pose, tool and timer context. */
@OptIn(ExperimentalTestApi::class)
@RunWith(AndroidJUnit4::class)
class CompanionTrialContinuityTest {
    // A Compose effect context for this test window only. No device setting is changed.
    private val scale = object : MotionDurationScale {
        override var scaleFactor by mutableFloatStateOf(1f)
    }
    @get:Rule val compose = createComposeRule(effectContext = scale)
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private fun localized(locale: Locale): Resources = context.createConfigurationContext(
        Configuration(context.resources.configuration).apply { setLocale(locale) }).resources
    private val zh = localized(Locale.SIMPLIFIED_CHINESE)
    private val en = localized(Locale.ENGLISH)
    private var cast by mutableStateOf(CompanionCast())
    private var mode by mutableStateOf(CompanionMode.FULL)
    private var autonomous by mutableStateOf(false)
    private var personality by mutableStateOf<TrialMaterial>(TrialMaterial.Builtin)
    private data class Still(val pose: String, val operation: String?, val busy: Boolean, val timer: String)
    private var reference by mutableStateOf(Still("timer_focus", null, false, "timer_focus"))

    private fun node(tag: String) = compose.onNodeWithTag(tag, useUnmergedTree = true)
    private val line get() = node("companion-trial-line")
    private val facts get() = node("companion-trial-fact")

    private fun tick(ms: Long = 48L) {
        compose.mainClock.advanceTimeBy(ms)
        compose.waitForIdle()
    }

    private fun activate(tag: String, advance: Long = 48L) {
        node(tag).assertIsEnabled().performSemanticsAction(SemanticsActions.OnClick)
        tick(advance)
    }

    private fun deliver(task: TrialTask, result: TrialResult) {
        activate("trial-result-${task.name}", 304)
        activate("trial-deliver-${result.name}", 256)
    }

    private fun mount(actor: CompanionActor, style: CompanionTemperament) {
        cast = CompanionCast().withActor(actor).withTemperament(style)
        compose.mainClock.autoAdvance = false
        compose.setContent {
            MaterialTheme {
                // Deterministic sample language, font size and reading deadline.
                // Device settings and the application's locale are left alone.
                CompositionLocalProvider(LocalConfiguration provides zh.configuration,
                    LocalDensity provides Density(LocalDensity.current.density, 1f),
                    LocalCompanionStageClock provides { compose.mainClock.currentTime },
                    LocalAccessibilityManager provides null) {
                    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
                        CompanionActorArt(actor, requireNotNull(cast.temperament), reference.pose, 64.dp,
                            Modifier.testTag("live-still"), busy = reference.busy,
                            timerPose = reference.timer, operationPose = reference.operation)
                        CompanionTrial(TrialMaterial.Builtin, personality, cast, mode, autonomous)
                    }
                }
            }
        }
        tick()
        activate("trial-scene-TOGETHER")
    }

    // Compare the full silhouette and internal tool outlines, ignoring the
    // two surfaces' different backgrounds and antialiased boundary colors.
    private fun outline(tag: String): BooleanArray {
        val image = node(tag).assertIsDisplayed().assertWidthIsEqualTo(64.dp).assertHeightIsEqualTo(64.dp)
            .captureToImage().toPixelMap()
        return BooleanArray(image.width * image.height) { i ->
            image[i % image.width, i / image.width].toArgb() == 0xff4a3029.toInt()
        }
    }

    private fun assertStill(pose: String, operation: String? = null, busy: Boolean = false, timer: String = "timer_focus") {
        compose.runOnIdle { reference = Still(pose, operation, busy, timer) }
        tick()
        val expected = outline("live-still")
        val actual = outline("companion-trial-actor")
        assertEquals(expected.size, actual.size)
        val ink = expected.count { it }
        assertTrue("Missing comparison actor", ink > expected.size / 50)
        val changed = actual.indices.count { expected[it] != actual[it] }
        assertTrue("$cast $reference changed $changed of $ink outline pixels", changed * 100 <= ink)
    }

    private fun assertLine(resources: Resources, pose: String, operation: String, busy: Boolean = true) {
        val expected = companionLine(resources, requireNotNull(cast.actor),
            requireNotNull(cast.temperament), pose, busy, operation)
        if (expected == null) line.assertDoesNotExist()
        else line.assertIsDisplayed().assertTextEquals(expected)
    }

    private fun fact(task: TrialTask, result: TrialResult) {
        val named = zh.getString(R.string.trial_status, zh.getString(task.label), zh.getString(result.status))
        facts.assertTextContains(named, true)
    }

    @Test fun queuedNextAndRetryCannotAdvanceAReplacementSceneBeforeItsFirstFrame() {
        mount(CompanionActor.CAT, CompanionTemperament.CALM)
        fun click(control: SemanticsNodeInteraction) =
            requireNotNull(control.fetchSemanticsNode().config[SemanticsActions.OnClick].action)
        for (target in listOf("ALBUM", "TOGETHER", "WATER")) {
            activate("trial-scene-READING")
            compose.onNodeWithText(context.getString(R.string.trial_choose)).performSemanticsAction(SemanticsActions.OnClick)
            tick(304)
            compose.onNodeWithText(zh.getString(R.string.trial_failure)).performSemanticsAction(SemanticsActions.OnClick)
            tick(304)
            facts.assertTextEquals(zh.getString(R.string.trial_failure))
            val switch = click(node("trial-scene-$target"))
            val next = click(node("companion-trial-next"))
            val retry = click(compose.onNodeWithText(zh.getString(R.string.companion_retry)))
            compose.runOnIdle {
                assertTrue(switch())
                assertTrue(next())
                assertTrue(retry())
            }
            tick()
            node("trial-scene-$target").assertIsSelected()
            when (target) {
                "ALBUM" -> node("album-current").assertExists()
                "TOGETHER" -> node("trial-admit-STRETCH").assertIsEnabled()
                else -> {
                    facts.assertTextEquals(zh.getString(R.string.trial_ready))
                    activate("companion-trial-next")
                    facts.assertTextEquals(zh.getString(R.string.trial_count_start))
                }
            }
        }
    }

    @Test fun catsBusyToolsAndBilingualLinesMatchTheLiveStageForAllSixStyles() =
        checkStyles(CompanionActor.CAT)

    @Test fun pandasBusyToolsAndBilingualLinesMatchTheLiveStageForAllSixStyles() =
        checkStyles(CompanionActor.PANDA)

    private fun checkStyles(actor: CompanionActor) {
        mount(actor, CompanionTemperament.CALM)
        val styles = CompanionTemperament.entries.filterNot { it == CompanionTemperament.QUIET }
        assertEquals(6, styles.size)
        for (style in styles) {
            compose.runOnIdle { cast = cast.withTemperament(style) }
            tick()
            for ((first, second) in listOf(TrialTask.STRETCH to TrialTask.DRINK, TrialTask.DRINK to TrialTask.STRETCH)) {
                activate("trial-reset")
                activate("trial-admit-${first.name}")
                activate("trial-admit-${second.name}", 800)
                fact(first, TrialResult.WRITING)
                fact(second, TrialResult.WRITING)
                val operation = if (second == TrialTask.DRINK) "counting" else "writing"
                assertStill(operation, operation, busy = true)
                for (resources in listOf(zh, en)) {
                    val named = resources.getString(R.string.companion_pair_writing,
                        resources.getString(first.label), resources.getString(second.label))
                    compose.onNodeWithText(named, useUnmergedTree = true).assertIsDisplayed()
                    assertLine(resources, operation, operation)
                    val language = if (resources === zh) "zh" else "en"
                    node("trial-stage").saveCompanionFit("${actor.name}_${style.name}_${operation}_$language")
                    activate("trial-language")
                }
            }
        }
    }

    @Test fun changingLanguageKeepsTheOriginalSpeechDeadlineAndTheTwoPendingFacts() {
        mount(CompanionActor.CAT, CompanionTemperament.CALM)
        activate("trial-admit-STRETCH")
        activate("trial-admit-DRINK")
        line.assertDoesNotExist()
        tick(176)
        assertLine(zh, "counting", "counting")
        tick(1_744)
        activate("trial-language")
        assertLine(en, "counting", "counting")
        tick(1_216)
        activate("trial-language")
        assertLine(zh, "counting", "counting")
        tick(976)
        line.assertDoesNotExist()
        activate("trial-language")
        line.assertDoesNotExist()
        activate("trial-language")
        fact(TrialTask.STRETCH, TrialResult.WRITING)
        fact(TrialTask.DRINK, TrialResult.WRITING)
        assertStill("counting", "counting", busy = true)
    }

    @Test fun askingAnEarlierCheckKeepsItsOwnReadingAndTerminalWhileTheCounterIsStillPending() {
        mount(CompanionActor.PANDA, CompanionTemperament.HURRIED)
        activate("trial-admit-STRETCH")
        activate("trial-admit-DRINK")
        activate("trial-ask-STRETCH")
        assertLine(zh, "listening", "writing")
        deliver(TrialTask.STRETCH, TrialResult.READING)
        fact(TrialTask.STRETCH, TrialResult.READING)
        assertLine(zh, "waiting", "writing")
        // Repeating the question must not switch an already stored check back to writing.
        activate("trial-ask-STRETCH")
        assertStill("waiting", "writing", busy = true)
        assertLine(zh, "waiting", "writing")
        deliver(TrialTask.STRETCH, TrialResult.SAVED)
        fact(TrialTask.STRETCH, TrialResult.SAVED)
        fact(TrialTask.DRINK, TrialResult.WRITING)
        node("trial-answering").assertTextEquals(zh.getString(R.string.trial_answering, zh.getString(R.string.trial_stretch)))
        assertStill("idle", "writing", busy = true)
        line.assertDoesNotExist()
        activate("trial-dismiss-answer")
        assertStill("counting", "counting", busy = true)
        deliver(TrialTask.DRINK, TrialResult.SAVED)
        tick(768)
        assertStill("timer_focus")
        line.assertDoesNotExist()
    }

    @Test fun laterCountReturnsToTheEarlierPenThenOneJointEndingReturnsToThePausedTimer() {
        mount(CompanionActor.CAT, CompanionTemperament.HURRIED)
        activate("trial-timer-toggle")
        activate("trial-admit-STRETCH")
        activate("trial-admit-DRINK")
        deliver(TrialTask.DRINK, TrialResult.SAVED)
        fact(TrialTask.DRINK, TrialResult.SAVED)
        line.assertDoesNotExist()
        tick(592)
        assertStill("writing", "writing", busy = true, timer = "timer_pause")
        line.assertDoesNotExist()
        deliver(TrialTask.STRETCH, TrialResult.SAVED)
        line.assertDoesNotExist()
        tick(544) // Present the group start before sampling the settled pose.
        tick(544)
        assertStill("relief", timer = "timer_pause")
        assertLine(zh, "relief", "writing", busy = false)
        tick(1_152)
        assertStill("timer_pause", timer = "timer_pause")
        line.assertDoesNotExist()
        activate("trial-ask-timer")
        assertLine(zh, "listening", "timer_pause", busy = false)
        node("trial-answering").assertTextEquals(zh.getString(R.string.trial_answering, "自习"))
        activate("trial-language")
        node("trial-answering").assertTextEquals(en.getString(R.string.trial_answering, "Focus"))
    }

    @Test fun aThirdPendingSourceAndAnUncertainOutcomeCannotBorrowTheTwoEntryEnding() {
        mount(CompanionActor.PANDA, CompanionTemperament.PLAYFUL)
        activate("trial-admit-STRETCH")
        activate("trial-admit-DRINK")
        activate("trial-admit-WALK", 288)
        val pending = zh.getQuantityString(R.plurals.companion_pending_sources, 3, 3)
        compose.onNodeWithText(pending, useUnmergedTree = true).assertIsDisplayed()
        line.assertDoesNotExist()
        deliver(TrialTask.STRETCH, TrialResult.UNKNOWN)
        deliver(TrialTask.DRINK, TrialResult.SAVED)
        deliver(TrialTask.WALK, TrialResult.SAVED)
        fact(TrialTask.STRETCH, TrialResult.UNKNOWN)
        tick(864)
        assertStill("timer_focus")
        line.assertDoesNotExist()
    }

    @Test fun earlierFailureDoesNotReplaceTheBusyAsideOrFlashANewOneNearTheDeadline() {
        mount(CompanionActor.CAT, CompanionTemperament.HURRIED)
        activate("trial-admit-STRETCH")
        activate("trial-admit-DRINK", 256)
        assertLine(zh, "counting", "counting")
        deliver(TrialTask.STRETCH, TrialResult.REJECTED)
        fact(TrialTask.STRETCH, TrialResult.REJECTED)
        line.assertDoesNotExist()
        tick(800)
        assertStill("counting", "counting")
        activate("trial-reset")
        activate("trial-admit-STRETCH")
        activate("trial-admit-DRINK", 3_120)
        deliver(TrialTask.STRETCH, TrialResult.REJECTED)
        node("trial-bubble").assertDoesNotExist()
        fact(TrialTask.DRINK, TrialResult.WRITING)
    }

    @Test fun aLateSavingCheckCannotTakeTheCountersShortBeatOrRestartIt() {
        val stage = OverlapTrial().admit(TrialTask.STRETCH).admit(TrialTask.DRINK)
        val first = stage.choose(TrialTask.DRINK, TrialResult.SAVED)
        val both = first.choose(TrialTask.STRETCH, TrialResult.SAVED)
        assertEquals(TrialBeat.RESULT, both.beat)
        assertEquals(TrialTask.DRINK, both.last)
        assertEquals(first.event, both.event)
        assertEquals(TrialBeat.RELIEF, both.settle().beat)
        val between = both.copy(direct = null, last = null)
        for (task in both.group) {
            val withdrawn = between.choose(task, TrialResult.REVERSED)
            assertEquals(TrialBeat.REST, withdrawn.beat)
            assertFalse(withdrawn.canCloseGroup)
        }
    }

    @Test fun autonomousWaitingStartsOnlyFromTheDraftAndIsInterruptedByTimerControls() {
        mount(CompanionActor.PANDA, CompanionTemperament.CALM)
        activate("trial-admit-DRINK", 848)
        val still = outline("companion-trial-actor")
        tick(12_352)
        assertArrayEquals(still, outline("companion-trial-actor"))
        compose.runOnIdle { autonomous = true }
        tick(12_352)
        assertFalse(still.contentEquals(outline("companion-trial-actor")))
        activate("trial-timer-toggle")
        assertStill("counting", "counting", timer = "timer_pause")
        line.assertDoesNotExist()
        compose.runOnIdle { autonomous = false }
        tick(12_352)
        assertStill("counting", "counting", timer = "timer_pause")
    }

    @Test fun motionChangesDuringTwoWritesKeepTheOriginalBubbleDeadlineAndFutureEnding() {
        mount(CompanionActor.CAT, CompanionTemperament.CALM)
        activate("trial-admit-STRETCH")
        activate("trial-admit-DRINK", 224)
        val pair = zh.getString(R.string.companion_pair_writing, zh.getString(R.string.trial_stretch),
            zh.getString(R.string.trial_drink))
        val id = line.fetchSemanticsNode().id
        for (amount in listOf(0f, 1f)) {
            compose.runOnIdle { scale.scaleFactor = amount }
            tick()
            compose.onNodeWithText(pair, useUnmergedTree = true).assertIsDisplayed()
            assertLine(zh, "counting", "counting")
            assertEquals(id, line.fetchSemanticsNode().id)
            assertStill("counting", "counting", busy = true)
            tick(1_664)
            assertLine(zh, "counting", "counting")
        }
        // Past four seconds from admission, well before four seconds from resume.
        tick(576)
        node("trial-bubble").assertDoesNotExist()
        fact(TrialTask.STRETCH, TrialResult.WRITING)
        fact(TrialTask.DRINK, TrialResult.WRITING)
        deliver(TrialTask.STRETCH, TrialResult.SAVED)
        deliver(TrialTask.DRINK, TrialResult.SAVED)
        tick(544)
        tick(544)
        assertStill("relief")
        assertLine(zh, "relief", "writing", busy = false)
        tick(1_152)
        assertStill("timer_focus")
        line.assertDoesNotExist()
    }

    @Test fun switchingOffTheCountersBeatReturnsToThePendingCheckAndKeepsTheGroup() {
        mount(CompanionActor.PANDA, CompanionTemperament.HURRIED)
        activate("trial-admit-STRETCH")
        activate("trial-admit-DRINK")
        deliver(TrialTask.DRINK, TrialResult.SAVED)
        for (amount in listOf(0f, 1f)) {
            compose.runOnIdle { scale.scaleFactor = amount }
            tick()
            fact(TrialTask.DRINK, TrialResult.SAVED)
            assertStill("writing", "writing", busy = true)
            node("trial-bubble").assertDoesNotExist()
        }
        deliver(TrialTask.STRETCH, TrialResult.SAVED)
        tick(544)
        tick(544)
        assertStill("relief")
        compose.runOnIdle { scale.scaleFactor = 0f }
        tick()
        assertStill("timer_focus")
        compose.runOnIdle { scale.scaleFactor = 1f }
        tick(800)
        assertStill("timer_focus")
        node("trial-bubble").assertDoesNotExist()
    }

    @Test fun changingMotionDuringAnAnswerKeepsTheOriginalCheckUntilDismissal() {
        mount(CompanionActor.CAT, CompanionTemperament.CALM)
        activate("trial-admit-STRETCH")
        activate("trial-admit-DRINK")
        activate("trial-ask-STRETCH", 128)
        val named = zh.getString(R.string.trial_answering, zh.getString(R.string.trial_stretch))
        val listening = outline("companion-trial-actor")
        for (amount in listOf(0f, 1f)) {
            compose.runOnIdle { scale.scaleFactor = amount }
            tick()
            node("trial-answering").assertTextEquals(named)
            assertLine(zh, "listening", "writing")
            assertStill("writing", "writing", busy = true)
            assertFalse(listening.contentEquals(outline("companion-trial-actor")))
            fact(TrialTask.DRINK, TrialResult.WRITING)
        }
        deliver(TrialTask.DRINK, TrialResult.SAVED)
        node("trial-answering").assertTextEquals(named)
        fact(TrialTask.DRINK, TrialResult.SAVED)
        deliver(TrialTask.STRETCH, TrialResult.READING)
        assertLine(zh, "waiting", "writing")
        deliver(TrialTask.STRETCH, TrialResult.SAVED)
        node("trial-answering").assertTextEquals(named)
        fact(TrialTask.STRETCH, TrialResult.SAVED)
        activate("trial-dismiss-answer")
        assertStill("timer_focus")
        node("trial-bubble").assertDoesNotExist()
    }

    @Test fun changingMotionKeepsThePausedTimerAnswerButChangingCastOrMaterialRetiresIt() {
        mount(CompanionActor.PANDA, CompanionTemperament.HURRIED)
        activate("trial-timer-toggle")
        activate("trial-ask-timer")
        val named = zh.getString(R.string.trial_answering, zh.getString(R.string.trial_timer_name))
        for (amount in listOf(0f, 1f)) {
            compose.runOnIdle { scale.scaleFactor = amount }
            tick()
            node("trial-answering").assertTextEquals(named)
            assertLine(zh, "listening", "timer_pause", busy = false)
            assertStill("timer_pause", "timer_pause", timer = "timer_pause")
        }
        val held = outline("companion-trial-actor")
        activate("trial-ask-timer", 128)
        assertFalse(held.contentEquals(outline("companion-trial-actor")))
        compose.runOnIdle {
            scale.scaleFactor = 0f
            cast = cast.withActor(CompanionActor.CAT)
        }
        tick()
        node("trial-answering").assertDoesNotExist()
        activate("trial-ask-timer")
        node("trial-answering").assertTextEquals(named)
        compose.runOnIdle {
            scale.scaleFactor = 1f
            personality = TrialMaterial.Loading
        }
        tick()
        node("trial-answering").assertDoesNotExist()
        line.assertDoesNotExist()
        facts.assertTextEquals(zh.getString(R.string.trial_timer_pause))
    }

    @Test fun changingModeRetiresAnOpenQuestionWithoutReplayingTheOldGesture() {
        mount(CompanionActor.CAT, CompanionTemperament.CALM)
        activate("trial-admit-DRINK", 288)
        activate("trial-ask-DRINK")
        assertLine(zh, "listening", "counting", busy = false)
        for (next in listOf(CompanionMode.COMPACT, CompanionMode.OFF)) {
            compose.runOnIdle { mode = next }
            tick()
            node("companion-trial-actor").assertDoesNotExist()
            node("trial-answering").assertDoesNotExist()
            line.assertDoesNotExist()
        }
        compose.runOnIdle { mode = CompanionMode.FULL }
        tick()
        fact(TrialTask.DRINK, TrialResult.WRITING)
        node("trial-answering").assertDoesNotExist()
        assertStill("counting", "counting")
        line.assertDoesNotExist()
    }
}
