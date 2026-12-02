package com.dayforge.ui

import android.content.Context
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.windowsizeclass.ExperimentalMaterial3WindowSizeClassApi
import androidx.compose.material3.windowsizeclass.WindowSizeClass
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewModelScope
import androidx.room.withTransaction
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.dayforge.R
import com.dayforge.data.companion.*
import com.dayforge.ui.companion.*
import com.dayforge.data.local.DatabaseEpochValue
import com.dayforge.data.local.DatabaseObjectSelection
import com.dayforge.data.local.PhysicalDatabaseEpochFixture
import com.dayforge.data.local.PreferencesManager
import com.dayforge.data.local.entity.HabitEntity
import com.dayforge.data.model.HabitSchedule
import com.dayforge.data.model.HabitType
import com.dayforge.data.repository.CountCommandPendingRepository
import com.dayforge.data.repository.CountCommandRecords
import com.dayforge.data.repository.CountCommandStore
import com.dayforge.domain.service.*
import com.dayforge.ui.metrics.LinkedMetricCoordinator
import com.dayforge.ui.recovery.CountCommandRecoveryPanel
import com.dayforge.ui.recovery.CountCommandRecoveryViewModel
import com.dayforge.ui.screens.dashboard.*
import com.dayforge.ui.screens.nested.*
import com.dayforge.widget.IsolatedWidgetRefreshRule
import dagger.hilt.android.testing.HiltAndroidRule
import dagger.hilt.android.testing.HiltAndroidTest
import java.util.UUID
import java.util.TimeZone
import java.time.Instant
import java.time.ZoneId
import javax.inject.Inject
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Actual Hilt/Host/Room and both original visible COUNT screens. ADD is the real Compose
 * button; UNDO/floor use each original public VM API and its captured source (not invented
 * minus controls). T2 is accepted model delivery, not a frame-latency or pixel SLA claim. */
@HiltAndroidTest
@RunWith(AndroidJUnit4::class)
class CountButtonCommandPhysicalTest {
    private val readFault = CountCompanionReadFault()
    @get:Rule(order = 0) val widgets = IsolatedWidgetRefreshRule()
    @get:Rule(order = 1) val epochs = PhysicalDatabaseEpochFixture().also { it.nativeFactory = readFault }
    @get:Rule(order = 2) val hilt = HiltAndroidRule(this)
    @get:Rule(order = 3) val compose = createEmptyComposeRule()
    @Inject lateinit var preferences: PreferencesManager
    @Inject lateinit var completion: HabitCompletionCoordinator
    @Inject lateinit var deletion: HabitDeletionCoordinator
    @Inject lateinit var windows: DashboardTimeWindowTicker
    @Inject lateinit var lifecycle: HabitLifecycleCoordinator
    @Inject lateinit var timers: HabitTimerCoordinator
    @Inject lateinit var metrics: LinkedMetricCoordinator
    @Inject lateinit var counts: CountActionGate
    private val context: Context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val models = ViewModelStore()
    private var model: ViewModel? = null
    private var activity: ActivityScenario<ComponentActivity>? = null
    private var dashboard: DashboardViewModel? = null
    private var nested: NestedViewModel? = null
    private lateinit var habit: HabitEntity
    private var originalZone: TimeZone? = null
    private var trialFiles: java.io.File? = null
    private val activePage = mutableStateOf("habits")
    private var display: CompanionDisplayModel? = null
    private var inspected: DatabaseObjectSelection? = null
    private val frames: StateFlow<DatabaseEpochValue<Map<String, CountButtonModel>>?> get() =
        dashboard?.countButtonFrame ?: requireNotNull(nested).countButtonFrame

