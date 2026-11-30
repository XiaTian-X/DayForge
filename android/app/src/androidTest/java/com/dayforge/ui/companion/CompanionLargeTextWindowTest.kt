package com.dayforge.ui.companion

import android.content.res.Configuration
import android.os.SystemClock
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.dayforge.R
import com.dayforge.data.companion.*
import com.dayforge.data.local.DatabaseEpochPublication
import com.dayforge.data.local.DatabaseObjectSelection
import com.dayforge.data.local.entity.HabitEntity
import com.dayforge.data.model.HabitSchedule
import com.dayforge.data.model.HabitType
import com.dayforge.ui.components.HabitCard
import com.dayforge.ui.components.LinkedMetricInfo
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import java.util.Locale
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** App-local configurations on the device Activity. Real host, card, bubble, menu and pointer targets. */
@RunWith(AndroidJUnit4::class)
class CompanionLargeTextWindowTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val dark = mutableStateOf(false)
    private val language = mutableStateOf("en")
    private val blue = Color(0xffc8e7fa)
    private val navy = Color(0xff203c58)
    private var clicked = 0
    private var inspected = 0
    private var metricClicks = 0
    private val metric = LinkedMetricInfo("Score", 17, 3.0, "", 0)
    private lateinit var resources: android.content.res.Resources
    private lateinit var name: String

    private fun mount(width: Dp, narrow: Boolean) {
        val access = mockk<CompanionLibraryAccess> { every { isLive() } returns true }
        val library = mockk<CompanionLibrary> { coEvery { position(access, "habits") } returns null }
        val full = CompanionDisplay(false, { true }, access, CompanionMode.FULL)
        val model = mockk<CompanionDisplayModel>()
        every { model.library } returns library
        every { model.display } returns MutableStateFlow(full)
        val publication = DatabaseEpochPublication(Any(), { true }, { it(); true }, { it() })
        val habit = HabitEntity(id = 1, name = "Reading", habitType = HabitType.CHECK_IN,
            iconResId = 1, colorHex = "#123456", schedule = HabitSchedule.Daily)
        val selection = DatabaseObjectSelection.habit(habit.id, habit.uuid, publication)
        compose.setContent {
            val system = LocalConfiguration.current
            val base = LocalContext.current
            val scale = 2f
            val density = LocalDensity.current.density
            val localized = remember(system, language.value, dark.value) {
                base.createConfigurationContext(Configuration(system).apply {
                    fontScale = scale
                    screenWidthDp = width.value.toInt()
                    setLocale(Locale.forLanguageTag(language.value))
                    uiMode = (uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or
                        if (dark.value) Configuration.UI_MODE_NIGHT_YES else Configuration.UI_MODE_NIGHT_NO
                })
            }
            val title = if (narrow) {
                if (language.value == "zh") "晚饭后读一章" else "Read a chapter"
            } else if (language.value == "zh") "茶" else "Tea"
            SideEffect { resources = localized.resources; name = title }
            CompositionLocalProvider(LocalContext provides localized, LocalConfiguration provides localized.resources.configuration,
                LocalDensity provides Density(density, scale)) {
                MaterialTheme(colorScheme = if (dark.value) darkColorScheme(secondaryContainer = navy, onSecondaryContainer = Color.White)
                    else lightColorScheme(secondaryContainer = blue, onSecondaryContainer = Color.Black)) {
                    CompanionHost(model, "habits", title to dark.value, { true }, Modifier.width(width).fillMaxHeight()) {
                        val visit = currentCompanionVisit()
                        Box(Modifier.fillMaxSize().testTag("window")) {
                            Box(Modifier.align(Alignment.TopStart)) { CompanionProblems() }
                            HabitCard(habit.copy(name = title), {}, {}, {}, modifier = Modifier.align(Alignment.BottomCenter),
                                linkedMetrics = if (narrow) emptyList() else listOf(metric),
                                onMetricClick = { metricClicks++ }, onCheckIn = {
                                    clicked++
                                    val attempt = requireNotNull(visit?.request(selection, title, CompanionActivity.CHECK) { inspected++ })
                                    attempt.admitted()
                                    if (narrow) attempt.failed(IllegalStateException("Unconfirmed fixture operation"))
                                })
                        }
                    }
                }
            }
        }
    }

    private fun options(exercise: (deadline: Long) -> Unit) {
        for (lang in listOf("en", "zh")) for (night in listOf(false, true)) {
            compose.runOnIdle { language.value = lang; dark.value = night }
            val deadline = SystemClock.uptimeMillis() + 5_000L
            compose.waitUntil(5_000) {
                compose.onAllNodesWithTag("companion-character", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
            }
            assertEquals(if (lang == "zh") "打卡" else "Check In", resources.getString(R.string.action_check_in))
            exercise(deadline)
        }
    }
    private fun checkedButton(): SemanticsNodeInteraction {
        val button = compose.onNode(hasText(resources.getString(R.string.action_check_in)) and hasClickAction())
        button.assertIsDisplayed().assertIsEnabled().assertHeightIsAtLeast(48.dp)
        val before = clicked
        button.performTouchInput { click() }
        compose.runOnIdle { assertEquals(before + 1, clicked) }
        return button
    }
    private fun assertTextFits(node: SemanticsNodeInteraction, expectedScale: Float? = null) {
        val layout = mutableListOf<TextLayoutResult>()
        node.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { assertTrue(it(layout)) }
        assertFalse(layout.single().hasVisualOverflow)
        if (expectedScale != null) assertEquals(expectedScale, layout.single().layoutInput.density.fontScale, 0f)
    }

    @Test fun bilingualLightAndDarkBubblesLeaveTheCardNameStatusMetricAndCheckInButtonOperableAtDoubleText() {
        mount(310.dp, narrow = false)
        options {
            val button = checkedButton()
            val fact = resources.getString(R.string.companion_recording)
            val title = compose.onNodeWithText(name, useUnmergedTree = true)
            val status = compose.onNodeWithContentDescription("$name · $fact", useUnmergedTree = true)
            val header = compose.onNode(hasText(resources.getString(R.string.linked_metrics_title)) and hasClickAction())
            // The card keeps a separate named accessibility status even when its bubble is visible.
            status.assertIsDisplayed()
            val bubble = compose.onNodeWithTag("companion-bubble", useUnmergedTree = true)
            bubble.assertIsDisplayed()
            val painted = bubble.fetchSemanticsNode().boundsInRoot
            val avatar = compose.onNodeWithTag("companion-character", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
            for (node in listOf(title, status, button, header)) {
                val rect = node.fetchSemanticsNode().boundsInRoot
                assertFalse("Bubble covers a card control or its facts", painted.overlaps(rect))
                assertFalse("Character covers a card control or its facts", avatar.overlaps(rect))
            }
            val pixels = bubble.captureToImage().toPixelMap()
            val surface = (if (dark.value) navy else blue).toArgb()
            val ink = (if (dark.value) Color.White else Color.Black).toArgb()
            var backgrounds = 0
            var letters = 0
            for (y in 0 until pixels.height) for (x in 0 until pixels.width) {
                val value = pixels[x, y].toArgb()
                if (value == surface) backgrounds++
                if (value == ink) letters++
            }
            assertTrue("Expected theme surface and actual painted letters", backgrounds > 0 && letters > 0)
            header.performTouchInput { click() }
            val score = compose.onNode(hasText(metric.metricName, substring = true) and hasClickAction())
            score.assertIsDisplayed()
            assertFalse(bubble.fetchSemanticsNode().boundsInRoot.overlaps(score.fetchSemanticsNode().boundsInRoot))
            val before = metricClicks
            score.performTouchInput { click() }
            compose.runOnIdle { assertEquals(before + 1, metricClicks) }
            header.performTouchInput { click() }
        }
    }

    @Test fun narrowCountKeepsItsNamedReceiptOnTheOriginalControlExactlyOnce() {
        val habit = HabitEntity(id = 1, name = "Count another glass of water", habitType = HabitType.COUNTING,
            iconResId = 1, colorHex = "#123456", schedule = HabitSchedule.Daily)
        val visit = CompanionVisit { true }
        val receipt = mockk<com.dayforge.ui.CountButtonModel> {
            every { kind } returns com.dayforge.ui.CountButtonModel.Kind.SAVED_ADD
        }
        compose.setContent {
            val density = LocalDensity.current.density
            CompositionLocalProvider(LocalDensity provides Density(density, 2f),
                LocalCompanionPresentation provides visit,
                com.dayforge.ui.LocalCountButtonModels provides mapOf(habit.uuid to receipt)) {
                Box(Modifier.width(210.dp)) { MaterialTheme { HabitCard(habit, {}, {}, {}) } }
            }
        }
        val saved = compose.activity.getString(R.string.count_action_saved_add)
        val named = SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "${habit.name} · $saved")
        compose.onAllNodes(named, useUnmergedTree = true).assertCountEquals(1)
        compose.onNode(named, useUnmergedTree = true).assertIsDisplayed()
    }

    private data class MenuWindow(val separate: Boolean, val focused: Boolean, val shown: Boolean,
        val windowPx: Rect, val displayPx: Rect, val actionPx: Rect, val maxWidthPx: Float) {
        val ready: Boolean get() = separate && focused && shown && !windowPx.isEmpty
    }

    @OptIn(ExperimentalComposeUiApi::class)
    private fun menuWindow(node: SemanticsNode): MenuWindow = compose.runOnIdle {
        val view = requireNotNull((node.root as? ViewRootForTest)?.view)
        val root = view.rootView
        val at = IntArray(2).also(root::getLocationOnScreen)
        val inWindow = IntArray(2).also(root::getLocationInWindow)
        val bounds = Rect(at[0].toFloat(), at[1].toFloat(),
            (at[0] + root.width).toFloat(), (at[1] + root.height).toFloat())
        val display = android.graphics.Rect().also(root::getWindowVisibleDisplayFrame)
        val displayBounds = Rect(display.left.toFloat(), display.top.toFloat(), display.right.toFloat(), display.bottom.toFloat())
        MenuWindow(root !== compose.activity.window.decorView.rootView, root.hasWindowFocus(),
            view.isAttachedToWindow && view.isShown, bounds, displayBounds,
            node.boundsInWindow.translate((at[0] - inWindow[0]).toFloat(), (at[1] - inWindow[1]).toFloat()),
            168 * view.resources.displayMetrics.density)
    }

    private fun popupAction(label: String, deadline: Long): SemanticsNodeInteraction {
        val inMenu = hasAnyAncestor(isPopup())
        val match = inMenu and hasText(label) and hasClickAction()
        val action = compose.onNode(match)
        var frame: MenuWindow? = null
        try {
            compose.waitUntil((deadline - SystemClock.uptimeMillis()).coerceAtLeast(1L)) {
                frame = compose.onAllNodes(match).fetchSemanticsNodes().singleOrNull()?.let(::menuWindow)
                frame?.ready == true
            }
            action.performScrollTo().assertIsDisplayed()
            val visible = menuWindow(action.fetchSemanticsNode())
            frame = visible
            assertTrue(visible.toString(), visible.ready && !visible.actionPx.isEmpty &&
                visible.windowPx.intersect(visible.displayPx).contains(visible.actionPx.center))
            assertTrue(visible.toString(), visible.actionPx.width <= visible.maxWidthPx + 1)
            assertTextFits(compose.onNode(inMenu and hasText(label), useUnmergedTree = true), expectedScale = 2f)
        } catch (failure: Throwable) {
            val nodes = compose.onAllNodes(inMenu, useUnmergedTree = true).fetchSemanticsNodes()
            val rendered = nodes.map { it.config.getOrNull(SemanticsProperties.Text).orEmpty() to it.boundsInWindow }
            val observed = frame ?: nodes.firstOrNull()?.let(::menuWindow)
            throw AssertionError("Review menu for ${language.value}/dark=${dark.value}: $observed labels/bounds=$rendered", failure)
        }
        return action
    }

    @Test fun extremelyNarrowHostKeepsNamedMultilineFactAndAnOperableReviewWithoutABubble() {
        mount(168.dp, narrow = true)
        options { deadline ->
            val button = checkedButton()
            val fact = resources.getString(R.string.companion_verify)
            val named = "$name · $fact"
            compose.onNodeWithTag("companion-bubble", useUnmergedTree = true).assertDoesNotExist()
            val cardFact = compose.onNodeWithText(named, useUnmergedTree = true)
            cardFact.assertIsDisplayed()
            assertTextFits(cardFact)
            val review = compose.onNode(hasText(resources.getString(R.string.companion_problems, 1)) and hasClickAction())
            val avatar = compose.onAllNodesWithTag("companion-character", useUnmergedTree = true).fetchSemanticsNodes().singleOrNull()
            for (node in listOf(cardFact, button, review)) {
                assertFalse(avatar?.boundsInRoot?.overlaps(node.fetchSemanticsNode().boundsInRoot) == true)
            }
            review.performTouchInput { click() }
            val action = popupAction("$named · ${resources.getString(R.string.companion_inspect)}", deadline)
            val before = inspected
            action.assertIsDisplayed().performTouchInput { click() }
            compose.runOnIdle { assertEquals(before + 1, inspected) }
        }
    }
}
