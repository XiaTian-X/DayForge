package com.dayforge.ui.companion

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.AccessibilityManager
import androidx.compose.ui.platform.LocalAccessibilityManager
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.dayforge.R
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
import java.util.UUID
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Measures the production host's use of a synthetic platform recommendation on the test Activity. */
@RunWith(AndroidJUnit4::class)
class CompanionAccessibleTimeoutTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private data class Request(val original: Long, val icons: Boolean, val text: Boolean, val controls: Boolean)
    private val calls = mutableListOf<Request>()
    private val extended = 10_000L
    private val recommendation = object : AccessibilityManager {
        override fun calculateRecommendedTimeoutMillis(originalTimeoutMillis: Long, containsIcons: Boolean,
            containsText: Boolean, containsControls: Boolean): Long {
            calls += Request(originalTimeoutMillis, containsIcons, containsText, containsControls)
            return extended
        }
    }
    private val authorized = mutableStateOf(true)
    private val publication = DatabaseEpochPublication(Any(), { authorized.value }, { work ->
        if (authorized.value) { work(); true } else false
    }, { it() })
    private val source = DatabaseObjectSelection.habit(1, UUID.randomUUID().toString(), publication)
    private val other = DatabaseObjectSelection.habit(2, UUID.randomUUID().toString(), publication)
    private val name = "Reading"
    private var visit: CompanionVisit? = null
    private var inspected = 0

    private fun mount() {
        val access = mockk<CompanionLibraryAccess> { every { isLive() } answers { authorized.value } }
        val library = mockk<CompanionLibrary> { coEvery { position(access, "habits") } returns null }
        val state = CompanionDisplay(false, { authorized.value }, access, CompanionMode.FULL)
        val model = mockk<CompanionDisplayModel>()
        every { model.library } returns library
        every { model.display } returns MutableStateFlow(state)
        compose.setContent {
            CompositionLocalProvider(LocalAccessibilityManager provides recommendation) {
                MaterialTheme {
                    CompanionHost(model, "habits", source, { true }, Modifier.fillMaxSize()) {
                        val active = currentCompanionVisit()
                        SideEffect { visit = active }
                        Box(Modifier.fillMaxSize()) {
                            Box(Modifier.align(Alignment.TopEnd)) { CompanionProblems() }
                            Column(Modifier.align(Alignment.BottomCenter).fillMaxWidth()) {
                                for ((item, title) in listOf(source to name, other to "Stretch")) {
                                    Column(Modifier.fillMaxWidth().companionBounds(item.uuid)) {
                                        Text(title)
                                        CompanionCardStatus(item.uuid)
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
        compose.waitUntil(5_000) { compose.onAllNodesWithTag("companion-character").fetchSemanticsNodes().size == 1 }
        compose.mainClock.autoAdvance = false
    }

    private fun begin() = compose.runOnIdle {
        requireNotNull(visit?.request(source, name, CompanionActivity.CHECK) { inspected++ }).also { it.admitted() }
    }
    private fun named(res: Int) = "$name · ${compose.activity.getString(res)}"
    private fun card(res: Int) = compose.onNodeWithContentDescription(named(res), useUnmergedTree = true)

    private fun aside(res: Int) = compose.onNode(hasText(compose.activity.getString(res)) and
        hasAnyAncestor(hasTestTag("companion-bubble")), useUnmergedTree = true)

    @Test(timeout = 150_000) fun writingWaitsForItsFactAndSavedTextUsesTheRecommendedDuration() {
        mount()
        val attempt = begin()
        compose.mainClock.advanceTimeBy(4_224)
        card(R.string.companion_recording).assertIsDisplayed()
        aside(R.string.companion_working).assertIsDisplayed()
        card(R.string.companion_confirmed).assertDoesNotExist()
        compose.runOnIdle {
            assertTrue("A pending write is not a timed success", calls.isEmpty())
            attempt.check(HabitCompletionOutcome(checkChange = CheckFactChange(CheckFactChange.Kind.ADDED, 1)))
            attempt.finish()
        }
        compose.mainClock.advanceTimeBy(64)
        card(R.string.companion_confirmed).assertIsDisplayed()
        compose.runOnIdle { assertEquals(listOf(Request(4_000, false, true, false)), calls) }
        compose.mainClock.advanceTimeBy(4_224)
        card(R.string.companion_confirmed).assertIsDisplayed()
        aside(R.string.companion_check_saved).assertIsDisplayed()
        compose.mainClock.advanceTimeBy(5_504)
        card(R.string.companion_confirmed).assertIsDisplayed()
        compose.mainClock.advanceTimeBy(512)
        card(R.string.companion_confirmed).assertDoesNotExist()
        aside(R.string.companion_check_saved).assertDoesNotExist()
        compose.runOnIdle { assertNull(visit?.current); assertEquals(0, inspected) }
    }

    @Test(timeout = 150_000) fun aNecessaryReviewOutlivesTheRecommendationAndRejectsItsRevokedAction() {
        mount()
        val attempt = begin()
        compose.runOnIdle {
            attempt.check(HabitCompletionOutcome(rejectedBeforeWrite = true))
            attempt.finish()
        }
        compose.mainClock.advanceTimeBy(extended + 1_000)
        card(R.string.companion_not_recorded).assertIsDisplayed()
        compose.runOnIdle {
            assertTrue("No dismiss timer for an outstanding problem", calls.isEmpty())
            val saved = requireNotNull(visit?.request(other, "Stretch", CompanionActivity.CHECK) { fail("Wrong source") })
            saved.admitted()
            saved.check(HabitCompletionOutcome(checkChange = CheckFactChange(CheckFactChange.Kind.ADDED, 2)))
            saved.finish()
        }
        compose.mainClock.advanceTimeBy(64)
        compose.runOnIdle { assertEquals(listOf(Request(4_000, false, true, false)), calls) }
        compose.mainClock.advanceTimeBy(extended + 512)
        compose.runOnIdle { assertNull(visit?.current); assertSame(attempt, requireNotNull(visit).problems.single()) }
        compose.mainClock.autoAdvance = true
        val review = compose.activity.getString(R.string.companion_problems, 1)
        compose.onNodeWithText(review).assertIsDisplayed().performClick()
        val action = "${named(R.string.companion_not_recorded)} · ${compose.activity.getString(R.string.companion_inspect)}"
        compose.onNodeWithText(action).assertIsDisplayed().performClick()
        compose.runOnIdle {
            assertEquals(1, inspected)
            authorized.value = false
            attempt.inspect()
            assertEquals("The original action must lose authority immediately", 1, inspected)
        }
        compose.onNodeWithText(review).assertDoesNotExist()
        card(R.string.companion_not_recorded).assertDoesNotExist()
    }
}
