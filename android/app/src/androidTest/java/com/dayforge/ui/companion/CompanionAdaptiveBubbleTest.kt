package com.dayforge.ui.companion

import android.content.res.Configuration
import androidx.activity.ComponentActivity
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.dayforge.R
import com.dayforge.data.companion.*
import com.dayforge.data.local.DatabaseEpochPublication
import com.dayforge.data.local.DatabaseObjectSelection
import com.dayforge.data.model.CheckFactChange
import com.dayforge.domain.service.HabitCompletionOutcome
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import java.util.Locale
import kotlin.math.roundToInt
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** The window, density and font scale are local to this composition on the physical device.
 * The real host decides whether the bubble fits. The card and button never depend on that decision. */
@RunWith(AndroidJUnit4::class)
class CompanionAdaptiveBubbleTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val source = DatabaseObjectSelection.habit(5, "book",
        DatabaseEpochPublication(Any(), { true }, { it(); true }, { it() }))
    private val library = mockk<CompanionLibrary>()
    private val stageClock = { compose.mainClock.currentTime }
    private var width by mutableIntStateOf(320)
    private var gap by mutableStateOf<Int?>(null)
    private var taps = 0
    private var selections = 0
    private var pixels = 0f
    private lateinit var visit: CompanionVisit
    private lateinit var fact: String
    private fun tag(name: String) = compose.onNodeWithTag(name, useUnmergedTree = true)
    private fun bounds(name: String) = tag(name).assertIsDisplayed().fetchSemanticsNode().boundsInRoot
    private val bubble get() = tag("companion-bubble")
    private val receipt get() = compose.onNodeWithContentDescription(fact, useUnmergedTree = true)
    private val next get() = tag("next")

    private fun open(
        position: CompanionPosition, sentence: String, title: String = "书", height: Int = 320,
        scale: Float = 1f, rtl: Boolean = false, footer: Int = 80
    ) {
        val access = mockk<CompanionLibraryAccess> { every { isLive() } returns true }
        coEvery { library.position(access, "habits") } returns position
        val author = mockk<CompanionCandidate> {
            every { voice(any()) } returns null
            every { line("check_saved", any(), any()) } answers { selections++; sentence }
        }
        val state = CompanionDisplay(false, { true }, access, CompanionMode.FULL, personality = author)
        val model = mockk<CompanionDisplayModel>()
        every { model.library } returns library
        every { model.display } returns MutableStateFlow(state)
        compose.setContent {
            val config = LocalConfiguration.current
            val base = LocalContext.current
            val localized = remember(base, config) {
                base.createConfigurationContext(Configuration(config).apply {
                    fontScale = scale
                    setLocale(Locale.SIMPLIFIED_CHINESE)
                })
            }
            BoxWithConstraints(Modifier.fillMaxSize().padding(8.dp)) {
                val density = minOf(LocalDensity.current.density, constraints.maxWidth.toFloat() / width,
                    constraints.maxHeight.toFloat() / height)
                CompositionLocalProvider(LocalContext provides localized,
                    LocalConfiguration provides localized.resources.configuration,
                    LocalLayoutDirection provides if (rtl) LayoutDirection.Rtl else LayoutDirection.Ltr,
                    LocalDensity provides Density(density, scale), LocalCompanionStageClock provides stageClock) {
                    val colors = if (rtl) darkColorScheme(secondaryContainer = Color(0xff203c58),
                        onSecondaryContainer = Color.White) else lightColorScheme(
                        secondaryContainer = Color(0xffc8e7fa), onSecondaryContainer = Color.Black)
                    MaterialTheme(colorScheme = colors) {
                        CompanionHost(model, "habits", Unit, { true },
                            Modifier.size(width.dp, height.dp).testTag("window")) {
                            val current = currentCompanionVisit()
                            SideEffect {
                                if (current != null) visit = current
                                fact = "$title · ${localized.getString(R.string.companion_confirmed)}"
                                pixels = density
                            }
                            Box(Modifier.fillMaxSize().companionBounds(cardUuid = source.uuid)) {
                                // Exercise covers independently of the ordinary occupied rectangles.
                                gap?.let { space ->
                                    Box(Modifier.align(Alignment.TopEnd).size((width - 64).dp, 64.dp)
                                        .companionReceiptCover().testTag("header"))
                                    Box(Modifier.fillMaxWidth().padding(top = (64 + space).dp)
                                        .height((height - footer - 64 - space).dp).companionBounds().testTag("panel"))
                                }
                                Row(Modifier.align(Alignment.BottomCenter).fillMaxWidth().height(footer.dp)
                                    .companionBounds().testTag("footer"), verticalAlignment = Alignment.CenterVertically) {
                                    Box(Modifier.weight(1f)) { CompanionCardStatus(source.uuid, titleClipped = true) }
                                    Box(Modifier.size(48.dp).companionBounds().testTag("next").clickable { taps++ })
                                }
                            }
                        }
                    }
                }
            }
        }
        compose.waitUntil(5_000) {
            compose.onAllNodesWithTag("companion-character", true).fetchSemanticsNodes().size == 1
        }
        compose.mainClock.autoAdvance = false
        update {
            val input = requireNotNull(visit.request(source, title, CompanionActivity.CHECK) {})
            input.admitted()
            input.check(HabitCompletionOutcome(checkChange = CheckFactChange(CheckFactChange.Kind.ADDED, 3)))
            input.finish()
        }
    }

    private fun update(action: () -> Unit) {
        compose.runOnIdle(action)
        compose.mainClock.advanceTimeBy(128)
        compose.waitForIdle()
    }

    private fun textLayout(node: SemanticsNodeInteraction): TextLayoutResult {
        val results = mutableListOf<TextLayoutResult>()
        node.assertIsDisplayed().performSemanticsAction(SemanticsActions.GetTextLayoutResult) { assertTrue(it(results)) }
        val layout = results.single()
        assertFalse("Actual text overflow width=${layout.didOverflowWidth} height=${layout.didOverflowHeight} " +
            "size=${layout.size} constraints=${layout.layoutInput.constraints} " +
            "paragraph=${layout.multiParagraph.width}×${layout.multiParagraph.height} " +
            "lines=${(0 until layout.lineCount).map { layout.getLineLeft(it) to layout.getLineRight(it) }}",
            layout.hasVisualOverflow)
        for (line in 0 until layout.lineCount) assertFalse(layout.isLineEllipsized(line))
        val bounds = node.fetchSemanticsNode().boundsInRoot
        assertTrue("Text clipped by its ancestors", bounds.width >= layout.size.width - 1f &&
            bounds.height >= layout.size.height - 1f)
        return layout
    }

    private fun inBubble(text: String) = compose.onNode(hasText(text) and
        hasAnyAncestor(hasTestTag("companion-bubble")), useUnmergedTree = true)

    // A draw-time guard can hide a measured candidate. Verify ink on each actual line.
    private fun paintedAside(text: String, lines: Int, ink: Color, paper: Color): TextLayoutResult {
        val node = inBubble(text)
        val layout = textLayout(node)
        assertEquals(lines, layout.lineCount)
        val image = node.captureToImage().toPixelMap()
        for (i in 0 until lines) {
            var glyph = false
            var surface = false
            val top = layout.getLineTop(i).roundToInt().coerceAtLeast(0)
            val bottom = layout.getLineBottom(i).roundToInt().coerceAtMost(image.height)
            for (y in top until bottom) for (x in 0 until image.width) {
                val color = image[x, y].toArgb()
                if (color == ink.toArgb()) glyph = true
                if (color == paper.toArgb()) surface = true
            }
            assertTrue("Aside line $i was not drawn", glyph && surface)
        }
        return layout
    }

    private fun readable(scale: Float = 1f): Rect {
        val root = bounds("window")
        val actual = bounds("companion-bubble")
        assertTrue(root.left > 0f && root.top > 0f)
        assertTrue(actual.left >= root.left && actual.top >= root.top &&
            actual.right <= root.right && actual.bottom <= root.bottom)
        assertTrue(actual.width <= (260 * pixels).roundToInt() + 1f)
        for (name in listOf("companion-character", "footer", "next")) {
            assertFalse("Bubble overlaps $name", actual.overlaps(bounds(name)))
        }
        val layout = textLayout(inBubble(fact))
        assertEquals(scale, layout.layoutInput.density.fontScale, 0f)
        assertTrue(layout.lineCount in 1..2)
        textLayout(receipt)
        assertFalse(bubble.fetchSemanticsNode().config.contains(SemanticsProperties.LiveRegion))
        val control = bounds("next")
        assertTrue(control.width >= (48 * pixels).roundToInt() && control.height >= (48 * pixels).roundToInt())
        return actual
    }

    @Test fun shortLinesFitBelowTheOldMinimumAndSurviveResizeWithoutReselection() {
        width = 120
        val line = "我在这里。"
        open(CompanionPosition(0f, 0f), line)
        assertTrue(readable().width <= (120 * pixels).roundToInt())
        paintedAside(line, 1, Color.Black, Color(0xffc8e7fa))
        tag("window").saveCompanionFit("narrow")
        update { width = 330 }
        readable()
        textLayout(inBubble(line))
        tag("window").saveCompanionFit("expanded")
        update { width = 120 }
        readable()
        textLayout(inBubble(line))
        next.performTouchInput { click(center) }
        compose.runOnIdle { assertEquals(1, taps); assertEquals(1, selections) }
        coVerify(exactly = 0) { library.savePosition(any(), any(), any()) }
    }

    @Test fun wideRtlViewportUsesTwoCompleteLinesAtDoubleTextBesideTheSavedActor() {
        width = 600
        val line = "今天的读书笔记收好了咱们下次接着看吧"
        open(CompanionPosition(1f, .3f), line, height = 280, scale = 2f, rtl = true)
        val actual = readable(2f)
        val layout = paintedAside(line, 2, Color.White, Color(0xff203c58))
        tag("window").saveCompanionFit("rtl-double")
        assertEquals(LayoutDirection.Rtl, layout.layoutInput.layoutDirection)
        assertTrue(actual.width > 180 * pixels)
        val viewport = bounds("window")
        assertEquals((600 * pixels).roundToInt().toFloat(), viewport.width, 1f)
        assertEquals(viewport.right, bounds("companion-character").right, 1f)
        next.performTouchInput { click(center) }
        compose.runOnIdle { assertEquals(1, taps) }
    }

    @Test fun aShrinkingGapDropsTheAsideThenOnlyTheBubbleDuringOneButtonPress() {
        val line = "我帮你看着这页。"
        open(CompanionPosition(0f, 0f), line)
        readable()
        textLayout(inBubble(line))
        val target = bounds("next")
        val actor = bounds("companion-character")
        next.performTouchInput { down(center) }
        // The one-line fact fits below the actor, but adding a second line would overlap the panel.
        update { gap = 30 }
        val small = readable()
        for (part in listOf("header", "panel")) assertFalse(small.overlaps(bounds(part)))
        inBubble(line).assertDoesNotExist()
        tag("window").saveCompanionFit("fact-only")
        assertEquals(target, bounds("next"))
        assertEquals(actor, bounds("companion-character"))
        update { gap = 4 }
        bubble.assertDoesNotExist()
        textLayout(receipt)
        assertEquals(target, bounds("next"))
        assertEquals(actor, bounds("companion-character"))
        next.performTouchInput { up() }
        update { gap = null }
        readable()
        textLayout(inBubble(line))
        compose.runOnIdle { assertEquals(1, taps); assertEquals(1, selections) }
    }

    @Test fun longLargeTextSourceKeepsItsDisambiguatingSuffixAndStatusOnTheCard() {
        width = 310
        val title = "晚饭后和家人一起到花园走一圈再读一段睡前故事甲"
        open(CompanionPosition(.5f, 0f), "我在这里。", title, height = 440, scale = 2f, footer = 190)
        bubble.assertDoesNotExist()
        val original = textLayout(receipt)
        assertEquals(fact, original.layoutInput.text.text)
        assertTrue(original.lineCount > 2)
        tag("window").saveCompanionFit("card-only")
        next.performTouchInput { click(center) }
        compose.runOnIdle { assertEquals(1, taps) }
    }
}
