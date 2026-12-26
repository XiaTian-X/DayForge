package com.dayforge.ui

import android.content.ComponentName
import android.content.Intent
import android.graphics.Bitmap
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.Window
import androidx.annotation.RequiresApi
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.getOrNull
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.room.withTransaction
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import com.dayforge.MainActivity
import com.dayforge.R
import com.dayforge.data.companion.*
import com.dayforge.data.local.*
import com.dayforge.data.model.HabitSchedule
import com.dayforge.data.model.HabitType
import com.dayforge.data.repository.CheckHouseholdNativeTrace
import com.dayforge.data.repository.NEXT_OPERATION
import com.dayforge.domain.model.IconReference
import com.dayforge.domain.model.ObjectAppearance
import com.dayforge.domain.service.DeviceThemeController
import com.dayforge.widget.IsolatedWidgetRefreshRule
import dagger.hilt.android.testing.HiltAndroidRule
import java.io.File
import java.util.Collections
import java.util.IdentityHashMap
import java.util.UUID
import javax.inject.Inject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.*
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.runners.model.MultipleFailureException

internal data class WindowState(val orientation: Int, val metrics: android.graphics.Rect, val safe: Rect,
    val taskId: Int, val multiWindow: Boolean, val windowId: Int, val activityId: Int,
    val decor: Rect, val rotation: Int)
internal data class WindowFrame(val state: WindowState, val character: CountJourneyWindows.Node,
    val button: CountJourneyWindows.Node, val source: CountJourneyWindows.Node, val guarded: List<Rect>, val viewport: Rect)

/** Both physical window changes use the original business Activity, card and account library. */
@RequiresApi(31)
abstract class CompanionWindowJourneyFixture {
    private val native = CheckHouseholdNativeTrace(observeCompanionJourney = true)
    @get:Rule(order = 0) val widgets = IsolatedWidgetRefreshRule()
    @get:Rule(order = 1) val epochs = PhysicalDatabaseEpochFixture().also { it.nativeFactory = native }
    @get:Rule(order = 2) val hilt = HiltAndroidRule(this)
    @Inject lateinit var preferences: PreferencesManager
    @Inject lateinit var themes: DeviceThemeController
    @Inject internal lateinit var library: CompanionLibrary

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app get() = instrumentation.targetContext
    private val account = UUID.randomUUID().toString()
    internal val checkUuid = UUID.randomUUID().toString()
    internal val checkName = "Window reading"
    private lateinit var access: CompanionLibraryAccess
    private var ownerDirectory: File? = null
    private var oldFilter: String? = null
    private var previousBattery: Boolean? = null
    private var task = -1
    private var previousOrientation: Int? = null
    private val watched = Collections.newSetFromMap(IdentityHashMap<Window, Boolean>())
    private val records = mutableListOf<JsonObject>()
    internal lateinit var scenario: ActivityScenario<MainActivity>
    internal lateinit var evidence: File
    internal lateinit var windows: CountJourneyWindows

    @Suppress("DEPRECATION")
    internal suspend fun startWindowJourney(label: String) {
        check(app.packageName == "com.dayforge.testbed" && label.matches(Regex("[a-z-]+")))
        val root = File(requireNotNull(InstrumentationRegistry.getArguments().getString("additionalTestOutputDir"))).canonicalFile
        check(app.externalMediaDirs.filterNotNull().any { root == File(it, "additional_test_output").canonicalFile })
        evidence = File(root, "companion-window/$label-$account").also { check(it.mkdirs()) }
        hilt.inject()
        themes.current()
        epochs.connect()
        epochs.prepareOfflineReplica(account)
        epochs.current { graph ->
            graph.habitRepository.createHabit(checkName, "", HabitType.CHECK_IN, 0, "#476476", HabitSchedule.Daily,
                predefinedUuid = checkUuid, appearance = ObjectAppearance(IconReference.Role("habit.custom"), "#476476", "object"),
                completionPolicy = "recurring", creationAuthority = graph.nextObjectCreator.capture())
            assertTrue(graph.completionDao.getAllCompletionsOnce().isEmpty())
        }
        oldFilter = preferences.filterMode.first()
        previousBattery = DataStoreProvider.get(app).data.first()[booleanPreferencesKey("battery_guidance_shown")]
        preferences.setFilterMode("all")
        preferences.setBatteryGuidanceShown()
        access = library.capture(requireNotNull(epochs.tokens.localFactAccess()).session) { true }
        ownerDirectory = File(File(app.noBackupFilesDir, "companion-library-v1"), access.owner).also { check(!it.exists()) }
        library.apply(access, 0, null, null, CompanionMode.FULL)
        assertNull(position())
        windows = CountJourneyWindows(evidence, inspectTags = true)
        native.arm()
        val intent = Intent.makeMainActivity(ComponentName(app, MainActivity::class.java))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
        scenario = ActivityScenario.launch(intent)
        scenario.onActivity { task = it.taskId; previousOrientation = it.requestedOrientation }
    }

