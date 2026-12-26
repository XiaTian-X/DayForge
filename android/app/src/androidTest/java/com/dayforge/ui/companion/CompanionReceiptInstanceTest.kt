package com.dayforge.ui.companion

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.dayforge.R
import com.dayforge.data.local.DatabaseEpochPublication
import com.dayforge.data.local.DatabaseEpochValue
import com.dayforge.data.local.DatabaseObjectSelection
import com.dayforge.data.local.entity.HabitEntity
import com.dayforge.data.model.CheckFactChange
import com.dayforge.data.model.HabitSchedule
import com.dayforge.data.model.HabitType
import com.dayforge.data.model.HabitWithStats
import com.dayforge.data.repository.TimerTerminalFeedback
import com.dayforge.domain.model.ActiveTimerState
import com.dayforge.domain.model.TimerActionAuthority
import com.dayforge.domain.service.HabitCompletionOutcome
import kotlinx.coroutines.flow.MutableSharedFlow
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

@RunWith(AndroidJUnit4::class)
class CompanionReceiptInstanceTest {
    @get:Rule val compose = createComposeRule()
    private val visit = CompanionVisit { true }
    private val places = CompanionPlaces()
    private var current = true
    private val publication = DatabaseEpochPublication(Any(), { current }, { it(); true }, { it() })
    private val habit = HabitEntity(id = 1, name = "Reading", habitType = HabitType.CHECK_IN,
        iconResId = 1, colorHex = "#476476", schedule = HabitSchedule.Daily)
    private val row = HabitWithStats(habit, false, 0, null, 0, 0, sourceEpoch = publication)
    private val selection = DatabaseObjectSelection.habit(habit, publication)

    private fun request() = requireNotNull(visit.request(selection, habit.name, CompanionActivity.CHECK) {})

    @Test fun aLateAdmissionRetainsItsOwnClickAndOnlyTheMatchingPublicationCanTakeOver() {
        fun card(source: DatabaseEpochPublication = publication, round: String? = null): CompanionReceiptInstance {
            val target = CompanionCardInstance(habit.uuid, source)
            val bounds = Rect(0f, 0f, 300f, 200f)
            places.register(target, bounds, bounds)
            return CompanionReceiptInstance(target, habit.id, round).also { target.receiptInstance = it }
        }
        val a = card()
        val b = card()
        card(round = "other")
        card(source = DatabaseEpochPublication(Any(), { true }, { it(); true }, { it() }))
        lateinit var first: CompanionAttempt
        lateinit var second: CompanionAttempt
        a.input(visit) { first = request() }
        b.input(visit) { second = request() }
        assertNull(visit.inputCard)
        assertNull(request().originCard)
        second.admitted()
        first.admitted()
        assertSame(a, places.receiptOwner(first, false))
        assertSame(b, places.receiptOwner(second, false))
        a.slot(true).clippedFor = first.order
        assertSame(b, places.receiptOwner(first, true))
        assertSame(a, places.receiptOwner(first, false))
        places.remove(a.card)
        assertSame(b, places.receiptOwner(first, false))
        current = false
        assertNull(places.receiptOwner(second, false))
        places.remove(b.card)
        current = true
        assertNull(places.receiptOwner(first, false))
    }

