package com.dayforge.ui.metrics

import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.windowsizeclass.ExperimentalMaterial3WindowSizeClassApi
import androidx.compose.material3.windowsizeclass.WindowSizeClass
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewModelScope
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.dayforge.data.local.PhysicalDatabaseEpochFixture
import com.dayforge.data.local.entity.MetricEntity
import com.dayforge.data.model.CheckInResult
import com.dayforge.data.model.HabitSchedule
import com.dayforge.data.model.HabitType
import com.dayforge.data.repository.WidgetFactSnapshot
import com.dayforge.domain.model.IconReference
import com.dayforge.domain.model.ObjectAppearance
import com.dayforge.widget.IsolatedWidgetRefreshRule
import dagger.hilt.android.testing.HiltAndroidRule
import dagger.hilt.android.testing.HiltAndroidTest
import javax.inject.Inject
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout
import org.junit.runner.RunWith

/** Real Host/Hilt/controlled Room and original COUNT -> linked metric read plan.
 * These are exact producer-frame/assignment gates, not a claim about rendered pixels.
 */
@HiltAndroidTest
@RunWith(AndroidJUnit4::class)
class CompletionPromptEpochTest {
    @get:Rule(order = 0) val timeout = Timeout.seconds(150)
    @get:Rule(order = 1) val widgets = IsolatedWidgetRefreshRule()
    @get:Rule(order = 2) val epochs = PhysicalDatabaseEpochFixture()
    @get:Rule(order = 3) val hilt = HiltAndroidRule(this)
    @get:Rule(order = 4) val compose = createEmptyComposeRule()
    @Inject lateinit var preferences: com.dayforge.data.local.PreferencesManager
    @Inject lateinit var completion: com.dayforge.domain.service.HabitCompletionCoordinator
    @Inject lateinit var deletion: com.dayforge.domain.service.HabitDeletionCoordinator
    @Inject lateinit var windows: com.dayforge.ui.screens.dashboard.DashboardTimeWindowTicker
    @Inject lateinit var timers: com.dayforge.domain.service.HabitTimerCoordinator
    @Inject lateinit var counts: com.dayforge.domain.service.CountActionGate
    @Inject lateinit var coordinator: LinkedMetricCoordinator
    @Inject lateinit var goals: com.dayforge.domain.service.HabitLifecycleCoordinator
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    @Before fun start() = runBlocking<Unit> { hilt.inject(); epochs.connect(); epochs.login() }

    private suspend fun completed(): Pair<WidgetFactSnapshot, Long> = epochs.host.withGraph { graph ->
        val appearance = ObjectAppearance(IconReference.Role("habit.custom"), "#123456", "theme")
        val habitId = graph.habitRepository.createHabit("Count prompt", "", HabitType.COUNTING,
            1, "#123456", HabitSchedule.Daily, targetValue = 3, completionPolicy = "recurring",
            appearance = appearance, creationAuthority = graph.nextObjectCreator.capture())
        val metricId = graph.metricRepository.createMetric(MetricEntity(name = "Prompt measurement", unit = "kg",
            decimalPlaces = 2, iconResId = 1, colorHex = "#123456",
            appearance = ObjectAppearance(IconReference.Role("metric.custom"), "#123456", "theme")),
            creationAuthority = graph.nextObjectCreator.capture())
        graph.metricRepository.linkHabits(requireNotNull(graph.metricDao.getMetricById(metricId)), setOf(habitId))
        val habit = requireNotNull(graph.habitRepository.getHabitById(habitId))
        val identity = requireNotNull(graph.habitRepository.getCountSummary(habit).actionIdentity)
        val result = graph.checkInService.incrementCount(context, habitId, identity)
        assertTrue(result is CheckInResult.Success)
        val source = requireNotNull((result as CheckInResult.Success).followUp)
        assertNotNull(source.claim.completionUuid)
        assertEquals(1, graph.completionDao.getCompletionsInRange(habitId,
            java.time.LocalDate.parse(source.claim.date), java.time.LocalDate.parse(source.claim.date).plusDays(1)).size)
        source to metricId
    }

