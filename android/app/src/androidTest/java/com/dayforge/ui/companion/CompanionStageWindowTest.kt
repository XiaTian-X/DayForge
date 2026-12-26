package com.dayforge.ui.companion

import android.graphics.Rect
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.annotation.RequiresApi
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalAccessibilityManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.dayforge.R
import com.dayforge.data.companion.*
import com.dayforge.data.local.AuthenticationSession
import com.dayforge.data.local.DatabaseEpochPublication
import com.dayforge.data.local.DatabaseObjectSelection
import com.dayforge.data.local.LocalDataSession
import com.dayforge.data.model.CheckFactChange
import com.dayforge.data.model.HabitType
import com.dayforge.data.repository.WidgetFactSnapshot
import com.dayforge.domain.model.CountActionIdentity
import com.dayforge.domain.service.CountActionGate
import com.dayforge.domain.service.CountLocalFact
import com.dayforge.domain.service.HabitCompletionOutcome
import com.dayforge.ui.CountButtonModel
import com.dayforge.ui.companion.CompanionActivity.CHECK
import com.dayforge.ui.companion.CompanionActivity.COUNT
import com.dayforge.ui.components.CompletionButton
import com.dayforge.ui.components.TimerState
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import java.util.UUID
import kotlin.math.roundToInt
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * A real isolated window and the production Host, with synthetic publications
 * held at explicit milestones. Real persistence and timer commands are covered
 * separately by CompanionNavigationJourneyTest.
 */
