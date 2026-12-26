package com.dayforge.ui.companion

import android.content.res.Configuration
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.dayforge.R
import com.dayforge.data.companion.*
import com.dayforge.ui.components.EmptyListMessage
import com.dayforge.ui.screens.dashboard.EmptyHabitList
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import java.util.Locale
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Real host, page messages and scrolling. Only this Activity's content uses
 * the specified viewport, locale and text scale. Never change system settings. */
@RunWith(AndroidJUnit4::class)
class CompanionEmptyListWindowTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private data class Sample(val width: Int, val height: Int, val scale: Float, val lang: String)
    private val sample = mutableStateOf(Sample(320, 400, 1f, "zh"))
    private lateinit var labels: List<String>
    private lateinit var places: CompanionPlaces

    @Test fun dashboardCanReadTheWholeMessageAtEachTextScale() = exercise("habits")
    @Test fun goalsCanReadTheWholeMessageAtEachTextScale() = exercise("goals")

    private fun exercise(page: String) {
        val home = page == "habits"
        val access = mockk<CompanionLibraryAccess> { every { isLive() } returns true }
        val library = mockk<CompanionLibrary>()
        coEvery { library.position(access, page) } returns CompanionPosition(.5f, .5f)
        val cast = CompanionCast().withActor(if (home) CompanionActor.CAT else CompanionActor.PANDA)
        val full = CompanionDisplay(false, { true }, access, CompanionMode.FULL, cast = cast)
        val model = mockk<CompanionDisplayModel>()
        every { model.library } returns library
        every { model.display } returns MutableStateFlow(full)
        val title = if (home) R.string.dashboard_empty_all else R.string.nested_no_goal_title
        val hint = if (home) R.string.dashboard_empty_all_hint else R.string.nested_goal_hint
        compose.setContent {
            val frame = sample.value
            val base = LocalContext.current
            val config = LocalConfiguration.current
            val density = LocalDensity.current.density
            val context = remember(config, frame) {
                base.createConfigurationContext(Configuration(config).apply {
                    fontScale = frame.scale
                    screenWidthDp = frame.width
                    setLocale(Locale.forLanguageTag(frame.lang))
                })
            }
            CompositionLocalProvider(LocalContext provides context, LocalConfiguration provides context.resources.configuration,
                LocalDensity provides Density(density, frame.scale)) {
                MaterialTheme {
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        CompanionHost(model, page, Unit, { true },
                            Modifier.size(frame.width.dp, frame.height.dp).testTag("viewport")) {
                            val current = LocalCompanionPlaces.current
                            SideEffect {
                                labels = listOf(context.getString(title), context.getString(hint))
                                if (current != null) places = current
                            }
                            val short = frame.height < 200
                            if (home) EmptyHabitList(compactHeight = short)
                            else EmptyListMessage(title, hint, short)
                        }
                    }
                }
            }
        }
        // A saved central placement would cover both pages without the text obstacles.
        val actor = compose.onNodeWithTag("companion-character", true)
        compose.waitUntil(5_000) { compose.onAllNodesWithTag("companion-character", true).fetchSemanticsNodes().size == 1 }
        actor.assertIsDisplayed()
        checkVisible(first = true, last = true)
        for (lang in listOf("zh", "en")) for (scale in listOf(.85f, 1f, 1.3f, 2f)) {
            val frame = if (scale <= 1f) Sample(360, 112, scale, lang) else Sample(230, 96, scale, lang)
            compose.runOnIdle { sample.value = frame }
            val scroll = compose.onNode(SemanticsMatcher.keyIsDefined(SemanticsProperties.VerticalScrollAxisRange), true)
            fun range() = scroll.fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange]
            fun move(delta: Float) {
                scroll.performSemanticsAction(SemanticsActions.ScrollBy) { it(0f, delta) }
                compose.waitForIdle()
            }
            move(-10000f)
            assertEquals(0f, range().value(), 1f)
            val limit = range().maxValue()
            if (scale == 2f) assertTrue("Large text must remain scrollable in $frame", limit > 0)
            if (lang == "zh" && scale <= 1f) assertEquals("Both lines fit in $frame", 0f, limit, 1f)
            checkVisible(first = true, last = limit == 0f)
            val step = scroll.fetchSemanticsNode().boundsInRoot.height * .7f
            while (range().value() < limit) {
                val before = range().value()
                move(step)
                assertTrue("Scroll stopped in $frame", range().value() > before)
                checkVisible(first = false, last = range().value() >= limit)
            }
        }
        compose.runOnIdle { sample.value = Sample(320, 400, 1f, "zh") }
        actor.assertIsDisplayed()
        checkVisible(first = true, last = true)
        coVerify(exactly = 0) { library.savePosition(any(), any(), any()) }
    }

    private fun checkVisible(first: Boolean, last: Boolean) {
        compose.waitForIdle()
        val viewport = compose.onNodeWithTag("viewport", true).fetchSemanticsNode().boundsInRoot
        val overlays = listOf("companion-character", "companion-bubble").flatMap {
            compose.onAllNodesWithTag(it, true).fetchSemanticsNodes().map { node -> node.boundsInRoot }
        }
        labels.forEachIndexed { index, label ->
            val text = compose.onNodeWithText(label, useUnmergedTree = true)
            val node = text.fetchSemanticsNode()
            val layouts = mutableListOf<TextLayoutResult>()
            text.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { assertTrue(it(layouts)) }
            val result = layouts.single()
            assertEquals(label, result.layoutInput.text.text)
            assertEquals(sample.value.scale, result.layoutInput.density.fontScale, 0f)
            assertFalse("Overflow at ${sample.value} for $label, size=${result.size}, " +
                "paragraph=${result.multiParagraph.width}×${result.multiParagraph.height}, " +
                "constraints=${result.layoutInput.constraints}", result.hasVisualOverflow)
            assertTrue((0 until result.lineCount).none { result.isLineEllipsized(it) })
            val top = node.positionInRoot.y
            val bottom = top + result.size.height
            if (first && index == 0) assertTrue(top >= viewport.top - 1f && top < viewport.bottom)
            if (last && index == 1) assertTrue(bottom <= viewport.bottom + 1f && bottom > viewport.top)
            val visible = node.boundsInRoot
            if (!visible.isEmpty) {
                assertTrue("$label is covered at ${sample.value}", overlays.none { it.overlaps(visible) })
                compose.runOnIdle {
                    assertTrue("Missing visible obstacle for $label", places.occupied.values.any { it == visible })
                }
            }
        }
    }
}