    private suspend fun checked(name: String, target: Int?, linked: Boolean = true): WidgetFactSnapshot =
        epochs.host.withGraph { graph ->
            val appearance = ObjectAppearance(IconReference.Role("habit.custom"), "#123456", "theme")
            val id = graph.habitRepository.createHabit(name, "", HabitType.CHECK_IN, 1, "#123456",
                HabitSchedule.Daily, targetValue = 1, targetCycles = target, failMode = com.dayforge.data.model.FailMode.STRICT,
                completionPolicy = "recurring", appearance = appearance, creationAuthority = graph.nextObjectCreator.capture())
            if (linked) {
                val metric = graph.metricRepository.createMetric(MetricEntity(name = "$name measure", unit = "kg",
                    decimalPlaces = 2, iconResId = 1, colorHex = "#123456",
                    appearance = ObjectAppearance(IconReference.Role("metric.custom"), "#123456", "theme")),
                    creationAuthority = graph.nextObjectCreator.capture())
                graph.metricRepository.linkHabits(requireNotNull(graph.metricDao.getMetricById(metric)), setOf(id))
            }
            val habit = requireNotNull(graph.habitRepository.getHabitById(id))
            val identity = requireNotNull(graph.habitRepository.getCheckProjection(habit).actionIdentity)
            val result = graph.checkInService.toggleCheckIn(context, id, habit.uuid, identity = identity) as CheckInResult.Success
            assertTrue(result.completed)
            requireNotNull(result.followUp)
        }

    private suspend fun publishGoal(source: WidgetFactSnapshot, request: CompletionPromptRequest) {
        epochs.host.withGraph {
            goals.showGoalCompletion(source, isCurrent = { coordinator.isCurrentCompletionPrompt(request) }) { next, current ->
                assertEquals(source.claim.completionUuid, next.claim.completionUuid)
                assertEquals(source.claim.roundHead, next.claim.roundHead)
                coordinator.showCompletionPrompt(next, request, current)
            }
        }
    }

    @Test fun twoGoalsFinishFirstContinueSecondAndFillFirstOriginalMetric() = runBlocking<Unit> { paired(false) }

    @Test fun reversedGoalsFinishBContinueAAndFillBOriginalMetric() = runBlocking<Unit> { paired(true) }