    @Test fun touchedCopyWinsUntilItsActualReceiptIsClippedAndScrollingCannotReplayIt() {
        var cards by mutableStateOf(listOf("A", "B"))
        var clipA by mutableStateOf(false)
        var coverA by mutableStateOf(false)
        var serial = 0L
        lateinit var attempt: CompanionAttempt
        val expected = habit.name + " · " + InstrumentationRegistry.getInstrumentation()
            .targetContext.getString(R.string.companion_confirmed)
        fun onlyIn(id: String) {
            compose.waitUntil(5_000) { attempt.receiptPlace == CompanionReceiptPlace.CARD }
            compose.onAllNodesWithContentDescription(expected, useUnmergedTree = true).assertCountEquals(1)
            compose.onNode(hasContentDescription(expected) and hasAnyAncestor(hasTestTag("copy-$id")),
                useUnmergedTree = true).assertIsDisplayed()
        }
        compose.setContent {
            CompositionLocalProvider(LocalCompanionPresentation provides visit, LocalCompanionPlaces provides places) {
                MaterialTheme {
                    Column {
                        for (id in cards) key(id) {
                            KanbanReceiptSource(row) { input ->
                                Column(Modifier.fillMaxWidth().companionBounds(habit.uuid, publication = publication)
                                    .testTag("copy-$id")) {
                                    Button(onClick = {
                                        input {
                                            attempt = request()
                                            attempt.admitted()
                                            attempt.check(HabitCompletionOutcome(
                                                checkChange = CheckFactChange(CheckFactChange.Kind.ADDED, ++serial)))
                                            attempt.finish()
                                        }
                                    }, modifier = Modifier.testTag("tap-$id")) { Text(id) }
                                    Box(Modifier.fillMaxWidth().height(56.dp).clipToBounds()) {
                                        Box(Modifier.offset(y = if (id == "A" && clipA) 55.dp else 0.dp)) {
                                            CompanionCardStatus(habit.uuid)
                                        }
                                        if (id == "A" && coverA) Box(Modifier.fillMaxWidth().height(56.dp)
                                            .companionReceiptCover().background(Color.Blue))
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
        compose.onNodeWithTag("tap-B").performClick()
        onlyIn("B")
        compose.onNodeWithTag("tap-A").performClick()
        onlyIn("A")
        compose.runOnIdle { clipA = true }
        compose.onNodeWithTag("tap-A").performClick()
        onlyIn("B")
        compose.runOnIdle { clipA = false; coverA = true }
        onlyIn("B")
        compose.onNodeWithTag("tap-A").performClick()
        onlyIn("B")
        compose.runOnIdle { coverA = false }
        onlyIn("B")
        compose.runOnIdle { cards = listOf("A") }
        compose.onAllNodesWithContentDescription(expected, useUnmergedTree = true).assertCountEquals(0)
        compose.runOnIdle { assertEquals(4L, serial) }
    }

    @Test fun timerHasOneBoardReceiptOnlyForItsObservedCardAndMatchingTerminal() {
        val timer = habit.copy(habitType = HabitType.TIMER)
        val displayed = row.copy(habit = timer)
        val clock = DatabaseEpochPublication(Any(), { true }, { it(); true }, { it() })
        val wrong = DatabaseEpochPublication(Any(), { true }, { it(); true }, { it() })
        val session = UUID.randomUUID().toString()
        val authority = TimerActionAuthority(UUID.randomUUID().toString(), UUID.randomUUID().toString(),
            null, null, null, timer.uuid, session, 2, null)
        var active by mutableStateOf<ActiveTimerState?>(ActiveTimerState(timer.id, 0, false, 1, authority = authority))
        val events = MutableSharedFlow<DatabaseEpochValue<TimerTerminalFeedback>>(extraBufferCapacity = 1)
        fun emit(command: Int) {
            val result = TimerTerminalFeedback(authority, null, session, command, TimerTerminalFeedback.Saved(60))
            assertTrue(events.tryEmit(DatabaseEpochValue(result, clock)))
        }
        compose.setContent {
            CompositionLocalProvider(LocalCompanionPresentation provides visit, LocalCompanionPlaces provides places) {
                MaterialTheme {
                    ObserveTimerCompanion(visit, active, active?.let { DatabaseObjectSelection.habit(timer, clock) },
                        timer.name, events, card = active?.let { DatabaseObjectSelection.habit(timer, publication) }) {}
                    Column {
                        for (id in listOf("expired", "completed", "all")) key(id) {
                            val source = if (id == "expired") wrong else publication
                            KanbanReceiptSource(displayed.copy(sourceEpoch = source)) {
                                Box(Modifier.fillMaxWidth().height(64.dp)
                                    .companionBounds(timer.uuid, publication = source).testTag(id)) {
                                    CompanionCardStatus(timer.uuid)
                                }
                            }
                        }
                    }
                }
            }
        }
        compose.waitUntil(5_000) { events.subscriptionCount.value == 1 }
        // The active row may leave before Stop is published. A different command
        // must neither display the receipt nor consume the valid session.
        compose.runOnIdle { active = null }
        compose.runOnIdle { emit(1) }
        compose.runOnIdle { assertNull(visit.current); emit(2) }
        compose.waitUntil(5_000) { visit.current?.receiptPlace == CompanionReceiptPlace.CARD }
        val expected = timer.name + " · " + InstrumentationRegistry.getInstrumentation().targetContext.getString(
            R.string.companion_timer_duration, android.text.format.DateUtils.formatElapsedTime(60))
        compose.onAllNodesWithContentDescription(expected, useUnmergedTree = true).assertCountEquals(1)
        compose.onAllNodes(hasContentDescription(expected) and SemanticsMatcher.keyIsDefined(SemanticsProperties.LiveRegion),
            useUnmergedTree = true).assertCountEquals(1)
        compose.onNode(hasContentDescription(expected) and hasAnyAncestor(hasTestTag("expired")),
            useUnmergedTree = true).assertDoesNotExist()
    }

    @Test fun receiptBoundsRejectOnlySurfacesAboveScaffoldContent() {
        val header = CompanionHeaderEdge()
        val fab = Any()
        val receipt = Rect(50f, 30f, 120f, 55f)
        places.occupied[Any()] = receipt
        assertTrue(places.cardReceiptClear(receipt))
        assertFalse(places.cardReceiptClear(Rect.Zero))
        val bar = Rect(0f, 0f, 220f, 31f)
        places.registerHeader(header, bar, bar)
        assertFalse(places.cardReceiptClear(receipt))
        assertTrue(places.cardReceiptClear(receipt, inHeader = true))
        places.removeEdge(header)
        assertTrue(places.cardReceiptClear(receipt))
        places.setReceiptCover(fab, Rect(119f, 45f, 190f, 100f))
        assertFalse(places.cardReceiptClear(receipt))
        assertFalse(places.cardReceiptClear(receipt, inHeader = true))
        places.setReceiptCover(fab, Rect(120f, 45f, 190f, 100f))
        assertTrue(places.cardReceiptClear(receipt))
        places.setReceiptCover(fab, Rect.Zero)
        assertTrue(places.cardReceiptClear(receipt))
    }

    @Test fun anUnmovedCardWaitsForBothOverlaysToClearAndTheHeaderDoesNotBlockItself() {
        var header by mutableStateOf(true)
        var fab by mutableStateOf(true)
        val top = AtomicBoolean()
        val bottom = AtomicBoolean()
        val ownHeader = AtomicBoolean()
        compose.setContent {
            CompositionLocalProvider(LocalCompanionPresentation provides visit, LocalCompanionPlaces provides places) {
                Box(Modifier.size(180.dp)) {
                    Box(Modifier.size(40.dp).onVisibleReceiptDraw { top.set(true) }.background(Color.Red))
                    Box(Modifier.align(Alignment.BottomEnd).size(40.dp)
                        .onVisibleReceiptDraw { bottom.set(true) }.background(Color.Red))
                    if (header) Box(Modifier.fillMaxWidth().height(48.dp).companionHeaderEdge()
                        .onVisibleReceiptDraw(onCard = false) { ownHeader.set(true) }.background(Color.Blue))
                    if (fab) Box(Modifier.align(Alignment.BottomEnd).size(56.dp)
                        .companionReceiptCover().background(Color.Blue))
                }
            }
        }
        compose.waitUntil(5_000) { ownHeader.get() }
        compose.runOnIdle {
            assertFalse(top.get())
            assertFalse(bottom.get())
            header = false
        }
        compose.waitUntil(5_000) { top.get() }
        compose.runOnIdle { assertFalse(bottom.get()); fab = false }
        compose.waitUntil(5_000) { bottom.get() }
    }
}
