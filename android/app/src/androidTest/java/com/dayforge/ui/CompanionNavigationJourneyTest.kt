package com.dayforge.ui

import android.Manifest
import android.app.Notification
import android.app.NotificationManager
import android.app.KeyguardManager
import android.content.ComponentName
import android.content.Intent
import android.content.res.Resources
import android.graphics.Bitmap
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import android.os.SystemClock
import android.view.MotionEvent
import android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.lifecycleScope
import androidx.room.withTransaction
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import com.dayforge.MainActivity
import com.dayforge.R
import com.dayforge.data.companion.*
import com.dayforge.data.local.*
import com.dayforge.data.local.entity.CompletionEntity
import com.dayforge.data.local.entity.MetricEntity
import com.dayforge.data.local.entity.TimeLogEntity
import com.dayforge.data.local.entity.TimerCommandEntity
import com.dayforge.data.local.entity.TimerSegmentEntity
import com.dayforge.data.model.*
import com.dayforge.data.repository.CheckHouseholdNativeTrace
import com.dayforge.data.repository.CountCommandRecords
import com.dayforge.data.repository.CountCommandOutcome
import com.dayforge.data.repository.CountCommandStore
import com.dayforge.data.repository.CountCommandInputs
import com.dayforge.data.repository.NextRequestSql
import com.dayforge.data.repository.NextStructureMapper
import com.dayforge.data.repository.NEXT_OPERATION
import com.dayforge.data.repository.NEXT_TIMER
import com.dayforge.data.repository.TimerTransition
import com.dayforge.data.repository.recordLatencyBaseline
import com.dayforge.domain.model.IconReference
import com.dayforge.domain.model.ObjectAppearance
import com.dayforge.domain.service.DeviceThemeController
import com.dayforge.domain.service.TimerElapsedCalculator
import com.dayforge.domain.service.TimerService
import com.dayforge.sync.AutoSyncCoordinator
import com.dayforge.widget.IsolatedWidgetRefreshRule
import dagger.hilt.android.testing.BindValue
import dagger.hilt.android.testing.HiltAndroidRule
import dagger.hilt.android.testing.HiltAndroidTest
import io.mockk.mockk
import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.util.UUID
import javax.inject.Inject
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.*
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.model.MultipleFailureException

/** One real Activity, navigation stack, foreground timer service and account-owned SQLite database.
 * Widget refresh and network scheduling are isolated so local facts/outbox remain independently inspectable.
 */
@HiltAndroidTest
@SdkSuppress(minSdkVersion = 29)
@RunWith(AndroidJUnit4::class)
class CompanionNavigationJourneyTest {
    private val native = CheckHouseholdNativeTrace(observeCompanionJourney = true)
    @get:Rule(order = 0) val widgets = IsolatedWidgetRefreshRule()
    @get:Rule(order = 1) val epochs = PhysicalDatabaseEpochFixture().also { it.nativeFactory = native }
    @get:Rule(order = 2) val hilt = HiltAndroidRule(this)
    @get:Rule(order = 3) val compose = createEmptyComposeRule()
    @BindValue @JvmField val offlineScheduler: AutoSyncCoordinator = mockk(relaxed = true)
    @Volatile private var pairSchedule: CompanionPairSchedule? = null
    @BindValue @JvmField internal val deliveryTiming: CompletionDeliveryTiming = CompletionDeliveryTiming { order, stage, read ->
        pairSchedule?.await(order, stage, read)
    }
    @Inject lateinit var preferences: PreferencesManager
    @Inject lateinit var themes: DeviceThemeController
    @Inject internal lateinit var library: CompanionLibrary

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app get() = instrumentation.targetContext
    private val account = UUID.randomUUID().toString()
    private val goalUuid = UUID.randomUUID().toString()
    private val checkUuid = UUID.randomUUID().toString()
    private lateinit var access: CompanionLibraryAccess
    private lateinit var image: CompanionEntry
    private lateinit var speech: CompanionEntry
    private lateinit var output: File
    private val timings = linkedMapOf<String, JsonElement>()
    private val businessInputs = linkedMapOf<String, Long>()
    private var lastStep = "prepare"
    private var complete = false
    private var ownerDirectory: File? = null
    private var originalPreferences: Pair<Boolean, String>? = null
    private var originalBattery: Boolean? = null
    private var activity: MainActivity? = null
    private var addedKeepScreenOn = false
    private lateinit var uiResources: Resources
    private var windows: CountJourneyWindows? = null
    private var countdownAlertAt: Long? = null
    private var timerId = 0L
    private lateinit var timerHabitUuid: String
    private var countId = 0L
    private lateinit var originalCountPlan: JsonObject
    private var checkId = 0L
    private var metricId = 0L
    private val plainName = "Stretch"
    private var plainId = 0L
    private val timerName = "Journey study"
    private val countName = "Journey water"
    private val goalName = "Journey learning"
    private val checkName = "Journey reading"
    private val metricName = "Journey pages"
    private fun label(id: Int, vararg args: Any): String = uiResources.getString(id, *args)

    @Suppress("DEPRECATION")
    private fun outputDirectory(): File {
        val supplied = InstrumentationRegistry.getArguments().getString("additionalTestOutputDir")
        val root = if (supplied == null) app.filesDir else File(supplied).canonicalFile.also { target ->
            require(app.externalMediaDirs.filterNotNull().any { target == File(it, "additional_test_output").canonicalFile })
        }
        return File(root, "companion-navigation/$account").also { check(it.mkdirs()) }
    }

    private suspend fun prepare(countdown: Boolean = false, pair: Boolean = false) {
        check(app.packageName == "com.dayforge.testbed")
        output = outputDirectory()
        hilt.inject()
        themes.current()
        epochs.connect()
        epochs.prepareOfflineReplica(account)
        epochs.current { graph ->
            fun art(role: String) = ObjectAppearance(IconReference.Role(role), "#476476", "object")
            metricId = graph.metricRepository.createMetric(MetricEntity(name = metricName, unit = "pages",
                iconResId = 0, colorHex = "#476476", appearance = art("metric.custom")), creationAuthority = graph.nextObjectCreator.capture())
            val child = HabitDraft(id = checkUuid, name = checkName, habitType = HabitType.CHECK_IN, appearance = art("habit.custom"),
                completionPolicy = "recurring", selectedMetricIds = setOf(metricId))
            graph.habitRepository.createGoal(HabitDraft(id = goalUuid, name = goalName, habitType = HabitType.GOAL,
                appearance = art("goal.custom")), listOf(child), creationAuthority = graph.nextObjectCreator.capture())
            val storedChild = graph.habitDao.getChildrenByParentUuidOnce(goalUuid).single()
            assertEquals(checkUuid, storedChild.uuid)
            checkId = storedChild.id
            suspend fun habit(name: String, kind: HabitType, target: Int, countdown: Boolean) =
                graph.habitRepository.createHabit(name, "", kind, 0, "#476476", HabitSchedule.Daily, targetValue = target,
                    isCountdown = countdown, appearance = art("habit.custom"), completionPolicy = "recurring", creationAuthority = graph.nextObjectCreator.capture())
            timerId = habit(timerName, HabitType.TIMER, 1, countdown)
            val timerHabit = requireNotNull(graph.habitDao.getHabitById(timerId))
            assertEquals(countdown, timerHabit.isCountdown)
            assertEquals(1, timerHabit.targetValue)
            assertNull(timerHabit.targetCycles)
            timerHabitUuid = timerHabit.uuid
            countId = habit(countName, HabitType.COUNTING, 3, true)
            if (pair) plainId = habit(plainName, HabitType.CHECK_IN, 1, false)
            val counter = requireNotNull(graph.habitDao.getHabitById(countId))
            assertTrue(counter.isCountdown)
            assertNull(counter.targetCycles)
            assertEquals(3, counter.targetValue)
            originalCountPlan = NextStructureMapper.writePlan(counter)
            assertTrue(graph.habitMetricLinkDao.getLinksByHabitSync(countId).isEmpty())
            assertTrue(graph.completionDao.getAllCompletionsOnce().isEmpty())
            assertEquals(0, graph.metricLogDao.countAll())
        }

        originalPreferences = preferences.countCompanionEnabled.first() to preferences.filterMode.first()
        originalBattery = DataStoreProvider.get(app).data.first()[booleanPreferencesKey("battery_guidance_shown")]
        preferences.setCountCompanionEnabled(true)
        preferences.setFilterMode("all")
        preferences.setBatteryGuidanceShown()
        access = library.capture(requireNotNull(epochs.tokens.localFactAccess()).session) { true }
        val directory = File(File(app.noBackupFilesDir, "companion-library-v1"), access.owner)
        check(!directory.exists()); ownerDirectory = directory
        assertNull(library.catalog(access).selection)
        suspend fun install(kind: CompanionKind, file: String): CompanionEntry {
            val bytes = instrumentation.context.assets.open("check-in-companion-v2/$file").use { it.readBytes() }
            return library.install(access, CompanionCandidate.parse(access, kind, bytes, access::checkLive))
        }
        if (pair) {
            val cast = CompanionCast().withActor(CompanionActor.CAT).withTemperament(CompanionTemperament.CALM)
            library.apply(access, library.catalog(access).generation, null, null, CompanionMode.FULL,
                autonomousMotion = false, cast = cast)
        } else {
            image = install(CompanionKind.APPEARANCE, "cat-clerk-r2.zip")
            speech = install(CompanionKind.PERSONALITY, "playful-r2.json")
            assertNull(library.catalog(access).selection)
        }
        windows = CountJourneyWindows(output, inspectTags = true)
        if (Build.VERSION.SDK_INT >= 33) instrumentation.uiAutomation.grantRuntimePermission(app.packageName, Manifest.permission.POST_NOTIFICATIONS)
        val launcher = Intent.makeMainActivity(ComponentName(app, MainActivity::class.java))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
        val owner = instrumentation.startActivitySync(launcher) as MainActivity
        activity = owner
        withContext(Dispatchers.Main.immediate) {
            requireInteractiveDevice()
            addedKeepScreenOn = owner.window.attributes.flags and FLAG_KEEP_SCREEN_ON == 0
            if (addedKeepScreenOn) owner.window.addFlags(FLAG_KEEP_SCREEN_ON)
            uiResources = owner.resources
            requireNotNull(windows).observeInput(owner.window) { false }
        }
        native.arm()
    }