    private suspend fun paired(reverse: Boolean) {
        val names = if (reverse) listOf("B", "A") else listOf("A", "B")
        val requests = names.map { coordinator.capturePagePrompt(invite = true) }
        val sources = names.map { checked(it, 1) }
        sources.zip(requests).forEach { (source, request) -> publishGoal(source, request) }
        val visible = requireNotNull(goals.goalFrames.value)
        assertEquals(names.first(), visible.value.habitName)
        val other = visible.value.otherGoals.single()
        assertEquals(names.last(), other.habitName)
        val stale = goals.captureGoalCompletion(true, visible)
        goals.selectGoal(other)
        assertFalse(stale())
        val selected = requireNotNull(goals.goalFrames.value)
        assertEquals(names.last(), selected.value.habitName)
        val decide = goals.captureGoalCompletion(false, selected)
        assertTrue(decide())
        assertFalse(decide())
        val retained = requireNotNull(goals.goalFrames.value)
        assertEquals(names.first(), retained.value.habitName)
        assertTrue(goals.captureGoalCompletion(true, retained)())
        assertNull(goals.goalFrames.value)
        assertNull(coordinator.postCheckInState.value)
        val invitations = coordinator.invitations.value.associateBy { it.habitName }
        assertEquals(setOf("A", "B"), invitations.keys)
        val fill = if (reverse) "B" else "A"
        val skip = if (reverse) "A" else "B"
        coordinator.openInvitation(invitations.getValue(fill))
        val frame = requireNotNull(coordinator.postCheckInFrames.value)
        val form = requireNotNull(frame.value)
        coordinator.openInvitation(invitations.getValue(skip))
        assertSame(frame, coordinator.postCheckInFrames.value)
        assertEquals(listOf(skip), coordinator.invitations.value.map { it.habitName })
        epochs.host.withSourceGraph(frame.publication) {
            coordinator.deferPrompt(form, frame)
        }
        assertEquals(2, coordinator.invitations.value.size)
        coordinator.openInvitation(invitations.getValue(fill))
        val reopened = requireNotNull(coordinator.postCheckInFrames.value)
        assertSame(form, reopened.value)
        val metric = form.linkedMetrics.single().metricId
        epochs.host.withSourceGraph(reopened.publication) {
            assertTrue(coordinator.recordMetricValues(form.habitId,
                listOf(com.dayforge.ui.components.MetricValueInput(metric, 2.75, "original form")),
                expectedFactPrompt = requireNotNull(form.factPrompt), frame = reopened))
            coordinator.closePrompt(form, reopened)
        }
        coordinator.openInvitation(invitations.getValue(skip))
        val skipFrame = requireNotNull(coordinator.postCheckInFrames.value)
        val skipForm = requireNotNull(skipFrame.value)
        epochs.host.withSourceGraph(skipFrame.publication) {
            coordinator.skipPrompt(skipForm.habitId, expectedFactPrompt = requireNotNull(skipForm.factPrompt), frame = skipFrame)
        }
        assertTrue(coordinator.invitations.value.isEmpty())
        assertNull(coordinator.postCheckInState.value)
        epochs.host.withGraph { graph ->
            sources.forEach { source ->
                val habit = requireNotNull(graph.habitRepository.getHabitById(source.habit.id))
                assertEquals(habit.name == names.last(), habit.isActive)
                if (habit.isActive) assertEquals(com.dayforge.data.model.FailMode.LOOSE, habit.failMode)
                val day = java.time.LocalDate.parse(source.claim.date)
                assertEquals(source.claim.completionUuid,
                    graph.completionDao.getCompletionsInRange(habit.id, day, day.plusDays(1)).single().uuid)
            }
            assertEquals(1, graph.metricLogDao.countAll())
            assertEquals(2.75, graph.metricLogDao.getLogsInRange(metric, 0L, Long.MAX_VALUE).single().value, 0.0)
        }
    }

    @Test fun originalCheckWaitsOnlyToRouteItsOptionalInputAndDropsAnExpiredVisit() = runBlocking<Unit> {
        suspend fun resolve(name: String, invite: Boolean, leave: Boolean) {
            val waiting = CompletableDeferred<Unit>()
            val choice = CompletableDeferred<Boolean>()
            val here = java.util.concurrent.atomic.AtomicBoolean(true)
            lateinit var pending: Job
            val request = coordinator.capturePagePrompt(PageMetricRouting(here::get,
                reading = { !choice.isCompleted }, launch = { work -> pending = launch { work() } }) {
                waiting.complete(Unit)
                choice.await()
            })
            val fact = checked(name, null)
            // The actual graph operation and its lease return while the selection is still unread.
            epochs.host.withGraph { coordinator.showCompletionPrompt(fact, request) }
            withTimeout(15_000) { waiting.await() }
            assertFalse(choice.isCompleted)
            assertTrue(pending.isActive)
            assertNull(coordinator.postCheckInState.value)
            assertTrue(coordinator.invitations.value.isEmpty())
            here.set(!leave)
            choice.complete(invite)
            withTimeout(15_000) { pending.join() }
            epochs.host.withGraph { graph ->
                val day = java.time.LocalDate.parse(fact.claim.date)
                assertEquals(fact.claim.completionUuid,
                    graph.completionDao.getCompletionsInRange(fact.habit.id, day, day.plusDays(1)).single().uuid)
                assertEquals(0, graph.metricLogDao.countAll())
            }
            when {
                leave -> {
                    assertNull(coordinator.postCheckInState.value)
                    assertTrue(coordinator.invitations.value.isEmpty())
                }
                invite -> {
                    assertNull(coordinator.postCheckInState.value)
                    assertEquals(name, coordinator.invitations.value.single().habitName)
                    coordinator.openInvitation(coordinator.invitations.value.single())
                }
                else -> assertTrue(coordinator.invitations.value.isEmpty())
            }
            if (!leave) {
                val frame = requireNotNull(coordinator.postCheckInFrames.value)
                assertEquals(fact.claim.completionUuid, frame.value?.factPrompt?.source?.completionUuid)
                epochs.host.withSourceGraph(frame.publication) { coordinator.closePrompt(requireNotNull(frame.value), frame) }
            }
        }
        resolve("Expired before selection", false, leave = true)
        resolve("Original direct route", false, leave = false)
        resolve("Original named invitation", true, leave = false)
    }

