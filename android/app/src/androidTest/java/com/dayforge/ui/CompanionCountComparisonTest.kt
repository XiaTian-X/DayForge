package com.dayforge.ui

import android.os.SystemClock
import android.os.Trace
import android.view.MotionEvent
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBarDefaults
import androidx.compose.material3.windowsizeclass.ExperimentalMaterial3WindowSizeClassApi
import androidx.compose.material3.windowsizeclass.calculateWindowSizeClass
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.platform.testTag
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.viewModelScope
import androidx.room.withTransaction
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import com.dayforge.BuildConfig
import com.dayforge.MainNavigationBar
import com.dayforge.R
import com.dayforge.data.companion.*
import com.dayforge.data.local.*
import com.dayforge.data.local.entity.CompletionEntity
import com.dayforge.data.local.entity.HabitEntity
import com.dayforge.data.repository.*
import com.dayforge.domain.service.*
import com.dayforge.ui.companion.CompanionDisplayModel
import com.dayforge.ui.companion.CompanionHost
import com.dayforge.ui.theme.DayForgeWindow
import com.dayforge.ui.metrics.LinkedMetricCoordinator
import com.dayforge.ui.screens.dashboard.*
import com.dayforge.widget.CountJourneyWidgetRule
import dagger.hilt.android.testing.HiltAndroidRule
import dagger.hilt.android.testing.HiltAndroidTest
import java.io.File
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import javax.inject.Inject
import kotlinx.coroutines.*
import kotlinx.coroutines.android.awaitFrame
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.*
import org.junit.After
import org.junit.Assert.*
import org.junit.FixMethodOrder
import org.junit.runners.MethodSorters
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Same synthetic history, two actual Dashboard cards, unmodified local command path.
 * No prompt links, uploads, custom packs or injected business delay in this scene. */
@HiltAndroidTest
@FixMethodOrder(MethodSorters.NAME_ASCENDING)
@SdkSuppress(minSdkVersion = 31)
@RunWith(AndroidJUnit4::class)
class CompanionCountComparisonTest {
    private val native = CountJourneyNativeTrace(observeCountPair = true)
    @get:Rule(order = 0) val widgets = CountJourneyWidgetRule()
    @get:Rule(order = 1) val epochs = PhysicalDatabaseEpochFixture().also {
        it.nativeFactory = native
        it.beforeCleanup = widgets::assertSafeForHostCleanup
    }
    @get:Rule(order = 2) val hilt = HiltAndroidRule(this)
    @Inject lateinit var preferences: PreferencesManager
    @Inject lateinit var completion: HabitCompletionCoordinator
    @Inject lateinit var deletion: HabitDeletionCoordinator
    @Inject lateinit var windows: DashboardTimeWindowTicker
    @Inject lateinit var lifecycle: HabitLifecycleCoordinator
    @Inject lateinit var timers: HabitTimerCoordinator
    @Inject lateinit var metrics: LinkedMetricCoordinator
    @Inject lateinit var counts: CountActionGate
    @Inject lateinit var sync: SyncManager

    private val app get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val models = ViewModelStore()
    private lateinit var dashboard: DashboardViewModel
    private lateinit var display: CompanionDisplayModel
    private var activity: ActivityScenario<ComponentActivity>? = null
    private var observer: CountJourneyWindows? = null
    private var dragFrames: CompanionDragFrames? = null
    private var peer: FormalCountJourneyServer? = null
    private var libraryDir: File? = null
    private var oldDeviceFlag: Boolean? = null
    private var directory: File? = null
    private val navigation = AtomicInteger()
    private val observations = linkedMapOf<String, JsonElement>()
    private val processing by lazy { app.getString(R.string.widget_count_processing) }
    private val saved by lazy { app.getString(R.string.count_action_saved_add) }
    private val label by lazy { app.getString(R.string.action_check_in) }
    private var trackedHabit = 0L
    private var stage = "setup"
    private fun now() = SystemClock.elapsedRealtimeNanos()

    @Suppress("DEPRECATION")
    private fun output(arm: String): File {
        val supplied = File(requireNotNull(InstrumentationRegistry.getArguments().getString("additionalTestOutputDir")))
        val owned = app.externalMediaDirs.filterNotNull().map { File(it, "additional_test_output").canonicalFile }
        check(app.packageName == "com.dayforge.testbed" && supplied.isAbsolute && supplied.canonicalFile in owned)
        return File(supplied, "companion-comparison/$arm-${UUID.randomUUID()}").also { check(it.mkdirs()) }
    }