    private fun waitFor(matcher: SemanticsMatcher, timeoutMs: Long = 12_000): SemanticsNodeInteraction {
        waitForScreen(matcher.description, timeoutMs) { compose.onAllNodes(matcher).fetchSemanticsNodes().size == 1 }
        return compose.onNode(matcher)
    }
    private fun waitForScreen(description: String, timeoutMs: Long, visible: () -> Boolean) {
        try {
            compose.waitUntil(timeoutMs, visible)
        } catch (failure: ComposeTimeoutException) {
            android.util.Log.e("CompanionJourney", "Timed out waiting for $description")
            try {
                File(output, "failed_screen.txt").writeText(description + "\n" +
                    compose.onAllNodes(isRoot()).printToString(maxDepth = 12))
                screenshot("failed_screen")
            } catch (diagnostic: Exception) {
                failure.addSuppressed(diagnostic)
            }
            throw failure
        }
    }
    private fun text(id: Int) = hasText(label(id))
    private fun click(matcher: SemanticsMatcher) = waitFor(matcher and hasClickAction()).performClick()
    private fun tab(id: Int) {
        val tab = text(id) and SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Tab)
        click(tab)
        waitFor(tab and isSelected()).assertIsDisplayed()
    }
    private fun back() = instrumentation.runOnMainSync {
        val owner = requireNotNull(activity)
        assertEquals(Lifecycle.State.RESUMED, owner.lifecycle.currentState)
        owner.onBackPressedDispatcher.onBackPressed()
    }
    private fun row(name: String) {
        waitFor(hasScrollToIndexAction()).performScrollToNode(hasText(name))
    }
    private fun assertCompletedTimerCard() {
        val list = compose.onNode(hasScrollToIndexAction())
        val card = hasTestTag("dashboard-habit-$timerHabitUuid")
        val within = hasAnyAncestor(card)
        val title = hasText(timerName) and within
        val done = text(R.string.habit_card_status_completed) and within
        val controls = (hasContentDescription(label(R.string.action_start_timer)) or
            hasContentDescription(label(R.string.action_pause)) or hasContentDescription(label(R.string.action_stop)) or
            hasContentDescription(label(R.string.action_resume))) and within
        val startedAt = SystemClock.elapsedRealtime()
        list.performScrollToKey(timerHabitUuid)
        waitForScreen("Visible completed timer card $timerHabitUuid", 12_000) {
            val nodes = compose.onAllNodes(card or done or controls, useUnmergedTree = true).fetchSemanticsNodes()
            if (nodes.none(card::matches)) {
                // ALL moves finished habits below unfinished ones as the real projection is published.
                list.performScrollToKey(timerHabitUuid)
                false
            } else nodes.count(done::matches) == 1 && nodes.none(controls::matches)
        }
        compose.onNode(done, useUnmergedTree = true).performScrollTo().assertIsDisplayed()
        compose.onNode(title, useUnmergedTree = true).assertIsDisplayed()
        compose.onAllNodes(controls, useUnmergedTree = true).assertCountEquals(0)
        assertTrue("The stopped timer was not visibly complete within 12 s", SystemClock.elapsedRealtime() - startedAt <= 12_000)
    }
    private val withinChild get() = hasAnyAncestor(hasTestTag("nested-child-$checkUuid"))
    private suspend fun expandGoal(): Int {
        val parent = hasAnyAncestor(hasText(goalName) and hasClickAction())
        fun arrow(id: Int) = hasContentDescription(label(id)) and hasClickAction() and parent
        waitFor(hasScrollToIndexAction()).performScrollToKey(goalUuid)
        waitFor(hasText(goalName)).assertIsDisplayed()
        compose.onNodeWithTag("companion-bubble").assertDoesNotExist()
        assertFalse(goalUuid in preferences.expandedParentUuids.first())
        waitFor(arrow(R.string.content_description_expand)).performScrollTo().assertIsDisplayed()
            .performTouchInput { click(center) }
        val deadline = SystemClock.elapsedRealtime() + 12_000
        fun remaining() = (deadline - SystemClock.elapsedRealtime()).also { check(it > 0) { "Goal expansion exceeded 12 s" } }
        withTimeout(remaining()) { preferences.expandedParentUuids.first { goalUuid in it } }
        waitFor(arrow(R.string.content_description_collapse), remaining()).assertExists()
        val title = hasText(checkName) and hasClickAction() and withinChild
        waitFor(title, remaining()).performScrollTo().assertIsDisplayed()
        val checkButton = text(R.string.action_check_in) and hasClickAction() and withinChild
        val id = waitFor(checkButton, remaining()).performScrollTo().assertIsDisplayed().assertIsEnabled().fetchSemanticsNode().id
        remaining()
        return id
    }
    private fun settings() {
        tab(R.string.tab_profile)
        val settingsRow = text(R.string.profile_settings) and hasClickAction()
        waitFor(hasScrollToIndexAction()).performScrollToNode(settingsRow)
        waitFor(settingsRow).assertIsDisplayed().performClick()
        waitFor(hasTestTag("settings-list")).performScrollToNode(hasTestTag("settings-companion-library"))
        click(hasTestTag("settings-companion-library"))
    }
    private fun choose(matcher: SemanticsMatcher) {
        waitFor(matcher and hasClickAction() and isEnabled()).performScrollTo().assertIsDisplayed().performClick()
    }
    private fun requireInteractiveDevice() {
        check(requireNotNull(app.getSystemService(PowerManager::class.java)).isInteractive &&
            !requireNotNull(app.getSystemService(KeyguardManager::class.java)).isKeyguardLocked) {
            "The original companion journey requires an awake and unlocked device"
        }
    }

    private suspend fun hitBusinessButton(stage: String, habit: String, icon: Int? = null, renderedId: Int? = null,
        stable: CountJourneyWindows.Node? = null) {
        lastStep = stage
        val observer = requireNotNull(windows)
        val controlId = renderedId ?: icon?.let { waitFor(hasContentDescription(label(it)) and hasClickAction()).fetchSemanticsNode().id }
        suspend fun current(): CountJourneyWindows.Node? = withContext(Dispatchers.Main.immediate) {
            val owner = requireNotNull(activity)
            val root = owner.window.decorView
            if (owner.lifecycle.currentState != Lifecycle.State.RESUMED || !root.isAttachedToWindow ||
                !root.isShown || !root.hasWindowFocus() || owner.window.attributes.flags and FLAG_KEEP_SCREEN_ON == 0)
                return@withContext null
            requireInteractiveDevice()
            val snapshot = observer.focusedSnapshot() ?: return@withContext null
            (if (controlId == null) snapshot.button(label(R.string.action_check_in), habit)
             else snapshot.nodes.singleOrNull { it.id == controlId && it.click })?.takeIf {
                it.window == System.identityHashCode(root) && it.enabled && it.fullyVisible
            }?.also {
                if (stable != null) {
                    inspectPairStop(snapshot, it, "before_tap")
                    assertEquals(stable.window, it.window)
                    assertEquals(stable.id, it.id)
                    assertEquals(stable.bounds, it.bounds)
                }
            }
        }
        val button = if (stable == null) awaitResult { current() } else requireNotNull(current())
        val press = observer.tap(button)
        val dispatch = observer.dispatches(press)
        assertEquals(listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP), dispatch.map { it.action })
        assertTrue(dispatch.all { it.handled && button.bounds.contains(Offset(it.rawX, it.rawY)) })
        businessInputs[stage] = dispatch.first().enteredAt
        timings["${stage}_touch"] = buildJsonObject {
            put("injection_requested_ns", press.started); put("down_entered_ns", dispatch.first().enteredAt)
            put("up_entered_ns", dispatch.last().enteredAt); put("up_returned_ns", dispatch.last().returnedAt)
        }
    }

    private fun observed(stage: String, state: String) {
        val now = SystemClock.elapsedRealtimeNanos()
        timings["${stage}_$state"] = buildJsonObject {
            put("observed_ns", now); put("elapsed_from_down_ns", now - businessInputs.getValue(stage))
            put("measurement", "observation_upper_bound")
        }
    }

    private fun proveEnd(stage: String, kind: CheckHouseholdNativeTrace.Kind, id: String, request: String) {
        val end = native.ends.single { it.kind == kind && id in (it.factUuids + it.metricUuids + it.timerCommands) }
        assertEquals(listOf(request), end.originRequests)
        val down = businessInputs.getValue(stage)
        assertTrue(end.endAt >= end.acquiredAt && end.acquiredAt >= end.beginAt && end.beginAt >= down)
        timings["${stage}_commit"] = buildJsonObject {
            put("original_id", id); put("request_id", request); put("native_sequence", end.sequence)
            put("actual_sqlite_end_returned_ns", end.endAt); put("elapsed_from_down_ns", end.endAt - down)
        }
    }

    private suspend fun proveCountClosure(counted: CompletionEntity) = epochs.current { graph ->
        val db = graph.database
        val habitUuid = requireNotNull(counted.habitUuid)
        val source = db.withTransaction {
            val counter = requireNotNull(graph.habitDao.getHabitById(countId))
            assertEquals(habitUuid, counter.uuid)
            assertEquals(originalCountPlan, NextStructureMapper.writePlan(counter))
            assertTrue(graph.habitMetricLinkDao.getLinksByHabitSync(countId).isEmpty())
            val linked = graph.habitMetricLinkDao.getLinkedMetricSnapshots(checkId).filter { it.promptOnComplete }
            assertEquals(listOf(metricId), linked.map { it.metricId })
            db.openHelper.writableDatabase.query("SELECT i.intentJson FROM count_command_results r " +
                "JOIN count_command_intents i ON i.commandId=r.commandId WHERE r.factUuid=?", arrayOf(counted.uuid)).use { c ->
                assertTrue(c.moveToFirst())
                val bytes = c.getString(0).toByteArray(Charsets.UTF_8)
                CountCommandRecords.Intent.decode(bytes, bytes.size) {}.also { assertFalse(c.moveToNext()) }
            }
        }
        assertFalse(preferences.getNeverAskAgain(access.session, habitUuid).first())
        assertEquals(CountCommandRecords.Action.COUNT_ADD, source.action)
        assertEquals(CountCommandRecords.Capture.EXECUTION_INPUT, source.capture)
        val device = requireNotNull(epochs.tokens.localCoreWriteAccess()).capturedDeviceId
        val expectedNamespace = CountCommandInputs.locator(db, access.session, device)
        assertEquals(expectedNamespace, source.namespace)
        assertEquals(access.session.authentication.generation, source.body().getValue("original_auth_generation").jsonPrimitive.content)
        val input = source.body().getValue("input").jsonObject
        assertEquals(habitUuid, input.getValue("habit_uuid").jsonPrimitive.content)
        assertEquals(countId, input.getValue("habit_id").jsonPrimitive.long)
        assertEquals(counted.uuid, input.getValue("reserved_fact_uuid").jsonPrimitive.content)
        assertEquals(counted.value, input.getValue("quantity").jsonPrimitive.int)
        assertEquals(originalCountPlan, input.getValue("plan"))
        assertEquals(JsonNull, input.getValue("widget_claim"))

        // Resolve the original catalog member under its current dataset and authenticate its complete
        // immutable outcome, native fact, original outbox and origin. This does not deliver or resume it.
        val reference = CountCommandStore.Reference(source.commandId, source.inputHash, expectedNamespace.hash, expectedNamespace.dataset)
        val located = CountCommandStore(db, epochs.tokens, epochs.sessions).resolve(reference)
        assertEquals(CountCommandStore.LocationScope.CURRENT, located.scope)
        val actual = located.historical
        val outcome = requireNotNull(actual.outcome)
        val status = actual.status
        val operation = graph.syncOutboxDao.getAll().single { it.entityUuid == counted.uuid }
        val origin = requireNotNull(db.nextRequestDao().origin(NEXT_OPERATION, operation.operationId))
        val stages = native.countStatusEnds.map { end ->
            val bytes = end.stateJson.toByteArray(Charsets.UTF_8)
            end to CountCommandRecords.Status.decode(bytes, bytes.size) {}
        }
        timings["count_receipt"] = buildJsonObject {
            put("command_id", source.commandId); put("input_hash", source.inputHash)
            put("namespace_hash", expectedNamespace.hash); put("dataset_id", expectedNamespace.dataset)
            put("habit_uuid", habitUuid); put("fact_uuid", counted.uuid); put("request_id", origin.requestId)
            put("outcome", outcome.kind.name); put("follow_up", outcome.followUp.name)
            put("delivery", status.delivery.name); put("persisted_reason", status.reason?.let(::JsonPrimitive) ?: JsonNull)
            put("linked_count_metrics", 0); put("never_ask", false)
            put("native_status_ends", JsonArray(stages.map { (end, state) -> buildJsonObject {
                put("sequence", end.sequence); put("ended_ns", end.endAt); put("revision", state.revision)
                put("execution", state.execution.name); put("delivery", state.delivery.name)
            } }))
        }
        assertEquals(CountCommandOutcome.Kind.APPLIED, outcome.kind)
        assertEquals(CountCommandOutcome.FollowUp.RECHECK_ORIGINAL_RULES, outcome.followUp)
        assertEquals(counted.uuid, outcome.primaryFactUuid)
        assertEquals(listOf(CountCommandOutcome.Effect(CountCommandOutcome.FactKind.COUNT_ADD, counted.uuid, habitUuid, null)), outcome.effects)
        assertEquals(origin.requestId, outcome.primaryRequestId)
        assertEquals(operation.id, origin.queueId)
        assertEquals(NextRequestSql.sourceHash(operation), origin.sourceHash)
        val recordedOrigin = outcome.origins.single()
        assertEquals(origin.requestId, recordedOrigin.requestId)
        assertEquals(operation.operationId, recordedOrigin.operationId)
        assertEquals(counted.uuid, recordedOrigin.entityUuid)
        assertEquals(NextRequestSql.immutableOriginHash(origin), recordedOrigin.immutableOriginHash)

        assertEquals(listOf(1L, 2L, 3L), stages.map { it.second.revision })
        assertEquals(listOf("PREPARED/PENDING_RESOLUTION", "APPLIED/FOLLOW_UP_PENDING", "APPLIED/CLOSED"),
            stages.map { (_, s) -> "${s.execution}/${s.delivery}" })
        assertTrue(stages.all { (_, s) -> s.commandId == reference.commandId && s.inputHash == reference.inputHash &&
            s.child == null && s.parent == null && s.reason == null })
        assertTrue(stages.zipWithNext().all { (a, b) -> a.first.sequence < b.first.sequence && a.first.endAt < b.first.endAt })
        assertEquals(listOf(false, true, false), stages.map { it.first.wroteBusinessRows })
        val business = native.ends.single { it.kind == CheckHouseholdNativeTrace.Kind.COUNT && counted.uuid in it.factUuids }
        assertEquals(stages[1].first.sequence, business.sequence)
        assertEquals(listOf(operation.operationId), business.originRequests)
        assertEquals(stages.last().second, status)
        assertFalse(status.pending)
    }

    private suspend fun assertImportedCharacter(pose: String = "idle", previousPose: String? = null) {
        val node = waitFor(hasTestTag("companion-character"))
        val width = node.captureToImage().width
        val appearance = library.read(access, image)
        val references = listOf(false, true).map { dark ->
            requireNotNull(appearance.raster(pose, dark, width)) to previousPose?.let { requireNotNull(appearance.raster(it, dark, width)) }
        }
        try {
            waitForScreen("Imported character $pose after ${previousPose ?: "initial display"}", 10_000) {
                val actual = node.captureToImage().toPixelMap()
                references.any { (expected, previous) ->
                    var compared = 0
                    var matches = 0
                    for (y in 2 until minOf(actual.height, expected.height) - 2 step 4)
                        for (x in 2 until minOf(actual.width, expected.width) - 2 step 4) {
                            val argb = expected.getPixel(x, y)
                            if (android.graphics.Color.alpha(argb) == 255 && previous?.getPixel(x, y) != argb) {
                                compared++
                                if (actual[x, y].toArgb() == argb) matches++
                            }
                        }
                    compared >= 24 && matches >= compared * 0.90
                }
            }
        } finally { references.forEach { (expected, previous) -> expected.recycle(); previous?.recycle() } }
    }
    private fun screenshot(name: String) {
        val frame = requireNotNull(instrumentation.uiAutomation.takeScreenshot())
        try { File(output, "$name.png").outputStream().use { check(frame.compress(Bitmap.CompressFormat.PNG, 100, it)) } }
        finally { frame.recycle() }
    }

    private suspend fun <T : Any> awaitResult(read: suspend () -> T?): T = withTimeout(15_000) {
        var result = read()
        while (result == null) { delay(150); result = read() }
        result
    }

    private suspend fun awaitOriginalMainFocus(stage: String) {
        val owner = requireNotNull(activity)
        try {
            // Closing a Compose dialog after an asynchronous Room write needs a test frame.
            compose.waitUntil(15_000) {
                compose.runOnUiThread { owner.lifecycle.currentState == Lifecycle.State.RESUMED && owner.window.decorView.hasWindowFocus() }
            }
        } catch (failure: ComposeTimeoutException) {
            try {
                recordFocusFailure(stage, owner)
            } catch (diagnostic: Exception) {
                failure.addSuppressed(diagnostic)
            }
            throw failure
        }
        timings["${stage}_main_window"] = JsonPrimitive(System.identityHashCode(owner.window.decorView))
    }

    private suspend fun recordFocusFailure(stage: String, owner: MainActivity) = withContext(Dispatchers.Main.immediate) {
        val observer = requireNotNull(windows)
        val resumed = androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry.getInstance()
            .getActivitiesInStage(androidx.test.runner.lifecycle.Stage.RESUMED)
        val window = observer.focusedOwnedWindow(resumed + owner)
        val state = window?.let(observer::snapshotOf)
        timings["${stage}_timeout"] = buildJsonObject {
            put("activity_state", owner.lifecycle.currentState.name)
            put("main_window", System.identityHashCode(owner.window.decorView))
            put("main_has_focus", owner.window.decorView.hasWindowFocus())
            put("focused_owned_window", window?.decorView?.let { JsonPrimitive(System.identityHashCode(it)) } ?: JsonNull)
            put("named_timer_goal", state?.button(label(R.string.followup_timer_goal, timerName))?.fullyVisible == true)
            put("named_timer_metric", state?.button(label(R.string.followup_fill_metric, timerName))?.fullyVisible == true)
            put("saved_pending", state?.text(label(R.string.metric_submission_saved_pending)) == true)
            put("continue_enabled", state?.button(label(R.string.metric_submission_continue))?.enabled == true)
            put("editable_values", JsonArray(state?.nodes.orEmpty().mapNotNull { it.editable?.let(::JsonPrimitive) }))
        }
        if (window != null) {
            val root = window.decorView
            val bitmap = Bitmap.createBitmap(root.width, root.height, Bitmap.Config.ARGB_8888)
            val result = CompletableDeferred<Int>()
            android.view.PixelCopy.request(window, bitmap, { result.complete(it) }, android.os.Handler(android.os.Looper.getMainLooper()))
            val status = withTimeoutOrNull(1_500) { result.await() }
            timings["${stage}_pixel_copy"] = status?.let(::JsonPrimitive) ?: JsonNull
            if (status != null) try {
                if (status == android.view.PixelCopy.SUCCESS) File(output, "${stage}_focused_window.png").outputStream().use {
                    check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
                }
            } finally { bitmap.recycle() }
        }
    }

    private suspend fun timer(): TimeLogEntity? = epochs.current { it.timeLogDao.getActiveTimeLogForHabit(timerId) }

    private suspend fun backgroundAndResume(sessionUuid: String) {
        val owner = requireNotNull(activity)
        val stopped = CompletableDeferred<Long>()
        val resumed = CompletableDeferred<Long>()
        val observer = LifecycleEventObserver { _, event ->
            when {
                event == Lifecycle.Event.ON_STOP -> stopped.complete(SystemClock.elapsedRealtimeNanos())
                event == Lifecycle.Event.ON_RESUME && stopped.isCompleted -> resumed.complete(SystemClock.elapsedRealtimeNanos())
                event == Lifecycle.Event.ON_DESTROY -> resumed.completeExceptionally(AssertionError("The original draft Activity was destroyed"))
                else -> Unit
            }
        }
        try {
            val task = withContext(Dispatchers.Main.immediate) {
                assertEquals(Lifecycle.State.RESUMED, owner.lifecycle.currentState)
                owner.lifecycle.addObserver(observer)
                assertTrue(owner.moveTaskToBack(true))
                owner.taskId
            }
            val stopAt = withTimeout(12_000) { stopped.await() }
            assertEquals(sessionUuid, requireNotNull(timer()).uuid)
            val requestedAt = SystemClock.elapsedRealtimeNanos()
            val resumeAt = withTimeout(12_000) {
                val launch = "am start -W --activity-reorder-to-front --activity-single-top " +
                    "-a android.intent.action.MAIN -c android.intent.category.LAUNCHER -n ${app.packageName}/com.dayforge.MainActivity"
                runInterruptible(Dispatchers.IO) {
                    val descriptor = instrumentation.uiAutomation.executeShellCommand(launch)
                    ParcelFileDescriptor.AutoCloseInputStream(descriptor).bufferedReader().use { result ->
                        check("Status: ok" in result.readText()) { "Launcher failed to return the task to the foreground" }
                    }
                }
                resumed.await()
            }
            assertTrue(stopAt <= requestedAt && requestedAt <= resumeAt)
            withContext(Dispatchers.Main.immediate) {
                assertEquals(task, owner.taskId)
                assertEquals(Lifecycle.State.RESUMED, owner.lifecycle.currentState)
            }
            assertEquals(sessionUuid, requireNotNull(timer()).uuid)
            timings["metric_draft_activity"] = buildJsonObject {
                put("task_id", task); put("original_on_stop_ns", stopAt)
                put("return_requested_ns", requestedAt); put("original_on_resume_ns", resumeAt)
            }
        } finally {
            withContext(Dispatchers.Main.immediate) { owner.lifecycle.removeObserver(observer) }
        }
    }

    @Test(timeout = 150_000) fun originalControlsKeepOneAccountAndOneTimerAcrossTheCompanionJourney() = runBlocking<Unit> {
        prepare()
        settings()
        waitFor(text(R.string.companion_legacy_enabled)).assertExists()
        choose(hasText("${image.name} · r${image.revision}"))
        choose(hasText("${speech.name} · r${speech.revision}"))
        choose(text(R.string.companion_full))
        choose(hasTestTag("companion-apply"))
        val applied = awaitResult { library.catalog(access).selection }
        assertEquals(image, applied.appearance); assertEquals(speech, applied.personality); assertEquals(CompanionMode.FULL, applied.mode)
        back(); waitFor(hasTestTag("settings-list")); back(); tab(R.string.dashboard_tab_habits)

        assertImportedCharacter()
        row(timerName)
        hitBusinessButton("timer_start", timerName, R.string.action_start_timer)
        val started = awaitResult { timer() }
        waitFor(hasContentDescription(label(R.string.action_pause)) and hasClickAction()).assertIsDisplayed()
        observed("timer_start", "running_control")
        row(countName)
        hitBusinessButton("home_count_control", countName)
        tab(R.string.tab_nested)
        val counted = awaitResult { epochs.current { it.completionDao.getByHabitOnce(countId).singleOrNull() } }
        assertEquals(1, counted.value)
        observed("home_count_control", "fact_read_after_navigation")
        val childButton = expandGoal()
        hitBusinessButton("nested_check_control", checkName, renderedId = childButton)
        val checked = awaitResult { epochs.current { it.completionDao.getByHabitOnce(checkId).singleOrNull() } }
        assertEquals(1, checked.value); assertNotEquals(counted.uuid, checked.uuid)
        val invitation = hasText(label(R.string.followup_fill_metric, checkName)) and hasClickAction()
        waitFor(invitation).assertIsDisplayed()
        observed("nested_check_control", "named_invitation")
        click(invitation)
        val input = hasSetTextAction() and hasText("$metricName (pages)")
        waitFor(input).performTextReplacement("12")
        val submittedInput = input and hasText("12")
        waitFor(submittedInput).assertExists()
        backgroundAndResume(started.uuid)
        waitFor(submittedInput).assertIsDisplayed()
        click(text(R.string.post_checkin_record))
        val observation = awaitResult { epochs.current { it.metricLogDao.getAllLogsForMetric(metricId).singleOrNull() } }
        assertEquals(12.0, observation.value, 0.0)
        compose.waitUntil(12_000) { compose.onAllNodes(hasSetTextAction()).fetchSemanticsNodes().isEmpty() }

        waitFor(hasScrollToIndexAction()).performScrollToKey(goalUuid)
        waitFor(hasText(checkName) and hasClickAction() and withinChild)
            .performScrollTo().assertIsDisplayed().performTouchInput { click(center) }
        waitFor(hasTestTag("companion-quiet")).assertExists()
        compose.onNodeWithTag("companion-bubble").assertDoesNotExist()
        waitFor(hasText(checkName)).assertIsDisplayed()
        screenshot("reading_detail")
        back(); tab(R.string.dashboard_tab_metrics)
        waitFor(hasText(metricName)).assertIsDisplayed()
        waitFor(hasText("12 pages")).assertIsDisplayed()
        waitFor(hasTestTag("companion-quiet")).assertExists()
        compose.onNodeWithTag("companion-bubble").assertDoesNotExist()
        settings()
        choose(text(R.string.companion_compact))
        val nextMoment = hasTestTag("companion-trial-next")
        val trialButtons = SemanticsMatcher.keyIsDefined(SemanticsProperties.HorizontalScrollAxisRange) and hasAnyDescendant(nextMoment)
        waitFor(trialButtons).performScrollTo()
        choose(nextMoment)
        waitFor(hasTestTag("companion-trial-fact") and text(R.string.trial_accepted)).performScrollTo().assertIsDisplayed()
        assertEquals(applied, library.catalog(access).selection)
        screenshot("unapplied_settings_trial")
        back(); waitFor(hasTestTag("settings-list")); back(); tab(R.string.dashboard_tab_habits)
        waitFor(hasTestTag("companion-character")).assertExists()
        assertEquals(applied, library.catalog(access).selection)
        row(countName)
        waitFor(hasText(label(R.string.timer_countdown_remaining, 2L))).assertIsDisplayed()
        observed("home_count_control", "remaining_on_home_revisit")
        row(timerName)
        val same = requireNotNull(timer())
        assertEquals(started.uuid, same.uuid)
        val remaining = 60_000L - TimerElapsedCalculator.elapsedMillis(same, app)
        if (remaining > 0) delay(remaining + 100L)
        hitBusinessButton("timer_stop", timerName, R.string.action_stop)
        val done = awaitResult { epochs.current { it.timeLogDao.getTimeLogByUuid(started.uuid)?.takeIf { row -> row.endTime != null } } }
        observed("timer_stop", "completed_session_read")
        assertTrue(done.durationSeconds >= 60)
        assertCompletedTimerCard()
        observed("timer_stop", "completed_card")
        screenshot("home_stopped")
        epochs.current { graph -> graph.database.withTransaction {
            val facts = graph.completionDao.getAllCompletionsOnce()
            assertEquals(setOf(counted.uuid, checked.uuid), facts.map { it.uuid }.toSet()); assertEquals(2, facts.size)
            assertEquals(requireNotNull(graph.habitDao.getHabitById(countId)).uuid, counted.habitUuid)
            assertEquals(requireNotNull(graph.habitDao.getHabitById(checkId)).uuid, checked.habitUuid)
            assertEquals(listOf(observation), graph.metricLogDao.getAllLogsForMetric(metricId))
            for (fact in listOf(counted.uuid, checked.uuid, observation.uuid)) {
                val operation = graph.syncOutboxDao.getAll().single { it.entityUuid == fact }
                val origin = requireNotNull(graph.database.nextRequestDao().origin(NEXT_OPERATION, operation.operationId))
                assertEquals(account, origin.accountId); assertEquals(operation.id, origin.queueId)
                when (fact) {
                    counted.uuid -> proveEnd("home_count_control", CheckHouseholdNativeTrace.Kind.COUNT, fact, operation.operationId)
                    checked.uuid -> proveEnd("nested_check_control", CheckHouseholdNativeTrace.Kind.CHECK, fact, operation.operationId)
                    observation.uuid -> {
                        val committed = native.ends.single { it.kind == CheckHouseholdNativeTrace.Kind.METRICS && it.metricUuids == listOf(fact) }
                        assertEquals(listOf(operation.operationId), committed.originRequests)
                        timings["metric_commit"] = buildJsonObject {
                            put("observation_uuid", fact); put("request_id", operation.operationId)
                            put("native_sequence", committed.sequence); put("actual_sqlite_end_returned_ns", committed.endAt)
                        }
                    }
                }
            }
            val commands = graph.timeLogDao.getPendingTimerCommands().filter { it.sessionUuid == started.uuid }
            assertEquals(listOf("start", "stop"), commands.map { it.commandType })
            commands.forEach { assertNotNull(graph.database.nextRequestDao().origin(NEXT_TIMER, it.commandId)) }
            proveEnd("timer_start", CheckHouseholdNativeTrace.Kind.TIMER, commands.first().commandId, commands.first().commandId)
            proveEnd("timer_stop", CheckHouseholdNativeTrace.Kind.TIMER, commands.last().commandId, commands.last().commandId)
            val receipt = requireNotNull(graph.database.timerMetricStopDao().get(started.uuid))
            val allocated = graph.timeLogDao.getDayAllocations(started.uuid).sumOf { it.durationMillis }
            val activeTimer = graph.timeLogDao.getActiveTimeLog()
            timings["timer_receipt"] = buildJsonObject {
                put("session_uuid", receipt.sessionUuid); put("habit_uuid", receipt.habitUuid)
                put("stop_command_id", receipt.stopCommandId); put("stop_sequence", receipt.stopSequence)
                put("origin", receipt.origin); put("goal_stage", receipt.goalStage); put("metric_stage", receipt.metricStage)
                put("duration_seconds", done.durationSeconds); put("active_millis", done.timerActiveElapsedMillis)
                put("allocated_millis", allocated); put("active_timer_remaining", activeTimer != null)
            }
            assertEquals(commands.last().commandId, receipt.stopCommandId)
            assertEquals(commands.last().sequence, receipt.stopSequence)
            assertEquals(started.uuid, receipt.sessionUuid); assertEquals(timerHabitUuid, receipt.habitUuid)
            assertEquals(account, receipt.accountId); assertEquals(done.endTime, receipt.stoppedAt)
            assertEquals("SCREEN", receipt.origin); assertEquals("none", receipt.goalStage)
            assertEquals("inactive", receipt.metricStage); assertNull(receipt.submission)
            assertEquals(done.timerActiveElapsedMillis, allocated)
            assertNull(activeTimer)
        } }
        proveCountClosure(counted)
        assertTrue(native.observationFailures.toString(), native.observationFailures.isEmpty())
        complete = true
    }

    // The original card's clickable node is resolved again for each running/paused projection.
    private fun countdownMatcher(icon: Int): SemanticsMatcher {
        val card = hasTestTag("dashboard-habit-$timerHabitUuid")
        return hasContentDescription(label(icon)) and hasClickAction() and isEnabled() and hasAnyAncestor(card)
    }

    private fun countdownControl(icon: Int, timeoutMs: Long = 12_000): SemanticsNodeInteraction =
        waitFor(countdownMatcher(icon), timeoutMs).performScrollTo().assertIsDisplayed().assertIsEnabled()

    private fun timerEndAfter(down: Long): CheckHouseholdNativeTrace.End? {
        check(native.observationFailures.isEmpty()) { native.observationFailures.toString() }
        val ends = native.ends.filter { it.kind == CheckHouseholdNativeTrace.Kind.TIMER && it.beginAt >= down }
        check(ends.size <= 1) { "Multiple timer transactions for one input" }
        return ends.singleOrNull()
    }

    private suspend fun observeCountdownAction(
        type: String,
        sequence: Int,
        previous: TimeLogEntity? = null,
        priorCommands: List<TimerCommandEntity> = emptyList()
    ): TimeLogEntity {
        val paused = type == "pause"
        val icon = when (type) {
            "start" -> R.string.action_start_timer
            "pause" -> R.string.action_pause
            "resume" -> R.string.action_resume
            else -> error("Unexpected timer control $type")
        }
        val stage = "timer_$type"
        hitBusinessButton(stage, timerName, renderedId = countdownControl(icon).fetchSemanticsNode().id)
        val down = businessInputs.getValue(stage)
        val nextIcon = if (paused) R.string.action_resume else R.string.action_pause
        val expectedControl = countdownMatcher(nextIcon)
        // Use the existing 15 s persistence observation first. A previous session's
        // commands cannot satisfy it. Keep probing the actual button during the write
        // so a premature success projection cannot be hidden by waiting for SQLite.
        val (committed, row) = awaitResult {
            val visible = compose.onAllNodes(expectedControl).fetchSemanticsNodes().isNotEmpty()
            val probedAt = SystemClock.elapsedRealtimeNanos()
            val end = timerEndAfter(down)
            if (visible) check(end != null && end.endAt <= probedAt) { "$stage control preceded timer commit" }
            if (end == null) null else end to requireNotNull(timer())
        }
        val readAt = SystemClock.elapsedRealtimeNanos()
        assertTrue("$stage missing timely timer END", committed.endAt - down in 0L..15_000_000_000L)
        assertEquals(timerId, row.habitId)
        assertEquals(paused, row.isPaused)
        assertEquals(sequence + 1, row.timerNextCommandSequence)
        timings["${stage}_native_end_ns"] = JsonPrimitive(committed.endAt)
        timings["${stage}_room_read_ns"] = JsonPrimitive(readAt)
        // Charge the Room read and all waiting after the actual END to the same
        // 12 s projection window. No input retry or fresh window on recomposition.
        val remainingNs = committed.endAt + 12_000_000_000L - SystemClock.elapsedRealtimeNanos()
        check(remainingNs > 0) { "$stage projection window elapsed before control lookup" }
        countdownControl(nextIcon, (remainingNs + 999_999L) / 1_000_000L)
        val controlAt = SystemClock.elapsedRealtimeNanos()
        observed(stage, if (paused) "paused_control" else "running_control")
        recordLatencyBaseline("$stage control observed ${controlAt - down} ns after DOWN", controlAt - down <= 12_000_000_000L)
        assertTrue("$stage control not actionable within 12 s of timer commit", controlAt - committed.endAt in 0L..12_000_000_000L)
        val current = requireNotNull(timer())
        assertEquals(row.uuid, current.uuid)
        assertEquals(row.timerLastCommandAt, current.timerLastCommandAt)
        assertEquals(sequence + 1, current.timerNextCommandSequence)
        assertEquals(paused, current.isPaused)
        assertNull(current.endTime)
        assertSame(committed, timerEndAfter(down))
        if (previous != null) assertEquals(previous.uuid, row.uuid)
        assertNull(row.endTime)
        val command = epochs.current { graph ->
            assertNull(graph.database.timerMetricStopDao().get(row.uuid))
            val (commands, otherSessions) = graph.timeLogDao.getPendingTimerCommands().partition { it.sessionUuid == row.uuid }
            assertEquals(priorCommands, otherSessions)
            assertEquals((1..sequence).toList(), commands.map { it.sequence })
            assertTrue(commands.all { it.sessionUuid == row.uuid })
            commands.last().also { cmd ->
                assertEquals(type, cmd.commandType)
                assertEquals(cmd.occurredAt, row.timerLastCommandAt)
                val origin = requireNotNull(graph.database.nextRequestDao().origin(NEXT_TIMER, cmd.commandId))
                assertEquals(account, origin.accountId); assertEquals(cmd.id, origin.queueId)
                when (type) {
                    "start" -> {
                        assertEquals(timerHabitUuid, cmd.activityUuid)
                        assertEquals(row.startTime, cmd.occurredAt)
                        assertEquals(0L, row.timerActiveElapsedMillis)
                    }
                    "pause" -> {
                        assertEquals(cmd.occurredAt, row.pausedAt)
                        assertEquals(cmd.activeElapsedMillis, row.timerActiveElapsedMillis)
                        assertNull(row.timerElapsedRealtimeAnchor)
                    }
                    "resume" -> {
                        val prior = requireNotNull(previous)
                        assertNull(row.pausedAt); assertNotNull(row.timerElapsedRealtimeAnchor)
                        assertEquals(prior.timerActiveElapsedMillis, row.timerActiveElapsedMillis)
                        assertEquals(cmd.occurredAt - requireNotNull(prior.pausedAt), row.accumulatedPauseMillis)
                    }
                }
            }
        }
        proveEnd(stage, CheckHouseholdNativeTrace.Kind.TIMER, command.commandId, command.commandId)
        val end = native.ends.single { command.commandId in it.timerCommands }
        assertSame(committed, end)
        assertTrue(end.endAt <= controlAt && end.endAt <= readAt)
        timings["${stage}_session"] = buildJsonObject {
            put("session_uuid", row.uuid); put("habit_uuid", timerHabitUuid); put("command_sequence", sequence)
            put("occurred_at_epoch_ms", command.occurredAt); put("active_ms_at_transition", row.timerActiveElapsedMillis)
            put("paused", row.isPaused); put("room_read_ns", readAt); put("visible_control_observed_ns", controlAt)
            put("commit_to_control_ns", controlAt - end.endAt); put("down_to_control_ns", controlAt - down)
        }
        val pose = if (paused) "timer_pause" else "timer_focus"
        assertImportedCharacter(pose, if (previous == null) "idle" else if (paused) "timer_focus" else "timer_pause")
        observed(stage, "verified_${pose}_pixels")
        screenshot(stage)
        return row
    }

    private suspend fun askAboutPausedTimer(paused: TimeLogEntity) {
        val card = hasAnyAncestor(hasTestTag("dashboard-habit-$timerHabitUuid"))
        suspend fun tap(action: String) {
            val button = waitFor(hasTestTag("companion-$action-$timerHabitUuid") and card and hasClickAction())
                .performScrollTo().assertIsDisplayed().assertIsEnabled()
            val add = waitFor(hasContentDescription("Add") and hasClickAction()).fetchSemanticsNode().boundsInRoot
            assertFalse("Timer $action overlaps Add", button.fetchSemanticsNode().boundsInRoot.overlaps(add))
            hitBusinessButton("timer_$action", timerName, renderedId = button.fetchSemanticsNode().id)
        }

        tap("ask")
        val answer = hasTestTag("companion-answer-$timerHabitUuid") and card
        val pausedAnswer = answer and hasContentDescription("$timerName · ${label(R.string.companion_resting)}")
        waitForScreen("Named paused reply on the timer card", 12_000) {
            compose.onAllNodes(pausedAnswer, useUnmergedTree = true).fetchSemanticsNodes().size == 1
        }
        compose.onNode(pausedAnswer, useUnmergedTree = true).assertIsDisplayed()
        observed("timer_ask", "paused_answer")
        countdownControl(R.string.action_resume)
        tap("close")
        waitForScreen("Timer reply closed", 12_000) {
            compose.onAllNodes(answer, useUnmergedTree = true).fetchSemanticsNodes().isEmpty()
        }
        observed("timer_close", "answer_closed")
        assertEquals(paused, timer())
    }

    @Test(timeout = 150_000) fun originalCountdownControlsPauseResumeAndExpireOnceInTheSameSession() = runBlocking<Unit> {
        prepare(countdown = true)
        timings["scenario"] = JsonPrimitive("original_countdown_controls_and_automatic_expiry")
        library.apply(access, library.catalog(access).generation, image, speech, CompanionMode.FULL)
        tab(R.string.dashboard_tab_habits)
        assertImportedCharacter()
        row(timerName)
        val notifications = app.getSystemService(NotificationManager::class.java)
        fun countdownAlert() = notifications.activeNotifications.singleOrNull {
            it.packageName == app.packageName && it.id == TimerService.COUNTDOWN_COMPLETE_NOTIFICATION_ID
        }
        val previousAlert = countdownAlert()?.postTime
        val started = observeCountdownAction("start", 1)
        val paused = observeCountdownAction("pause", 2, started)
        askAboutPausedTimer(paused)
        val resumed = observeCountdownAction("resume", 3, paused)
        assertEquals(previousAlert, countdownAlert()?.postTime)

        lastStep = "automatic_countdown_expiry"
        val targetMs = 60_000L
        val dueElapsedMs = requireNotNull(resumed.timerElapsedRealtimeAnchor) + targetMs - resumed.timerActiveElapsedMillis
        timings["active_time_boundary"] = buildJsonObject {
            put("session_uuid", resumed.uuid); put("target_active_ms", targetMs)
            put("due_elapsed_realtime_ms", dueElapsedMs); put("total_paused_ms", resumed.accumulatedPauseMillis)
        }
        // Sleep only until the persisted active-time deadline. Only TimerService can issue this Stop.
        delay((dueElapsedMs - SystemClock.elapsedRealtime()).coerceAtLeast(0))
        val done = awaitResult { epochs.current { it.timeLogDao.getTimeLogByUuid(started.uuid)?.takeIf { log -> log.endTime != null } } }
        val terminalReadAt = SystemClock.elapsedRealtimeNanos()
        timings["automatic_terminal_room_read_ns"] = JsonPrimitive(terminalReadAt)
        val alert = awaitResult { countdownAlert()?.takeIf { it.postTime != previousAlert } }
        countdownAlertAt = alert.postTime
        assertEquals(app.getString(R.string.timer_notification_countdown_complete_title),
            alert.notification.extras.getCharSequence(Notification.EXTRA_TITLE)?.toString())
        // The ticker builds this alert on the zero branch just before it requests the automatic Stop.
        // Its OS post time, the capped business end time, and a later UI observation are different events.
        val alertCreated = alert.notification.`when`
        assertTrue(alertCreated >= started.startTime)
        epochs.current { graph -> graph.database.withTransaction {
            val commands = graph.timeLogDao.getPendingTimerCommands()
            assertEquals(listOf("start", "pause", "resume", "stop"), commands.map { it.commandType })
            assertEquals(listOf(1, 2, 3, 4), commands.map { it.sequence })
            assertEquals(4, commands.map { it.commandId }.distinct().size)
            assertTrue(commands.all { it.sessionUuid == started.uuid })
            val stop = commands.last()
            val receipt = requireNotNull(graph.database.timerMetricStopDao().get(started.uuid))
            assertEquals("AUTOMATIC", receipt.origin); assertEquals(account, receipt.accountId)
            assertEquals(timerHabitUuid, receipt.habitUuid); assertEquals(started.uuid, receipt.sessionUuid)
            assertEquals(stop.commandId, receipt.stopCommandId); assertEquals(stop.sequence, receipt.stopSequence)
            val origin = requireNotNull(graph.database.nextRequestDao().origin(NEXT_TIMER, stop.commandId))
            assertEquals(account, origin.accountId); assertEquals(stop.id, origin.queueId)
            assertEquals(done.endTime, receipt.stoppedAt); assertEquals(done.endTime, stop.occurredAt)
            assertEquals(60, done.durationSeconds); assertEquals(targetMs, done.timerActiveElapsedMillis)
            assertEquals(done.timerActiveElapsedMillis, stop.activeElapsedMillis)
            assertEquals(listOf(done), graph.timeLogDao.getAllTimeLogsForHabit(timerId))
            assertNull(graph.timeLogDao.getActiveTimeLog())
            assertTrue(graph.completionDao.getAllCompletionsOnce().isEmpty())
            assertEquals(0, graph.metricLogDao.countAll())
            val segments = graph.timeLogDao.getTimerSegments(started.uuid)
            assertEquals(listOf(1, 3), segments.map { it.sequence })
            assertEquals(listOf(commands[0].occurredAt, commands[2].occurredAt), segments.map { it.startedAt })
            assertEquals(listOf(commands[1].occurredAt, stop.occurredAt), segments.map { it.endedAt })
            assertEquals(targetMs, segments.sumOf { requireNotNull(it.endedAt) - it.startedAt })
            assertEquals(targetMs, graph.timeLogDao.getDayAllocations(started.uuid).sumOf { it.durationMillis })
            val ends = native.ends.filter { it.kind == CheckHouseholdNativeTrace.Kind.TIMER }
            assertEquals(commands.map { it.commandId }, ends.map { it.timerCommands.single() })
            val end = ends.last()
            assertEquals(listOf(stop.commandId), end.originRequests)
            val endWall = requireNotNull(end.timerEndWallMillis)
            assertTrue(dueElapsedMs <= end.beginAt / 1_000_000L && end.beginAt <= end.acquiredAt &&
                end.acquiredAt <= end.endAt && end.endAt <= terminalReadAt)
            assertTrue(alertCreated <= endWall)
            timings["automatic_stop"] = buildJsonObject {
                put("session_uuid", done.uuid); put("command_id", stop.commandId); put("sequence", stop.sequence)
                put("origin", receipt.origin); put("command_occurred_at_epoch_ms", stop.occurredAt)
                put("zero_alert_created_epoch_ms", alertCreated); put("system_alert_posted_epoch_ms", alert.postTime)
                put("native_begin_ns", end.beginAt); put("native_end_ns", end.endAt); put("native_end_wall_ms", endWall)
                put("zero_alert_creation_to_commit_wall_ms", endWall - alertCreated)
                put("start_down_to_terminal_ns", end.endAt - businessInputs.getValue("timer_start"))
                put("duration_seconds", done.durationSeconds); put("active_ms", done.timerActiveElapsedMillis)
            }
        } }
        assertCompletedTimerCard()
        timings["completed_card_observed_ns"] = JsonPrimitive(SystemClock.elapsedRealtimeNanos())
        screenshot("automatic_countdown_completed")
        assertTrue(native.observationFailures.toString(), native.observationFailures.isEmpty())
        complete = true
    }

    private suspend fun seedTimerDayBelowTarget(): List<TimerCommandEntity> = epochs.current { graph ->
        // One complete historical minute straddles midnight. Neither day is qualified yet.
        // Even if the live button is pressed one millisecond before midnight, that Stop
        // will take at least one of its two business days over the one-minute target.
        val zone = ZoneId.systemDefault()
        val now = Instant.now()
        val today = now.atZone(zone).toLocalDate()
        val recentBoundary = today.atStartOfDay(zone).toInstant()
        val boundary = if (now.toEpochMilli() >= recentBoundary.toEpochMilli() + 60_000L) recentBoundary
            else today.minusDays(1).atStartOfDay(zone).toInstant()
        val start = boundary.toEpochMilli() - 1L
        val end = start + 60_000L
        val session = UUID.randomUUID().toString()
        val writer = graph.nextTimerWriter
        val date = Instant.ofEpochMilli(start).atZone(zone).toLocalDate().atStartOfDay(zone).toInstant().toEpochMilli()
        val id = writer.write(timerId, requireNotNull(writer.capture(timerId))) {
            writer.applyTransition(TimerTransition.Start(
                TimeLogEntity(habitId = timerId, uuid = session, startTime = start, endTime = null,
                    durationSeconds = 0, date = date, timerTimezone = zone.id, timerControlGeneration = 1,
                    timerNextCommandSequence = 2, timerLastCommandAt = start),
                TimerCommandEntity(sessionUuid = session, sequence = 1, commandType = "start", occurredAt = start,
                    expectedControlGeneration = 0, activityUuid = timerHabitUuid, timezone = zone.id),
                TimerSegmentEntity(sessionUuid = session, sequence = 1, startedAt = start)))
        }
        writer.write(timerId, requireNotNull(writer.capture(timerId))) {
            writer.applyTransition(TimerTransition.Stop(id, end, 60, 0, 3, 60_000,
                TimerCommandEntity(sessionUuid = session, sequence = 2, commandType = "stop", occurredAt = end,
                    expectedControlGeneration = 1, activeElapsedMillis = 60_000), false))
        }
        assertEquals(listOf(1L, 59_999L), graph.timeLogDao.getDayAllocations(session).map { it.durationMillis }.sorted())
        val habit = requireNotNull(graph.habitDao.getHabitById(timerId))
        val projection = graph.timerHistoryReader.readProjection(habit)
        assertEquals(0, projection.qualifiedDayCount)
        assertFalse(projection.hasFailed)
        graph.timeLogDao.getPendingTimerCommands().also { before ->
            assertEquals(listOf("start", "stop"), before.map { it.commandType })
            assertTrue(before.all { it.sessionUuid == session })
        }
    }

    private suspend fun assertGoalFallback(session: LocalDataSession, expectedLookups: Int) {
        var lookups = 0
        var launches = 0
        com.dayforge.domain.service.ForegroundMetricEditors.launchUnlessEditing(session, canReopen = {
            lookups++
            false
        }) { launches++ }
        assertEquals(expectedLookups, lookups)
        assertEquals(1, launches)
    }

    @Test(timeout = 150_000) fun editingTheCheckMetricKeepsItsWindowWhenAnotherCountdownReachesItsGoal() = runBlocking<Unit> {
        prepare(countdown = true)
        timings["scenario"] = JsonPrimitive("check_editor_and_automatic_timer_goal")
        epochs.current { graph ->
            val edit = graph.habitRepository.getHabitForEditing(timerId)
            // The seeded partial day deliberately misses its target. This timer must remain
            // actionable today so the real expiry can reach its first qualified day.
            val goal = requireNotNull(edit.value).copy(targetCycles = 1, failMode = FailMode.LOOSE)
            graph.habitRepository.updateHabit(goal, editAuthority = edit.authority)
        }
        val priorCommands = seedTimerDayBelowTarget()
        val timeMetric = epochs.current { graph ->
            val id = graph.metricRepository.createMetric(MetricEntity(name = "Timer quality", unit = "points",
                iconResId = 0, colorHex = "#476476",
                appearance = ObjectAppearance(IconReference.Role("metric.custom"), "#476476", "object")),
                creationAuthority = graph.nextObjectCreator.capture())
            graph.metricRepository.linkHabits(requireNotNull(graph.metricDao.getMetricById(id)), setOf(timerId))
            id
        }

        library.apply(access, library.catalog(access).generation, image, speech, CompanionMode.FULL)
        tab(R.string.dashboard_tab_habits)
        assertImportedCharacter()
        row(timerName)
        val notifications = app.getSystemService(NotificationManager::class.java)
        fun countdownAlert() = notifications.activeNotifications.singleOrNull {
            it.packageName == app.packageName && it.id == TimerService.COUNTDOWN_COMPLETE_NOTIFICATION_ID
        }
        val priorAlert = countdownAlert()?.postTime
        val started = observeCountdownAction("start", 1, priorCommands = priorCommands)
        val session = started.uuid
        val monitor = androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry.getInstance()
        val openedGoals = mutableSetOf<com.dayforge.widget.checkin.GoalCompletionActivity>()
        val observer = androidx.test.runner.lifecycle.ActivityLifecycleCallback { candidate, _ ->
            if (candidate is com.dayforge.widget.checkin.GoalCompletionActivity &&
                com.dayforge.data.repository.TimerCompletionFollowUpClaim.read(candidate.intent)?.source?.sessionUuid == session) {
                openedGoals += candidate
            }
        }
        val goalLaunch = instrumentation.addMonitor(
            com.dayforge.widget.checkin.GoalCompletionActivity::class.java.name, null, false)
        try {
            instrumentation.runOnMainSync { monitor.addLifecycleCallback(observer) }
            tab(R.string.tab_nested)
            val childButton = expandGoal()
            hitBusinessButton("nested_check_control", checkName, renderedId = childButton)
            val fact = awaitResult { epochs.current { it.completionDao.getByHabitOnce(checkId).singleOrNull() } }
            click(hasText(label(R.string.followup_fill_metric, checkName)) and hasClickAction())
            val field = hasSetTextAction() and hasText("$metricName (pages)")
            waitFor(field).performClick()
            waitFor(field).performTextReplacement("12")
            waitFor(field).assertIsFocused()
            fun focusedEditorWindow() = requireNotNull(windows).focusedSnapshot()?.takeIf { frame ->
                frame.focused && frame.nodes.any { it.editable == "12" }
            }?.window
            val editorWindow = awaitResult { withContext(Dispatchers.Main.immediate) { focusedEditorWindow() } }
            // An editor can defer only a recoverable decision belonging to this login.
            assertGoalFallback(access.session, expectedLookups = 1)
            val otherLogin = access.session.copy(authentication = access.session.authentication.copy(
                generation = UUID.randomUUID().toString()))
            assertGoalFallback(otherLogin, expectedLookups = 0)
            assertEquals(session, timer()?.uuid)
            assertNull(epochs.current { it.database.timerMetricStopDao().get(session) })
            screenshot("check_editor_before_timer_goal")
            val due = requireNotNull(started.timerElapsedRealtimeAnchor) + 60_000L - started.timerActiveElapsedMillis
            timings["due_elapsed_realtime_ms"] = JsonPrimitive(due)
            delay((due - SystemClock.elapsedRealtime()).coerceAtLeast(0L))
            val pending = awaitResult { epochs.current { it.database.timerMetricStopDao().get(session) } }
            awaitTimerServiceStopped()
            instrumentation.waitForIdleSync()
            assertEquals("AUTOMATIC", pending.origin)
            assertEquals("pending", pending.goalStage)
            assertEquals(timerHabitUuid, pending.habitUuid)
            assertEquals(account, pending.accountId)
            val stopEnd = native.ends.single { pending.stopCommandId in it.timerCommands }
            assertEquals(listOf(pending.stopCommandId), stopEnd.originRequests)
            assertTrue(stopEnd.beginAt / 1_000_000L >= due)
            timings["automatic_stop_sqlite_begin_ns"] = JsonPrimitive(stopEnd.beginAt)
            timings["automatic_stop_sqlite_end_ns"] = JsonPrimitive(stopEnd.endAt)
            timings["automatic_stop_command"] = JsonPrimitive(pending.stopCommandId)
            val alert = awaitResult { countdownAlert()?.takeIf { it.postTime != priorAlert && it.postTime >= started.startTime } }
            countdownAlertAt = alert.postTime
            instrumentation.runOnMainSync {
                assertEquals("The service attempted to open B over A", 0, goalLaunch.hits)
                assertTrue("The original goal opened before A finished editing", openedGoals.isEmpty())
                val currentWindow = requireNotNull(focusedEditorWindow())
                assertEquals(editorWindow, currentWindow)
                timings["editor_window_after_stop"] = JsonPrimitive(currentWindow)
                timings["goal_launches_while_editing"] = JsonPrimitive(goalLaunch.hits)
            }
            waitFor(field).assertIsFocused().assertTextContains("12")
            screenshot("check_editor_after_timer_goal")
            waitFor(field).performTextReplacement("13")
            click(text(R.string.post_checkin_record))
            val saved = awaitResult { epochs.current { it.metricLogDao.getAllLogsForMetric(metricId).singleOrNull() } }
            assertEquals(13.0, saved.value, 0.0)
            timings["check_metric_recorded_value"] = JsonPrimitive(saved.value)
            awaitOriginalMainFocus("after_check_metric_save")
            assertGoalFallback(access.session, expectedLookups = 0)

            click(hasText(label(R.string.followup_timer_goal, timerName), substring = true))
            waitFor(text(R.string.action_confirm_complete) and hasClickAction()).assertIsDisplayed()
            instrumentation.runOnMainSync {
                assertEquals(1, goalLaunch.hits)
                timings["goal_launches_after_named_action"] = JsonPrimitive(goalLaunch.hits)
                val goal = openedGoals.single()
                val claim = requireNotNull(com.dayforge.data.repository.TimerCompletionFollowUpClaim.read(goal.intent))
                assertEquals(Json.decodeFromString<com.dayforge.data.repository.TimerCompletionFollowUpClaim>(
                    requireNotNull(pending.goalClaim)), claim)
                assertEquals(session, claim.source.sessionUuid)
                assertEquals(timerHabitUuid, claim.source.habitUuid)
                assertEquals(pending.stopSequence, claim.source.nextSequence)
            }
            click(text(R.string.action_confirm_complete))
            awaitOriginalMainFocus("after_timer_goal_decision")
            click(hasText(label(R.string.followup_fill_metric, timerName), substring = true))
            waitFor(hasSetTextAction() and hasText("Timer quality (points)")).assertIsDisplayed()
            click(text(R.string.post_checkin_skip))
            awaitResult { epochs.current { it.database.timerMetricStopDao().get(session)?.takeIf { stop -> stop.metricStage == "skipped" } } }
            epochs.current { graph -> graph.database.withTransaction {
                val receipt = requireNotNull(graph.database.timerMetricStopDao().get(session))
                assertEquals(pending.stopCommandId, receipt.stopCommandId)
                assertEquals("resolved", receipt.goalStage)
                assertFalse(requireNotNull(graph.habitDao.getHabitById(timerId)).isActive)
                assertEquals(listOf(fact), graph.completionDao.getByHabitOnce(checkId))
                assertEquals(listOf(saved), graph.metricLogDao.getAllLogsForMetric(metricId))
                assertTrue(graph.metricLogDao.getAllLogsForMetric(timeMetric).isEmpty())
                val priorSession = priorCommands.first().sessionUuid
                val logs = graph.timeLogDao.getAllTimeLogsForHabit(timerId)
                assertEquals(setOf(priorSession, session), logs.map { it.uuid }.toSet())
                assertEquals(2, logs.size)
                assertEquals(60_000L, logs.single { it.uuid == session }.timerActiveElapsedMillis)
                val (commands, otherSessions) = graph.timeLogDao.getPendingTimerCommands().partition { it.sessionUuid == session }
                assertEquals(priorCommands, otherSessions)
                assertEquals(listOf("start", "stop"), commands.map { it.commandType })
                assertEquals(pending.stopCommandId, commands.last().commandId)
                commands.forEach { command ->
                    assertEquals(session, command.sessionUuid)
                    assertNotNull(graph.database.nextRequestDao().origin(NEXT_TIMER, command.commandId))
                }
                for (uuid in listOf(fact.uuid, saved.uuid)) {
                    val operation = graph.syncOutboxDao.getAll().single { it.entityUuid == uuid }
                    assertNotNull(graph.database.nextRequestDao().origin(NEXT_OPERATION, operation.operationId))
                }
            } }
            timings["history_session_spanning_midnight"] = JsonPrimitive(priorCommands.first().sessionUuid)
            timings["original_editor_window"] = JsonPrimitive(editorWindow)
            timings["stop_session"] = JsonPrimitive(session)
            complete = true
        } finally {
            try {
                instrumentation.runOnMainSync {
                    monitor.removeLifecycleCallback(observer)
                    openedGoals.filter { !it.isDestroyed && !it.isFinishing }.forEach { it.finish() }
                }
            } finally {
                instrumentation.removeMonitor(goalLaunch)
            }
        }
    }

    /** One real testbed window and two original controls. The existing test-only delivery
     * gates hold A before its transaction while B is allowed to commit and publish first.
     * The long reading driver and its exact touch/command protocol stay independent. */
    @Test(timeout = 150_000) fun aRunningTimerKeepsBothOriginalWritesAndReturnsToItsHourglass() = runBlocking<Unit> {
        prepare(pair = true)
        timings["scenario"] = JsonPrimitive("running_timer_check_and_count")
        val countUuid = epochs.current { requireNotNull(it.habitDao.getHabitById(countId)).uuid }
        val check = epochs.current { requireNotNull(it.habitDao.getHabitById(plainId)) }
        assertNull(check.parentHabitId)
        assertTrue(epochs.current { it.habitMetricLinkDao.getLinksByHabitSync(plainId).isEmpty() })
        tab(R.string.dashboard_tab_habits)
        row(timerName)
        waitFor(hasTestTag("companion-character")).assertIsDisplayed()
        pairFrame("idle")
        hitBusinessButton("timer_start", timerName, renderedId =
            countdownControl(R.string.action_start_timer).fetchSemanticsNode().id)
        val started = awaitResult { timer() }
        countdownControl(R.string.action_pause)
        verifyPairTimerDeadline("timer_start", "running_control")
        assertEquals(timerId, started.habitId)
        assertFalse(started.isPaused)
        assertEquals(2, started.timerNextCommandSequence)
        val focus = pairFrame("focus")
        val schedule = CompanionPairSchedule()
        pairSchedule = schedule
        try {
            val a = admitPairInput(schedule, "plain_check", check.uuid, plainName)
            val b = admitPairInput(schedule, "count", countUuid, countName)
            assertTrue(a.order < b.order)
            assertPairAdmission(a, check.uuid)
            assertPairAdmission(b, countUuid)
            assertTrue(epochs.current { it.completionDao.getAllCompletionsOnce().isEmpty() })
            assertEquals(started, timer())
            pairFrame("both")
            releasePairInput(schedule, b, "count", countUuid, countName, counting = true)
            assertPairAdmission(a, check.uuid)
            assertEquals(started, timer())
            val counted = epochs.current { it.completionDao.getAllCompletionsOnce().single() }
            assertEquals(countUuid, counted.habitUuid)
            assertEquals(countId, counted.habitId)
            // Bring A's original card back if it left the lazy window. Never repeat the tap.
            val list = compose.onNode(hasScrollToIndexAction())
            list.performScrollToKey(check.uuid)
            val waiting = hasContentDescription("$plainName · ${label(R.string.companion_recording)}") and
                hasAnyAncestor(hasTestTag("dashboard-habit-${check.uuid}"))
            compose.onNode(waiting, useUnmergedTree = true).performScrollTo().assertIsDisplayed()
            pairFrame("check_only")
            val lastPublished = releasePairInput(schedule, a, "plain_check", check.uuid, plainName, counting = false)
            schedule.verifyDrained()
            val checked = epochs.current { it.completionDao.getByHabitOnce(plainId).single() }
            assertEquals(check.uuid, checked.habitUuid)
            assertNotEquals(checked.uuid, counted.uuid)
            assertEquals(1, checked.value)
            assertEquals(1, counted.value)
            assertEquals(started, timer())
            // Verify the original running state before the next touch or navigation can
            // interrupt the result. Never infer a return from the absence of the bubble.
            val returnDeadline = lastPublished + 12_000L
            // A quiet gap can precede the group's release. Wait past its possible onset
            // and require continuous silence before sampling the original hourglass.
            var quietSince = 0L
            waitForScreen("Pair feedback retires while timer keeps running",
                (returnDeadline - SystemClock.elapsedRealtime()).also { check(it > 0) }) {
                val now = SystemClock.elapsedRealtime()
                if (now - lastPublished < 1_000L ||
                    compose.onAllNodesWithTag("companion-bubble", true).fetchSemanticsNodes().isNotEmpty()) {
                    quietSince = 0L
                } else if (quietSince == 0L) quietSince = now
                quietSince > 0L && now - quietSince >= 1_600L
            }
            pairFrame("returned", focus)
            assertTrue("Return to the running session", SystemClock.elapsedRealtime() <= returnDeadline)
            compose.onNodeWithTag("companion-bubble", true).assertDoesNotExist()
            assertEquals(started, timer())
            observed("timer_start", "same_running_session_after_pair")
            val stop = stablePairStop(started)
            hitBusinessButton("timer_stop", timerName, renderedId = stop.id, stable = stop)
            val done = awaitResult {
                epochs.current { it.timeLogDao.getTimeLogByUuid(started.uuid)?.takeIf { row -> row.endTime != null } }
            }
            assertCompletedTimerCard()
            verifyPairTimerDeadline("timer_stop", "completed_card")
            provePair(started, done, counted, checked)
            proveCountClosure(counted)
            assertTrue(native.observationFailures.toString(), native.observationFailures.isEmpty())
            complete = true
        } finally {
            pairSchedule = null
            schedule.cancel()
        }
    }

    private fun inspectPairStop(window: CountJourneyWindows.Snapshot, button: CountJourneyWindows.Node, stage: String) {
        val original = window.nodes.singleOrNull { it.tag == "dashboard-habit-$timerHabitUuid" }
        val cover = window.nodes.firstOrNull { other ->
            (other.click || other.tag == "companion-character" ||
                other.tag == "companion-header-receipt" || other.tag == "companion-bubble") &&
                other.id !in button.descendants && button.id !in other.descendants &&
                other.bounds.contains(button.bounds.center)
        }
        timings["pair_stop_$stage"] = buildJsonObject {
            put("observed_ns", SystemClock.elapsedRealtimeNanos())
            put("window", button.window); put("node", button.id)
            put("left", button.bounds.left); put("top", button.bounds.top)
            put("right", button.bounds.right); put("bottom", button.bounds.bottom)
            put("under_original_card", original?.descendants?.contains(button.id) == true)
            cover?.let { put("cover", it.id) }
        }
        check(button.id in requireNotNull(original).descendants && cover == null)
    }

    /** Elapsed time alone does not locate Stop. The next running tick adds a badge,
     * moving the target, and scrolling a short row to the leading edge can put it under
     * the app bar. Observe two actual window commits before the only physical tap. */
    private suspend fun stablePairStop(started: TimeLogEntity): CountJourneyWindows.Node {
        waitFor(hasScrollToIndexAction()).performScrollToKey(timerHabitUuid)
        val card = hasTestTag("dashboard-habit-$timerHabitUuid")
        val badge = hasContentDescription(label(R.string.habit_card_status_completed)) and hasAnyAncestor(card)
        val pause = countdownMatcher(R.string.action_pause)
        val stop = countdownMatcher(R.string.action_stop)
        waitFor(pause).assertIsDisplayed()
        val remaining = 60_000L - TimerElapsedCalculator.elapsedMillis(started, app)
        if (remaining > 0L) delay(remaining + 100L)
        waitForScreen("Original running card shows its target badge", 12_000) {
            compose.onAllNodes(badge, true).fetchSemanticsNodes().size == 1
        }
        assertEquals(started, timer())
        val root = requireNotNull(activity).window.decorView
        val frames = mutableListOf<Long>()
        suspend fun sample(): CountJourneyWindows.Node {
            val committed = CompletableDeferred<Long>()
            compose.runOnIdle {
                check(root.hasWindowFocus() && root.isHardwareAccelerated)
                root.viewTreeObserver.registerFrameCommitCallback { committed.complete(SystemClock.elapsedRealtimeNanos()) }
                root.postInvalidateOnAnimation()
            }
            waitForScreen("Running timer frame commit", 5_000) { committed.isCompleted }
            frames += committed.await()
            compose.onNode(badge, true).assertIsDisplayed()
            compose.onNode(pause).assertIsDisplayed()
            val target = compose.onNode(stop).assertIsDisplayed().fetchSemanticsNode()
            val filter = hasContentDescription(label(R.string.dashboard_filter_content_desc)) and hasClickAction()
            val bar = compose.onNode(filter).assertIsDisplayed().fetchSemanticsNode()
            val title = compose.onNode(hasText(timerName) and hasAnyAncestor(card), true)
                .assertIsDisplayed().fetchSemanticsNode()
            return compose.runOnIdle {
                val window = requireNotNull(windows?.focusedSnapshot())
                check(window.window == System.identityHashCode(root))
                val button = window.nodes.single { it.id == target.id && it.click && it.enabled && it.fullyVisible }
                inspectPairStop(window, button, "sample_${frames.size}")
                val bounds = target.boundsInWindow
                check(bounds.width >= target.size.width - 1f && bounds.height >= target.size.height - 1f)
                check(title.boundsInWindow.top > bar.boundsInWindow.bottom && bounds.top > bar.boundsInWindow.bottom)
                button
            }
        }
        val first = sample()
        val second = sample()
        assertTrue(frames.last() > frames.first())
        assertEquals(first.id, second.id)
        assertEquals(first.window, second.window)
        assertEquals(first.bounds, second.bounds)
        timings["pair_stop_target"] = buildJsonObject {
            put("session_uuid", started.uuid); put("habit_uuid", timerHabitUuid)
            put("next_sequence", started.timerNextCommandSequence)
            put("elapsed_ms", TimerElapsedCalculator.elapsedMillis(started, app))
            put("target_badge", true); put("pause_visible", true)
            put("first_commit_ns", frames.first()); put("second_commit_ns", frames.last())
        }
        return second
    }

    private fun verifyPairTimerDeadline(stage: String, state: String) {
        val down = businessInputs.getValue(stage)
        val commit = requireNotNull(timerEndAfter(down)).endAt
        val at = SystemClock.elapsedRealtimeNanos()
        assertTrue("$stage SQLite deadline", commit - down in 0L..15_000_000_000L)
        assertTrue("$stage projection deadline", at - commit in 0L..12_000_000_000L)
        observed(stage, state)
    }

    private fun assertPairAdmission(stop: CompanionPairSchedule.Stop, uuid: String) {
        val actual = compose.runOnIdle { requireNotNull(stop.read)(uuid) }
        assertEquals(CompletionDeliveryTiming.Admission(true, true, true, true), actual)
    }

    private suspend fun admitPairInput(schedule: CompanionPairSchedule, stage: String, uuid: String, name: String):
        CompanionPairSchedule.Stop {
        val list = waitFor(hasScrollToIndexAction())
        list.performScrollToKey(uuid)
        val card = hasTestTag("dashboard-habit-$uuid")
        val control = waitFor(text(R.string.action_check_in) and hasClickAction() and isEnabled() and hasAnyAncestor(card))
            .performScrollTo().assertIsDisplayed()
        hitBusinessButton(stage, name, renderedId = control.fetchSemanticsNode().id)
        val source = schedule.next(CompletionDeliveryTiming.Stage.BEFORE_SOURCE)
        val admitted = schedule.next(CompletionDeliveryTiming.Stage.ADMITTED, source)
        assertPairAdmission(admitted, uuid)
        observed(stage, "admitted")
        timings["${stage}_order"] = JsonPrimitive(admitted.order)
        return admitted
    }

    private suspend fun releasePairInput(schedule: CompanionPairSchedule, admitted: CompanionPairSchedule.Stop,
        stage: String, uuid: String, name: String, counting: Boolean): Long {
        val card = hasTestTag("dashboard-habit-$uuid")
        val under = hasAnyAncestor(card)
        val kind = if (counting) CheckHouseholdNativeTrace.Kind.COUNT else CheckHouseholdNativeTrace.Kind.CHECK
        val released = SystemClock.elapsedRealtimeNanos()
        timings["${stage}_admission_release_ns"] = JsonPrimitive(released)
        val publication = schedule.next(CompletionDeliveryTiming.Stage.BEFORE_PUBLICATION, admitted)
        val end = native.ends.single { it.kind == kind }
        val returned = SystemClock.elapsedRealtimeNanos()
        assertTrue(end.beginAt >= released && end.endAt <= returned)
        assertTrue("$stage commit after release", end.endAt - released in 0L..15_000_000_000L)
        // Neither the test gate nor a later read restarts the UI observation window.
        fun remaining() = ((end.endAt + 12_000_000_000L - SystemClock.elapsedRealtimeNanos()) / 1_000_000L)
            .also { assertTrue("$stage projection deadline elapsed", it > 0) }
        val early = hasContentDescription("$name · ${label(R.string.companion_count_saved_reading)}") and under
        waitForScreen("$stage early local receipt", remaining()) {
            // The ALL filter sorts a completed check below unfinished habits
            // even while the screen's final receipt is held for inspection.
            if (compose.onAllNodes(card, true).fetchSemanticsNodes().isEmpty())
                compose.onNode(hasScrollToIndexAction()).performScrollToKey(uuid)
            compose.onAllNodes(early, useUnmergedTree = true).fetchSemanticsNodes().size == 1
        }
        compose.onNode(early, useUnmergedTree = true).performScrollTo().assertIsDisplayed()
        observed(stage, "local_receipt")
        timings["${stage}_publication_release_ns"] = JsonPrimitive(SystemClock.elapsedRealtimeNanos())
        publication.release()
        if (counting) {
            val saved = SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, label(R.string.count_action_saved_add)) and under
            val quantity = hasText(label(R.string.timer_countdown_remaining, 2L)) and under
            waitForScreen("Original count receipt and remaining two", remaining()) {
                compose.onAllNodes(saved, true).fetchSemanticsNodes().size == 1 &&
                    compose.onAllNodes(quantity, true).fetchSemanticsNodes().size == 1
            }
            compose.onNode(saved, true).assertIsDisplayed()
            compose.onNode(quantity, true).assertIsDisplayed()
        } else {
            val saved = hasContentDescription("$name · ${label(R.string.companion_confirmed)}") and
                (under or hasTestTag("companion-header-receipt"))
            waitForScreen("Original check card or named header", remaining()) {
                compose.onAllNodes(saved, true).fetchSemanticsNodes().size == 1 &&
                    compose.onNode(saved, true).isDisplayed()
            }
            compose.onNode(saved, true).assertIsDisplayed()
        }
        observed(stage, "published")
        remaining()
        return SystemClock.elapsedRealtime()
    }

    /** One crop of the original actor surface for each stable stage. The 75 s autonomous
     * interval is disabled in this scenario. Neither a timer digit nor a new card position
     * can satisfy the fixed prop masks. These samples do not time the transition frame. */
    private suspend fun pairFrame(stage: String, focus: BooleanArray? = null): BooleanArray {
        if (stage != "returned") delay(1_000L)
        val owner = requireNotNull(activity)
        fun foreground() = compose.runOnUiThread {
            val root = owner.window.decorView
            check(root.hasWindowFocus() && root.isAttachedToWindow && owner.lifecycle.currentState == Lifecycle.State.RESUMED)
            System.identityHashCode(root)
        }
        val window = foreground()
        val start = SystemClock.elapsedRealtimeNanos()
        val actor = compose.onNodeWithTag("companion-character", useUnmergedTree = true).assertIsDisplayed()
        val frame = actor.captureToImage().asAndroidBitmap()
        val end = SystemClock.elapsedRealtimeNanos()
        try {
            assertEquals(window, foreground())
            val file = File(output, "pair_$stage.png")
            file.outputStream().use { check(frame.compress(Bitmap.CompressFormat.PNG, 100, it)) }
            val w = frame.width
            val h = frame.height
            assertTrue(w > 0 && kotlin.math.abs(w - h) <= 1)
            val pixels = IntArray(w * h)
            frame.getPixels(pixels, 0, w, 0, 0, w, h)
            val ink = BooleanArray(pixels.size)
            var sand = 0
            var nib = 0
            var bead = 0
            var fur = 0
            for (i in pixels.indices) {
                val x = (i % w) * 100 / w
                val y = (i / w) * 100 / h
                when (pixels[i]) {
                    0xfff2ad60.toInt() -> fur++
                    0xff4a3029.toInt() -> ink[i] = true
                    0xffffc44e.toInt() -> {
                        // Large hourglass, pencil, left (not yet moved) abacus bead.
                        // The small background hourglass sits further right and lower.
                        if (x in 66..85 && y in 53..63) sand++
                        if (x in 3..38 && y in 32..59) nib++
                        if (x in 29..38 && y in 65..75) bead++
                    }
                }
            }
            val changes = focus?.let { original ->
                assertEquals(original.size, ink.size)
                ink.indices.count { ink[it] != original[it] }
            }
            timings["pair_$stage"] = buildJsonObject {
                put("window", window); put("capture_from_ns", start); put("capture_to_ns", end)
                put("file", file.name); put("width", w); put("height", h)
                put("fur_pixels", fur); put("sand_pixels", sand); put("pencil_pixels", nib); put("bead_pixels", bead)
                changes?.let { put("outline_difference_from_focus", it) }
            }
            assertTrue("Missing original cat at $stage", fur > pixels.size / 50)
            assertEquals("Hourglass at $stage", stage == "focus" || stage == "returned", sand > pixels.size / 600)
            assertEquals("Pencil at $stage", stage == "check_only", nib > pixels.size / 600)
            assertEquals("Bead at $stage", stage == "both", bead > pixels.size / 600)
            if (changes != null) assertTrue("Did not resume the original focus pose", changes < pixels.size / 100)
            return ink
        } finally { frame.recycle() }
    }

    private suspend fun provePair(started: TimeLogEntity, done: TimeLogEntity, counted: CompletionEntity,
        checked: CompletionEntity) = epochs.current { graph ->
        graph.database.withTransaction {
            val ordered = listOf(counted, checked)
            assertEquals(ordered, graph.completionDao.getAllCompletionsOnce().sortedBy { it.id })
            assertEquals(0, graph.metricLogDao.countAll())
            val queue = graph.syncOutboxDao.getAll().filter { it.recordType == "completion" }.sortedBy { it.id }
            assertEquals(ordered.map { it.uuid }, queue.map { it.entityUuid })
            assertEquals(2, queue.map { it.operationId }.distinct().size)
            for ((row, item) in ordered.zip(queue)) {
                val origin = requireNotNull(graph.database.nextRequestDao().origin(NEXT_OPERATION, item.operationId))
                assertEquals(account, origin.accountId)
                assertEquals(item.operationId, origin.requestId)
                assertEquals(item.id, origin.queueId)
                assertEquals(NextRequestSql.sourceHash(item), origin.sourceHash)
                assertEquals(row.habitUuid, item.referenceUuid)
                assertEquals("upsert", item.action)
                if (row.uuid == counted.uuid)
                    proveEnd("count", CheckHouseholdNativeTrace.Kind.COUNT, row.uuid, item.operationId)
                else proveEnd("plain_check", CheckHouseholdNativeTrace.Kind.CHECK, row.uuid, item.operationId)
            }

            assertEquals(started.uuid, done.uuid)
            assertEquals(timerId, done.habitId)
            assertTrue(done.durationSeconds >= 60)
            assertNull(graph.timeLogDao.getActiveTimeLog())
            assertEquals(listOf(done), graph.timeLogDao.getAllTimeLogsForHabit(timerId))
            val commands = graph.timeLogDao.getPendingTimerCommands()
            assertEquals(listOf("start", "stop"), commands.map { it.commandType })
            assertEquals(listOf(1, 2), commands.map { it.sequence })
            val ends = native.ends.filter { it.kind == CheckHouseholdNativeTrace.Kind.TIMER }
            assertEquals(commands.map { it.commandId }, ends.map { it.timerCommands.single() })
            for (command in commands) {
                val origin = requireNotNull(graph.database.nextRequestDao().origin(NEXT_TIMER, command.commandId))
                assertEquals(account, origin.accountId)
                assertEquals(command.id, origin.queueId)
                assertEquals(started.uuid, command.sessionUuid)
                proveEnd("timer_${command.commandType}", CheckHouseholdNativeTrace.Kind.TIMER, command.commandId, command.commandId)
            }
            val receipt = requireNotNull(graph.database.timerMetricStopDao().get(started.uuid))
            assertEquals("SCREEN", receipt.origin)
            assertEquals(account, receipt.accountId)
            assertEquals(timerHabitUuid, receipt.habitUuid)
            assertEquals(started.uuid, receipt.sessionUuid)
            assertEquals(commands.last().commandId, receipt.stopCommandId)
            assertEquals(done.endTime, receipt.stoppedAt)
            val allocated = graph.timeLogDao.getDayAllocations(started.uuid).sumOf { it.durationMillis }
            assertEquals(done.timerActiveElapsedMillis, allocated)
            timings["pair_session"] = buildJsonObject {
                put("session_uuid", started.uuid); put("habit_uuid", timerHabitUuid)
                put("active_ms", done.timerActiveElapsedMillis); put("allocated_ms", allocated)
                put("checked_habit", checked.habitUuid); put("counted_habit", counted.habitUuid)
            }
        }
    }

    private fun writeEvidence() {
        if (::output.isInitialized) File(output, "journey.json").writeText(buildJsonObject {
            put("format", "companion-original-controls/v1"); put("completed", complete); put("last_input", lastStep)
            put("monotonic_clock", "elapsedRealtimeNanos"); put("timings", JsonObject(timings.toMap()))
            put("samples_per_action", 1); put("screenshots_are_first_visible_frames", false)
            put("native_observation_failures", JsonArray(native.observationFailures.map(::JsonPrimitive)))
            put("observed_native_ends", JsonArray(native.ends.map { end -> buildJsonObject {
                put("kind", end.kind.name); put("sequence", end.sequence); put("ended_ns", end.endAt)
                put("facts", JsonArray(end.factUuids.map(::JsonPrimitive)))
                put("observations", JsonArray(end.metricUuids.map(::JsonPrimitive)))
                put("timer_commands", JsonArray(end.timerCommands.map(::JsonPrimitive)))
                put("origin_requests", JsonArray(end.originRequests.map(::JsonPrimitive)))
            } }))
        }.toString())
    }

    private suspend fun finishActivity() {
        activity?.let { owner ->
            val lifecycle = withContext(Dispatchers.Main.immediate) {
                val job = requireNotNull(owner.lifecycleScope.coroutineContext[Job])
                if (addedKeepScreenOn && !owner.isDestroyed) owner.window.clearFlags(FLAG_KEEP_SCREEN_ON)
                if (!owner.isDestroyed && !owner.isFinishing) owner.finish()
                job
            }
            withTimeout(5_000) { lifecycle.join() }
            withContext(Dispatchers.Main.immediate) { assertEquals(Lifecycle.State.DESTROYED, owner.lifecycle.currentState) }
        }
    }

    private suspend fun stopTimerService() {
        app.stopService(Intent(app, TimerService::class.java))
        awaitTimerServiceStopped()
    }

    private suspend fun awaitTimerServiceStopped() {
        withTimeout(15_000) {
            do {
                val descriptor = instrumentation.uiAutomation.executeShellCommand("dumpsys activity services ${app.packageName}/com.dayforge.domain.service.TimerService")
                val active = ParcelFileDescriptor.AutoCloseInputStream(descriptor).bufferedReader().use { it.readText().contains("ServiceRecord{") }
                if (active) delay(150)
            } while (active)
        }
    }

    private suspend fun restorePreferences() {
        originalPreferences?.let { (flag, filter) ->
            val expanded = preferences.expandedParentUuids.first()
            if (goalUuid in expanded) preferences.setExpandedParentUuids(expanded - goalUuid)
            preferences.setCountCompanionEnabled(flag); preferences.setFilterMode(filter)
            DataStoreProvider.get(app).edit {
                val key = booleanPreferencesKey("battery_guidance_shown")
                originalBattery?.let { previous -> it[key] = previous } ?: it.remove(key)
            }
        }
    }

    @After fun cleanup() = runBlocking<Unit> {
        val failures = mutableListOf<Throwable>()
        suspend fun clean(action: suspend () -> Unit) {
            try { action() } catch (failure: Throwable) { failures += failure }
        }
        clean { writeEvidence() }
        clean { finishActivity() }
        clean { windows?.close() }
        clean { stopTimerService() }
        clean { countdownAlertAt?.let { posted ->
            val manager = app.getSystemService(NotificationManager::class.java)
            if (manager.activeNotifications.any { it.id == TimerService.COUNTDOWN_COMPLETE_NOTIFICATION_ID && it.postTime == posted })
                manager.cancel(TimerService.COUNTDOWN_COMPLETE_NOTIFICATION_ID)
        } }
        clean { restorePreferences() }
        clean { if (::themes.isInitialized) withTimeout(5_000) { themes.close() } }
        clean { ownerDirectory?.let { assertTrue(it.deleteRecursively()) } }
        MultipleFailureException.assertEmpty(failures)
    }
}
