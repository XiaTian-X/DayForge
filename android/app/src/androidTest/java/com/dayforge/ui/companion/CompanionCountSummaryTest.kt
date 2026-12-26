package com.dayforge.ui.companion

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.dayforge.data.local.DatabaseEpochPublication
import com.dayforge.data.local.DatabaseObjectSelection
import com.dayforge.data.model.CheckFactChange
import com.dayforge.domain.service.HabitCompletionOutcome
import com.dayforge.ui.CountButtonModel
import io.mockk.every
import io.mockk.mockk
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CompanionCountSummaryTest {
    @get:Rule val compose = createComposeRule()
    private val visit = CompanionVisit(clock = { compose.mainClock.currentTime }) { true }
    private val publication = DatabaseEpochPublication(Any(), { true }, { it(); true }, { it() })
    private val water = DatabaseObjectSelection.habit(11, "water", publication)
    private val pages = DatabaseObjectSelection.habit(12, "pages", publication)
    private val showCard = mutableStateOf(true)
    private val showOverlay = mutableStateOf(false)
    private val slot = CountBubble()

    private fun mount() {
        compose.setContent {
            MaterialTheme {
                CompositionLocalProvider(LocalCompanionPresentation provides visit, LocalCountBubble provides slot) {
                    CompanionReceiptSchedule(visit)
                    Column(Modifier.fillMaxWidth()) {
                        if (showCard.value) CompanionCardStatus(water.uuid)
                        CompanionCardStatus(pages.uuid)
                        val item = visit.current
                        if (showOverlay.value && item != null && item.summary > 1 &&
                            (item.summaryPlace == null || item.summaryPlace == CompanionReceiptPlace.BUBBLE))
                            CountSummaryBubble(visit, item, item.name + " · " + factText(item), Modifier)
                    }
                }
            }
        }
        compose.waitForIdle()
        compose.mainClock.autoAdvance = false
    }

    private fun pair(row: DatabaseObjectSelection, label: String): CompanionAttempt {
        fun add(id: String): CompanionAttempt {
            val item = requireNotNull(visit.request(row, label, CompanionActivity.COUNT, "round") {})
            item.admitted()
            val result = mockk<CountButtonModel> {
                every { commandId } returns id
                every { kind } returns CountButtonModel.Kind.SAVED_ADD
            }
            item.count(result)
            item.finish()
            return item
        }
        add(label + "1")
        return add(label + "2")
    }

    private fun line(uuid: String) = compose.onNodeWithTag("companion-count-summary-$uuid", useUnmergedTree = true)
    private fun advance(ms: Long) {
        // With autoAdvance disabled Android draws after the virtual clock step.
        // Split the same time budget to include the subsequent semantics frame.
        require(ms >= 32L && ms % 16L == 0L)
        val start = compose.mainClock.currentTime
        compose.mainClock.advanceTimeBy(ms - 32L)
        compose.waitForIdle()
        repeat(2) {
            compose.mainClock.advanceTimeByFrame()
            compose.waitForIdle()
        }
        assertEquals(start + ms, compose.mainClock.currentTime)
    }

    @Test fun twoSourcesMatureIndependentlyAndUnreadTimeStartsOnlyWhenTheRowDraws() {
        mount()
        lateinit var a: CompanionAttempt
        lateinit var b: CompanionAttempt
        compose.runOnIdle {
            showCard.value = false
            a = pair(water, "Water")
            b = pair(pages, "Pages")
        }
        advance(608)
        compose.runOnIdle { assertEquals(0, a.summary); assertEquals(0, b.summary) }
        advance(320)
        line(pages.uuid).assertIsDisplayed()
        compose.runOnIdle {
            assertEquals(2, a.summary)
            assertEquals(2, b.summary)
            assertNull(a.summaryDeliveredAt)
            assertEquals(CompanionReceiptPlace.CARD, b.summaryPlace)
        }
        advance(5_504)
        compose.runOnIdle {
            assertNull(visit.cardStatus(pages.uuid))
            assertSame(a, visit.cardStatus(water.uuid))
            showCard.value = true
        }
        advance(128)
        line(water.uuid).assertIsDisplayed()
        compose.runOnIdle { assertEquals(CompanionReceiptPlace.CARD, a.summaryPlace) }
        advance(4_256)
        line(water.uuid).assertIsDisplayed()
        advance(1_024)
        line(water.uuid).assertDoesNotExist()
    }

    @Test fun losingTheFirstDrawBeforeSemanticsTransfersOnlyTheMissingSpeechToTheCard() {
        mount()
        val item = compose.runOnIdle {
            pair(water, "Water")
        }
        compose.runOnIdle { showCard.value = false }
        advance(928)
        compose.runOnIdle {
            assertEquals(2, item.summary)
            // The overlay has been drawn, but the next composition with a live region did not happen.
            item.markSummaryDrawn(CompanionReceiptPlace.BUBBLE)
            assertNull(item.summaryAnnouncementOwner)
            showCard.value = true
        }
        advance(128)
        line(water.uuid).assertIsDisplayed().assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.LiveRegion))
        val owner = compose.runOnIdle {
            showCard.value = false
            requireNotNull(item.summaryAnnouncementOwner)
        }
        advance(80)
        compose.runOnIdle { showCard.value = true }
        advance(80)
        line(water.uuid).assertIsDisplayed().assert(SemanticsMatcher.keyNotDefined(SemanticsProperties.LiveRegion))
        compose.runOnIdle { assertSame(owner, item.summaryAnnouncementOwner) }
    }

    @Test fun checkCardReturnsAsTextOnlyWhenAnotherOperationOwnsTheStage() {
        mount()
        val saved = compose.runOnIdle {
            val a = requireNotNull(visit.request(water, "Water", CompanionActivity.CHECK) {})
            val b = requireNotNull(visit.request(pages, "Pages", CompanionActivity.CHECK) {})
            a.admitted()
            b.admitted()
            a.check(HabitCompletionOutcome(checkChange = CheckFactChange(CheckFactChange.Kind.ADDED, 9)))
            a.finish()
            a
        }
        advance(160)
        val label = "Water · " + androidx.test.platform.app.InstrumentationRegistry.getInstrumentation()
            .targetContext.getString(com.dayforge.R.string.companion_confirmed)
        val row = compose.onNodeWithContentDescription(label, useUnmergedTree = true)
        row.assertIsDisplayed().assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.LiveRegion))
        compose.runOnIdle { showCard.value = false }
        advance(80)
        compose.runOnIdle { showCard.value = true }
        advance(80)
        row.assertIsDisplayed().assert(SemanticsMatcher.keyNotDefined(SemanticsProperties.LiveRegion))
        compose.runOnIdle {
            assertSame(saved, visit.cardStatus(water.uuid))
            assertSame(visit.current, visit.waitingAttempt())
        }
    }

    @Test fun releaseInTheExpiryFrameCannotStrandTheReceiptOrNextDeadline() {
        mount()
        compose.mainClock.advanceTimeBy(4, ignoreFrameDuration = true)
        val item = compose.runOnIdle {
            showCard.value = false
            val a = requireNotNull(visit.request(water, "Water", CompanionActivity.CHECK) {})
            a.admitted()
            a.check(HabitCompletionOutcome(checkChange = CheckFactChange(CheckFactChange.Kind.ADDED, 15)))
            a.finish()
            // Start reading between frame boundaries and take the button out of the schedule.
            visit.endButtonGuard(a)
            a.markReceiptDrawn(CompanionReceiptPlace.CARD)
            a
        }
        compose.mainClock.advanceTimeBy(3_998, ignoreFrameDuration = true)
        compose.runOnIdle {
            assertSame(item, visit.cardStatus(water.uuid))
            visit.touch(true)
        }
        compose.mainClock.advanceTimeBy(4, ignoreFrameDuration = true)
        compose.runOnIdle {
            assertSame(item, visit.cardStatus(water.uuid))
            visit.touch(false)
        }
        advance(96)
        compose.runOnIdle { assertNull(visit.cardStatus(water.uuid)) }
    }

    @Test fun closingAnUnreadResultCannotReleaseOrExtendTheOriginalCheckGuard() {
        mount()
        val saved = compose.runOnIdle {
            showCard.value = false
            val a = requireNotNull(visit.request(water, "Water", CompanionActivity.CHECK) {})
            a.admitted()
            a.check(HabitCompletionOutcome(checkChange = CheckFactChange(CheckFactChange.Kind.ADDED, 11)))
            a.finish()
            a
        }
        advance(256)
        compose.runOnIdle {
            assertNull(saved.deliveredAt)
            visit.expireReceipt(saved)
            assertSame(saved, visit.buttonStatus(water.uuid))
        }
        advance(3_520)
        compose.runOnIdle { assertSame(saved, visit.buttonStatus(water.uuid)) }
        advance(512)
        compose.runOnIdle { assertNull(visit.buttonStatus(water.uuid)) }
    }

    @Test fun losingTheOverlayLeavesReadableTextWithoutASecondLiveRegionOrFreshTimeout() {
        mount()
        val item = compose.runOnIdle {
            showOverlay.value = true
            pair(water, "Water")
        }
        // Let the overlay actually draw at the end of the 700ms aggregation
        // window before evaluating the original card's first-draw fallback.
        advance(688)
        repeat(4) {
            compose.mainClock.advanceTimeByFrame()
            compose.waitForIdle()
        }
        advance(464)
        val live = SemanticsMatcher.keyIsDefined(SemanticsProperties.LiveRegion)
        compose.runOnIdle {
            assertEquals(CompanionReceiptPlace.BUBBLE, item.summaryPlace)
            assertNotNull(item.summaryAnnouncementOwner)
        }
        compose.onAllNodes(live, useUnmergedTree = true).assertCountEquals(1)
        compose.onNodeWithTag("companion-bubble", useUnmergedTree = true).assert(live)
        line(water.uuid).assertDoesNotExist()
        val first = compose.runOnIdle {
            assertEquals(CompanionReceiptPlace.BUBBLE, item.summaryPlace)
            requireNotNull(item.summaryDeliveredAt)
        }
        advance(3_200)
        compose.runOnIdle { showOverlay.value = false }
        advance(128)
        line(water.uuid).assertIsDisplayed().assert(SemanticsMatcher.keyNotDefined(SemanticsProperties.LiveRegion))
        compose.runOnIdle { assertEquals(first, item.summaryDeliveredAt) }
        advance(1_728)
        line(water.uuid).assertDoesNotExist()
        compose.runOnIdle { assertNull(visit.current) }
    }
}
