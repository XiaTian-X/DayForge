package com.dayforge.ui.companion

import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.platform.LocalAccessibilityManager
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.dayforge.R
import com.dayforge.data.local.DatabaseEpochPublication
import com.dayforge.data.local.DatabaseObjectSelection
import com.dayforge.data.model.CheckFactChange
import com.dayforge.domain.service.HabitCompletionOutcome
import com.dayforge.ui.CountButtonModel
import io.mockk.every
import io.mockk.mockk
import java.util.UUID
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Exercise actual Compose drawing, clipping, focus and pointer dispatch with controlled deliveries. */
@RunWith(AndroidJUnit4::class)
class CompanionResultHeaderTest {
    @get:Rule val compose = createComposeRule()
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val publication = DatabaseEpochPublication(Any(), { true }, { it(); true }, { it() })
    private val stretch = DatabaseObjectSelection.habit(1, UUID.randomUUID().toString(), publication)
    private val water = DatabaseObjectSelection.habit(2, UUID.randomUUID().toString(), publication)
    private val pages = DatabaseObjectSelection.habit(3, UUID.randomUUID().toString(), publication)
    private var now = 1_000L
    private val visit = CompanionVisit(clock = { now }) { true }
    private val places = CompanionPlaces()
    private fun tag(value: String) = compose.onNodeWithTag(value, useUnmergedTree = true)
    private fun saved(name: String) = "$name · " + context.getString(R.string.companion_confirmed)
    private fun header(text: String) = compose.onNode(
        hasTestTag("companion-header-receipt") and hasContentDescription(text), useUnmergedTree = true)
    private fun singleAnnouncement(text: String) {
        compose.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.LiveRegion) and
            hasContentDescription(text), useUnmergedTree = true).assertCountEquals(1)
    }

    private fun show(width: Dp = 320.dp, scheduled: Boolean = false, bubble: CountBubble? = null,
        fontScale: Float? = null, cards: @Composable () -> Unit = {}) {
        compose.setContent {
            MaterialTheme {
                val density = LocalDensity.current
                CompositionLocalProvider(LocalCompanionPresentation provides visit,
                    LocalDensity provides (fontScale?.let { Density(density.density, it) } ?: density),
                    LocalCompanionInquiry provides visit, LocalCompanionPlaces provides places,
                    LocalCountBubble provides bubble) {
                    Column(Modifier.width(width).fillMaxHeight().watchCompanionTouches(visit).testTag("page")) {
                        if (scheduled) CompositionLocalProvider(LocalAccessibilityManager provides null) {
                            CompanionReceiptSchedule(visit)
                        }
                        CompanionReceiptTopBar { CompanionInProgressButton(reserveHeight = true) }
                        cards()
                    }
                }
            }
        }
    }

    private fun begin(row: DatabaseObjectSelection, name: String, type: CompanionActivity = CompanionActivity.CHECK) =
        requireNotNull(visit.request(row, name, type) { fail("No history or retry from a receipt") })
            .also { it.admitted() }

    private fun CompanionAttempt.save(id: Long) {
        check(HabitCompletionOutcome(checkChange = CheckFactChange(CheckFactChange.Kind.ADDED, id)))
        finish()
    }

    private fun CompanionAttempt.countResult(outcome: CountButtonModel.Kind = CountButtonModel.Kind.SAVED_ADD) {
        val command = UUID.randomUUID().toString()
        count(mockk<CountButtonModel> {
            every { commandId } returns command
            every { kind } returns outcome
        })
        finish()
    }

    @Test fun reverseDeliveryOnOneFrameKeepsBothOffscreenOriginalsAndIndependentExpiry() {
        show()
        val (a, b) = compose.runOnIdle {
            val first = begin(stretch, "Stretch")
            val second = begin(water, "Water")
            second.save(2)
            first.save(1)
            assertSame(second, visit.current)
            first to second
        }
        for (label in listOf(saved("Stretch"), saved("Water"))) {
            header(label).assertIsDisplayed()
            singleAnnouncement(label)
        }
        val original = header(saved("Water")).fetchSemanticsNode().id
        compose.runOnIdle {
            assertEquals(CompanionReceiptPlace.HEADER, a.receiptPlace)
            assertEquals(CompanionReceiptPlace.HEADER, b.receiptPlace)
            assertSame(b, visit.current)
            visit.expireReceipt(a)
        }
        header(saved("Stretch")).assertDoesNotExist()
        assertEquals(original, header(saved("Water")).fetchSemanticsNode().id)
        compose.runOnIdle { visit.leave() }
        header(saved("Water")).assertDoesNotExist()
    }

    @Test fun aVisibleCardEdgeWithoutACompleteStatusStillNeedsTheNamedHeader() {
        show {
            Box(Modifier.fillMaxWidth().height(24.dp).clipToBounds().companionBounds(cardUuid = stretch.uuid)) {
                Box(Modifier.offset(y = 20.dp)) { CompanionCardStatus(stretch.uuid) }
            }
        }
        val a = compose.runOnIdle { begin(stretch, "Stretch").also { it.save(1) } }
        header(saved("Stretch")).assertIsDisplayed()
        singleAnnouncement(saved("Stretch"))
        compose.runOnIdle {
            assertTrue(places.hasVisibleCard(stretch.uuid))
            assertEquals(CompanionReceiptPlace.HEADER, a.receiptPlace)
        }
    }

    @Test fun anOffscreenResultCannotDisplaceTheHeldAskOrStealItsAnswer() {
        show { CompanionCardInquiry(stretch.uuid) }
        val (a, b) = compose.runOnIdle { begin(stretch, "Stretch") to begin(water, "Water") }
        val page = tag("page")
        val ask = tag("companion-ask-${stretch.uuid}")
        val center = ask.fetchSemanticsNode().boundsInRoot.center
        val target = center - page.fetchSemanticsNode().boundsInRoot.topLeft
        page.performTouchInput { down(target) }
        compose.runOnIdle {
            assertTrue(visit.touching)
            b.save(2)
        }
        assertEquals(center, ask.fetchSemanticsNode().boundsInRoot.center)
        header(saved("Water")).assertDoesNotExist()
        page.performTouchInput { up() }
        val answer = tag("companion-answer-${stretch.uuid}")
        answer.assertContentDescriptionEquals("Stretch · " + context.getString(R.string.companion_recording))
        header(saved("Water")).assertIsDisplayed()
        val node = answer.fetchSemanticsNode()
        val id = node.id
        val position = node.boundsInRoot.center
        compose.runOnIdle {
            assertSame(a, visit.activeAnswer()?.attempt)
            visit.expireReceipt(b)
        }
        assertEquals(id, answer.fetchSemanticsNode().id)
        assertEquals(position, answer.fetchSemanticsNode().boundsInRoot.center)
        compose.runOnIdle { a.save(1) }
        answer.assertContentDescriptionEquals(saved("Stretch"))
        singleAnnouncement(saved("Stretch"))
        compose.runOnIdle { assertEquals(CompanionReceiptPlace.ANSWER, a.receiptPlace) }
        tag("companion-close-${stretch.uuid}").performClick()
        header(saved("Stretch")).assertDoesNotExist()
    }

    @Test fun anOlderRequestAdmittedAfterTheQuestionCannotMoveTheOpenAnswer() {
        show { CompanionCardInquiry(stretch.uuid) }
        val (first, late) = compose.runOnIdle {
            begin(stretch, "Stretch") to requireNotNull(visit.request(water, "Water", CompanionActivity.CHECK) {})
        }
        val ask = tag("companion-ask-${stretch.uuid}")
        ask.performClick()
        val answer = tag("companion-answer-${stretch.uuid}")
        val question = ask.fetchSemanticsNode()
        val original = answer.fetchSemanticsNode()
        val focus = question.config.getOrNull(SemanticsProperties.Focused)
        val bounds = original.boundsInRoot
        fun unchanged() {
            assertEquals(question.id, ask.fetchSemanticsNode().id)
            assertEquals(focus, ask.fetchSemanticsNode().config.getOrNull(SemanticsProperties.Focused))
            assertEquals(original.id, answer.fetchSemanticsNode().id)
            assertEquals(bounds, answer.fetchSemanticsNode().boundsInRoot)
            answer.assertContentDescriptionEquals("Stretch · " + context.getString(R.string.companion_recording))
            compose.runOnIdle { assertSame(first, visit.activeAnswer()?.attempt) }
        }
        compose.runOnIdle { late.admitted() }
        unchanged()
        compose.runOnIdle { late.save(2) }
        header(saved("Water")).assertIsDisplayed()
        unchanged()
        compose.runOnIdle { visit.expireReceipt(late) }
        unchanged()
    }

    @Test fun aTimerAnswerKeepsItsPlaceWhenAnEarlierGestureHasNotYetBeenAdmitted() {
        show { CompanionCardInquiry(stretch.uuid) }
        val late = compose.runOnIdle {
            visit.updateTimer(CompanionTimer(stretch.uuid, "one-timer", "Reading", false, publication))
            requireNotNull(visit.request(water, "Water", CompanionActivity.CHECK) {})
        }
        val ask = tag("companion-ask-${stretch.uuid}")
        ask.performClick()
        val answer = tag("companion-answer-${stretch.uuid}")
        val before = answer.fetchSemanticsNode()
        val bounds = before.boundsInRoot
        val focus = ask.fetchSemanticsNode().config.getOrNull(SemanticsProperties.Focused)
        fun stillReading() {
            assertEquals(before.id, answer.fetchSemanticsNode().id)
            assertEquals(bounds, answer.fetchSemanticsNode().boundsInRoot)
            assertEquals(focus, ask.fetchSemanticsNode().config.getOrNull(SemanticsProperties.Focused))
            compose.runOnIdle { assertEquals("one-timer", visit.activeAnswer()?.key) }
        }
        compose.runOnIdle { late.admitted(); assertFalse(visit.awaitingSource) }
        stillReading()
        compose.runOnIdle { late.save(2) }
        header(saved("Water")).assertIsDisplayed()
        stillReading()
        compose.runOnIdle { visit.expireReceipt(late) }
        stillReading()
    }

    @Test fun aRejectedGestureFromTheOldVisitCannotConsumeANewHintOrLeaveABlankRow() {
        show {
            Spacer(Modifier.size(1.dp).testTag("content-top"))
            CompanionCardInquiry(stretch.uuid)
        }
        val originalTop = tag("content-top").fetchSemanticsNode().boundsInRoot.top
        compose.runOnIdle {
            val obsolete = requireNotNull(visit.request(water, "Water", CompanionActivity.COUNT) {})
            visit.obscure()
            visit.updateTimer(CompanionTimer(stretch.uuid, "one-timer", "Reading", false, publication))
            val refused = requireNotNull(visit.request(water, "Water", CompanionActivity.CHECK) {})
            obsolete.endSourceCheck()
            assertTrue(visit.awaitingSource)
            val other = requireNotNull(visit.request(pages, "Pages", CompanionActivity.COUNT) {})
            refused.endSourceCheck()
            refused.endSourceCheck()
            assertTrue(visit.awaitingSource)
            other.endSourceCheck()
            assertFalse(visit.awaitingSource)
        }
        tag("companion-ask-${stretch.uuid}").performClick()
        tag("companion-answer-${stretch.uuid}").assertIsDisplayed()
        assertEquals(originalTop, tag("content-top").fetchSemanticsNode().boundsInRoot.top, 0f)
    }

    @Test fun cancellationReleasesTheHeaderWithoutInvokingThePressedControl() {
        show { CompanionCardInquiry(stretch.uuid) }
        val (_, b) = compose.runOnIdle { begin(stretch, "Stretch") to begin(water, "Water") }
        val ask = tag("companion-ask-${stretch.uuid}")
        val point = ask.fetchSemanticsNode().boundsInRoot.center
        ask.performTouchInput { down(center) }
        compose.runOnIdle { b.save(2) }
        assertEquals(point, ask.fetchSemanticsNode().boundsInRoot.center)
        ask.performTouchInput { cancel() }
        header(saved("Water")).assertIsDisplayed()
        compose.runOnIdle {
            assertFalse(visit.touching)
            assertNull(visit.question)
        }
    }

    @Test fun shortDashboardKeepsTimerAnswerAndReadsEveryOffscreenResultAtDoubleTextSize() =
        shortHeader(64.dp)

    @Test fun shortGoalsKeepsTimerAnswerAndReadsEveryOffscreenResultAtDoubleTextSize() =
        shortHeader(48.dp)

    /** The Mi 6 split window leaves the page 159dp above its bottom navigation.
     * Match each page's fixed controls and floating action, with three absent cards. */
    private fun shortHeader(actionsHeight: Dp) {
        var available by mutableStateOf(159.dp)
        compose.setContent {
            MaterialTheme {
                val density = LocalDensity.current
                CompositionLocalProvider(LocalCompanionPresentation provides visit,
                    LocalCompanionInquiry provides visit, LocalCompanionPlaces provides places,
                    LocalDensity provides Density(density.density, 2f)) {
                    Box(Modifier.width(360.dp).height(available).watchCompanionTouches(visit).testTag("short-page")) {
                        Column {
                            CompanionReceiptTopBar {
                                Box(Modifier.fillMaxWidth().height(actionsHeight)) {
                                    CompanionInProgressButton(reserveHeight = true)
                                }
                            }
                        }
                        androidx.compose.material3.FloatingActionButton(
                            onClick = { fail("The floating action covered the intended control") },
                            modifier = Modifier.align(Alignment.BottomEnd).padding(16.dp).size(56.dp)
                                .companionReceiptCover().testTag("page-add")
                        ) {}
                    }
                }
            }
        }
        val reading = UUID.randomUUID().toString()
        val timer = CompanionTimer(reading, "original-session", "Read", false, publication)
        val names = listOf("Track stretching", "Track drinking", "Track chapters")
        val inputs = compose.runOnIdle {
            visit.updateTimer(timer)
            listOf(stretch, water, pages).mapIndexed { i, row -> begin(row, names[i]) }
        }
        tag("companion-in-progress").performTouchInput { click(center) }
        val ask = tag("companion-list-ask-$reading")
        ask.assertIsDisplayed().performTouchInput { click(center) }
        val answer = tag("companion-list-answer-$reading")
        val close = tag("companion-list-close-$reading")
        val add = tag("page-add").fetchSemanticsNode().boundsInRoot
        close.performScrollTo().assertIsDisplayed().assertHeightIsAtLeast(48.dp)
        assertTrue(close.fetchSemanticsNode().boundsInRoot.right <= add.left)
        val before = answer.assertIsDisplayed().fetchSemanticsNode()
        val original = before.boundsInRoot
        val focus = ask.fetchSemanticsNode().config.getOrNull(SemanticsProperties.Focused)
        compose.runOnIdle { inputs.forEachIndexed { i, value -> value.save(200L + i) } }
        compose.mainClock.advanceTimeBy(128L)
        assertEquals(before.id, answer.fetchSemanticsNode().id)
        assertEquals(original, answer.fetchSemanticsNode().boundsInRoot)
        assertEquals(focus, ask.fetchSemanticsNode().config.getOrNull(SemanticsProperties.Focused))
        val toggle = tag("companion-results")
        val page = tag("short-page")
        val viewport = compose.onNode(SemanticsMatcher.keyIsDefined(SemanticsProperties.VerticalScrollAxisRange) and
            hasAnyDescendant(hasTestTag("companion-results")), useUnmergedTree = true)
        val scroll = viewport.fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange]
        fun holdThroughUpdate(next: CompanionTimer?, fact: Int, release: Boolean) {
            val held = toggle.performScrollTo().assertIsDisplayed().assertHeightIsAtLeast(48.dp).fetchSemanticsNode()
            val bounds = held.boundsInRoot
            assertTrue(bounds.right <= add.left)
            val point = bounds.center - page.fetchSemanticsNode().boundsInRoot.topLeft
            val offset = scroll.value()
            assertTrue(offset > 0f)
            val toggleFocus = held.config.getOrNull(SemanticsProperties.Focused)
            val askFocus = ask.fetchSemanticsNode().config.getOrNull(SemanticsProperties.Focused)
            page.performTouchInput { down(point) }
            compose.runOnIdle {
                assertTrue(visit.touching)
                visit.updateTimer(next)
            }
            compose.mainClock.advanceTimeBy(256L)
            val named = "Read · " + context.getString(fact)
            answer.assertContentDescriptionEquals(named)
            singleAnnouncement(named)
            assertEquals(before.id, answer.fetchSemanticsNode().id)
            assertEquals(askFocus, ask.fetchSemanticsNode().config.getOrNull(SemanticsProperties.Focused))
            val after = toggle.fetchSemanticsNode()
            assertEquals(toggleFocus, after.config.getOrNull(SemanticsProperties.Focused))
            assertEquals(held.id, after.id)
            assertEquals(bounds, after.boundsInRoot)
            assertEquals(offset, scroll.value(), 0f)
            page.performTouchInput { if (release) up() else cancel() }
            compose.runOnIdle { assertFalse(visit.touching) }
            val title = if (release) R.string.companion_results_hide else R.string.companion_results_view
            toggle.assertContentDescriptionEquals(context.getString(title, 3))
        }
        holdThroughUpdate(timer.copy(paused = true), R.string.companion_resting, release = false)
        holdThroughUpdate(null, R.string.companion_timer_verifying, release = true)
        // Even an explicit collapse cannot retire facts hidden behind the toggle.
        toggle.performScrollTo().performTouchInput { click(center) }
        compose.runOnIdle {
            assertEquals("original-session", visit.activeAnswer()?.key)
            assertEquals(3, visit.receipts().size)
            inputs.forEach { assertNull(it.deliveredAt) }
        }
        toggle.performTouchInput { click(center) }
        val step = viewport.fetchSemanticsNode().boundsInRoot.height / 3f
        assertTrue(step > 0f && scroll.maxValue() > scroll.value())
        var count = 0
        while (scroll.value() + 1f < scroll.maxValue() && count++ < 80) {
            val old = scroll.value()
            viewport.performSemanticsAction(SemanticsActions.ScrollBy) { move -> move(0f, step) }
            compose.waitForIdle()
            assertTrue(scroll.value() > old)
        }
        assertTrue(scroll.value() + 1f >= scroll.maxValue())
        names.forEach { singleAnnouncement(saved(it)) }
        // An offscreen question may update while the reader is still at the final result.
        compose.runOnIdle { visit.updateTimer(timer) }
        compose.mainClock.advanceTimeBy(256L)
        answer.assertContentDescriptionEquals("Read · " + context.getString(R.string.companion_focusing))
        assertTrue(scroll.value() > 0f && scroll.value() + 1f >= scroll.maxValue())
        compose.runOnIdle {
            inputs.forEach {
                assertEquals(CompanionReceiptPlace.HEADER, it.receiptPlace)
                assertEquals(now, it.deliveredAt)
            }
            available = 360.dp
        }
        assertEquals(before.id, answer.fetchSemanticsNode().id)
        compose.runOnIdle { available = 159.dp }
        assertEquals(before.id, answer.fetchSemanticsNode().id)
        toggle.performScrollTo().performTouchInput { click(center) }
        toggle.assertDoesNotExist()
        compose.runOnIdle {
            assertTrue(visit.receipts().isEmpty())
            assertEquals("original-session", visit.activeAnswer()?.key)
        }
        close.performScrollTo().assertIsDisplayed().performTouchInput { click(center) }
        compose.runOnIdle {
            assertNull(visit.activeAnswer())
            assertEquals("original-session", visit.inProgress().single().key)
        }
    }

    @Test fun threeOffscreenResultsStayUnreadUntilExpandedAndCanBeDismissedTogether() {
        show()
        val items = compose.runOnIdle {
            val inputs = listOf(begin(stretch, "Stretch"), begin(water, "Water"), begin(pages, "Pages"))
            inputs.forEachIndexed { index, item -> item.save(index + 1L) }
            inputs
        }
        val button = tag("companion-results")
        button.assertContentDescriptionEquals(context.getString(R.string.companion_results_view, 3))
        tag("companion-header-receipt").assertDoesNotExist()
        compose.runOnIdle {
            now += 20_000
            for (item in items) {
                assertTrue(item.headerClaimed)
                assertNull(item.deliveredAt)
            }
        }
        button.performClick()
        for (name in listOf("Stretch", "Water", "Pages")) {
            header(saved(name)).assertIsDisplayed()
            singleAnnouncement(saved(name))
        }
        compose.runOnIdle { items.forEach { assertEquals(now, it.deliveredAt) } }
        button.assertContentDescriptionEquals(context.getString(R.string.companion_results_hide, 3)).performClick()
        button.assertDoesNotExist()
        compose.runOnIdle { assertTrue(visit.receipts().isEmpty()) }
    }

    @Test fun heldResultsButtonKeepsItsIdentityWhenTwoPreviouslyDrawnRowsExpire() {
        show(scheduled = true)
        compose.runOnIdle {
            begin(stretch, "Stretch").save(1)
            begin(water, "Water").save(2)
        }
        header(saved("Stretch")).assertIsDisplayed()
        header(saved("Water")).assertIsDisplayed()
        val last = compose.runOnIdle {
            assertTrue(visit.receipts().all { it.deliveredAt == now })
            begin(pages, "Pages").also { it.save(3) }
        }
        val button = tag("companion-results")
        val title = context.getString(R.string.companion_results_view, 3)
        button.assertContentDescriptionEquals(title)
        val held = button.fetchSemanticsNode()
        val center = held.boundsInRoot.center
        val page = tag("page")
        val point = center - page.fetchSemanticsNode().boundsInRoot.topLeft
        page.performTouchInput { down(point) }
        compose.runOnIdle {
            assertTrue(visit.touching)
            assertNull(last.deliveredAt)
            now += 4_256L
        }
        compose.mainClock.advanceTimeBy(4_256L)
        button.assertContentDescriptionEquals(title)
        assertEquals(held.id, button.fetchSemanticsNode().id)
        assertEquals(center, button.fetchSemanticsNode().boundsInRoot.center)
        page.performTouchInput { up() }
        compose.mainClock.advanceTimeBy(256L)
        button.assertContentDescriptionEquals(context.getString(R.string.companion_results_hide, 1))
        header(saved("Pages")).assertIsDisplayed()
        singleAnnouncement(saved("Pages"))
        compose.runOnIdle {
            assertFalse(visit.touching)
            assertSame(last, visit.receipts().single())
            assertEquals(now, last.deliveredAt)
        }
    }

    @Test fun heldButtonSurvivesSourceReplacementButCannotDismissTheNewFact() {
        show()
        compose.runOnIdle {
            begin(stretch, "Stretch").save(1)
            begin(water, "Water").save(2)
            begin(pages, "Pages").save(3)
        }
        val button = tag("companion-results")
        val page = tag("page")
        fun holdAndReplace(row: DatabaseObjectSelection, old: String, replacement: String, id: Long) {
            val before = button.fetchSemanticsNode()
            val bounds = before.boundsInRoot
            val point = bounds.center - page.fetchSemanticsNode().boundsInRoot.topLeft
            page.performTouchInput { down(point) }
            compose.runOnIdle {
                assertTrue(visit.touching)
                begin(row, replacement).save(id)
            }
            header(saved(old)).assertDoesNotExist()
            header(saved(replacement)).assertDoesNotExist()
            assertEquals(before.id, button.fetchSemanticsNode().id)
            assertEquals(bounds, button.fetchSemanticsNode().boundsInRoot)
        }
        holdAndReplace(stretch, "Stretch", "Run", 4)
        button.assertContentDescriptionEquals(context.getString(R.string.companion_results_view, 2))
        page.performTouchInput { cancel() }
        button.assertContentDescriptionEquals(context.getString(R.string.companion_results_view, 3))
        button.performClick()
        header(saved("Run")).assertIsDisplayed()
        header(saved("Water")).assertIsDisplayed()
        holdAndReplace(water, "Water", "Tea", 5)
        button.assertContentDescriptionEquals(context.getString(R.string.companion_results_hide, 2))
        page.performTouchInput { up() }
        header(saved("Tea")).assertIsDisplayed()
        singleAnnouncement(saved("Tea"))
        compose.runOnIdle { assertEquals("Tea", visit.receipts().single().name) }
    }

    @Test fun aCheckUndoCannotReplaceAnOpenNoChangeReplyOrAnnounceItAgainOnTransfer() {
        var onCard by mutableStateOf(true)
        show { if (onCard) CompanionCardInquiry(water.uuid) }
        val (a, b) = compose.runOnIdle { begin(stretch, "Stretch") to begin(water, "Water") }
        val ask = tag("companion-ask-${water.uuid}")
        ask.performClick()
        val answer = tag("companion-answer-${water.uuid}")
        val button = ask.fetchSemanticsNode()
        val response = answer.fetchSemanticsNode()
        val center = response.boundsInRoot.center
        compose.runOnIdle {
            a.removing()
            a.check(HabitCompletionOutcome(checkChange = CheckFactChange(CheckFactChange.Kind.REMOVED, 41)))
            a.finish()
        }
        val undone = "Stretch · " + context.getString(R.string.companion_removed)
        header(undone).assertIsDisplayed()
        singleAnnouncement(undone)
        header(saved("Stretch")).assertDoesNotExist()
        assertEquals(button.id, ask.fetchSemanticsNode().id)
        assertEquals(response.id, answer.fetchSemanticsNode().id)
        assertEquals(center, answer.fetchSemanticsNode().boundsInRoot.center)
        compose.runOnIdle {
            assertSame(b, visit.activeAnswer()?.attempt)
            b.check(HabitCompletionOutcome(checkChange = CheckFactChange(CheckFactChange.Kind.NO_CHANGE, null)))
            b.finish()
        }
        val unchanged = "Water · " + context.getString(R.string.companion_unchanged)
        answer.assertContentDescriptionEquals(unchanged)
        singleAnnouncement(unchanged)
        header(unchanged).assertDoesNotExist()
        compose.runOnIdle {
            assertEquals(CompanionReceiptPlace.ANSWER, b.receiptPlace)
            assertEquals(CompanionReceiptPlace.HEADER, a.receiptPlace)
            onCard = false
        }
        val moved = tag("companion-list-answer-${water.uuid}")
        moved.assertContentDescriptionEquals(unchanged)
        compose.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.LiveRegion) and
            hasContentDescription(unchanged), useUnmergedTree = true).assertCountEquals(0)
        tag("companion-list-ask-${water.uuid}").performScrollTo().performClick()
        singleAnnouncement(unchanged)
        header(undone).assertIsDisplayed()
    }

    @Test fun countUndoAndNoEffectHaveDirectionsWithoutAnySummaryDeadline() {
        show()
        val (a, b) = compose.runOnIdle {
            val first = begin(stretch, "Stretch", CompanionActivity.COUNT)
            val second = begin(water, "Water", CompanionActivity.COUNT)
            second.countResult(CountButtonModel.Kind.NO_EFFECT)
            first.countResult(CountButtonModel.Kind.SAVED_UNDO)
            first to second
        }
        val undone = "Stretch · " + context.getString(R.string.companion_removed)
        val unchanged = "Water · " + context.getString(R.string.companion_no_change)
        header(undone).assertIsDisplayed()
        header(unchanged).assertIsDisplayed()
        singleAnnouncement(undone)
        singleAnnouncement(unchanged)
        compose.runOnIdle {
            for (attempt in listOf(a, b)) {
                assertEquals(0, attempt.summary)
                assertEquals(CompanionReceiptPlace.HEADER, attempt.receiptPlace)
                assertNull(attempt.summaryDeliveredAt)
            }
        }
    }

    @Test fun samePrefixInANarrowHeaderCanBeExpandedToTheExactNames() {
        val first = "Read another chapter of the travel diary before lunch"
        val second = "Read another chapter of the travel diary after lunch"
        show(176.dp)
        compose.runOnIdle {
            begin(stretch, first).save(1)
            begin(water, second).save(2)
        }
        tag("companion-results").assertIsDisplayed().performClick()
        header(saved(first)).performScrollTo().assertIsDisplayed()
        header(saved(second)).performScrollTo().assertIsDisplayed()
    }

    @Test fun aTallNamedCountIsHeardOnceAndOnlyStartsItsClockAfterContinuousScrolling() {
        val name = "每天专注阅读二十五分钟".repeat(5)
        show(width = 176.dp, fontScale = 2f)
        val item = compose.runOnIdle {
            begin(water, name, CompanionActivity.COUNT).countResult()
            val latest = begin(water, name, CompanionActivity.COUNT)
            latest.countResult()
            now += 700
            visit.announceCount(latest)
            latest
        }
        val label = "$name · " + context.resources.getQuantityString(R.plurals.companion_count_entries, 2, 2)
        tag("companion-results").performClick()
        val panel = compose.onNode(SemanticsMatcher.keyIsDefined(SemanticsProperties.VerticalScrollAxisRange) and
            hasAnyDescendant(hasTestTag("companion-header-receipt")), useUnmergedTree = true)
        val scroll = panel.fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange]
        val step = panel.fetchSemanticsNode().boundsInRoot.height / 3f
        assertTrue(step > 0f && scroll.maxValue() > 0f)
        singleAnnouncement(label)
        val speaker = compose.runOnIdle {
            assertNull(item.summaryDeliveredAt)
            now += 12_000L
            requireNotNull(item.summaryAnnouncementOwner)
        }
        var steps = 0
        while (scroll.value() + 1f < scroll.maxValue() && steps++ < 40) {
            val before = scroll.value()
            panel.performSemanticsAction(SemanticsActions.ScrollBy) { move -> move(0f, step) }
            compose.waitForIdle()
            assertTrue(scroll.value() > before)
        }
        assertTrue(scroll.value() + 1f >= scroll.maxValue())
        singleAnnouncement(label)
        compose.runOnIdle {
            assertSame(speaker, item.summaryAnnouncementOwner)
            assertEquals(CompanionReceiptPlace.HEADER, item.summaryPlace)
            assertEquals(now, item.summaryDeliveredAt)
        }
    }

    @Test fun losingTheBubbleBeforeItsAnnouncementTransfersSpeechWithoutRestartingTheClock() {
        val bubble = CountBubble()
        show(bubble = bubble)
        val item = compose.runOnIdle {
            begin(water, "Water", CompanionActivity.COUNT).countResult()
            val second = begin(water, "Water", CompanionActivity.COUNT)
            second.countResult()
            now += 700
            visit.announceCount(second)
            // Simulate the boundary between drawing the summary and applying its live region.
            second.markSummaryDrawn(CompanionReceiptPlace.BUBBLE)
            bubble.drawn = second
            second
        }
        val text = "Water · " + context.resources.getQuantityString(R.plurals.companion_count_entries, 2, 2)
        header(text).assertDoesNotExist()
        val opened = compose.runOnIdle {
            assertNull(item.summaryAnnouncementOwner)
            assertEquals(now, item.summaryDeliveredAt)
            now += 250
            bubble.drawn = null
            item.summaryDeliveredAt
        }
        header(text).assertIsDisplayed()
        singleAnnouncement(text)
        compose.runOnIdle {
            assertTrue(item.summaryHeaderClaimed)
            assertNotNull(item.summaryAnnouncementOwner)
            assertEquals(CompanionReceiptPlace.BUBBLE, item.summaryPlace)
            assertEquals(opened, item.summaryDeliveredAt)
        }
    }

    @Test fun theCountAggregateGoesOnlyToTheOpenAnswerOrToTheOtherSourcesHeader() {
        show { CompanionCardInquiry(stretch.uuid) }
        val (a, b) = compose.runOnIdle {
            begin(stretch, "Stretch", CompanionActivity.COUNT).countResult()
            begin(water, "Water", CompanionActivity.COUNT).countResult()
            begin(stretch, "Stretch", CompanionActivity.COUNT) to begin(water, "Water", CompanionActivity.COUNT)
        }
        tag("companion-ask-${stretch.uuid}").performClick()
        compose.runOnIdle {
            a.countResult()
            b.countResult()
            now += 700
            visit.announceCount(a)
            visit.announceCount(b)
        }
        val fact = context.resources.getQuantityString(R.plurals.companion_count_entries, 2, 2)
        val first = "Stretch · $fact"
        val second = "Water · $fact"
        tag("companion-answer-${stretch.uuid}").assertContentDescriptionEquals(first)
        header(first).assertDoesNotExist()
        header(second).assertIsDisplayed()
        singleAnnouncement(first)
        singleAnnouncement(second)
        compose.runOnIdle {
            assertEquals(CompanionReceiptPlace.ANSWER, a.summaryPlace)
            assertEquals(CompanionReceiptPlace.HEADER, b.summaryPlace)
            assertSame(a, visit.activeAnswer()?.attempt)
        }
    }
}