    internal suspend fun position(): CompanionPosition? = library.position(access, "habits")

    private fun currentActivity(): MainActivity? = ActivityLifecycleMonitorRegistry.getInstance()
        .getActivitiesInStage(Stage.RESUMED).filterIsInstance<MainActivity>().singleOrNull { it.taskId == task }

    internal fun state(owner: MainActivity): WindowState? {
        check(owner.taskId == task && owner.packageName == app.packageName)
        val window = owner.window
        val view = window.decorView
        if (!view.isAttachedToWindow || !view.isShown || !view.hasWindowFocus() || view.width <= 0 || view.height <= 0) return null
        val insets = ViewCompat.getRootWindowInsets(view)?.getInsets(
            WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()) ?: return null
        val at = IntArray(2).also(view::getLocationOnScreen)
        val bounds = Rect(at[0].toFloat(), at[1].toFloat(), (at[0] + view.width).toFloat(), (at[1] + view.height).toFloat())
        val safe = Rect(bounds.left + insets.left, bounds.top + insets.top, bounds.right - insets.right, bounds.bottom - insets.bottom)
        if (safe.isEmpty) return null
        if (watched.add(window)) windows.observeInput(window) { false }
        return WindowState(owner.resources.configuration.orientation, android.graphics.Rect(owner.windowManager.currentWindowMetrics.bounds),
            safe, owner.taskId, owner.isInMultiWindowMode, System.identityHashCode(view), System.identityHashCode(owner),
            bounds, requireNotNull(view.display).rotation)
    }

    /** boundsInWindow may already have been clipped by a scrolling parent. */
    internal fun whole(node: SemanticsNode, bounds: Rect): Boolean = !bounds.isEmpty &&
        kotlin.math.abs(bounds.width - node.size.width) <= 1f &&
        kotlin.math.abs(bounds.height - node.size.height) <= 1f

    private fun within(rect: Rect, safe: Rect): Boolean = rect.left >= safe.left && rect.top >= safe.top &&
        rect.right <= safe.right && rect.bottom <= safe.bottom

    private data class Control(val names: Set<String>, val tab: Boolean, val touch: Rect)

    /** Preserve the original platform clock. Material's painted icon box may be 40dp,
     * so check the actual minimum touch target separately, on the same semantics node. */
    @OptIn(ExperimentalComposeUiApi::class)
    private fun controls(owner: MainActivity, state: WindowState, tabGuards: MutableList<Rect>? = null): List<Control> {
        val minimum = 48f * owner.resources.displayMetrics.density - 1f
        val targets = mutableListOf<Control>()
        fun visit(view: View) {
            if (view is ViewRootForTest) {
                val screen = IntArray(2).also(view.view::getLocationOnScreen)
                val local = IntArray(2).also(view.view::getLocationInWindow)
                val offset = Offset((screen[0] - local[0]).toFloat(), (screen[1] - local[1]).toFloat())
                val root = Offset(screen[0].toFloat(), screen[1].toFloat())
                fun collect(node: SemanticsNode, unavailable: Boolean): Set<String> {
                    val blocked = unavailable || node.config.contains(SemanticsProperties.InvisibleToUser) ||
                        node.config.contains(SemanticsProperties.Disabled)
                    val names = node.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty().toMutableSet()
                    // A labelled Material tab may omit the icon's accessibility description.
                    node.config.getOrNull(SemanticsProperties.Text)?.forEach { names += it.text }
                    node.children.forEach { names += collect(it, blocked) }
                    val isTab = node.config.getOrNull(SemanticsProperties.Role) == Role.Tab
                    if (isTab && tabGuards != null && !node.config.contains(SemanticsProperties.InvisibleToUser)) {
                        val visible = node.boundsInWindow.translate(offset)
                        if (!visible.isEmpty) tabGuards += visible
                    }
                    if (!blocked && node.config.getOrNull(SemanticsActions.OnClick)?.action != null) {
                        val area = node.boundsInWindow.translate(offset)
                        val touch = node.touchBoundsInRoot.translate(root)
                        if (whole(node, area) && within(area, state.safe) && within(touch, state.safe) &&
                            touch.width >= minimum && touch.height >= minimum && touch.contains(area.center)) {
                            targets += Control(names, isTab, touch)
                        }
                    }
                    return names
                }
                collect(view.semanticsOwner.unmergedRootSemanticsNode, false)
            }
            if (view is ViewGroup) for (i in 0 until view.childCount) visit(view.getChildAt(i))
        }
        visit(owner.window.decorView)
        return targets
    }