    @After fun finish() = runBlocking<Unit> {
        var failure: Throwable? = null
        suspend fun clean(action: suspend () -> Unit): Boolean = try { action(); true } catch (error: Throwable) {
            if (failure == null) failure = error else failure!!.addSuppressed(error)
            false
        }
        clean { dragFrames?.let {
            val result = it.close()
            observations["drag_window_deadlines"] = result
            check(result.getValue("known_deadlines").jsonPrimitive.int > 0) { "No measured window deadlines during physical drag" }
        } }
        clean { observer?.close() }
        val joined = clean {
            var job: Job? = null
            activity?.onActivity { job = requireNotNull(it.lifecycleScope.coroutineContext[Job]) }
            activity?.close()
            job?.let { withTimeout(5_000) { it.join() } }
            val jobs = withContext(Dispatchers.Main.immediate) {
                listOfNotNull(if (::display.isInitialized) display else null,
                    if (::dashboard.isInitialized) dashboard else null).map {
                    requireNotNull(it.viewModelScope.coroutineContext[Job])
                }.also { models.clear() }
            }
            withTimeout(5_000) { jobs.joinAll() }
        }
        if (widgets.real && joined) clean {
            if (peer != null) epochs.current { graph ->
                check(graph.habitDao.getVisibleHabitsOnce().none { it.bestTime != null })
                check(graph.timeLogDao.getActiveTimeLog() == null)
            }
            widgets.drainAfterProducersJoined()
        }
        clean { widgets.writeEvidence(directory) }
        clean { oldDeviceFlag?.let { preferences.setCountCompanionEnabled(it) } }
        clean { peer?.close() }
        if (joined) clean { libraryDir?.let { check(it.deleteRecursively()) } }
        clean { directory?.let {
            observations["ended_stage"] = JsonPrimitive(stage)
            observations["cleanup_error"] = failure?.javaClass?.name?.let(::JsonPrimitive) ?: JsonNull
            File(it, "observation.json").writeText(JsonObject(observations).toString())
        } }
        failure?.let { throw it }
    }

    private suspend fun waitScreen(predicate: (CountJourneyWindows.Snapshot) -> Boolean) =
        withContext(Dispatchers.Main.immediate) {
            withTimeout(45_000) {
                var snapshot = requireNotNull(observer).focusedSnapshot()
                while (snapshot == null || !predicate(snapshot)) {
                    awaitFrame()
                    snapshot = requireNotNull(observer).focusedSnapshot()
                }
                requireNotNull(snapshot)
            }
        }

    private fun CountJourneyWindows.Snapshot.action(habit: HabitEntity) =
        button(label, habit.name)?.takeIf { it.fullyVisible }

    private fun CountJourneyWindows.Snapshot.status(habit: HabitEntity): String? {
        val id = action(habit)?.id ?: return null
        return nodes.firstOrNull { id in it.descendants && it.state in setOf(processing, saved) }?.state
    }

    @OptIn(ExperimentalMaterial3WindowSizeClassApi::class)
    private suspend fun open(modelLibrary: CompanionLibrary) {
        withContext(Dispatchers.Main.immediate) {
            display = CompanionDisplayModel(epochs.tokens, modelLibrary).also { models.put("display", it) }
            dashboard = DashboardViewModel(app, epochs.host, completion, deletion, windows, lifecycle, timers,
                preferences, metrics, counts).also { models.put("dashboard", it) }
        }
        activity = ActivityScenario.launch(ComponentActivity::class.java)
        requireNotNull(observer).attach()
        requireNotNull(activity).onActivity { screen ->
            requireNotNull(observer).observeInput(screen.window) { trackedHabit in counts.busyHabitIds.value }
            screen.setContent {
                MaterialTheme {
                    DayForgeWindow(screen, NavigationBarDefaults.containerColor, bottomBar = {
                        Box(Modifier.testTag("comparison-bottom-navigation")) {
                            MainNavigationBar(0) { navigation.incrementAndGet() }
                        }
                    }) { contentModifier ->
                        CompanionHost(display, "habits", screen, { true }, contentModifier) {
                            DashboardScreen(dashboard, calculateWindowSizeClass(screen), { navigation.incrementAndGet() },
                                { navigation.incrementAndGet() }, { navigation.incrementAndGet() }, { navigation.incrementAndGet() },
                                onHabitSelection = { navigation.incrementAndGet() }, onEditHabitSelection = { navigation.incrementAndGet() })
                        }
                    }
                }
            }
        }
    }

