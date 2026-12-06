package com.dayforge.ui.companion

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.dayforge.R
import com.dayforge.data.local.DatabaseEpochPublication
import com.dayforge.data.local.DatabaseObjectSelection
import com.dayforge.data.repository.WidgetFactSnapshot
import com.dayforge.ui.CountButtonModel
import io.mockk.every
import io.mockk.mockk
import java.util.UUID
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Controlled presentation timing; CountButtonCommandPhysicalTest drives the real buttons and Room. */
@RunWith(AndroidJUnit4::class)
class CompanionInteractionPhysicalTest {
    @get:Rule val compose = createComposeRule()
    private var now = 1000L
    private val visit = CompanionVisit(clock = { now }) { true }
    private val publication = DatabaseEpochPublication(Any(), { true }, { it(); true }, { it() })
    private val first = DatabaseObjectSelection.habit(1, UUID.randomUUID().toString(), publication)
    private val second = DatabaseObjectSelection.habit(2, UUID.randomUUID().toString(), publication)

    private fun count(selection: DatabaseObjectSelection = first, round: String = "first") =
        requireNotNull(visit.request(selection, "Water", CompanionActivity.COUNT, round) {}).also { it.admitted() }

    private fun receipt(id: String, status: CountButtonModel.Kind = CountButtonModel.Kind.SAVED_ADD): CountButtonModel = mockk {
        every { commandId } returns id
        every { kind } returns status
    }

    @Test fun onlyDistinctAcceptedAddsForTheSameVisibleHabitAndRoundAreAnnouncedAfterThePause() {
        val a = count()
        a.count(receipt("a"))
        a.finish()
        now += 500
        val b = count()
        b.count(receipt("b"))
        b.count(receipt("b"))
        now += 699
        visit.announceCount(b)
        assertEquals(0, b.summary)
        now++
        visit.announceCount(b)
        assertEquals(0, b.summary) // The second operation has not finished its follow-up.
        b.finish()
        visit.announceCount(b)
        assertEquals(2, b.summary)

        val c = count()
        c.count(receipt("c"))
        c.finish()
        val undo = count()
        undo.count(receipt("undo", CountButtonModel.Kind.SAVED_UNDO))
        undo.finish()
        val afterUndo = count()
        afterUndo.count(receipt("after-undo"))
        afterUndo.finish()
        now += 700
        visit.announceCount(afterUndo)
        assertEquals(1, afterUndo.summary)
        assertEquals(CompanionPhase.UNDONE, undo.phase)
    }