    internal fun actionRect(owner: MainActivity, state: WindowState, label: Int, tab: Boolean = false): Rect? {
        val name = owner.getString(label)
        return controls(owner, state).singleOrNull { it.tab == tab && name in it.names }?.touch
    }

    internal fun protectedChrome(owner: MainActivity, state: WindowState): List<Rect>? {
        val filterName = owner.getString(R.string.dashboard_filter_content_desc)
        val compactAddName = owner.getString(R.string.fab_menu_content_desc)
        val tabs = mutableListOf<Rect>()
        val all = controls(owner, state, tabs)
        val add = all.singleOrNull { "Add" in it.names || compactAddName in it.names }?.touch ?: return null
        val filter = all.singleOrNull { filterName in it.names }?.touch ?: return null
        if (add.overlaps(filter)) return null
        val tabTop = tabs.minOfOrNull { it.top } ?: return null
        return listOf(add, filter) + tabs + Rect(state.safe.left, tabTop, state.safe.right, state.safe.bottom)
    }

    private val cardByWindow = mutableMapOf<Int, Int>()

    private fun originalCard(tree: CountJourneyWindows.Snapshot): CountJourneyWindows.Node? {
        val titled = tree.nodes.filter { checkName in it.text }.map { it.id }.toSet()
        val tagged = tree.nodes.singleOrNull { it.tag == "dashboard-habit-$checkUuid" }
        val remembered = cardByWindow[tree.window]?.let { id -> tree.nodes.singleOrNull { it.id == id } }
        val source = tagged ?: remembered ?: tree.nodes.filter { node ->
            node.click && node.descendants.any(titled::contains)
        }.minByOrNull { it.bounds.width * it.bounds.height }
        if (source != null) cardByWindow[tree.window] = source.id
        return source
    }

    private fun originalAction(owner: MainActivity, tree: CountJourneyWindows.Snapshot, card: CountJourneyWindows.Node): CountJourneyWindows.Node? {
        val labels = tree.nodes.filter { it.id in card.descendants && owner.getString(R.string.action_check_in) in it.text }.map { it.id }.toSet()
        val minimum = 48f * owner.resources.displayMetrics.density - 1f
        return tree.nodes.filter { it.id != card.id && it.id in card.descendants && it.click && it.enabled &&
            it.fullyVisible && it.bounds.height >= minimum && it.bounds.width >= minimum &&
            it.descendants.any(labels::contains) }.minByOrNull { it.bounds.width * it.bounds.height }
    }

    private fun boardLabels(owner: MainActivity, tree: CountJourneyWindows.Snapshot): List<CountJourneyWindows.Node> {
        val labels = listOf(R.string.kanban_column_pending, R.string.kanban_column_completed, R.string.filter_mode_terminated,
            R.string.filter_mode_all, R.string.dashboard_empty_checkable, R.string.dashboard_empty_checkable_hint,
            R.string.dashboard_empty_completed, R.string.dashboard_empty_completed_hint, R.string.dashboard_empty_terminated,
            R.string.dashboard_empty_terminated_hint, R.string.dashboard_empty_all, R.string.dashboard_empty_all_hint).map(owner::getString).toSet()
        return tree.nodes.filter { n -> n.text.any(labels::contains) }
    }

