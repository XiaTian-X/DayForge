package com.dayforge.ui.companion

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.dayforge.R
import com.dayforge.data.companion.CompanionLibrary
import com.dayforge.data.companion.CompanionLibraryAccess
import com.dayforge.data.companion.CompanionMode
import com.dayforge.data.companion.CompanionPosition
import com.dayforge.data.local.entity.HabitEntity
import com.dayforge.data.model.HabitSchedule
import com.dayforge.data.model.HabitType
import com.dayforge.data.model.HabitWithStats
import com.dayforge.domain.model.CardColorStyle
import com.dayforge.ui.screens.dashboard.KanbanLayout
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class KanbanCompanionPlacementTest {
    @get:Rule val compose = createComposeRule()

    @Test fun onlyAnUnplacedActorMayUseTheLastFullCornerBelowAnExpandedHeader() {
        val side = Size(64f, 64f)
        for (right in listOf(false, true)) for (reverse in listOf(false, true)) {
            val places = CompanionPlaces()
            val origin = Offset(11.5f, 53.25f)
            val viewport = Rect(origin, Size(192f, 128f))
            val desired = origin + Offset(64f, 0f)
            val header = Rect(origin, Size(192f, 64f))
            val row = Rect(origin + Offset(if (right) 0f else 64f, 64f), Size(128f, 64f))
            places.registerHeader(CompanionHeaderEdge(), header, header)
            for (area in if (reverse) listOf(row, header) else listOf(header, row)) places.occupied[Any()] = area
            fun position(automatic: Boolean = true, allow: Boolean = true) =
                places.resting(viewport, side, desired, 12f, true, automatic, allow)
            assertNull(places.fit(viewport, side, desired))
            assertNull(position(automatic = false))
            assertNull(position(allow = false))
            val expected = origin + Offset(if (right) 128f else 0f, 64f)
            assertEquals(expected, position())
            assertEquals(expected, places.resting(viewport, Size(64.4f, 64.4f), desired, 12f, true, true, true))
            places.drag(desired)
            assertNull(position())
            places.cancelDrag()
            val blocker = Any()
            places.setReceiptCover(blocker, Rect(expected, Size(1f, 1f)))
            assertNull(position())
            places.setReceiptCover(blocker, Rect.Zero)
            places.occupied.clear()
            assertEquals(requireNotNull(position(allow = false)), position())
            val card = CompanionCardInstance("original")
            places.register(card, row, row, name = "Original")
            assertTrue(places.choose(places.choices(viewport, side).single { it.name == "Original" }, viewport, side))
            places.remove(card)
            places.occupied[1] = header
            places.occupied[2] = row
            assertNull(position())
        }
    }

    @Test fun automaticCornerUsesTheMeasuredSpaceAndDoesNotWriteAPreference() {
        val access = mockk<CompanionLibraryAccess> { every { isLive() } returns true }
        val library = mockk<CompanionLibrary>()
        coEvery { library.position(access, "habits") } returns null
        val display = CompanionDisplay(false, { true }, access, CompanionMode.FULL)
        val model = mockk<CompanionDisplayModel>()
        every { model.library } returns library
        every { model.display } returns MutableStateFlow(display)
        compose.setContent {
            MaterialTheme {
                CompanionHost(model, "habits", Unit, { true }, Modifier.size(200.dp, 140.dp).testTag("window")) {
                    Column {
                        Box(Modifier.size(200.dp, 68.dp).testTag("panel").companionBounds())
                        Box(Modifier.size(129.dp, 72.dp).testTag("row").companionBounds())
                    }
                }
            }
        }
        compose.waitUntil(5_000) { compose.onAllNodesWithTag("companion-character", true).fetchSemanticsNodes().size == 1 }
        compose.waitForIdle()
        val actor = compose.onNodeWithTag("companion-character", true).assertIsDisplayed()
            .assertWidthIsEqualTo(64.dp).assertHeightIsEqualTo(64.dp).fetchSemanticsNode().boundsInRoot
        fun bounds(tag: String) = compose.onNodeWithTag(tag, true).fetchSemanticsNode().boundsInRoot
        val viewport = bounds("window")
        assertTrue(actor.left >= bounds("row").right && actor.top >= bounds("panel").bottom)
        assertTrue(actor.right <= viewport.right && actor.bottom <= viewport.bottom)
        coVerify(exactly = 0) { library.savePosition(any(), any(), any()) }
    }

    @Test fun fourScrollingColumnTitlesAndEmptyMessagesKeepTheFullCharacterClear() {
        val access = mockk<CompanionLibraryAccess> { every { isLive() } returns true }
        val library = mockk<CompanionLibrary>()
        // The saved upper-left preference would cover the first header without its measured exclusion.
        coEvery { library.position(access, "habits") } returns CompanionPosition(0f, 0f)
        val display = CompanionDisplay(false, { true }, access, CompanionMode.FULL)
        val model = mockk<CompanionDisplayModel>()
        every { model.library } returns library
        every { model.display } returns MutableStateFlow(display)
        val row = HabitWithStats(HabitEntity(id = 1, name = "Board reading", habitType = HabitType.CHECK_IN,
            iconResId = 1, colorHex = "#476476", schedule = HabitSchedule.Daily), false, 0, null, 0, 0)
        var places: CompanionPlaces? = null
        compose.setContent {
            MaterialTheme {
                CompanionHost(model, "habits", Unit, { true }, Modifier.size(320.dp, 300.dp).testTag("board-window")) {
                    val registry = LocalCompanionPlaces.current
                    SideEffect { places = registry }
                    KanbanLayout(listOf(row), null, CardColorStyle.DEFAULT, emptyMap(), emptySet(),
                        onHabitClick = {}, onDelete = {}, onEdit = {}, onCheckIn = {}, onUndo = { _, _ -> },
                        onIncrement = {}, onDecrement = {}, onTimerStart = { _, _ -> }, onTimerPause = {},
                        onTimerResume = {}, onTimerStop = {}, onRecordMetrics = {}, onMetricClick = {}, onReactivation = {})
                }
            }
        }
        val actor = compose.onNodeWithTag("companion-character", useUnmergedTree = true)
        compose.waitUntil(5_000) { compose.onAllNodesWithTag("companion-character", useUnmergedTree = true).fetchSemanticsNodes().size == 1 }
        val viewport = compose.onNodeWithTag("board-window").fetchSemanticsNode().boundsInRoot
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        fun covers(area: Rect, original: Rect) = area.left <= original.left + 1f && area.top <= original.top + 1f &&
            area.right >= original.right - 1f && area.bottom >= original.bottom - 1f

        fun verify(label: Int, header: Boolean = false) {
            val text = compose.onNodeWithText(context.getString(label), useUnmergedTree = true)
            text.performScrollTo().assertIsDisplayed()
            val original = text.fetchSemanticsNode().boundsInRoot
            val actual = actor.assertIsDisplayed().assertWidthIsEqualTo(64.dp).assertHeightIsEqualTo(64.dp)
                .fetchSemanticsNode().boundsInRoot
            assertFalse(original.isEmpty)
            assertTrue(covers(viewport, actual))
            assertFalse("The character covers the visible text of ${context.getString(label)}", actual.overlaps(original))
            compose.runOnIdle {
                val registry = requireNotNull(places)
                val registered = registry.occupied.values.filter { covers(it, original) }
                assertTrue("The original visible label is missing from the active page's exclusions", registered.isNotEmpty())
                if (header) assertTrue("The label should leave adjacent header whitespace available",
                    registered.any { it.width <= original.width + 1f && it.height <= original.height + 1f })
                // Ask the same overlay solver for this particular collision, even when normal
                // scrolling has moved the label away from the saved upper-left preference.
                val desired = original.center - Offset(actual.width / 2, actual.height / 2)
                val resting = requireNotNull(registry.fit(viewport, actual.size, desired))
                val candidate = Rect(resting, actual.size)
                assertTrue(covers(viewport, candidate))
                assertFalse(candidate.overlaps(original))
            }
        }
        verify(R.string.kanban_column_pending, header = true)
        verify(R.string.kanban_column_completed, header = true)
        verify(R.string.dashboard_empty_completed)
        verify(R.string.dashboard_empty_completed_hint)
        verify(R.string.filter_mode_terminated, header = true)
        verify(R.string.dashboard_empty_terminated)
        verify(R.string.dashboard_empty_terminated_hint)
        verify(R.string.filter_mode_all, header = true)
        verify(R.string.kanban_column_pending, header = true)
    }
}