    @Test fun aDrawnCheckNeverMovesToTheHeaderAndAnUnseenNewFactAppearsOnlyOnceInItsOriginalVisit() {
        var accountGeneration by androidx.compose.runtime.mutableIntStateOf(1)
        val original = DatabaseEpochPublication(Any(), { accountGeneration == 1 }, { it(); true }, { it() })
        val selection = DatabaseObjectSelection.habit(first.id, first.uuid, original)
        var active by androidx.compose.runtime.mutableStateOf(visit)
        var card by androidx.compose.runtime.mutableStateOf(true)
        var redraw by androidx.compose.runtime.mutableIntStateOf(0)
        val places = CompanionPlaces()
        val header = compose.onNodeWithTag("companion-header-receipt", useUnmergedTree = true)
        val saved = "Reading · " + InstrumentationRegistry.getInstrumentation().targetContext.getString(R.string.companion_confirmed)
        fun request() = requireNotNull(active.request(selection, "Reading", CompanionActivity.CHECK) {}).also { it.admitted() }
        fun check(kind: com.dayforge.data.model.CheckFactChange.Kind, id: Long?) =
            com.dayforge.domain.service.HabitCompletionOutcome(checkChange = com.dayforge.data.model.CheckFactChange(kind, id))
        val added = com.dayforge.data.model.CheckFactChange.Kind.ADDED
        compose.setContent {
            CompositionLocalProvider(LocalCompanionPresentation provides active, LocalCompanionPlaces provides places) {
                androidx.compose.foundation.layout.Column {
                    CompanionReceiptTopBar { androidx.compose.material3.Text(redraw.toString()) }
                    if (card) Box(Modifier.companionBounds(cardUuid = first.uuid)) { CompanionCardStatus(first.uuid) }
                }
            }
        }
        lateinit var seen: CompanionAttempt
        compose.runOnIdle { seen = request(); seen.check(check(added, 10)) }
        compose.waitUntil(5_000) { seen.receiptPlace == CompanionReceiptPlace.CARD }
        compose.runOnIdle { card = false }
        compose.waitUntil(5_000) { visit.current == null }
        header.assertDoesNotExist()
        compose.runOnIdle { request().check(check(added, 10)) }
        header.assertDoesNotExist()
        compose.runOnIdle { request().check(check(com.dayforge.data.model.CheckFactChange.Kind.NO_CHANGE, null)) }
        header.assertDoesNotExist()
        compose.runOnIdle { request().check(check(added, 11)) }
        header.assertIsDisplayed().assertContentDescriptionEquals(saved)
        val originalNode = header.fetchSemanticsNode().id
        compose.runOnIdle { card = true; redraw++ }
        compose.onAllNodesWithContentDescription(saved, useUnmergedTree = true).assertCountEquals(1)
        assertEquals(originalNode, header.fetchSemanticsNode().id)
        compose.runOnIdle { card = false; redraw++ }
        assertEquals(originalNode, header.fetchSemanticsNode().id)
        // A replaced visit and a revoked original publication each reject a late result.
        lateinit var late: CompanionAttempt
        compose.runOnIdle { late = request(); active.leave(); active = CompanionVisit { true }; late.check(check(added, 12)) }
        header.assertDoesNotExist()
        compose.runOnIdle { late = request(); accountGeneration = 2; late.check(check(added, 13)) }
        header.assertDoesNotExist()
        compose.runOnIdle { assertNull(active.request(selection, "Reading", CompanionActivity.CHECK) {}) }
    }

    @Test fun timerSpeechAccompaniesTheAppFactAndNeverJoinsItsAnnouncement() {
        var announce by androidx.compose.runtime.mutableStateOf(false)
        val fact = "Reading · 05:00 saved"
        val aside = "Phew. My pen can take a breather."
        compose.setContent { MaterialTheme { CompanionBubble(fact, aside, announce) } }
        compose.onNodeWithText(fact, useUnmergedTree = true).assertIsDisplayed()
        compose.onNodeWithText(aside, useUnmergedTree = true).assertIsDisplayed()
        compose.onAllNodesWithContentDescription(fact).assertCountEquals(0)
        compose.runOnIdle { announce = true }
        compose.onAllNodesWithContentDescription(fact).assertCountEquals(1)
        compose.onAllNodesWithContentDescription(aside).assertCountEquals(0)
    }

    @Test fun aTerminalReceivedOutsideTheOriginalForegroundVisitIsNotReplayed() {
        var foreground by androidx.compose.runtime.mutableStateOf(true)
        val actualVisit = CompanionVisit { foreground }
        val session = UUID.randomUUID().toString()
        val ticket = mockk<com.dayforge.domain.model.TimerActionAuthority> {
            every { habitUuid } returns first.uuid
            every { sessionUuid } returns session
            every { nextSequence } returns 2
        }
        val active = com.dayforge.domain.model.ActiveTimerState(first.id, 0, false, 1, authority = ticket)
        val frames = kotlinx.coroutines.flow.MutableSharedFlow<com.dayforge.data.local.DatabaseEpochValue<com.dayforge.data.repository.TimerTerminalFeedback>>(extraBufferCapacity = 1)
        compose.setContent { ObserveTimerCompanion(actualVisit, active, first, "Focus", frames) {} }
        compose.waitUntil(5_000) { frames.subscriptionCount.value == 1 }
        compose.runOnIdle {
            foreground = false
            val terminal = com.dayforge.data.repository.TimerTerminalFeedback(ticket, null, session, 2,
                com.dayforge.data.repository.TimerTerminalFeedback.Saved(60))
            assertTrue(frames.tryEmit(com.dayforge.data.local.DatabaseEpochValue(terminal, publication)))
        }
        compose.waitForIdle()
        compose.runOnIdle { assertNull(actualVisit.current); foreground = true }
        compose.runOnIdle { assertNull(actualVisit.current) }
    }