    @OptIn(ExperimentalComposeUiApi::class)
    private fun originalList(owner: MainActivity, cardId: Int): Rect? {
        val lists = mutableListOf<Rect>()
        fun visit(view: View) {
            if (view is ViewRootForTest) {
                val screen = IntArray(2).also(view.view::getLocationOnScreen)
                val local = IntArray(2).also(view.view::getLocationInWindow)
                val delta = Offset((screen[0] - local[0]).toFloat(), (screen[1] - local[1]).toFloat())
                fun locate(node: SemanticsNode): Boolean {
                    val containsCard = node.id == cardId || node.children.any(::locate)
                    if (containsCard && node.config.contains(SemanticsProperties.VerticalScrollAxisRange) &&
                        node.config.contains(SemanticsActions.ScrollBy)) lists += node.boundsInWindow.translate(delta)
                    return containsCard
                }
                locate(view.semanticsOwner.unmergedRootSemanticsNode)
            }
            if (view is ViewGroup) for (i in 0 until view.childCount) visit(view.getChildAt(i))
        }
        visit(owner.window.decorView)
        return lists.filterNot { it.isEmpty }.minByOrNull { it.width * it.height }
    }

    private data class ScrollView(val owner: MainActivity, val state: WindowState, val card: CountJourneyWindows.Node,
        val list: Rect, val button: CountJourneyWindows.Node?, val partner: CountJourneyWindows.Node?, val guarded: List<Rect>)

    internal suspend fun revealOriginalCheck(label: String, predicate: (WindowState) -> Boolean): CountJourneyWindows.Node {
        suspend fun sample(): ScrollView? = withContext(Dispatchers.Main.immediate) {
            val owner = currentActivity() ?: return@withContext null
            val s = state(owner)?.takeIf(predicate) ?: return@withContext null
            val tree = windows.focusedSnapshot()?.takeIf { it.window == s.windowId } ?: return@withContext null
            val card = originalCard(tree) ?: return@withContext null
            val list = originalList(owner, card.id)?.intersect(s.safe) ?: return@withContext null
            val chrome = protectedChrome(owner, s) ?: return@withContext null
            val columnText = boardLabels(owner, tree).map { it.bounds }
            val partner = tree.nodes.singleOrNull { it.tag == "companion-character" }
            val button = originalAction(owner, tree, card)?.takeIf { action ->
                val b = action.bounds
                list.contains(b.topLeft) && b.right <= list.right && b.bottom <= list.bottom &&
                    chrome.none { it.contains(b.center) }
            }
            ScrollView(owner, s, card, list, button, partner, chrome + columnText)
        }
        suspend fun ready(test: (ScrollView) -> Boolean): ScrollView = withTimeout(15_000) {
            var snapshot = sample()
            while (snapshot == null || !test(snapshot)) { delay(24); snapshot = sample() }
            snapshot
        }
        fun capture(phase: String, sample: ScrollView) {
            val name = "${label}_$phase"
            screenshot(name)
            records += buildJsonObject {
                put("stage", name); put("image", "$name.png"); put("window", sample.state.windowId); put("card_node", sample.card.id)
                put("original_card_px", bounds(sample.card.bounds)); put("original_list_px", bounds(sample.list))
                put("protected_text_and_chrome_px", JsonArray(sample.guarded.map(::bounds)))
                put("character_px", sample.partner?.let { bounds(it.bounds) } ?: JsonNull)
                put("enabled_button_px", sample.button?.let { bounds(it.bounds) } ?: JsonNull)
            }
            sample.partner?.let { assertTrue("Partner obscures a visible column label or system control in $name",
                sample.guarded.none(it.bounds::overlaps)) }
        }
        val before = ready { true }
        val saved = position()
        capture("before_scroll", before)
        before.button?.let { return it }
        val visibleCard = before.card.bounds.intersect(before.list)
        check(!visibleCard.isEmpty)
        val margin = minOf(12f, visibleCard.height / 8)
        val y = visibleCard.bottom - margin
        val from = listOf(.50f, .30f, .72f).map { Offset(visibleCard.left + it * visibleCard.width, y) }.first { point ->
            before.partner?.bounds?.contains(point) != true && before.guarded.none { it.contains(point) }
        }
        // Keep the stream captured by the original column while the finger moves above its header.
        val to = Offset(from.x, maxOf(before.state.safe.top + 2 * margin, from.y - before.state.safe.height * .72f))
        check(from.y - to.y > 3 * margin)
        val drag = CompanionDragFrames(before.owner.window, windows)
        try {
            val touch = drag.drag(from, to)
            val events = windows.dispatches(touch)
            assertEquals(MotionEvent.ACTION_DOWN, events.first().action); assertEquals(MotionEvent.ACTION_UP, events.last().action)
            assertTrue(events.any { it.action == MotionEvent.ACTION_MOVE })
            assertTrue(events.all { it.window == before.state.windowId })
        } finally { drag.close() }
        val after = try {
            ready { it.state.windowId == before.state.windowId && it.card.id == before.card.id && it.button != null }
        } catch (timeout: kotlinx.coroutines.TimeoutCancellationException) {
            sample()?.let { failed -> try { capture("failed_after_scroll", failed) } catch (other: Throwable) { timeout.addSuppressed(other) } }
            throw timeout
        }
        capture("after_scroll", after)
        assertEquals("Scrolling moved the user's saved partner position", saved, position())
        epochs.current { assertTrue("Scrolling triggered an original business action", it.completionDao.getAllCompletionsOnce().isEmpty()) }
        return requireNotNull(after.button)
    }