@RequiresApi(29)
@RunWith(AndroidJUnit4::class)
class CompanionStageWindowTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val clock get() = compose.mainClock.currentTime
    private val stageClock = { clock }
    private val publication = DatabaseEpochPublication(Any(), { true }, { it(); true }, { it() })
    private val session = LocalDataSession(AuthenticationSession(uuid(), uuid()), null, null)
    private val timer = CompanionTimer(uuid(), uuid(), "Study", false, publication)
    private var paused by mutableStateOf(false)
    private lateinit var cast: CompanionCast
    private lateinit var visit: CompanionVisit
    private lateinit var capture: CompanionStageCapture
    private lateinit var a: Card
    private lateinit var b: Card
    private lateinit var windowArea: Rect
    private fun uuid() = UUID.randomUUID().toString()

    private inner class Card(val key: String, val name: String, val kind: CompanionActivity, id: Long) {
        val selection = DatabaseObjectSelection.habit(id, uuid(), publication)
        val writing get() = if (kind == COUNT) "counting" else "writing"
        val command = uuid()
        private val fact = uuid()
        private val record = id + 100
        private val check = CheckFactChange(CheckFactChange.Kind.ADDED, record)
        private val countResult by lazy {
            mockk<CountButtonModel> {
                every { commandId } returns command
                every { kind } returns CountButtonModel.Kind.SAVED_ADD
            }
        }
        private var projected by mutableStateOf(false)
        lateinit var attempt: CompanionAttempt

        fun start() {
            attempt = requireNotNull(visit.request(selection, name, kind, intent = CompanionIntent.ADD) {
                fail("The frame observer must not invoke an action")
            })
            attempt.latestCompletion = { record.takeIf { projected } }
            attempt.admitted()
        }

        fun early() {
            if (kind == CHECK) attempt.localCheck(check) else {
                val identity = CountActionIdentity(session, selection.id, selection.uuid, null, null, null)
                val gate = mockk<CountActionGate> { every { isCurrent(identity) } returns true }
                val accept = requireNotNull(attempt.countObserver(identity, gate) { identity })
                accept(mockk<CountLocalFact> {
                    every { habitUuid } returns selection.uuid
                    every { commandId } returns command
                    every { undone } returns false
                })
            }
            assertFalse(attempt.hasSavedReceipt)
        }

        fun save() {
            if (kind == CHECK) attempt.check(HabitCompletionOutcome(checkChange = check))
            else attempt.count(countResult, fact, record, mockk<WidgetFactSnapshot> {
                every { claim.completionUuid } returns fact
            })
            projected = true
            attempt.finish()
            assertTrue(attempt.additionStillShown())
        }

        @Composable
        fun Content() {
            val row = currentCompanionVisit()
            Column(Modifier.fillMaxWidth().testTag(key).companionBounds(selection.uuid)
                .companionBounds().drawWithContent {
                    drawContent()
                    capture.card(key, row?.cardStatus(selection.uuid))
                }.padding(8.dp)) {
                Text(name)
                CompanionCardStatus(selection.uuid)
                if (kind == COUNT) CompletionButton(
                    completed = false, undoAvailable = false, habitType = HabitType.COUNTING,
                    targetValue = 3, currentCount = if (projected) 1 else 0,
                    countHabitUuid = selection.uuid, clippedCountName = name,
                    countCommandModel = if (projected) countResult else null,
                    onCheckIn = {}, onUndo = {}, textColor = MaterialTheme.colorScheme.onSurface
                )
            }
        }

        fun verify() {
            val phase = attempt.phase
            val button = phase == CompanionPhase.COUNT_SAVED
            val resource = when (phase) {
                CompanionPhase.WRITING -> R.string.companion_recording
                CompanionPhase.CHECK_ADD_READING, CompanionPhase.COUNT_ADD_READING -> R.string.companion_count_saved_reading
                CompanionPhase.SAVED -> R.string.companion_confirmed
                CompanionPhase.COUNT_SAVED -> R.string.count_action_saved_add
                else -> error("Unexpected $key phase $phase")
            }
            val named = "$name · " + compose.activity.getString(resource)
            val matcher = if (button) SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, named)
                else hasContentDescription(named)
            compose.onNode(matcher and hasAnyAncestor(hasTestTag(key)), useUnmergedTree = true).assertIsDisplayed()
        }
    }

    @Test(timeout = 150_000) fun homeTwoChecks() = exercise("habits", CHECK, CHECK)
    @Test(timeout = 150_000) fun homeCheckThenCount() = exercise("habits", CHECK, COUNT)
    @Test(timeout = 150_000) fun homeCountThenCheck() = exercise("habits", COUNT, CHECK)
    @Test(timeout = 150_000) fun homeTwoCounts() = exercise("habits", COUNT, COUNT)
    @Test(timeout = 150_000) fun goalsTwoChecks() = exercise("goals", CHECK, CHECK)
    @Test(timeout = 150_000) fun goalsCheckThenCount() = exercise("goals", CHECK, COUNT)
    @Test(timeout = 150_000) fun goalsCountThenCheck() = exercise("goals", COUNT, CHECK)
    @Test(timeout = 150_000) fun goalsTwoCounts() = exercise("goals", COUNT, COUNT)

    private fun open(page: String, cast: CompanionCast) {
        val activity = compose.activity
        capture = CompanionStageCapture(activity, stageClock) { work -> compose.runOnUiThread { work() } }
        val access = mockk<CompanionLibraryAccess> { every { isLive() } returns true }
        val library = mockk<CompanionLibrary> { coEvery { position(access, page) } returns null }
        val display = CompanionDisplay(false, { true }, access, CompanionMode.FULL, cast = cast)
        val model = mockk<CompanionDisplayModel>()
        every { model.library } returns library
        every { model.display } returns MutableStateFlow(display)
        compose.runOnUiThread { activity.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
        compose.setContent {
            MaterialTheme {
                CompositionLocalProvider(LocalAccessibilityManager provides null,
                    LocalCompanionFrameProbe provides capture.probe,
                    LocalCompanionStageClock provides stageClock) {
                    Box(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing)) {
                        Column(Modifier.fillMaxSize().background(Color.White).testTag("scene")
                            .onGloballyPositioned { windowArea = it.boundsInWindow().pixels() }) {
                            capture.Strip()
                            CompanionHost(model, page, timer.session, { true }, Modifier.fillMaxSize()) {
                                val current = currentCompanionVisit()
                                SideEffect { if (current != null) visit = current }
                                Box(Modifier.fillMaxSize()) {
                                    Column(Modifier.align(Alignment.BottomCenter)) {
                                        CompletionButton(completed = false, undoAvailable = false,
                                            modifier = Modifier.testTag("timer").companionBounds()
                                                .drawWithContent { drawContent(); capture.timer() },
                                            habitType = HabitType.TIMER, targetValue = 25, currentCount = 123,
                                            timerState = if (paused) TimerState.PAUSED else TimerState.RUNNING,
                                            onCheckIn = {}, onUndo = {}, textColor = MaterialTheme.colorScheme.onSurface)
                                        a.Content()
                                        b.Content()
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
        compose.waitUntil(5_000) { compose.onAllNodesWithTag("companion-character", true).fetchSemanticsNodes().size == 1 }
        compose.mainClock.autoAdvance = false
        compose.runOnIdle { visit.updateTimer(timer) }
        advance(96)
    }

    private fun advance(ms: Long) {
        compose.mainClock.advanceTimeBy(ms)
        compose.waitForIdle()
    }

    private fun exercise(page: String, first: CompanionActivity, second: CompanionActivity) {
        a = Card("a", if (first == CHECK) "Walk" else "Tea", first, 1)
        b = Card("b", if (second == CHECK) "Run" else "Water", second, 2)
        val actor = if (page == "habits") CompanionActor.CAT else CompanionActor.PANDA
        val temperament = if (second == COUNT) CompanionTemperament.HURRIED else CompanionTemperament.CALM
        cast = CompanionCast().withActor(actor).withTemperament(temperament)
        open(page, cast)
        compose.runOnIdle { a.start(); b.start() }
        advance(256)
        take("writing", b.writing, b, R.string.companion_pair_writing)
        compose.runOnIdle { b.early() }
        advance(96)
        take("local", "waiting", b)
        compose.runOnIdle { b.save() }
        advance(160)
        take("confirmed", if (second == COUNT) "count_mark" else "celebrate", b)
        val beforeSwitch = clock
        compose.runOnIdle {
            paused = true
            visit.updateTimer(timer.copy(paused = true))
        }
        // Observe the short action's handoff one rendered frame at a time.
        advance(512)
        repeat(10) { advance(16) }
        take("back-to-a", a.writing, a)
        compose.runOnIdle {
            capture.transition(beforeSwitch, a.attempt, b.attempt)
            assertSame(a.attempt, visit.waitingAttempt())
            if (page == "goals") {
                paused = false
                visit.updateTimer(timer)
            }
            a.save()
        }
        advance(864)
        take("relief", "relief", null, R.string.companion_pair_saved)
        val both = compose.activity.getString(R.string.companion_pair_saved, a.name, b.name)
        val shared = compose.onNode(hasText(both) and hasAnyAncestor(hasTestTag("companion-bubble")), true)
        val showing = shared.fetchSemanticsNode().id
        advance(1_120)
        assertEquals(showing, shared.assertIsDisplayed().fetchSemanticsNode().id)
        compose.runOnIdle { assertEquals(listOf(a.attempt, b.attempt), visit.relief) }
        take("settled", "relief", null, R.string.companion_pair_saved)
        val deadline = requireNotNull(capture.namedAt) + 1_600L
        while (clock + 16 < deadline) advance(16)
        assertTrue(clock in (deadline - 16) until deadline)
        assertEquals(showing, shared.assertIsDisplayed().fetchSemanticsNode().id)
        take("last-readable", "relief", null, R.string.companion_pair_saved)
        advance(48)
        take("timer", if (paused) "timer_pause" else "timer_focus", null)
        compose.runOnIdle {
            assertTrue(visit.inProgress().single().key == timer.session)
            assertNull(visit.relief)
            capture.save(page, actor.name, temperament.name)
        }
    }

    private fun androidx.compose.ui.geometry.Rect.pixels() =
        Rect(left.roundToInt(), top.roundToInt(), right.roundToInt(), bottom.roundToInt())

    private fun take(stage: String, pose: String, owner: Card?, pair: Int? = null) {
        a.verify()
        b.verify()
        val root = compose.onNodeWithTag("scene", true).fetchSemanticsNode().boundsInRoot.topLeft
        val areas = mutableMapOf<String, Rect>()
        fun record(part: String, tag: String) {
            val node = compose.onNodeWithTag(tag, true).assertIsDisplayed().fetchSemanticsNode()
            areas[part] = node.boundsInRoot.translate(-root).pixels()
        }
        record("a", "a")
        record("b", "b")
        record("timer", "timer")
        record("actor", "companion-character")
        val bubble = "companion-bubble"
        val bubbles = compose.onAllNodesWithTag(bubble, true).fetchSemanticsNodes()
        assertTrue(bubbles.size <= 1)
        if (bubbles.isNotEmpty()) record("bubble", bubble)
        if (pair != null) assertEquals(1, bubbles.size)
        if (bubbles.isNotEmpty()) {
            val label = if (pair != null) compose.activity.getString(pair, a.name, b.name) else {
                val item = requireNotNull(owner)
                val resource = when (item.attempt.phase) {
                    CompanionPhase.CHECK_ADD_READING, CompanionPhase.COUNT_ADD_READING -> R.string.companion_count_saved_reading
                    CompanionPhase.COUNT_SAVED, CompanionPhase.SAVED -> R.string.companion_confirmed
                    CompanionPhase.WRITING -> R.string.companion_recording
                    else -> error("Unexpected fact for $stage")
                }
                "${item.name} · " + compose.activity.getString(resource)
            }
            compose.onNode(hasText(label) and hasAnyAncestor(hasTestTag(bubble)), true).assertIsDisplayed()
            val lines = compose.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.Text)
                and hasAnyAncestor(hasTestTag(bubble)), true).fetchSemanticsNodes()
                .flatMap { it.config[SemanticsProperties.Text].map { text -> text.text } }
            assertTrue(lines.size in 1..2)
            if (stage == "writing") {
                // This roomy fixture pins the selected cues independently of production lookup.
                val expected = when {
                    b.kind == COUNT && cast.actor == CompanionActor.CAT -> R.string.cast_busy_count_hurried_cat
                    b.kind == COUNT -> R.string.cast_busy_count_hurried_panda
                    cast.actor == CompanionActor.CAT -> R.string.cast_busy_write_calm_cat
                    else -> R.string.cast_busy_write_calm_panda
                }
                assertEquals(listOf(label, compose.activity.getString(expected)), lines)
            }
            if (lines.size == 2) {
                val actual = lines.single { it != label }
                val aside = companionLine(compose.activity.resources, cast.actor, requireNotNull(cast.temperament),
                    pose, pose != "relief", owner?.writing)
                assertEquals(aside, actual)
            }
        }
        if (stage == "timer") assertTrue(bubbles.isEmpty())
        val bounds = Rect(windowArea)
        capture.copy(stage, bounds, areas, a.attempt, b.attempt) { frame ->
            assertEquals(pose, frame.pose)
            assertSame(owner?.attempt, frame.owner)
            assertNull(frame.answerKey)
            assertEquals(timer.session, frame.timerSession)
            assertEquals(if (paused) "timer_pause" else "timer_focus", frame.timerPose)
            if (owner != null) {
                assertEquals(owner.attempt.phase, frame.phase)
                assertEquals(owner.writing, frame.operationPose)
            }
            if (stage == "writing") assertTrue(frame.busy)
            if (stage == "back-to-a" || stage == "timer") assertNull(frame.event)
            val members = listOf(a.attempt, b.attempt)
            if (pose == "relief") {
                assertEquals(members, frame.group)
                assertSame(visit.relief, frame.group)
                assertSame(frame.group, frame.event)
            }
            val expected = if (pair != null) members else listOfNotNull(owner?.attempt)
            if (bubbles.isNotEmpty()) assertEquals(expected, frame.bubbleOwners)
            else assertTrue(frame.bubbleOwners.all { it in expected })
        }
        assertEquals(bounds, windowArea)
        a.verify()
        b.verify()
    }
}