    @Test fun aCollapsedParentOpensOnlyTheOriginalChildIssue() {
        val parent = com.dayforge.data.local.entity.HabitEntity(id = 10, uuid = UUID.randomUUID().toString(), name = "School",
            habitType = com.dayforge.data.model.HabitType.GOAL, iconResId = 1, colorHex = "#123456",
            schedule = com.dayforge.data.model.HabitSchedule.Daily)
        val reading = parent.copy(id = first.id, uuid = first.uuid, name = "Reading",
            habitType = com.dayforge.data.model.HabitType.CHECK_IN, parentHabitId = parent.uuid)
        val child = com.dayforge.ui.screens.nested.ChildHabitWithStats(reading, false, 0, null, 0, 0, sourceEpoch = publication)
        var visibleChild by androidx.compose.runtime.mutableStateOf(child)
        var expanded by androidx.compose.runtime.mutableStateOf(true)
        var opened = 0
        var cardClicks = 0
        val issue = requireNotNull(visit.request(first, reading.name, CompanionActivity.CHECK) { opened++ })
        val other = requireNotNull(visit.request(second, "Different child", CompanionActivity.CHECK) { error("Other child") })
        compose.setContent {
            CompositionLocalProvider(LocalCompanionPresentation provides visit) {
                MaterialTheme {
                    com.dayforge.ui.components.ParentHabitCard(parent, listOf(visibleChild), 0, 1,
                        isExpanded = expanded, onExpandToggle = { expanded = !expanded }, onClick = { cardClicks++ },
                        onChildCheckIn = { _, _ -> }, onChildUndo = {}, onChildIncrement = {}, onChildDecrement = {},
                        onChildTimerStart = { _, _ -> }, onChildTimerPause = {}, onChildTimerResume = {},
                        onChildTimerStop = {}, activeTimer = null)
                }
            }
        }
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        compose.runOnIdle { issue.admitted(); other.admitted() }
        compose.onNodeWithContentDescription(context.getString(R.string.content_description_collapse)).performClick()
        compose.runOnIdle { issue.failed(IllegalStateException()); other.failed(IllegalStateException()) }
        val label = context.getString(R.string.companion_review_child, reading.name)
        compose.onNodeWithText(label).assertIsDisplayed().performClick()
        compose.onNodeWithText(context.getString(R.string.companion_review_child, "Different child")).assertDoesNotExist()
        compose.runOnIdle {
            assertEquals(1, opened)
            assertEquals(0, cardClicks)
            assertFalse(expanded)
            visibleChild = child.copy(habit = reading.copy(uuid = UUID.randomUUID().toString()))
        }
        compose.onNodeWithText(label).assertDoesNotExist()
    }