    private fun windowSafeBounds(): Rect {
        var safe: Rect? = null
        requireNotNull(activity).onActivity { screen ->
            val decor = screen.window.decorView
            val insets = requireNotNull(ViewCompat.getRootWindowInsets(decor))
            val status = insets.getInsets(WindowInsetsCompat.Type.statusBars())
            check(status.top > 0) { "Missing visible status-bar witness" }
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            val at = IntArray(2).also(decor::getLocationOnScreen)
            safe = Rect((at[0] + bars.left).toFloat(), (at[1] + bars.top).toFloat(),
                (at[0] + decor.width - bars.right).toFloat(), (at[1] + decor.height - bars.bottom).toFloat())
        }
        return requireNotNull(safe)
    }

    private fun verifyPlacement(screen: CountJourneyWindows.Snapshot, window: Rect,
        habits: List<HabitEntity>, requireBubble: Boolean): JsonObject {
        val bar = screen.nodes.single { it.tag == "comparison-bottom-navigation" }
        val safe = Rect(window.left, window.top, window.right, minOf(window.bottom, bar.bounds.top))
        val character = screen.nodes.single { it.tag == "companion-character" }
        val bubble = screen.nodes.singleOrNull { it.tag == "companion-bubble" }
        if (requireBubble) assertNotNull("No rendered feedback bubble was observed", bubble)
        val controls = habits.map { requireNotNull(screen.action(it)) }
        val titles = habits.map { habit -> screen.nodes.filter { it.text.contains(habit.name) }
            .minBy { it.bounds.width * it.bounds.height } }
        fun box(r: Rect) = JsonArray(listOf(r.left, r.top, r.right, r.bottom).map(::JsonPrimitive))
        for (overlay in listOfNotNull(character, bubble)) {
            val r = overlay.bounds
            assertTrue("Clipped or empty overlay", overlay.fullyVisible && !r.isEmpty)
            assertTrue("Overlay outside real system insets or over navigation: $r / $safe",
                r.left >= safe.left && r.top >= safe.top && r.right <= safe.right && r.bottom <= safe.bottom)
            assertFalse("Overlay covers an original button or card name", (controls + titles).any { it.bounds.overlaps(r) })
        }
        assertFalse("Bubble covers the character", bubble?.bounds?.overlaps(character.bounds) == true)
        return buildJsonObject {
            put("safe_screen_px", box(safe)); put("character_px", box(character.bounds))
            put("bubble_px", bubble?.let { box(it.bounds) } ?: JsonNull)
            put("buttons_px", JsonArray(controls.map { box(it.bounds) }))
            put("names_px", JsonArray(titles.map { box(it.bounds) }))
        }
    }