    @Test fun goalWithoutLinksAndIndependentMetricKeepAnAlreadyOpenedForm() = runBlocking<Unit> {
        val metricSource = checked("Open form", null)
        val request = coordinator.capturePagePrompt(invite = false)
        epochs.host.withGraph { coordinator.showCompletionPrompt(metricSource, request) }
        val form = requireNotNull(coordinator.postCheckInFrames.value)
        val goal = checked("No metric", 1, linked = false)
        val goalRequest = coordinator.capturePagePrompt(invite = true)
        publishGoal(goal, goalRequest)
        val second = checked("Later invitation", null)
        epochs.host.withGraph { coordinator.showCompletionPrompt(second, coordinator.capturePagePrompt(invite = true)) }
        assertSame(form, coordinator.postCheckInFrames.value)
        assertEquals(listOf(second.habit.name), coordinator.invitations.value.map { it.habitName })
        val goalFrame = requireNotNull(goals.goalFrames.value)
        assertTrue(goals.captureGoalCompletion(true, goalFrame)())
        assertSame(form, coordinator.postCheckInFrames.value)
        assertEquals(listOf(second.habit.name), coordinator.invitations.value.map { it.habitName })
        val old = coordinator.invitations.value.single()
        epochs.login()
        assertTrue(coordinator.invitations.value.isEmpty())
        assertNull(coordinator.postCheckInFrames.value)
        val expired = runCatching { coordinator.openInvitation(old) }.exceptionOrNull()
        assertTrue(expired == null || expired is IllegalStateException)
        assertNull(coordinator.postCheckInFrames.value)
    }