    internal suspend fun windowFrame(label: String, predicate: (WindowState) -> Boolean = { true }): WindowFrame =
        windowFrame(label, predicate, false) { true }

    internal suspend fun windowFrame(label: String, predicate: (WindowState) -> Boolean, completed: Boolean = false, placement: (Rect) -> Boolean): WindowFrame {
        var observedNodes = 0
        var sawOriginalCard = false
        var sawPartner = false
        var sawButton = false
        var sawChrome = false
        val result = try { withTimeout(15_000) {
            var found: WindowFrame? = null
            while (found == null) {
                found = withContext(Dispatchers.Main.immediate) {
                    val owner = currentActivity() ?: return@withContext null
                    val s = state(owner)?.takeIf(predicate) ?: return@withContext null
                    val tree = windows.focusedSnapshot()?.takeIf { it.window == s.windowId } ?: return@withContext null
                    observedNodes = tree.nodes.size
                    sawOriginalCard = tree.nodes.any { checkName in it.text }
                    val actor = tree.nodes.singleOrNull { it.tag == "companion-character" && it.fullyVisible && placement(it.bounds) }
                    val source = originalCard(tree) ?: return@withContext null
                    val viewport = tree.nodes.singleOrNull { it.tag == "companion-viewport" }?.bounds ?: return@withContext null
                    val button = if (completed) tree.nodes.singleOrNull { it.id in source.descendants && it.fullyVisible &&
                        owner.getString(R.string.habit_card_status_completed) in it.text } else originalAction(owner, tree, source)
                    sawPartner = actor != null
                    sawButton = button != null
                    if (actor == null || button == null) return@withContext null
                    val headers = tree.nodes.filter { owner.getString(R.string.dashboard_tab_habits) in it.text || checkName in it.text }.map { it.bounds } +
                        boardLabels(owner, tree).map { it.bounds }
                    val chrome = protectedChrome(owner, s)
                    sawChrome = chrome != null
                    if (chrome == null) return@withContext null
                    WindowFrame(s, actor, button, source, listOf(button.bounds) + headers + chrome, viewport)
                }
                if (found == null) delay(24)
            }
            found
        } } catch (timeout: kotlinx.coroutines.TimeoutCancellationException) {
            val actual = withContext(Dispatchers.Main.immediate) { currentActivity()?.let(::state) }
            records += buildJsonObject {
                put("stage", label); put("ready", false); put("actual_orientation", actual?.orientation?.let(::JsonPrimitive) ?: JsonNull)
                put("actual_metrics", actual?.metrics?.flattenToString()?.let(::JsonPrimitive) ?: JsonNull)
                put("source_nodes", observedNodes); put("saw_named_card", sawOriginalCard); put("saw_eligible_partner", sawPartner)
                put("saw_enabled_button", sawButton); put("saw_complete_chrome", sawChrome)
            }
            if (actual != null) try { screenshot("failed_$label") } catch (capture: Exception) { timeout.addSuppressed(capture) }
            throw timeout
        }
        val actor = result.character.bounds
        assertTrue("$label actor escapes real window insets", result.state.safe.contains(actor.topLeft) &&
            actor.right <= result.state.safe.right && actor.bottom <= result.state.safe.bottom)
        assertTrue("$label overlaps original control", result.guarded.none { it.overlaps(actor) })
        val before = result.state
        screenshot(label)
        val after = withContext(Dispatchers.Main.immediate) { currentActivity()?.let(::state) }
        assertEquals("$label window changed during capture", before, after)
        records += buildJsonObject {
            put("stage", label); put("task", before.taskId); put("window", before.windowId); put("activity", before.activityId)
            put("orientation", before.orientation); put("rotation", before.rotation); put("multi_window", before.multiWindow)
            put("window_metrics", before.metrics.flattenToString()); put("decor_px", bounds(before.decor)); put("safe_px", bounds(before.safe))
            put("character_px", bounds(actor)); put("button_px", bounds(result.button.bounds)); put("viewport_px", bounds(result.viewport))
            put("guarded_px", JsonArray(result.guarded.map(::bounds))); put("image", "$label.png")
        }
        return result
    }