    private suspend fun press(subject: HabitEntity, button: CountJourneyWindows.Node): CountJourneyWindows.Input {
        val observed = requireNotNull(observer)
        withContext(Dispatchers.Main.immediate) { trackedHabit = subject.id }
        val touch = observed.tap(button)
        val events = observed.dispatches(touch)
        assertEquals(listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP), events.map { it.action })
        assertTrue(events.all { it.handled && button.bounds.contains(Offset(it.rawX, it.rawY)) })
        // OnClick launches CountActionGate from the original button, per habit.
        val up = events.last()
        observations["input_${subject.uuid}"] = buildJsonObject {
            put("requested_ns", touch.started); put("down_entered_ns", events.first().enteredAt)
            put("up_entered_ns", up.enteredAt); put("up_returned_ns", up.returnedAt)
            put("busy_before_down", events.first().busyBefore); put("busy_after_up", up.busyAfter)
        }
        return touch
    }

    private suspend fun assertTerminal(original: List<CompletionEntity>, habits: List<HabitEntity>,
        receipts: Map<String, CountButtonModel>): Map<String, Long> = epochs.current { graph -> graph.database.withTransaction {
        val facts = graph.completionDao.getAllCompletionsOnce()
        val baseline = original.map { it.uuid }.toSet()
        assertEquals(original.sortedBy { it.uuid }, facts.filter { it.uuid in baseline }.sortedBy { it.uuid })
        val added = facts.filterNot { it.uuid in baseline }
        val sources = graph.syncOutboxDao.getAll()
        assertEquals(2, added.size); assertEquals(2, sources.size)
        val committed = native.ends.filter { it.kind == CountJourneyNativeTrace.Kind.COUNT_T1 }
        assertEquals(2, committed.size); assertTrue(native.observationFailures.toString(), native.observationFailures.isEmpty())
        val sql = graph.database.openHelper.writableDatabase
        for (table in listOf("count_command_intents", "count_command_results", "next_request_origins")) {
            sql.query("SELECT count(*) FROM main.$table").use { check(it.moveToFirst()); assertEquals(2, it.getInt(0)) }
        }
        habits.associate { habit ->
            val fact = added.single { it.habitUuid == habit.uuid }
            assertEquals(1, fact.value); assertEquals(requireNotNull(peer).today.toString(), fact.recordedLocalDate)
            val source = sources.single { it.entityUuid == fact.uuid }
            assertEquals("completion", source.recordType); assertEquals(habit.uuid, source.referenceUuid)
            val model = receipts.getValue(habit.uuid)
            assertEquals(CountButtonModel.Kind.SAVED_ADD, model.kind)
            sql.query("SELECT factUuid FROM main.count_command_results WHERE commandId=?", arrayOf(model.commandId)).use {
                check(it.moveToFirst()); assertEquals(fact.uuid, it.getString(0)); assertFalse(it.moveToNext())
            }
            habit.uuid to committed.single { it.outcomeCommandId == model.commandId }.endAt
        }
    } }

    private suspend fun journey(mode: CompanionMode?) = coroutineScope {
        val arm = mode?.name ?: "LEGACY"
        val evidence = output(arm).also { directory = it }
        observations["arm"] = JsonPrimitive(arm)
        observations["build_type"] = JsonPrimitive(BuildConfig.BUILD_TYPE)
        observations["widget_mode"] = JsonPrimitive(if (widgets.real) "real" else "isolated")
        observations["human_observer"] = JsonPrimitive(false)
        if (BuildConfig.BUILD_TYPE == "releaseCalibration") check(widgets.real)
        val seen = CountJourneyWindows(evidence, inspectTags = true).also { observer = it }
        hilt.inject()
        epochs.connect(); epochs.login()
        val server = FormalCountJourneyServer(nested = false, linkSelectedMetrics = false).also { peer = it }
        oldDeviceFlag = preferences.countCompanionEnabled.first()
        preferences.setCountCompanionEnabled(true)
        preferences.setServerUrl(server.server.origin.toString()); preferences.setRemoteServerUrl(null)
        preferences.setFilterMode("all")
        sync.sync().getOrThrow()
        val habits = epochs.current { graph -> server.counts.map { requireNotNull(graph.habitDao.getHabitByUuid(it.uuid)) } }
        val baseline = epochs.current { graph ->
            assertTrue(graph.syncOutboxDao.getAll().isEmpty())
            graph.completionDao.getAllCompletionsOnce().also { rows ->
                assertEquals((100 until 108).map(server::id).toSet(), rows.map { it.uuid }.toSet())
            }
        }
        val privateRoot = Files.createTempDirectory(app.noBackupFilesDir.toPath(), "comparison-").toFile().also { libraryDir = it }
        val library = CompanionLibrary(privateRoot, epochs.tokens, epochs.sessions) { _, _ -> error("Built-in comparison opened a document") }
        val access = library.capture(requireNotNull(epochs.tokens.localFactAccess()).session) { true }
        assertEquals(0L, library.catalog(access).generation)
        if (mode != null) library.apply(access, 0L, null, null, mode)
        stage = "screen"
        val opened = now()
        open(library)
        val ready = waitScreen { screen ->
            val pick = display.display.value
            pick != null && pick.live() && pick.mode == mode && pick.legacyAllowed == (mode == null) &&
                habits.all { screen.action(it)?.enabled == true && screen.status(it) == null } &&
                (screen.nodes.count { it.tag == "companion-character" } == if (mode == CompanionMode.FULL) 1 else 0)
        }
        observations["screen_open_to_both_actions_observed_ns"] = JsonPrimitive(now() - opened)
        assertNotEquals(ready.action(habits[0])!!.id, ready.action(habits[1])!!.id)
        val safe = if (mode == CompanionMode.FULL) windowSafeBounds() else null
        if (mode == CompanionMode.FULL) {
            observations["ready_placement"] = verifyPlacement(ready, requireNotNull(safe), habits, requireBubble = false)
            stage = "drag"
            val character = ready.nodes.single { it.tag == "companion-character" }
            val button = requireNotNull(ready.action(habits.first()))
            assertFalse(character.bounds.overlaps(button.bounds))
            requireNotNull(activity).onActivity { dragFrames = CompanionDragFrames(it.window, seen) }
            val drag = requireNotNull(dragFrames).drag(character.bounds.center, button.bounds.center)
            val dispatched = seen.dispatches(drag)
            assertEquals(MotionEvent.ACTION_DOWN, dispatched.first().action)
            assertTrue(dispatched.any { it.action == MotionEvent.ACTION_MOVE })
            assertEquals(MotionEvent.ACTION_UP, dispatched.last().action)
            assertTrue(character.bounds.contains(Offset(dispatched.first().rawX, dispatched.first().rawY)))
            assertTrue(button.bounds.contains(Offset(dispatched.last().rawX, dispatched.last().rawY)))
            val dropped = waitScreen { it.nodes.singleOrNull { node -> node.tag == "companion-character" }?.let { node ->
                node.bounds != character.bounds && !node.bounds.overlaps(button.bounds)
            } == true }
            assertTrue(dropped.action(habits.first())?.enabled == true)
            epochs.current { graph -> assertEquals(baseline.sortedBy { it.uuid }, graph.completionDao.getAllCompletionsOnce().sortedBy { it.uuid })
                assertTrue(graph.syncOutboxDao.getAll().isEmpty()) }
            assertEquals(0, navigation.get())
        }
        var firstBubble: CountJourneyWindows.Snapshot? = null
        val busyAt = mutableMapOf<String, Long>()
        val savedAt = mutableMapOf<String, Long>()
        val localReceiptAt = mutableMapOf<String, Long>()
        val receiptTags = habits.associateBy { "companion-count-local-${it.uuid}" }
        val localReceipt = app.getString(R.string.companion_count_saved_reading)
        val allowsLocalReceipt = mode == CompanionMode.COMPACT || mode == CompanionMode.FULL
        stage = "two_original_taps"
        val states = async(Dispatchers.Main.immediate) {
            withTimeout(45_000) {
                while (savedAt.size != 2) {
                    awaitFrame()
                    val frame = seen.focusedSnapshot() ?: continue
                    if (mode == CompanionMode.FULL && firstBubble == null && frame.nodes.any { it.tag == "companion-bubble" })
                        firstBubble = frame
                    for (habit in habits) when (frame.status(habit)) {
                        processing -> busyAt.putIfAbsent(habit.uuid, now())
                        saved -> savedAt.putIfAbsent(habit.uuid, now())
                    }
                    // Inspect the same acquired frame, after the original observations.
                    // The card must contain the real localized text, as well as its source tag.
                    for (node in frame.nodes) {
                        val tag = node.tag ?: continue
                        val habit = receiptTags[tag] ?: continue
                        check(allowsLocalReceipt) { "Local receipt appeared in ${arm} mode" }
                        if (habit.uuid in localReceiptAt || !node.fullyVisible) continue
                        val named = "${habit.name} · $localReceipt"
                        if (node.text.any { it == localReceipt || it == named }) {
                            localReceiptAt[habit.uuid] = now()
                        }
                    }
                }
            }
        }
        val gateAt = mutableMapOf<String, Long>()
        val gates = launch(Dispatchers.Main.immediate, start = CoroutineStart.UNDISPATCHED) {
            counts.busyHabitIds.collect { ids -> for (habit in habits) if (habit.id in ids) gateAt.putIfAbsent(habit.uuid, now()) }
        }
        native.arm()
        val inputs = mutableListOf<CountJourneyWindows.Input>()
        try {
            Trace.beginAsyncSection("DF.companion.$arm.two_cards", 1)
            for (habit in habits) {
                val current = waitScreen { it.action(habit)?.enabled == true }
                inputs += press(habit, requireNotNull(current.action(habit)))
            }
            // Only the coverage/functional arm brackets an early composite capture. The
            // release arm keeps screenshot collection outside the interaction interval.
            if (!widgets.real) {
                val candidate = seen.seen("feedback", inputs.first().started) { screen ->
                    habits.any { screen.status(it) in setOf(processing, saved) }
                }
                observations["early_candidate"] = buildJsonObject {
                    put("png", candidate.image); put("capture_started_ns", candidate.captureStarted)
                    put("capture_returned_ns", candidate.observedAt)
                    for (habit in habits) put(habit.uuid, candidate.snapshot.status(habit)?.let(::JsonPrimitive) ?: JsonNull)
                }
            }
            states.await()
        } finally {
            Trace.endAsyncSection("DF.companion.$arm.two_cards", 1)
            gates.cancelAndJoin()
        }
        stage = "saved"
        val results = withTimeout(45_000) { dashboard.countButtonFrame.first { receipts ->
            receipts?.publication?.isCurrentInMemory() == true &&
                habits.all { receipts.value[it.uuid]?.kind == CountButtonModel.Kind.SAVED_ADD }
        } }!!.value
        val end = seen.seen("saved", inputs.first().started) { screen ->
            habits.all { screen.status(it) == saved && screen.text(app.getString(R.string.timer_countup_progress, 1L, it.targetValue)) } &&
                (screen.nodes.count { it.tag == "count-companion-saved" } == if (mode == null) 1 else 0) &&
                (screen.nodes.count { it.tag == "companion-character" } == if (mode == CompanionMode.FULL) 1 else 0)
        }
        if (safe != null) {
            val visible = firstBubble ?: end.snapshot.takeIf { it.nodes.any { node -> node.tag == "companion-bubble" } }
                ?: waitScreen { it.nodes.any { node -> node.tag == "companion-bubble" } }
            observations["feedback_placement"] = verifyPlacement(visible, safe, habits, requireBubble = true)
            observations["saved_placement"] = verifyPlacement(end.snapshot, safe, habits, requireBubble = false)
        }
        val confirmed = assertTerminal(baseline, habits, results)
        assertEquals(0, navigation.get())
        observations["original_processing_text"] = JsonPrimitive(processing)
        observations["original_saved_text"] = JsonPrimitive(saved)
        observations["candidate_png"] = JsonPrimitive(end.image)
        observations["screenshot_started_ns"] = JsonPrimitive(end.captureStarted)
        observations["screenshot_returned_ns"] = JsonPrimitive(end.observedAt)
        observations["exact_first_presented_frame_known"] = JsonPrimitive(false)
        observations["next_original_admission_from_first_touch_ns"] = JsonPrimitive(gateAt.getValue(habits[1].uuid) - inputs[0].started)
        observations["rows"] = JsonArray(habits.mapIndexed { index, habit ->
            val commit = confirmed.getValue(habit.uuid)
            val admitted = gateAt.getValue(habit.uuid)
            val result = savedAt.getValue(habit.uuid)
            val touch = inputs[index].started
            assertTrue(touch <= admitted && admitted < commit && commit <= result)
            val receiptAt = localReceiptAt[habit.uuid]
            if (receiptAt != null) assertTrue("Early receipt must follow its own native commit", receiptAt >= commit)
            val firstSaved = minOf(result, receiptAt ?: result)
            buildJsonObject {
                put("habit", habit.uuid); put("initial_facts", 4); put("new_facts", 1)
                put("touch_ns", touch); put("admission_observed_ns", admitted)
                put("processing_semantics_observed_ns", busyAt[habit.uuid]?.let(::JsonPrimitive) ?: JsonNull)
                put("native_commit_returned_ns", commit); put("saved_semantics_observed_ns", result)
                put("touch_to_first_observed_feedback_ns", (busyAt[habit.uuid] ?: result) - touch)
                put("touch_to_commit_ns", commit - touch); put("commit_to_saved_semantics_ns", result - commit)
                put("touch_to_saved_semantics_ns", result - touch)
                put("local_receipt_semantics_observed_ns", receiptAt?.let(::JsonPrimitive) ?: JsonNull)
                put("commit_to_first_saved_feedback_ns", firstSaved - commit)
                put("touch_to_first_saved_feedback_ns", firstSaved - touch)
            }
        })
        stage = "terminal_oracles_returned"
    }

    private fun compare(mode: CompanionMode?) = runBlocking<Unit> {
        try {
            journey(mode)
        } catch (error: Throwable) {
            observations["failure"] = JsonPrimitive(error.javaClass.name)
            try { observer?.failureEvidence(stage, JsonObject(emptyMap())) } catch (diagnostic: Throwable) { error.addSuppressed(diagnostic) }
            throw error
        }
    }

    @Test(timeout = 150_000) fun aOriginalDevicePanda() = compare(null)
    @Test(timeout = 150_000) fun bAccountCompact() = compare(CompanionMode.COMPACT)
    @Test(timeout = 150_000) fun cAccountFullBuiltIn() = compare(CompanionMode.FULL)
    @Test(timeout = 150_000) fun dAccountOff() = compare(CompanionMode.OFF)
}