    @OptIn(ExperimentalMaterial3WindowSizeClassApi::class)
    @Test fun dashboardKeepsTypedValueAndFocusWhileAnotherGoalArrives() = runBlocking<Unit> {
        val a = checked("Reading", null)
        val b = checked("Walking", 1)
        epochs.host.withGraph { coordinator.showCompletionPrompt(a, coordinator.capturePagePrompt(invite = true)) }
        val store = ViewModelStore()
        val model = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main.immediate) {
            com.dayforge.ui.screens.dashboard.DashboardViewModel(context, epochs.host, completion, deletion, windows,
                goals, timers, preferences, coordinator, counts).also { store.put("goals", it) }
        }
        val modelJob = requireNotNull(model.viewModelScope.coroutineContext[kotlinx.coroutines.Job])
        try {
            ActivityScenario.launch(ComponentActivity::class.java).use { scenario ->
                scenario.onActivity { screen -> screen.setContent { MaterialTheme {
                    val size = WindowSizeClass.calculateFromSize(DpSize(400.dp, 800.dp))
                    com.dayforge.ui.screens.dashboard.DashboardScreen(model, size, {}, {}, {}, {})
                } } }
                val fill = context.getString(com.dayforge.R.string.followup_fill_metric, a.habit.name)
                fun waitFor(matcher: SemanticsMatcher) {
                    compose.waitUntil(15_000) { compose.onAllNodes(matcher).fetchSemanticsNodes().size == 1 }
                }
                waitFor(hasText(fill) and hasClickAction())
                compose.onNodeWithText(fill).performClick()
                val label = hasText("Reading measure (kg)") and hasSetTextAction()
                waitFor(label)
                val field = compose.onNode(label)
                field.performClick()
                field.performTextInput("12.75")
                field.assertIsFocused()
                val frame = requireNotNull(coordinator.postCheckInFrames.value)
                publishGoal(b, coordinator.capturePagePrompt(invite = true))
                compose.waitForIdle()
                field.assertIsFocused()
                field.assertTextContains("12.75")
                assertSame(frame, coordinator.postCheckInFrames.value)
                val confirm = hasText(context.getString(com.dayforge.R.string.action_confirm_complete)) and hasClickAction()
                compose.onAllNodes(confirm).assertCountEquals(0)
                compose.onNodeWithText(context.getString(com.dayforge.R.string.post_checkin_record)).performClick()
                waitFor(confirm)
                compose.onNode(confirm).performClick()
                waitFor(hasText(context.getString(com.dayforge.R.string.followup_fill_metric, b.habit.name)) and hasClickAction())
                epochs.host.withGraph { graph ->
                    assertEquals(1, graph.metricLogDao.countAll())
                    val metric = requireNotNull(frame.value).linkedMetrics.single().metricId
                    assertEquals(12.75, graph.metricLogDao.getLogsInRange(metric, 0L, Long.MAX_VALUE).single().value, 0.0)
                    assertFalse(requireNotNull(graph.habitRepository.getHabitById(b.habit.id)).isActive)
                }
            }
        } finally {
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main.immediate) { store.clear() }
            kotlinx.coroutines.withTimeout(5_000) { modelJob.join() }
        }
    }

    @Test fun originalCompletionReadPlanPublishesExactHostFrameAndReloginRevokesAssignment() = runBlocking<Unit> {
        val (source, metricId) = completed()
        val before = epochs.exactMain()
        val stale = coordinator.captureCompletionPrompt()
        val current = coordinator.captureCompletionPrompt()
        epochs.host.withGraph { coordinator.showCompletionPrompt(source, stale) }
        assertNull(coordinator.postCheckInFrames.value)
        epochs.host.withGraph { coordinator.showCompletionPrompt(source, current) }
        val frame = requireNotNull(coordinator.postCheckInFrames.value)
        val state = requireNotNull(frame.value)
        assertSame(state, coordinator.postCheckInState.value)
        assertSame(source, state.factPrompt?.completion)
        assertSame(source.claim, state.factPrompt?.source)
        assertEquals(metricId, state.linkedMetrics.single().metricId)
        assertEquals(source.habit.uuid, state.habitUuid)
        var assignments = 0
        assertTrue(coordinator.publishPromptFrame(frame) { assignments++ })
        assertEquals(1, assignments)
        epochs.host.withGraph { coordinator.showCompletionPrompt(source, coordinator.captureCompletionPrompt()) }
        assertSame(frame, coordinator.postCheckInFrames.value)
        assertEquals(before, epochs.exactMain())
        epochs.login() // Same account, real new authentication generation; no database replacement.
        assertNull(coordinator.postCheckInFrames.value)
        assertFalse(coordinator.publishPromptFrame(frame) { assignments++ })
        assertEquals(1, assignments)
        assertEquals(before, epochs.exactMain())
    }

    @Test fun actualClearReplacesOwnerAndOldPromptFrameCannotPublishOrSaveIntoNewGraph() = runBlocking<Unit> {
        val (source, metricId) = completed()
        epochs.host.withGraph { coordinator.showCompletionPrompt(source, coordinator.captureCompletionPrompt()) }
        val frame = requireNotNull(coordinator.postCheckInFrames.value)
        val proof = requireNotNull(frame.value?.factPrompt)
        assertEquals(metricId, frame.value?.linkedMetrics?.single()?.metricId)
        assertTrue(coordinator.publishPromptFrame(frame) { })
        epochs.clearAndAwaitReplacement()
        val before = epochs.exactMain()
        assertNull(coordinator.postCheckInFrames.value)
        assertFalse(coordinator.publishPromptFrame(frame) { fail("Old owner prompt assigned") })
        var entered = false
        val failure = try {
            epochs.host.withSourceGraph(frame.publication) { entered = true }
            null
        } catch (error: IllegalStateException) { error }
        assertEquals("DATABASE_EPOCH_INPUT_EXPIRED", failure?.message)
        assertFalse(entered)
        assertSame(source, proof.completion)
        assertEquals(before, epochs.exactMain())
    }
}