    @Before fun connect() = runBlocking<Unit> {
        originalZone = TimeZone.getDefault()
        // Exercise original real clock/zone code with a genuine IANA zone whose noon is
        // safely away from this150s case's day boundary. Midnight semantics have separate gates.
        val now = Instant.now()
        val zone = ZoneId.getAvailableZoneIds().asSequence().filter { it.startsWith("Etc/GMT") }.sorted()
            .map(ZoneId::of).first { now.atZone(it).hour == 12 }
        TimeZone.setDefault(TimeZone.getTimeZone(zone))
        hilt.inject(); epochs.connect(); epochs.login()
    }
    @After fun finish() = runBlocking<Unit> {
        try {
            activity?.close(); activity = null
            model?.let { original ->
                val job = withContext(Dispatchers.Main.immediate) {
                    requireNotNull(original.viewModelScope.coroutineContext[Job]).also { models.clear() }
                }
                withTimeout(5_000) { job.join() }
            }
        } finally {
            originalZone?.let(TimeZone::setDefault)
            trialFiles?.let { assertTrue(it.deleteRecursively()) }
        }
    }
    @OptIn(ExperimentalMaterial3WindowSizeClassApi::class)
    private suspend fun open(child: Boolean, scrollable: Boolean = false, singleCountdown: Boolean = false) {
        val goal = HabitEntity(id = 801, name = "Count command parent", habitType = HabitType.GOAL,
            iconResId = 1, colorHex = "#123456", schedule = HabitSchedule.Daily, uuid = UUID.randomUUID().toString())
        habit = HabitEntity(id = 802, name = "Count command button", habitType = HabitType.COUNTING,
            iconResId = 1, colorHex = "#123456", schedule = HabitSchedule.Daily,
            targetValue = if (singleCountdown) 1 else 10, isCountdown = singleCountdown,
            uuid = UUID.randomUUID().toString(), parentHabitId = goal.uuid.takeIf { child })
        epochs.current { graph -> graph.database.withTransaction {
            val sql = graph.database.openHelper.writableDatabase
            sql.execSQL("UPDATE sync_control SET suppressOutbox=1 WHERE id=1")
            if (child) assertEquals(goal.id, graph.habitDao.insert(goal))
            assertEquals(habit.id, graph.habitDao.insert(habit))
            if (scrollable) repeat(12) { index ->
                graph.habitDao.insert(goal.copy(id = 900L + index, name = "Other goal $index",
                    uuid = UUID.randomUUID().toString(), createdAt = goal.createdAt - 1000L - index))
            }
            sql.execSQL("UPDATE sync_control SET suppressOutbox=0 WHERE id=1")
        } }
        if (child) preferences.setExpandedParentUuids(setOf(goal.uuid))
        withContext(Dispatchers.Main.immediate) {
            model = if (child) NestedViewModel(context, epochs.host, completion, deletion, preferences, metrics, lifecycle, timers, counts)
                .also { nested = it }
            else DashboardViewModel(context, epochs.host, completion, deletion, windows, lifecycle, timers, preferences, metrics, counts)
                .also { dashboard = it }
            models.put("actual-count-screen", requireNotNull(model))
        }
        activity = ActivityScenario.launch(ComponentActivity::class.java).also { scenario -> scenario.onActivity { screen ->
            screen.setContent { MaterialTheme {
                val size = WindowSizeClass.calculateFromSize(DpSize(400.dp, 800.dp))
                val surface: @Composable () -> Unit = {
                    if (child) NestedScreen(requireNotNull(nested), size, {}, onHabitSelection = { inspected = it })
                    else DashboardScreen(requireNotNull(dashboard), size, {}, {}, {}, {})
                }
                val companion = display
                if (companion == null) surface() else {
                    val page = activePage.value
                    CompanionHost(companion, page, screen, { activePage.value == page }, Modifier.fillMaxSize()) {
                        if (page == if (child) "goals" else "habits") surface() else QuietCompanion()
                    }
                }
            } }
        } }
        selection()
    }
    private suspend fun selection(): DatabaseObjectSelection = withTimeout(45_000) {
        dashboard?.let { visible ->
            val row = visible.habitsWithStats.first { rows -> rows.any { it.habit.uuid == habit.uuid && it.sourceEpoch?.isCurrentInMemory() == true && it.countActionIdentity != null } }
                .single { it.habit.uuid == habit.uuid }
            requireNotNull(row.renderedSelection())
        } ?: requireNotNull(nested).let { visible ->
            val row = visible.topLevelHabitsWithChildren.first { parents -> parents.flatMap { it.children }.any { it.habit.uuid == habit.uuid && it.sourceEpoch?.isCurrentInMemory() == true && it.countActionIdentity != null } }
                .flatMap { it.children }.single { it.habit.uuid == habit.uuid }
            requireNotNull(row.renderedSelection())
        }
    }
    private suspend fun accepted(kind: CountButtonModel.Kind): CountButtonModel {
        val frame = withTimeout(45_000) { frames.first { it?.value?.get(habit.uuid)?.kind == kind } }!!
        assertTrue(frame.publication.belongsTo(epochs.host)); assertTrue(frame.publication.isCurrentInMemory())
        val result = requireNotNull(frame.value[habit.uuid]); assertNotNull(result.commandId)
        withTimeout(45_000) { counts.busyHabitIds.first { habit.id !in it } }
        return result
    }
    private suspend fun status(id: String): CountCommandRecords.Status = epochs.current { graph ->
        val input = graph.database.withTransaction {
            graph.database.openHelper.writableDatabase.query("SELECT intentJson FROM count_command_intents WHERE commandId=?", arrayOf(id)).use {
                assertTrue(it.moveToFirst()); val bytes = it.getString(0).toByteArray(Charsets.UTF_8)
                assertFalse(it.moveToNext()); CountCommandRecords.Intent.decode(bytes, bytes.size) {}
            }
        }
        CountCommandStore(graph.database, epochs.tokens, epochs.sessions).resolve(CountCommandStore.Reference(input.commandId,
            input.inputHash, input.namespace.hash, input.namespace.dataset)).historical.status
    }
    private suspend fun assertNative(facts: Int, sources: Int) = epochs.current { graph ->
        assertEquals(facts, graph.database.completionDao().getAllCompletionsOnce().size)
        assertEquals(sources, graph.database.syncOutboxDao().getAll().count { it.recordType == "completion" })
        graph.database.openHelper.writableDatabase.query("SELECT count(*) FROM metric_logs").use {
            assertTrue(it.moveToFirst()); assertEquals(0L, it.getLong(0)); assertFalse(it.moveToNext())
        }
    }
    private suspend fun decrement() {
        val original = selection()
        withContext(Dispatchers.Main.immediate) {
            dashboard?.decrementCount(habit.id, original) ?: requireNotNull(nested).decrementCount(habit.id, original)
        }
    }
    private suspend fun visibleAddThenOriginalUndo(child: Boolean) {
        open(child)
        val label = context.getString(R.string.action_check_in)
        compose.waitUntil(45_000) { compose.onAllNodesWithText(label).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText(label).performClick()
        val added = accepted(CountButtonModel.Kind.SAVED_ADD)
        compose.onNode(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, context.getString(R.string.count_action_saved_add))).assertExists()
        assertNative(1, 1)
        assertEquals(CountCommandRecords.Delivery.CLOSED, status(requireNotNull(added.commandId)).delivery)
        decrement()
        val undo = accepted(CountButtonModel.Kind.SAVED_UNDO)
        assertNotEquals(added.commandId, undo.commandId)
        val undoPage = CountCompanionPage().also { it.enter() }
        val undoFeedback = requireNotNull(undoPage.request(selection()))
        undoFeedback.admitted(); undoFeedback.committed(undo)
        assertNull(undoFeedback.drawable(habit.uuid, undo))
        compose.onNode(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, context.getString(R.string.count_action_saved_undo))).assertExists()
        assertNative(0, 2)
        assertEquals(CountCommandRecords.Delivery.DELIVERED, status(requireNotNull(undo.commandId)).delivery)
    }
    private suspend fun originalFloorNoEffect(child: Boolean) {
        open(child)
        val queued = epochs.current { it.database.syncOutboxDao().getAll() }
        decrement(); val noEffect = accepted(CountButtonModel.Kind.NO_EFFECT)
        compose.onNode(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, context.getString(R.string.count_action_no_effect))).assertExists()
        assertNative(0, 0)
        epochs.current { assertEquals(queued, it.database.syncOutboxDao().getAll()) }
        val floorPage = CountCompanionPage().also { it.enter() }
        val floorFeedback = requireNotNull(floorPage.request(selection()))
        floorFeedback.admitted(); floorFeedback.committed(noEffect)
        assertNull(floorFeedback.drawable(habit.uuid, noEffect))
        val stored = status(requireNotNull(noEffect.commandId))
        assertEquals(CountCommandRecords.Execution.NO_EFFECT, stored.execution)
        assertEquals(CountCommandRecords.Delivery.DELIVERED, stored.delivery)
    }
    @Test(timeout = 150_000) fun optionalDashboardCompanionOnlyShowsANewlyAdmittedAndCommittedAddition() = runBlocking<Unit> {
        val previous = preferences.countCompanionEnabled.first()
        try {
            preferences.setCountCompanionEnabled(true)
            open(false)
            val label = context.getString(R.string.action_check_in)
            compose.waitUntil(45_000) { compose.onAllNodesWithText(label).fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty() }
            val saved = compose.onNodeWithTag("count-companion-saved", useUnmergedTree = true)
            val writing = compose.onNodeWithTag("count-companion-recording", useUnmergedTree = true)
            saved.assertDoesNotExist()
            writing.assertDoesNotExist()
            compose.onNodeWithText(label).performClick()
            val added = accepted(CountButtonModel.Kind.SAVED_ADD)
            compose.waitUntil(45_000) {
                compose.onAllNodesWithTag("count-companion-saved", useUnmergedTree = true)
                    .fetchSemanticsNodes(atLeastOneRootRequired = false).size == 1
            }
            val image = saved.assertIsDisplayed().fetchSemanticsNode()
            val imageBounds = image.boundsInRoot
            val actionBounds = compose.onNode(hasText(label) and hasClickAction()).fetchSemanticsNode().boundsInRoot
            assertFalse("The companion must leave the count button unobstructed", imageBounds.overlaps(actionBounds))
            val decoration = image.config
            assertFalse(decoration.contains(SemanticsProperties.ContentDescription))
            assertFalse(decoration.contains(SemanticsProperties.StateDescription))
            assertFalse(decoration.contains(SemanticsActions.OnClick))
            val savedStatus = SemanticsMatcher.expectValue(SemanticsProperties.StateDescription,
                context.getString(R.string.count_action_saved_add))
            compose.onAllNodes(savedStatus).assertCountEquals(1)

            // The real visit and its retained model are independent. Resuming cannot replay that result.
            val screen = requireNotNull(activity)
            screen.moveToState(androidx.lifecycle.Lifecycle.State.CREATED)
            screen.moveToState(androidx.lifecycle.Lifecycle.State.RESUMED)
            compose.onNodeWithText(label).assertIsDisplayed()
            assertEquals(added.commandId, frames.value?.value?.get(habit.uuid)?.commandId)
            saved.assertDoesNotExist()
            writing.assertDoesNotExist()

            val original = selection()
            val page = CountCompanionPage()
            page.enter()
            val admitted = requireNotNull(page.request(original))
            assertNull(page.current)
            admitted.admitted()
            assertEquals(R.drawable.count_companion_recording, admitted.drawable(habit.uuid, added))
            val declined = requireNotNull(page.request(original))
            assertSame(admitted, page.current)
            admitted.committed(added)
            assertEquals(R.drawable.count_companion_saved, admitted.drawable(habit.uuid, added))
            val duplicate = requireNotNull(page.request(original))
            duplicate.admitted()
            duplicate.committed(added)
            assertNull(duplicate.drawable(habit.uuid, added))
            assertNull(admitted.drawable(habit.uuid, added))
            page.leave(); page.enter()
            declined.admitted()
            assertNull(page.current)
            assertNull(declined.drawable(habit.uuid, added))

            preferences.setCountCompanionEnabled(false)
            compose.onNodeWithText(label).assertIsEnabled().performClick()
            withTimeout(45_000) { frames.first { fresh -> fresh?.value?.get(habit.uuid)?.let {
                it.kind == CountButtonModel.Kind.SAVED_ADD && it.commandId != added.commandId
            } == true } }
            withTimeout(45_000) { counts.busyHabitIds.first { habit.id !in it } }
            compose.onAllNodes(savedStatus).assertCountEquals(1)
            saved.assertDoesNotExist()
            writing.assertDoesNotExist()
            assertNative(2, 2)
        } finally { preferences.setCountCompanionEnabled(previous) }
    }

    @Test(timeout = 150_000) fun savedCountWithFailedProgressHasNoAcceptedButtonOrWaveAndIsRecoverable() =
        runBlocking { verifyFailedRead(CountCompanionReadFault.At.PROGRESS) }

    @Test(timeout = 150_000) fun failedMetricPreparationRetainsTheAcceptedCountAndWaveOnlyOnTheOriginalPage() =
        runBlocking { verifyFailedRead(CountCompanionReadFault.At.PROMPT_PREFERENCE) }

    private suspend fun verifyFailedRead(at: CountCompanionReadFault.At) {
        val previous = preferences.countCompanionEnabled.first()
        try {
            preferences.setCountCompanionEnabled(true)
            open(child = false)
            val button = context.getString(R.string.action_check_in)
            compose.waitUntil(45_000) { compose.onAllNodesWithText(button).fetchSemanticsNodes().isNotEmpty() }
            readFault.arm(at)
            compose.onNodeWithText(button).assertIsEnabled().performClick()
            val command = withTimeout(45_000) { readFault.failedCommand.await() }
            withTimeout(45_000) { counts.busyHabitIds.first { habit.id !in it } }
            val saved = compose.onNodeWithTag("count-companion-saved", useUnmergedTree = true)
            val savedStatus = SemanticsMatcher.expectValue(SemanticsProperties.StateDescription,
                context.getString(R.string.count_action_saved_add))
            compose.onNodeWithTag("count-companion-recording", useUnmergedTree = true).assertDoesNotExist()
            if (at == CountCompanionReadFault.At.PROGRESS) {
                assertNull(frames.value?.value?.get(habit.uuid))
                compose.onAllNodes(savedStatus).assertCountEquals(0)
                saved.assertDoesNotExist()
            } else {
                assertEquals(command, accepted(CountButtonModel.Kind.SAVED_ADD).commandId)
                compose.onAllNodes(savedStatus).assertCountEquals(1)
                saved.assertIsDisplayed()
            }
            verifyOriginalRecovery(command)
        } finally {
            preferences.setCountCompanionEnabled(previous)
        }
    }

    private suspend fun originalBusinessRows() = epochs.current { graph -> graph.database.withTransaction {
        val fact = graph.completionDao.getAllCompletionsOnce().single()
        val outbox = graph.database.syncOutboxDao().getAll().single { it.recordType == "completion" }
        assertEquals(habit.id, fact.habitId)
        assertEquals(1, fact.value)
        assertEquals(fact.uuid, outbox.entityUuid)
        assertEquals(0, graph.metricLogDao.countAll())
        fact to outbox
    } }

    private suspend fun verifyOriginalRecovery(command: String) {
        val original = originalBusinessRows()
        val workflow = CountCommandRecoveryWorkflow(context, epochs.host, counts)
        val recovery = withContext(Dispatchers.Main.immediate) {
            CountCommandRecoveryViewModel(epochs.host, workflow).also { models.put("original-recovery", it) }
        }
        requireNotNull(activity).onActivity { screen ->
            screen.setContent { MaterialTheme { CountCommandRecoveryPanel(recovery) } }
        }
        compose.onNodeWithText(context.getString(R.string.count_recovery_open)).performClick()
        val page = withTimeout(45_000) { recovery.frames.first { it != null } }!!.value.page
        val entry = page.value.entries.single()
        assertEquals(command, entry.reference.commandId)
        assertEquals(CountCommandRecords.Execution.APPLIED, entry.execution)
        assertEquals(CountCommandRecords.Delivery.FOLLOW_UP_PENDING, entry.delivery)
        compose.onNodeWithText(context.getString(R.string.count_recovery_add, command.takeLast(8))).assertIsDisplayed()
        compose.onNodeWithTag("count-companion-saved", useUnmergedTree = true).assertDoesNotExist()
        assertEquals(original, originalBusinessRows())

        // Use the same explicit business continuation as the panel without launching another Activity.
        val followUp = workflow.resume(page, entry.reference) { result ->
            val saved = result as CountCommandPendingRepository.Result.Saved
            assertEquals(entry.reference, saved.receipt.reference)
            assertEquals(original.first.uuid, saved.receipt.factUuid)
            assertTrue(saved.receipt.recorded)
            true
        }
        assertEquals(entry.reference, requireNotNull(followUp).reference)
        assertEquals(original, originalBusinessRows())
    }

    private suspend fun openCompanion(child: Boolean, scrollable: Boolean = false, singleCountdown: Boolean = false) {
        epochs.sessions.exclusive { epochs.tokens.saveServerIdentity(UUID.randomUUID().toString(), UUID.randomUUID().toString()) }
        val directory = java.nio.file.Files.createTempDirectory(context.noBackupFilesDir.toPath(), "companion-touch-").toFile()
        trialFiles = directory
        val library = CompanionLibrary(directory, epochs.tokens, epochs.sessions) { _, _ -> error("No provider for builtin art") }
        display = withContext(Dispatchers.Main.immediate) {
            CompanionDisplayModel(epochs.tokens, library).also { models.put("companion", it) }
        }
        withTimeout(15_000) { requireNotNull(display).display.first { it?.legacyAllowed == true } }
        activePage.value = if (child) "goals" else "habits"
        open(child, scrollable, singleCountdown)
    }

    private suspend fun choose(mode: CompanionMode) {
        val model = requireNotNull(display)
        val displayed = requireNotNull(model.display.value?.access)
        // Settings edits belong to the authenticated graph. Applying one retires the old display.
        val source = epochs.host.snapshot { requireNotNull(epochs.tokens.localFactAccess()).session }
        assertEquals(displayed.session, source.value)
        val editor = model.library.capture(source.value, source.publication::isCurrentInMemory)
        val generation = model.library.catalog(editor).generation
        val selection = model.library.apply(editor, generation, null, null, mode)
        assertEquals(generation + 1, selection.generation)
        assertEquals(mode, selection.mode)
        assertEquals(selection, model.library.selection(editor))
        val stale = assertThrows(IllegalStateException::class.java) { displayed.checkLive() }
        assertEquals("COMPANION_ACCESS_CHANGED", stale.message)
        withTimeout(15_000) { model.display.first { it?.mode == mode && it.access?.session == source.value && it.live() } }
        compose.waitForIdle()
    }

    private fun waitForTag(tag: String) {
        compose.waitUntil(15_000) { compose.onAllNodesWithTag(tag, useUnmergedTree = true)
            .fetchSemanticsNodes(atLeastOneRootRequired = false).size == 1 }
    }

    private suspend fun pressAndSave(previous: String? = null): CountButtonModel {
        val button = compose.onNode(hasText(context.getString(R.string.action_check_in)) and hasClickAction())
        button.assertIsEnabled().performTouchInput { click(center) }
        val model = withTimeout(45_000) { frames.first {
            val candidate = it?.value?.get(habit.uuid)
            candidate?.kind == CountButtonModel.Kind.SAVED_ADD && candidate.commandId != previous
        } }!!.value.getValue(habit.uuid)
        withTimeout(45_000) { counts.busyHabitIds.first { habit.id !in it } }
        return model
    }

    @Test(timeout = 150_000) fun accountModesOverrideTheEnabledLegacySwitchAndKeepTheSameRealCountButton() = runBlocking<Unit> {
        val prior = preferences.countCompanionEnabled.first()
        try {
            preferences.setCountCompanionEnabled(true)
            openCompanion(child = false)
            val legacy = pressAndSave()
            waitForTag("count-companion-saved")
            compose.onNodeWithTag("companion-character").assertDoesNotExist()
            choose(CompanionMode.COMPACT)
            compose.onNodeWithTag("count-companion-saved").assertDoesNotExist()
            compose.onNodeWithTag("companion-character").assertDoesNotExist()
            val compact = pressAndSave(legacy.commandId)
            choose(CompanionMode.FULL)
            waitForTag("companion-character")
            val full = pressAndSave(compact.commandId)
            choose(CompanionMode.OFF)
            compose.onNodeWithTag("companion-character").assertDoesNotExist()
            compose.onNodeWithTag("count-companion-saved").assertDoesNotExist()
            pressAndSave(full.commandId)
            assertNative(4, 4)
        } finally { preferences.setCountCompanionEnabled(prior) }
    }

    @Test(timeout = 150_000) fun dragAndSingleTapPlacementOverTheActualCountButtonCannotWriteOrNavigate() = runBlocking<Unit> {
        openCompanion(child = false)
        choose(CompanionMode.FULL)
        waitForTag("companion-character")
        val character = compose.onNodeWithTag("companion-character")
        val button = compose.onNode(hasText(context.getString(R.string.action_check_in)) and hasClickAction())
        val target = button.fetchSemanticsNode().boundsInRoot.center
        val root = compose.onRoot()
        val offset = root.fetchSemanticsNode().boundsInRoot.topLeft
        val start = character.fetchSemanticsNode().boundsInRoot.center
        assertFalse(character.fetchSemanticsNode().boundsInRoot.overlaps(button.fetchSemanticsNode().boundsInRoot))
        root.performTouchInput { swipe(start - offset, target - offset, durationMillis = 480) }
        assertNative(0, 0)
        character.performClick()
        compose.onNodeWithText(context.getString(R.string.companion_place)).assertIsDisplayed()
        root.performTouchInput { click(target - offset) }
        compose.onNodeWithText(context.getString(R.string.companion_place)).assertDoesNotExist()
        assertNative(0, 0)
        val model = requireNotNull(display)
        val access = requireNotNull(model.display.value?.access)
        val beforeShortcut = model.library.position(access, "habits")
        character.performClick()
        compose.onNodeWithText(context.getString(R.string.companion_dock_card, habit.name))
            .performScrollTo().performClick()
        compose.onNodeWithText(context.getString(R.string.companion_place)).assertDoesNotExist()
        assertFalse(character.fetchSemanticsNode().boundsInRoot.overlaps(button.fetchSemanticsNode().boundsInRoot))
        assertEquals(beforeShortcut, model.library.position(access, "habits"))
        character.performClick()
        compose.onNodeWithText(context.getString(R.string.companion_dock_header)).performScrollTo().performClick()
        withTimeout(5_000) { while (model.library.position(access, "habits")?.header != true) delay(10) }
        assertFalse(character.fetchSemanticsNode().boundsInRoot.overlaps(button.fetchSemanticsNode().boundsInRoot))
        assertNative(0, 0)
        val original = pressAndSave()
        lateinit var cover: android.app.AlertDialog
        requireNotNull(activity).onActivity { screen ->
            cover = android.app.AlertDialog.Builder(screen).setMessage("Cover").create().also { it.show() }
        }
        try {
            compose.waitUntil(15_000) { compose.onAllNodesWithTag("companion-character")
                .fetchSemanticsNodes(atLeastOneRootRequired = false).isEmpty() }
        } finally { requireNotNull(activity).onActivity { cover.dismiss() } }
        waitForTag("companion-character")
        compose.onNodeWithTag("companion-bubble", useUnmergedTree = true).assertDoesNotExist()
        compose.runOnIdle { activePage.value = "profile" }
        waitForTag("companion-quiet")
        compose.onNodeWithTag("companion-character").assertDoesNotExist()
        compose.runOnIdle { activePage.value = "habits" }
        waitForTag("companion-character")
        compose.onNodeWithTag("companion-bubble", useUnmergedTree = true).assertDoesNotExist()
        assertEquals(original.commandId, frames.value?.value?.get(habit.uuid)?.commandId)
        assertNative(1, 1)
    }

    @Test(timeout = 150_000) fun compactCheckableFilterRemovesTheSavedCheckAndShowsItsOneNamedReceipt() = runBlocking<Unit> {
        val previous = preferences.filterMode.first()
        try {
            preferences.setFilterMode("all")
            openCompanion(child = false)
            choose(CompanionMode.COMPACT)
            val check = habit.copy(id = 803, uuid = UUID.randomUUID().toString(), name = "Read after lunch",
                habitType = HabitType.CHECK_IN, targetValue = 1, createdAt = System.currentTimeMillis())
            epochs.current { graph -> graph.database.withTransaction {
                val sql = graph.database.openHelper.writableDatabase
                sql.execSQL("UPDATE sync_control SET suppressOutbox=1 WHERE id=1")
                assertEquals(check.id, graph.habitDao.insert(check))
                sql.execSQL("UPDATE sync_control SET suppressOutbox=0 WHERE id=1")
            } }
            val vm = requireNotNull(dashboard)
            val checkTag = "dashboard-habit-${check.uuid}"
            val button = compose.onNode(hasText(context.getString(R.string.action_check_in)) and hasClickAction() and
                hasAnyAncestor(hasTestTag(checkTag)))
            fun filter(label: Int) {
                compose.onNodeWithContentDescription(context.getString(R.string.dashboard_filter_content_desc)).performClick()
                compose.onNodeWithText(context.getString(label)).performClick()
            }
            filter(R.string.filter_mode_checkable)
            withTimeout(45_000) {
                vm.filterMode.first { it == "checkable" }
                vm.habitsWithStats.first { rows -> rows.any { it.habit.uuid == check.uuid && !it.completedForDisplay } &&
                    rows.any { it.habit.uuid == habit.uuid } }
            }
            button.assertIsEnabled().assertIsDisplayed()
            val header = compose.onNodeWithTag("companion-header-receipt", useUnmergedTree = true)
            header.assertDoesNotExist()
            // Deterministic adverse draw order: admit the actual touch, then let the database and the original
            // Checkable filter publish before the next Compose frame. This tests a missed source frame, not latency.
            epochs.sessions.exclusive {
                button.performTouchInput { click(center) }
                withTimeout(15_000) { vm.busyHabitIds.first { check.id in it } }
                compose.mainClock.autoAdvance = false
            }
            try {
                withTimeout(45_000) {
                    vm.habitsWithStats.first { rows -> rows.none { it.habit.uuid == check.uuid } &&
                        rows.any { it.habit.uuid == habit.uuid && it.sourceEpoch?.isCurrentInMemory() == true } }
                    vm.busyHabitIds.first { check.id !in it }
                }
            } finally { compose.mainClock.autoAdvance = true }
            waitForTag("companion-header-receipt")
            val named = "${check.name} · ${context.getString(R.string.companion_confirmed)}"
            header.assertIsDisplayed().assertContentDescriptionEquals(named)
            val receiptNode = header.fetchSemanticsNode().id
            val announced = hasContentDescription(named) and SemanticsMatcher.expectValue(
                SemanticsProperties.LiveRegion, androidx.compose.ui.semantics.LiveRegionMode.Polite)
            compose.onAllNodes(announced, useUnmergedTree = true).assertCountEquals(1)
            compose.onNodeWithTag(checkTag, useUnmergedTree = true).assertDoesNotExist()
            compose.onNodeWithTag("dashboard-habit-${habit.uuid}", useUnmergedTree = true).assertIsDisplayed()
            compose.onNodeWithTag("companion-bubble", useUnmergedTree = true).assertDoesNotExist()
            compose.onNodeWithTag("companion-character", useUnmergedTree = true).assertDoesNotExist()

            filter(R.string.filter_mode_all)
            withTimeout(45_000) { vm.habitsWithStats.first { rows -> rows.any { it.habit.uuid == check.uuid && it.completedForDisplay } } }
            waitForTag(checkTag)
            val remaining = compose.onAllNodesWithTag("companion-header-receipt", useUnmergedTree = true).fetchSemanticsNodes()
            assertTrue(remaining.isEmpty() || remaining.single().id == receiptNode)
            epochs.current { graph -> graph.database.withTransaction {
                val fact = graph.completionDao.getAllCompletionsOnce().single()
                assertEquals(check.id, fact.habitId)
                assertEquals(check.uuid, fact.habitUuid)
                assertEquals(1, fact.value)
                val queued = graph.syncOutboxDao.getAll().single { it.recordType == "completion" }
                assertEquals(fact.uuid, queued.entityUuid)
            } }
        } finally { preferences.setFilterMode(previous) }
    }

    private suspend fun singleCountAfterSourceLeavesViewport(child: Boolean) {
        val prior = preferences.filterMode.first()
        try {
            preferences.setFilterMode("all")
            openCompanion(child, scrollable = true)
            choose(CompanionMode.COMPACT)
            val card = if (child) "nested-child-${habit.uuid}" else "dashboard-habit-${habit.uuid}"
            val button = compose.onNode(hasText(context.getString(R.string.action_check_in)) and hasClickAction())
            val list = compose.onNode(hasScrollToIndexAction())
            list.performScrollToKey(if (child) requireNotNull(habit.parentHabitId) else habit.uuid)
            compose.onNodeWithTag(card, useUnmergedTree = true).assertIsDisplayed()
            val header = compose.onNodeWithTag("companion-header-receipt", useUnmergedTree = true)
            // Hold the real credential lock before the original write. Scrolling an already loaded list needs no read.
            epochs.sessions.exclusive {
                button.assertIsDisplayed().performTouchInput { click(center) }
                withTimeout(15_000) { counts.busyHabitIds.first { habit.id in it } }
                list.performScrollToIndex(11)
                assertTrue(compose.onAllNodesWithTag(card, useUnmergedTree = true).fetchSemanticsNodes()
                    .all { it.boundsInRoot.isEmpty })
                header.assertDoesNotExist()
            }
            val added = accepted(CountButtonModel.Kind.SAVED_ADD)
            waitForTag("companion-header-receipt")
            val named = "${habit.name} · ${context.getString(R.string.companion_confirmed)}"
            val oneReading = hasContentDescription(named) and SemanticsMatcher.expectValue(
                SemanticsProperties.LiveRegion, androidx.compose.ui.semantics.LiveRegionMode.Polite)
            compose.onAllNodes(oneReading, useUnmergedTree = true).assertCountEquals(1)
            header.assertIsDisplayed()
            compose.runOnIdle { activePage.value = "profile" }
            header.assertDoesNotExist()
            compose.runOnIdle { activePage.value = if (child) "goals" else "habits" }
            compose.waitUntil(15_000) { compose.onAllNodes(hasScrollToIndexAction()).fetchSemanticsNodes().size == 1 }
            list.performScrollToKey(if (child) requireNotNull(habit.parentHabitId) else habit.uuid)
            waitForTag(card)
            header.assertDoesNotExist()
            assertEquals(added.commandId, frames.value?.value?.get(habit.uuid)?.commandId)
            assertNative(1, 1)
            assertEquals(CountCommandRecords.Delivery.CLOSED, status(added.commandId).delivery)
        } finally { preferences.setFilterMode(prior) }
    }

    @Test(timeout = 150_000) fun compactDashboardNamesTheSingleRealSaveAfterItsCardScrollsOut() =
        runBlocking { singleCountAfterSourceLeavesViewport(false) }

    @Test(timeout = 150_000) fun compactGoalsNamesTheSingleRealSaveAfterItsChildScrollsOut() =
        runBlocking { singleCountAfterSourceLeavesViewport(true) }

    @Test(timeout = 150_000) fun collapsedGoalStillNamesTheFailedChildAndInspectsTheOriginalSelection() = runBlocking<Unit> {
        openCompanion(child = true)
        choose(CompanionMode.FULL)
        waitForTag("companion-character")
        readFault.arm(CountCompanionReadFault.At.PROGRESS)
        compose.onNodeWithText(context.getString(R.string.action_check_in)).assertIsEnabled().performTouchInput { click(center) }
        withTimeout(45_000) { readFault.failedCommand.await() }
        withTimeout(45_000) { counts.busyHabitIds.first { habit.id !in it } }
        val originalRows = originalBusinessRows()
        val parent = requireNotNull(habit.parentHabitId)
        val parentAction = context.getString(R.string.companion_review_child, habit.name)
        compose.onNodeWithContentDescription(context.getString(R.string.content_description_collapse)).performClick()
        // The persisted preference reaches the screen asynchronously, then the child animates out.
        withTimeout(15_000) { requireNotNull(nested).expandedParentUuids.first { parent !in it } }
        compose.waitUntil(15_000) {
            compose.onAllNodesWithText(habit.name).fetchSemanticsNodes().isEmpty() &&
                compose.onAllNodesWithText(parentAction).fetchSemanticsNodes().size == 1
        }
        compose.onNodeWithText(habit.name).assertDoesNotExist()
        compose.onNodeWithText(parentAction).assertIsDisplayed().performClick()
        val originalSelection = compose.runOnIdle {
            requireNotNull(inspected).also {
                assertEquals(DatabaseObjectSelection.Kind.HABIT, it.kind)
                assertEquals(habit.id, it.id)
                assertEquals(habit.uuid, it.uuid)
                assertTrue(it.publication.belongsTo(epochs.host) && it.publication.isCurrentInMemory())
                inspected = null
            }
        }
        compose.onNodeWithText(context.getString(R.string.companion_problems, 1)).performClick()
        val item = "${habit.name} · ${context.getString(R.string.companion_refresh)} · ${context.getString(R.string.companion_inspect)}"
        compose.onNodeWithText(item).assertIsDisplayed().performClick()
        compose.runOnIdle { assertSame(originalSelection, inspected) }
        assertEquals(originalRows, originalBusinessRows())
        assertNative(1, 1)
    }

    @Test(timeout = 150_000) fun originalVisibleCallbackAfterCredentialReplacementCannotCreateOrDeliverACommand() = runBlocking<Unit> {
        open(false)
        val label = context.getString(R.string.action_check_in)
        compose.waitUntil(45_000) { compose.onAllNodesWithText(label).fetchSemanticsNodes().isNotEmpty() }
        val original = requireNotNull(compose.onNodeWithText(label).fetchSemanticsNode().config[SemanticsActions.OnClick].action)
        val oldSource = selection()
        compose.mainClock.autoAdvance = false
        try {
            epochs.sessions.exclusive {
                epochs.tokens.saveLoginSession("synthetic-replacement-access", "synthetic-replacement-refresh", "member",
                    "ac490000-0000-4000-8000-000000000001", false)
            }
            assertFalse(oldSource.publication.isCurrentInMemory())
            selection() // Actual new-source data, not a re-signed old callback.
            val before = epochs.exactMain()
            requireNotNull(activity).onActivity { assertFalse(it.isFinishing); assertFalse(it.isDestroyed) }
            val actionChildren = withContext(Dispatchers.Main.immediate) {
                val caller = requireNotNull(requireNotNull(model).viewModelScope.coroutineContext[Job])
                val previous = caller.children.toSet()
                assertTrue(original.invoke())
                caller.children.filter { it !in previous }.toList()
            }
            withTimeout(5_000) { actionChildren.forEach { it.join() } }
            assertTrue(habit.id !in counts.busyHabitIds.value)
            assertEquals(before, epochs.exactMain())
            assertNative(0, 0)
            epochs.current { graph -> graph.database.openHelper.writableDatabase.query("SELECT count(*) FROM count_command_intents").use {
                assertTrue(it.moveToFirst()); assertEquals(0L, it.getLong(0)); assertFalse(it.moveToNext())
            } }
            assertNull(frames.value?.value?.get(habit.uuid))
        } finally { compose.mainClock.autoAdvance = true }
        compose.waitForIdle()
        compose.onNodeWithText(label).assertIsEnabled().performClick()
        val fresh = accepted(CountButtonModel.Kind.SAVED_ADD)
        assertNative(1, 1); assertEquals(CountCommandRecords.Delivery.CLOSED, status(requireNotNull(fresh.commandId)).delivery)
    }

    private suspend fun refreshSavedProgressOnOriginalPage(child: Boolean) {
        openCompanion(child, singleCountdown = !child)
        choose(CompanionMode.FULL)
        waitForTag("companion-character")
        readFault.arm(CountCompanionReadFault.At.PROGRESS)
        compose.onNodeWithText(context.getString(R.string.action_check_in)).assertIsEnabled().performTouchInput { click(center) }
        val command = withTimeout(45_000) { readFault.failedCommand.await() }
        withTimeout(45_000) { counts.busyHabitIds.first { habit.id !in it } }
        val originalRows = originalBusinessRows()
        val originalStatus = status(command)
        assertEquals(CountCommandRecords.Execution.APPLIED, originalStatus.execution)
        assertEquals(CountCommandRecords.Delivery.FOLLOW_UP_PENDING, originalStatus.delivery)

        val problem = context.getString(R.string.companion_problems, 1)
        compose.waitUntil(15_000) { compose.onAllNodesWithText(problem).fetchSemanticsNodes().size == 1 }
        if (child) {
            compose.onNodeWithContentDescription(context.getString(R.string.content_description_collapse)).performClick()
            withTimeout(15_000) { requireNotNull(nested).expandedParentUuids.first { habit.parentHabitId !in it } }
        } else {
            compose.onNodeWithContentDescription(context.getString(R.string.dashboard_filter_content_desc)).performClick()
            compose.onNodeWithText(context.getString(R.string.filter_mode_checkable)).performClick()
            withTimeout(15_000) {
                requireNotNull(dashboard).filterMode.first { it == "checkable" }
                requireNotNull(dashboard).habitsWithStats.first { rows -> rows.none { it.habit.uuid == habit.uuid } }
            }
        }
        compose.waitUntil(15_000) { compose.onAllNodesWithText(habit.name).fetchSemanticsNodes().isEmpty() }
        compose.onNodeWithText(problem).assertIsDisplayed().performTouchInput { click(center) }
        coroutineScope {
            val fresh = async(start = CoroutineStart.UNDISPATCHED) {
                withTimeout(15_000) {
                    if (child) requireNotNull(nested).topLevelHabitsWithChildren.first { parents ->
                        parents.flatMap { it.children }.any { it.habit.uuid == habit.uuid && it.progressReadGeneration > 0 && it.actualTodayCount == 1L }
                    } else requireNotNull(dashboard).refreshedProgress.first {
                        it != null && it.habit.uuid == habit.uuid && it.progressReadGeneration > 0 && it.actualTodayCount == 1L
                    }
                }
            }
            compose.onNodeWithText(context.getString(R.string.companion_refresh_progress, habit.name))
                .assertIsDisplayed().performTouchInput { click(center) }
            fresh.await()
        }
        compose.waitUntil(15_000) { compose.onAllNodesWithText(problem).fetchSemanticsNodes().isEmpty() }
        compose.onNodeWithText(habit.name).assertDoesNotExist()
        compose.onNodeWithText(problem).assertDoesNotExist()
        assertNull(inspected)
        assertEquals(originalStatus, status(command))
        assertEquals(originalRows, originalBusinessRows())
        assertNative(1, 1)
    }

    @Test(timeout = 150_000) fun dashboardNamedRefreshClosesOnlyAfterTheSavedCountIsReadWithoutAnyWrite() =
        runBlocking {
            val filter = preferences.filterMode.first()
            try { preferences.setFilterMode("all"); refreshSavedProgressOnOriginalPage(false) }
            finally { preferences.setFilterMode(filter) }
        }

    @Test(timeout = 150_000) fun goalsNamedRefreshClosesOnlyAfterTheSavedChildCountIsReadWithoutAnyWrite() =
        runBlocking { refreshSavedProgressOnOriginalPage(true) }

    @Test(timeout = 150_000) fun dashboardRealButtonAndOriginalUndoConsumeTheirOwnCommittedModels() = runBlocking<Unit> { visibleAddThenOriginalUndo(false) }
    @Test(timeout = 150_000) fun nestedRealButtonAndOriginalUndoConsumeTheirOwnCommittedModels() = runBlocking<Unit> { visibleAddThenOriginalUndo(true) }
    @Test(timeout = 150_000) fun dashboardOriginalFloorNoEffectIsDeliveredWithoutClaimingAnAddition() = runBlocking<Unit> { originalFloorNoEffect(false) }
    @Test(timeout = 150_000) fun nestedOriginalFloorNoEffectIsDeliveredWithoutClaimingAnAddition() = runBlocking<Unit> { originalFloorNoEffect(true) }
}