    /** Independent free-area witness on the single-card screen; no slot inside the card counts. */
    internal fun verifyCardExternalSlot(frame: WindowFrame) {
        val area = frame.state.safe.intersect(frame.viewport)
        val size = frame.character.bounds.size
        val excluded = frame.guarded + frame.source.bounds
        val x = listOf(area.left) + excluded.map { it.right }
        val y = listOf(area.top) + excluded.map { it.bottom }
        val slot = x.asSequence().flatMap { left -> y.asSequence().map { top -> Rect(Offset(left, top), size) } }
            .firstOrNull { r -> r.left >= area.left && r.top >= area.top && r.right <= area.right &&
                r.bottom <= area.bottom && excluded.none(r::overlaps) }
        requireNotNull(slot) { "The real landscape geometry did not establish the single-card free-area witness" }
        records += buildJsonObject { put("stage", "landscape_free_area"); put("clear_square_px", bounds(slot))
            put("source_card_px", bounds(frame.source.bounds)); put("safe_px", bounds(area)) }
    }

    private fun bounds(rect: Rect) = JsonArray(listOf(rect.left, rect.top, rect.right, rect.bottom).map(::JsonPrimitive))
    internal fun screenshot(label: String) {
        val image = requireNotNull(instrumentation.uiAutomation.takeScreenshot())
        try { File(evidence, "$label.png").outputStream().use { check(image.compress(Bitmap.CompressFormat.PNG, 100, it)) } }
        finally { image.recycle() }
    }