    @Test fun firstVisitKeepsItsNamedCardReceiptThroughModeAndArtworkPublication() {
        val read = CompanionModeRead(0) { 0 }
        val pending = CompanionDisplay(false, { false }, modeRead = read, readingMode = true)
        val displayed = kotlinx.coroutines.flow.MutableStateFlow<CompanionDisplay?>(pending)
        val access = mockk<com.dayforge.data.companion.CompanionLibraryAccess> {
            every { isLive() } returns true
        }
        val library = mockk<com.dayforge.data.companion.CompanionLibrary>()
        io.mockk.coEvery { library.position(access, "habits") } returns null
        val model = mockk<CompanionDisplayModel>()
        every { model.display } returns displayed
        every { model.library } returns library
        lateinit var input: CompanionVisit
        val name = "Cold selection"
        val saved = "$name · " + InstrumentationRegistry.getInstrumentation().targetContext.getString(R.string.companion_confirmed)
        compose.setContent { MaterialTheme {
            CompanionHost(model, "habits", Unit, { true }, Modifier.fillMaxSize()) {
                val captured = currentCompanionInput()
                androidx.compose.runtime.SideEffect { if (captured != null) input = captured }
                Box(Modifier.offset(y = 180.dp).companionBounds(cardUuid = first.uuid)) { CompanionCardStatus(first.uuid) }
            }
        } }
        val original = compose.runOnIdle {
            val attempt = requireNotNull(input.request(first, name, CompanionActivity.CHECK) {})
            attempt.admitted()
            attempt.check(com.dayforge.domain.service.HabitCompletionOutcome(checkChange =
                com.dayforge.data.model.CheckFactChange(com.dayforge.data.model.CheckFactChange.Kind.ADDED, 13)))
            attempt
        }
        compose.onNodeWithContentDescription(saved, useUnmergedTree = true).assertDoesNotExist()
        compose.onNodeWithTag("companion-character", useUnmergedTree = true).assertDoesNotExist()
        val selected = CompanionDisplay(false, { true }, access, com.dayforge.data.companion.CompanionMode.FULL,
            modeRead = read, loadingAppearance = true)
        compose.runOnIdle { displayed.value = selected; read.resolve(null, selected.mode) }
        val named = compose.onNodeWithContentDescription(saved, useUnmergedTree = true)
        named.assertIsDisplayed()
        val originalNode = named.fetchSemanticsNode().id
        compose.onNodeWithTag("companion-character", useUnmergedTree = true).assertDoesNotExist()
        compose.runOnIdle { displayed.value = selected.copy(loadingAppearance = false) }
        compose.onNodeWithTag("companion-character", useUnmergedTree = true).assertExists()
        assertEquals(originalNode, named.fetchSemanticsNode().id)
        compose.runOnIdle { assertSame(original, input.current) }
    }