    internal suspend fun placePartner(frame: WindowFrame): CompanionPosition {
        val safe = frame.state.safe.intersect(frame.viewport)
        val actor = frame.character.bounds
        val candidates = listOf(.7f, .53f, .3f, .84f).flatMap { y -> listOf(.75f, .24f, .55f).map { x ->
            Offset(safe.left + x * safe.width, safe.top + y * safe.height)
        } }
        val target = candidates.first { point ->
            val r = Rect(point - Offset(actor.width / 2, actor.height / 2), actor.size)
            r.top > frame.source.bounds.bottom + actor.height / 4 && r.bottom <= safe.bottom &&
                (point - actor.center).getDistance() > actor.width && frame.guarded.none { it.overlaps(r) }
        }
        val originalWindow = withContext(Dispatchers.Main.immediate) { requireNotNull(currentActivity()).window }
        val drag = CompanionDragFrames(originalWindow, windows)
        val drop = try {
            val input = drag.drag(actor.center, target)
            val events = windows.dispatches(input)
            val first = events.first()
            val last = events.last()
            assertEquals(MotionEvent.ACTION_DOWN, first.action); assertEquals(MotionEvent.ACTION_UP, last.action)
            assertTrue(events.any { it.action == MotionEvent.ACTION_MOVE })
            assertTrue(events.all { it.window == frame.state.windowId })
            val grab = Offset(first.rawX, first.rawY) - actor.topLeft
            val released = Offset(last.rawX, last.rawY)
            val topLeft = released - grab
            records += buildJsonObject {
                put("stage", "free_drop_requested"); put("viewport_px", bounds(frame.viewport))
                put("initial_character_px", bounds(actor)); put("source_card_px", bounds(frame.source.bounds))
                put("grab_x", grab.x); put("grab_y", grab.y); put("release_x", released.x); put("release_y", released.y)
                put("desired_left", topLeft.x); put("desired_top", topLeft.y)
            }
            topLeft
        } finally { drag.close() }
        val selected = withTimeout(6_000) {
            var saved = position()
            while (saved == null) { delay(24); saved = position() }
            saved
        }
        val xRange = frame.viewport.width - actor.width
        val yRange = frame.viewport.height - actor.height
        check(xRange > 0f && yRange > 0f)
        val savedLeft = frame.viewport.left + selected.x * xRange
        val savedTop = frame.viewport.top + selected.y * yRange
        val actual = withContext(Dispatchers.Main.immediate) {
            windows.focusedSnapshot()?.takeIf { it.window == frame.state.windowId }?.nodes?.singleOrNull { it.tag == "companion-character" }?.bounds
        }
        records += buildJsonObject {
            put("stage", "free_drop"); put("account_x", selected.x); put("account_y", selected.y)
            put("saved_left_px", savedLeft); put("saved_top_px", savedTop); put("observed_px", actual?.let(::bounds) ?: JsonNull)
        }
        assertTrue(selected.x in 0f..1f && selected.y in 0f..1f)
        assertEquals("Free drop changed the original finger's horizontal placement", drop.x, savedLeft, 2f)
        assertEquals("Free drop changed the original finger's vertical placement", drop.y, savedTop, 2f)
        withTimeout(6_000) {
            while (!withContext(Dispatchers.Main.immediate) {
                val shown = windows.focusedSnapshot()?.takeIf { it.window == frame.state.windowId }?.nodes
                    ?.singleOrNull { it.tag == "companion-character" && it.fullyVisible }?.bounds
                shown != null && kotlin.math.abs(shown.left - drop.x) <= 2f && kotlin.math.abs(shown.top - drop.y) <= 2f
            }) delay(24)
        }
        epochs.current { assertTrue("Placement produced a business write", it.completionDao.getAllCompletionsOnce().isEmpty()) }
        return selected
    }

    internal suspend fun tapAndProve(frame: WindowFrame): String = tapAndProve(frame.button)

    internal suspend fun tapAndProve(button: CountJourneyWindows.Node): String {
        val before = epochs.current { it.syncOutboxDao.getAll() }
        val input = windows.tap(button)
        val events = windows.dispatches(input)
        assertEquals(listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP), events.map { it.action })
        assertTrue(events.all { it.window == button.window && it.handled && button.bounds.contains(Offset(it.rawX, it.rawY)) })
        val end = withTimeout(12_000) {
            while (native.ends.none { it.kind == CheckHouseholdNativeTrace.Kind.CHECK }) delay(24)
            native.ends.single { it.kind == CheckHouseholdNativeTrace.Kind.CHECK }
        }
        val factId = epochs.current { graph -> graph.database.withTransaction {
            val fact = graph.completionDao.getAllCompletionsOnce().single()
            assertEquals(checkUuid, fact.habitUuid); assertEquals(1, fact.value)
            val after = graph.syncOutboxDao.getAll()
            assertEquals(before, after.filter { row -> before.any { it.id == row.id } })
            val row = after.single { entry -> before.none { it.id == entry.id } }
            assertEquals("completion", row.recordType); assertEquals(fact.uuid, row.entityUuid)
            assertEquals(row.id, requireNotNull(graph.database.nextRequestDao().origin(NEXT_OPERATION, row.operationId)).queueId)
            assertEquals(listOf(fact.uuid), end.factUuids); assertEquals(listOf(row.operationId), end.originRequests)
            assertTrue(end.endAt >= events.last().enteredAt)
            records += buildJsonObject { put("stage", "original_check"); put("fact", fact.uuid); put("request", row.operationId)
                put("down_entered_ns", events.first().enteredAt); put("up_entered_ns", events.last().enteredAt)
                put("native_sequence", end.sequence); put("native_end_ns", end.endAt) }
            fact.uuid
        } }
        assertTrue(native.observationFailures.toString(), native.observationFailures.isEmpty())
        return factId
    }

    /** Check the visible text itself, never the entire partially scrolled card. */
    @OptIn(ExperimentalComposeUiApi::class)
    internal fun rateProof(owner: MainActivity, tree: CountJourneyWindows.Snapshot, card: CountJourneyWindows.Node,
        chrome: List<Rect>): JsonObject {
        val rate = tree.nodes.single { it.id in card.descendants && it.text.any { text ->
            text.matches(Regex("(100|[1-9]?[0-9])%"))
        } }
        val add = chrome.first()
        // Compare the same unmerged node, not the visible sliver returned by the viewport snapshot.
        fun find(node: SemanticsNode): SemanticsNode? =
            if (node.id == rate.id) node else node.children.firstNotNullOfOrNull(::find)
        fun locate(view: View): SemanticsNode? = when (view) {
            is ViewRootForTest -> find(view.semanticsOwner.unmergedRootSemanticsNode)
            is ViewGroup -> (0 until view.childCount).firstNotNullOfOrNull { locate(view.getChildAt(it)) }
            else -> null
        }
        val source = requireNotNull(locate(owner.window.decorView))
        val overlays = tree.nodes.filter { it.tag == "companion-character" || it.tag == "companion-bubble" }
        assertTrue("Activity percentage clipped or covered by controls", rate.fullyVisible &&
            whole(source, source.boundsInWindow) && whole(source, rate.bounds) &&
            chrome.none { it.overlaps(rate.bounds) } && overlays.none { it.bounds.overlaps(rate.bounds) })
        assertTrue("Add and filter must be separately reachable", !add.isEmpty && !add.overlaps(chrome[1]))
        return buildJsonObject {
            put("value", rate.text.single()); put("text_screen_px", bounds(rate.bounds))
            put("node", source.id); put("measured_width", source.size.width); put("measured_height", source.size.height)
            put("companion_px", JsonArray(overlays.map { bounds(it.bounds) }))
            put("add_screen_px", bounds(add)); put("filter_screen_px", bounds(chrome[1]))
        }
    }

    internal suspend fun visibleSavedCheck(label: String) {
        var activity: JsonObject? = null
        val locked = withTimeout(15_000) {
            var window: Int? = null
            while (window == null) {
                window = withContext(Dispatchers.Main.immediate) {
                    val owner = currentActivity() ?: return@withContext null
                    val s = state(owner) ?: return@withContext null
                    val tree = windows.focusedSnapshot()?.takeIf { it.window == s.windowId } ?: return@withContext null
                    val card = tree.nodes.singleOrNull { it.tag == "dashboard-habit-$checkUuid" } ?: return@withContext null
                    val complete = owner.getString(R.string.habit_card_status_completed)
                    if (tree.nodes.none { it.id in card.descendants && complete in it.text && it.fullyVisible }) return@withContext null
                    if (s.multiWindow) {
                        val chrome = protectedChrome(owner, s) ?: return@withContext null
                        activity = rateProof(owner, tree, card, chrome)
                    }
                    s.windowId
                }
                if (window == null) delay(24)
            }
            window
        }
        screenshot(label)
        assertEquals(locked, withContext(Dispatchers.Main.immediate) { currentActivity()?.let(::state)?.windowId })
        records += buildJsonObject {
            put("stage", label); put("window", locked); put("image", "$label.png")
            activity?.let { put("activity_rate", it) }
        }
    }

    @After fun finishWindowJourney() = runBlocking<Unit> {
        val failures = mutableListOf<Throwable>()
        suspend fun clean(action: suspend () -> Unit) { try { action() } catch (failure: Throwable) { failures += failure } }
        clean { if (::evidence.isInitialized) File(evidence, "windows.json").writeText(JsonArray(records).toString()) }
        clean { if (::scenario.isInitialized && previousOrientation != null) scenario.onActivity {
            if (it.requestedOrientation != previousOrientation) it.requestedOrientation = requireNotNull(previousOrientation)
        } }
        clean { if (::scenario.isInitialized) scenario.close() }
        clean { if (::windows.isInitialized) windows.close() }
        clean { oldFilter?.let {
            preferences.setFilterMode(it)
            val key = booleanPreferencesKey("battery_guidance_shown")
            DataStoreProvider.get(app).edit { p -> previousBattery?.let { old -> p[key] = old } ?: p.remove(key) }
        } }
        clean { if (::themes.isInitialized) withTimeout(5_000) { themes.close() } }
        clean { ownerDirectory?.let { assertTrue(it.deleteRecursively()) } }
        MultipleFailureException.assertEmpty(failures)
    }
}