    @Test fun aDropFollowsOnlyThatCardAndCancelOrScrollNeverOverwritesTheFreeSpot() {
        val access = mockk<com.dayforge.data.companion.CompanionLibraryAccess> { every { isLive() } returns true }
        val saved = mutableListOf<com.dayforge.data.companion.CompanionPosition>()
        val fakeLibrary = mockk<com.dayforge.data.companion.CompanionLibrary>()
        io.mockk.coEvery { fakeLibrary.position(access, "habits") } answers { saved.lastOrNull() }
        io.mockk.coEvery { fakeLibrary.savePosition(access, "habits", any()) } answers { saved.add(thirdArg()); Unit }
        val published = CompanionDisplay(false, { true }, access, com.dayforge.data.companion.CompanionMode.FULL)
        val model = mockk<CompanionDisplayModel> {
            every { library } returns fakeLibrary
            every { display } returns kotlinx.coroutines.flow.MutableStateFlow(published)
        }
        var originalTop by androidx.compose.runtime.mutableIntStateOf(160)
        var otherTop by androidx.compose.runtime.mutableIntStateOf(270)
        var pageVisit by androidx.compose.runtime.mutableIntStateOf(0)
        var showHeader by androidx.compose.runtime.mutableStateOf(false)
        var crowdedHeader by androidx.compose.runtime.mutableStateOf(true)
        var hideSecond by androidx.compose.runtime.mutableStateOf(false)
        var coverOriginal by androidx.compose.runtime.mutableStateOf(false)
        var epochLive = true
        val source = DatabaseEpochPublication(Any(), { epochLive }, { it(); true }, { it() })
        compose.setContent {
            MaterialTheme {
                CompanionHost(model, "habits", pageVisit, { true }, Modifier.fillMaxSize()) {
                    Box(Modifier.fillMaxSize().testTag("placement-page")) {
                        Box(Modifier.offset(x = 16.dp, y = originalTop.dp).size(180.dp, 55.dp)
                            .companionBounds(first.uuid, "Reading", "All", source).testTag("original-card"))
                        if (!hideSecond) Box(Modifier.offset(x = 16.dp, y = otherTop.dp).size(180.dp, 55.dp)
                            .companionBounds(first.uuid, "Reading", "Daily", source).testTag("duplicate-card"))
                        if (coverOriginal) Box(Modifier.fillMaxWidth().offset(y = (originalTop - 62).dp)
                            .height(62.dp).companionBounds())
                        if (showHeader) Box(Modifier.fillMaxWidth().height(90.dp)
                            .companionHeaderEdge().testTag("actual-header")) {
                            Box(Modifier.size(48.dp).companionBounds().testTag("protected-header-action"))
                        } else if (crowdedHeader) Box(Modifier.fillMaxWidth().height(0.dp).companionHeaderEdge())
                        if (crowdedHeader) Box(Modifier.fillMaxWidth().height(90.dp)
                            .companionBounds().testTag("protected-top"))
                    }
                }
            }
        }
        fun bounds(tag: String) = compose.onNodeWithTag(tag, useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        val avatar = "companion-character"
        compose.waitUntil(5_000) { compose.onAllNodesWithTag(avatar, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
        val page = bounds("placement-page")
        assertTrue(bounds(avatar).top >= bounds("protected-top").bottom - 1.5f)
        compose.runOnIdle { assertTrue(saved.isEmpty()); crowdedHeader = false }
        fun place(center: Offset) {
            compose.onNodeWithTag(avatar, useUnmergedTree = true).performClick()
            compose.onNodeWithTag("placement-page").performTouchInput { click(center - page.topLeft) }
            compose.waitForIdle()
        }
        // Make a real free drop before an attachment, so recreation has a previous preference to restore.
        val height = bounds(avatar).height
        place(Offset(page.right - height, page.center.y))
        compose.runOnIdle { assertEquals(1, saved.size) }
        val free = bounds(avatar).center
        val original = bounds("original-card")
        place(Offset(original.center.x, original.top - height / 2))
        fun assertOnOriginal() = assertEquals(bounds("original-card").top, bounds(avatar).bottom, 1.5f)
        assertOnOriginal()
        compose.runOnIdle { originalTop += 28; otherTop -= 16 }
        assertOnOriginal()
        val anchored = bounds(avatar).center - page.topLeft
        compose.onNodeWithTag("placement-page").performTouchInput {
            down(anchored)
            moveTo(anchored + Offset(height, height / 2))
            cancel()
        }
        assertOnOriginal()
        compose.runOnIdle { originalTop = -220 }
        assertEquals(page.top, bounds(avatar).top, 1.5f)
        compose.runOnIdle { otherTop = 160; originalTop = 188 }
        assertEquals(page.top, bounds(avatar).top, 1.5f)
        compose.runOnIdle { assertEquals(1, saved.size); pageVisit++ }
        val restored = bounds(avatar).center
        assertEquals(free.x, restored.x, 1.5f)
        assertEquals(free.y, restored.y, 1.5f)
        compose.runOnIdle { assertEquals(1, saved.size); showHeader = true }

        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val headerLabel = context.getString(R.string.companion_dock_header)
        fun cardLabel(column: String) = context.getString(R.string.companion_dock_card,
            context.getString(R.string.companion_card_column, "Reading", column))
        fun menu() = compose.onNodeWithTag(avatar, useUnmergedTree = true).performClick()
        fun pick(label: String) = compose.onNodeWithText(label).performScrollTo().performClick()
        menu()
        pick(cardLabel("All"))
        assertOnOriginal()
        menu()
        pick(cardLabel("Daily"))
        assertEquals(bounds("duplicate-card").top, bounds(avatar).bottom, 1.5f)
        menu()
        pick(headerLabel)
        fun assertHeader() {
            val actual = bounds(avatar)
            assertEquals(bounds("actual-header").bottom, actual.bottom, 1.5f)
            assertFalse(actual.overlaps(bounds("protected-header-action")))
        }
        assertHeader()
        compose.runOnIdle { assertEquals(2, saved.size); assertTrue(saved.last().header); pageVisit++ }
        assertHeader()
        compose.runOnIdle { crowdedHeader = true }
        compose.onNodeWithTag(avatar, useUnmergedTree = true).assertDoesNotExist()
        compose.runOnIdle { assertEquals(2, saved.size); crowdedHeader = false }
        assertHeader()

        // Capture the accessible action from the rendered menu. A recycled copy or revoked
        // publication must not redirect its old action to the remaining card with the same UUID.
        menu()
        lateinit var oldChoice: () -> Boolean
        compose.onNodeWithText(cardLabel("Daily")).performSemanticsAction(SemanticsActions.OnClick) { oldChoice = it }
        compose.runOnIdle { hideSecond = true }
        compose.onNodeWithText(cardLabel("Daily")).assertDoesNotExist()
        compose.runOnIdle { oldChoice() }
        compose.onNodeWithText(headerLabel).assertExists()
        assertHeader()
        compose.onNodeWithText(cardLabel("All")).performSemanticsAction(SemanticsActions.OnClick) { oldChoice = it }
        compose.runOnIdle { coverOriginal = true }
        compose.onNodeWithText(cardLabel("All")).assertDoesNotExist()
        compose.runOnIdle { oldChoice() }
        assertHeader()
        compose.runOnIdle { coverOriginal = false }
        compose.onNodeWithText(cardLabel("All")).performSemanticsAction(SemanticsActions.OnClick) { oldChoice = it }
        compose.runOnIdle { epochLive = false; oldChoice() }
        assertHeader()
        compose.onNodeWithText(context.getString(R.string.action_cancel)).performScrollTo().performClick()

        // Tap-to-place just inside the actual header band snaps vertically, retaining the
        // requested horizontal position. Below the band a free drop persists a new coordinate.
        val edge = bounds("actual-header")
        val x = edge.right - height * .8f
        place(Offset(x, edge.bottom - height / 2 + height / 10))
        assertHeader()
        assertEquals(x, bounds(avatar).center.x, 1.5f)
        compose.runOnIdle { assertEquals(3, saved.size); assertTrue(saved.last().header); pageVisit++ }
        compose.waitUntil(5_000) {
            val node = compose.onAllNodesWithTag(avatar, useUnmergedTree = true).fetchSemanticsNodes().singleOrNull()
            node != null && kotlin.math.abs(node.boundsInRoot.center.x - x) <= 1.5f
        }
        assertHeader()
        assertEquals(x, bounds(avatar).center.x, 1.5f)
        place(Offset(x, edge.bottom + height / 2))
        assertEquals(edge.bottom + height / 2, bounds(avatar).center.y, 1.5f)
        compose.runOnIdle { assertEquals(4, saved.size); assertFalse(saved.last().header) }
    }

    @Test fun anotherHabitRoundOrHiddenVisitCannotContributeToTheNextCount() {
        val original = count()
        original.count(receipt("first"))
        original.finish()
        val other = count(second)
        other.count(receipt("second"))
        other.finish()
        val newRound = count(second, round = "next")
        newRound.count(receipt("third"))
        newRound.finish()
        now += 700
        visit.announceCount(newRound)
        assertEquals(1, newRound.summary)
        assertEquals(0, original.summary)
        assertEquals(0, other.summary)

        val late = count()
        visit.obscure()
        late.count(receipt("late"))
        late.finish()
        assertNull(visit.current)
        val fresh = count()
        fresh.count(receipt("fresh"))
        fresh.finish()
        now += 700
        visit.announceCount(fresh)
        assertEquals(1, fresh.summary)
    }

    @Test fun outgoingNavigationContentCannotAcquireTheNewVisitOrDrawASecondQuietCharacter() {
        val outgoing = mockk<androidx.navigation.NavBackStackEntry>(relaxed = true)
        val incoming = mockk<androidx.navigation.NavBackStackEntry>(relaxed = true)
        val active = CompanionDisplay(false, { true }, mode = com.dayforge.data.companion.CompanionMode.FULL)
        val selected = mutableListOf<CompanionVisit?>()
        compose.setContent {
            CompositionLocalProvider(LocalCompanionEntry provides incoming, LocalQuietCompanion provides active,
                LocalCompanionPresentation provides visit) {
                for (owner in listOf(outgoing, incoming)) {
                    CompositionLocalProvider(androidx.lifecycle.compose.LocalLifecycleOwner provides owner) {
                        val candidate = currentCompanionVisit()
                        androidx.compose.runtime.SideEffect { selected.add(candidate) }
                        QuietCompanion()
                    }
                }
            }
        }
        compose.onAllNodesWithTag("companion-quiet", useUnmergedTree = true).assertCountEquals(1)
        compose.runOnIdle {
            assertTrue(selected.isNotEmpty())
            assertEquals(listOf(null, visit), selected.takeLast(2))
        }
    }

    @Test fun weekFactRequiresTheVerifiedAdditionAndOnlyOnePresentationClaim() {
        val originalClaim = mockk<com.dayforge.data.repository.WidgetFactClaim> {
            every { habitId } returns first.id
            every { habitUuid } returns first.uuid
            every { roundHead } returns null
            every { completionUuid } returns UUID.randomUUID().toString()
        }
        val snapshot = mockk<WidgetFactSnapshot> {
            every { claim } returns originalClaim
            every { habit.id } returns first.id
            every { habit.uuid } returns first.uuid
            every { habit.targetCycles } returns null
        }
        var redraw by androidx.compose.runtime.mutableIntStateOf(0)
        compose.setContent {
            CompositionLocalProvider(LocalCompanionPresentation provides visit) {
                androidx.compose.foundation.layout.Column {
                    androidx.compose.material3.Text(redraw.toString())
                    CompanionCardStatus(first.uuid)
                }
            }
        }
        val added = requireNotNull(visit.request(first, "Reading", CompanionActivity.CHECK) {})
        fun outcome(kind: com.dayforge.data.model.CheckFactChange.Kind, firstWeek: Boolean) =
            com.dayforge.domain.service.HabitCompletionOutcome(followUp = snapshot,
                checkChange = com.dayforge.data.model.CheckFactChange(kind, 32L, firstWeek))
        val label = InstrumentationRegistry.getInstrumentation().targetContext.getString(R.string.companion_week_saved)
        compose.runOnIdle {
            added.admitted()
            added.check(outcome(com.dayforge.data.model.CheckFactChange.Kind.ADDED, true))
            assertSame(originalClaim, added.weekCandidate)
        }
        compose.onNodeWithText(label).assertDoesNotExist()
        compose.runOnIdle { added.weekReviewed(originalClaim, true); redraw++ }
        compose.onAllNodesWithText(label).assertCountEquals(1)
        compose.runOnIdle { redraw++; added.weekReviewed(originalClaim, false) }
        compose.onAllNodesWithText(label).assertCountEquals(1)
        compose.runOnIdle {
            val undo = requireNotNull(visit.request(first, "Reading", CompanionActivity.CHECK) {})
            undo.admitted()
            undo.check(outcome(com.dayforge.data.model.CheckFactChange.Kind.REMOVED, false))
            assertNull(undo.weekCandidate)
            added.weekReviewed(originalClaim, true)
        }
        compose.onNodeWithText(label).assertDoesNotExist()
    }

    @Test fun onlyTheSavedSourcesMatchingRoundAndGoalCanShowRemainingDaysOnItsCard() {
        val round = com.dayforge.domain.model.initialChallengeRoundUuid(first.uuid)
        val head = com.dayforge.domain.model.ChallengeRoundHead(first.uuid, round, 0)
        val action = count(round = round)
        val snapshot = mockk<WidgetFactSnapshot> {
            every { habit.id } returns first.id
            every { habit.uuid } returns first.uuid
            every { habit.targetCycles } returns 7
            every { claim.habitUuid } returns first.uuid
            every { claim.roundHead } returns head
            every { targetProgress } returns 3
        }
        compose.setContent {
            CompositionLocalProvider(LocalCompanionPresentation provides visit) {
                MaterialTheme { CompanionCardStatus(first.uuid) }
            }
        }
        val line = InstrumentationRegistry.getInstrumentation().targetContext.resources.getQuantityString(
            R.plurals.companion_remaining_days, 4, 4)
        compose.runOnIdle { action.progress(snapshot) }
        compose.onNodeWithText(line).assertDoesNotExist()
        compose.runOnIdle {
            action.count(receipt("saved"))
            every { snapshot.claim.roundHead } returns com.dayforge.domain.model.ChallengeRoundHead(first.uuid, UUID.randomUUID().toString(), 1)
            action.progress(snapshot)
        }
        compose.onNodeWithText(line).assertDoesNotExist()
        compose.runOnIdle {
            every { snapshot.claim.roundHead } returns head
            action.progress(snapshot)
            action.finish()
        }
        compose.onNodeWithText(line).assertIsDisplayed()
        compose.runOnIdle { visit.leave() }
        compose.onNodeWithText(line).assertDoesNotExist()
    }
}
