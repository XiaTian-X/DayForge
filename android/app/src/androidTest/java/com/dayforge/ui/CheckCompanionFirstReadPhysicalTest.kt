package com.dayforge.ui

import android.content.ComponentName
import android.content.Intent
import android.content.res.Resources
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.room.withTransaction
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.dayforge.MainActivity
import com.dayforge.R
import com.dayforge.data.companion.CompanionActor
import com.dayforge.data.companion.CompanionCast
import com.dayforge.data.companion.CompanionTemperament
import com.dayforge.data.companion.CompanionLibrary
import com.dayforge.data.companion.CompanionMode
import com.dayforge.data.local.PhysicalDatabaseEpochFixture
import com.dayforge.data.local.PreferencesManager
import com.dayforge.data.local.entity.CompletionEntity
import com.dayforge.data.local.entity.NextRequestOriginEntity
import com.dayforge.data.local.entity.SyncOutboxEntity
import com.dayforge.data.model.HabitDraft
import com.dayforge.data.model.HabitSchedule
import com.dayforge.data.model.HabitType
import com.dayforge.data.model.HabitType.CHECK_IN
import com.dayforge.data.model.HabitType.COUNTING
import com.dayforge.ui.CompletionDeliveryTiming.Stage
import com.dayforge.data.repository.CountCommandInputs
import com.dayforge.data.repository.CountCommandOutcome
import com.dayforge.data.repository.CountCommandRecords
import com.dayforge.data.repository.CountCommandStore
import com.dayforge.data.repository.NEXT_OPERATION
import com.dayforge.data.repository.NextCoreLocalIntentStore
import com.dayforge.data.repository.NextCountDayStore
import com.dayforge.data.repository.ObjectCreationAuthority
import com.dayforge.data.repository.NextRequestSql
import com.dayforge.domain.model.IconReference
import com.dayforge.domain.model.ObjectAppearance
import com.dayforge.domain.service.DeviceThemeController
import com.dayforge.sync.AutoSyncCoordinator
import com.dayforge.widget.IsolatedWidgetRefreshRule
import dagger.hilt.android.testing.BindValue
import dagger.hilt.android.testing.HiltAndroidRule
import dagger.hilt.android.testing.HiltAndroidTest
import io.mockk.mockk
import java.io.File
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID
import javax.inject.Inject
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Original recurring CHECK and COUNT buttons, overlapping submissions, first result read,
 * named read-only refresh and exact-id undo. No replacement result publisher or business service. */
@HiltAndroidTest
@RunWith(AndroidJUnit4::class)
class CheckCompanionFirstReadPhysicalTest {
    private val app get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val account = UUID.randomUUID().toString()
    private val server = UUID.randomUUID().toString()
    private val epoch = UUID.randomUUID().toString()
    private val parent = UUID.randomUUID().toString()
    private val target = UUID.randomUUID().toString()
    private val other = UUID.randomUUID().toString()
    private val name = "Reading"
    private val fault = CheckCompanionFirstReadFault(target)
    @Volatile private var schedule: CompletionDeliveryTiming? = null
    @BindValue @JvmField internal val deliveryTiming: CompletionDeliveryTiming = CompletionDeliveryTiming { order, stage, read ->
        schedule?.await(order, stage, read)
    }
    @get:Rule(order = 0) val widgets = IsolatedWidgetRefreshRule()
    @get:Rule(order = 1) val epochs = PhysicalDatabaseEpochFixture().also { it.nativeFactory = fault }
    @get:Rule(order = 2) val hilt = HiltAndroidRule(this)
    @get:Rule(order = 3) val compose = createEmptyComposeRule()
    @BindValue @JvmField val offlineScheduler: AutoSyncCoordinator = mockk(relaxed = true)
    @Inject lateinit var preferences: PreferencesManager
    @Inject internal lateinit var library: CompanionLibrary
    @Inject lateinit var themes: DeviceThemeController
    private var activity: ActivityScenario<MainActivity>? = null
    private lateinit var resources: Resources
    private var directory: File? = null
    private var filter: String? = null
    private var expanded: Set<String>? = null

    private fun text(id: Int, vararg args: Any) = resources.getString(id, *args)
    private fun status(id: Int) = hasContentDescription("$name · ${text(id)}")
    private fun awaitNode(matcher: SemanticsMatcher, unmerged: Boolean, timeout: Long): SemanticsNodeInteraction {
        try { compose.waitUntil(timeout) { compose.onAllNodes(matcher, unmerged).fetchSemanticsNodes().size == 1 } }
        catch (failure: ComposeTimeoutException) { throw AssertionError("Waiting for ${matcher.description}", failure) }
        return compose.onNode(matcher, unmerged)
    }
    private fun visible(matcher: SemanticsMatcher, unmerged: Boolean = false) =
        awaitNode(matcher, unmerged, 12_000).assertIsDisplayed()
    private fun tap(matcher: SemanticsMatcher) {
        visible(matcher and hasClickAction()).assertIsEnabled().performTouchInput { click(center) }
    }

    private fun draft(uuid: String, type: HabitType): HabitDraft {
        val counting = type == HabitType.COUNTING
        val label = when {
            uuid == target -> if (counting) "Pages" else name
            counting -> "Water"
            else -> "Stretch"
        }
        return HabitDraft(id = uuid, name = label, habitType = type, targetValue = if (counting) 3 else 1,
            isCountdown = counting && uuid == other, completionPolicy = "recurring",
            appearance = ObjectAppearance(IconReference.Role("habit.custom"), "#476476", "object"))
    }

    private suspend fun open(child: Boolean, first: HabitDraft = draft(target, HabitType.CHECK_IN),
        second: HabitDraft? = null, cast: CompanionCast = CompanionCast(),
        firstQualifiedDay: LocalDate? = null): Long {
        check(app.packageName == "com.dayforge.testbed")
        hilt.inject()
        themes.current()
        epochs.connect()
        epochs.prepareOfflineReplica(account, server, epoch)
        val id = epochs.current { graph ->
            val items = listOfNotNull(first, second)
            val zone = ZoneId.systemDefault()
            suspend fun creation() = graph.nextObjectCreator.capture().let { ticket ->
                if (firstQualifiedDay == null) ticket else ObjectCreationAuthority(ticket.session, ticket.rounds) {
                    firstQualifiedDay.atTime(8, 0).atZone(zone).toInstant() to zone
                }
            }
            if (child) graph.habitRepository.createGoal(
                HabitDraft(id = parent, name = "Books", habitType = HabitType.GOAL,
                    appearance = ObjectAppearance(IconReference.Role("goal.custom"), "#476476", "object")),
                items, creationAuthority = creation())
            else for (item in items) graph.habitRepository.createHabit(item.name, "", item.habitType, 0, "#476476",
                HabitSchedule.Daily, targetValue = item.targetValue, isCountdown = item.isCountdown,
                targetCycles = item.targetCycles, failMode = item.failMode,
                predefinedUuid = item.id, appearance = item.appearance, completionPolicy = item.completionPolicy,
                creationAuthority = creation())
            val row = requireNotNull(graph.habitDao.getHabitByUuid(target))
            if (firstQualifiedDay != null) {
                // Use the same original producer and day-rule binding as CountRoundConsumerTest.
                // These historical inputs are outside the two user commands under observation.
                val old = CompletionEntity(habitId = row.id, habitUuid = row.uuid, value = 8,
                    date = firstQualifiedDay.atStartOfDay(zone).toInstant().toEpochMilli(),
                    actualCompletedAt = firstQualifiedDay.atTime(12, 0).atZone(zone).toInstant().toEpochMilli(),
                    recordedTimezone = zone.id, recordedLocalDate = firstQualifiedDay.toString())
                val producer = NextCoreLocalIntentStore(graph.database, epochs.tokens, epochs.sessions)
                producer.writeRounds(producer.captureRounds()) {
                    NextCountDayStore(graph.database).capture(row, old)
                    graph.completionDao.insert(old)
                }
                graph.habitRepository.logCompletion(app, row.id, 7, expectedHabitUuid = row.uuid)
            }
            row.id
        }
        filter = preferences.filterMode.first()
        preferences.setFilterMode("all")
        if (child) {
            expanded = preferences.expandedParentUuids.first()
            preferences.setExpandedParentUuids(requireNotNull(expanded) + parent)
        }
        val access = library.capture(requireNotNull(epochs.tokens.localFactAccess()).session) { true }
        directory = File(File(app.noBackupFilesDir, "companion-library-v1"), access.owner).also { check(!it.exists()) }
        library.apply(access, library.catalog(access).generation, null, null,
            if (child && second == null) CompanionMode.COMPACT else CompanionMode.FULL, cast = cast)
        activity = ActivityScenario.launch<MainActivity>(Intent.makeMainActivity(ComponentName(app, MainActivity::class.java))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
        requireNotNull(activity).onActivity { resources = it.resources }
        if (child) {
            val tab = hasText(text(R.string.tab_nested)) and SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Tab)
            tap(tab)
            visible(tab and isSelected())
            visible(hasTestTag("nested-child-$target"))
        }
        visible(hasTestTag("companion-viewport"))
        visible(hasText(first.name))
        return id
    }

    private data class Rows(val facts: List<CompletionEntity>, val queue: List<SyncOutboxEntity>,
        val origins: List<NextRequestOriginEntity>)

    private suspend fun rows() = epochs.current { graph -> graph.database.withTransaction {
        val queue = graph.syncOutboxDao.getAll().filter { it.recordType == "completion" }.sortedBy { it.id }
        val origins = queue.map { row ->
            requireNotNull(graph.database.nextRequestDao().origin(NEXT_OPERATION, row.operationId)).also {
                assertEquals(row.id, it.queueId)
                assertEquals(account, it.accountId)
                assertEquals(server, it.serverInstanceId)
                assertEquals(epoch, it.syncEpoch)
            }
        }
        Rows(graph.completionDao.getAllCompletionsOnce(), queue, origins)
    } }

    @Test(timeout = 150_000) fun homeCheckIntegratesHalfwayWithItsSaveAndRollsBackTheBookmark() = growth(false)
    @Test(timeout = 150_000) fun goalsCountdownIntegratesHalfwayAndKeepsTheOriginalCommand() = growth(true)

    private fun growth(child: Boolean) = runBlocking<Unit> {
        val type = if (child) HabitType.COUNTING else HabitType.CHECK_IN
        val goal = draft(target, type).copy(targetCycles = 2, targetValue = 1, isCountdown = child)
        val actor = if (child) CompanionActor.PANDA else CompanionActor.CAT
        open(child, goal, if (child) draft(other, HabitType.CHECK_IN) else null,
            CompanionCast().withActor(actor).withTemperament(CompanionTemperament.CALM))
        val card = hasTestTag(if (child) "nested-child-$target" else "dashboard-habit-$target")
        val add = hasAnyAncestor(card) and hasText(text(R.string.action_check_in)) and hasClickAction()
        val done = hasAnyAncestor(card) and hasText(text(R.string.habit_card_status_completed))
        val stage = hasTestTag("companion-growth-HALF")
        fun days(value: Int) = hasText(text(R.string.growth_days, value, 2)) and hasAnyAncestor(card)
        awaitNode(days(0), true, 20_000).performScrollTo().assertIsDisplayed()
        val button = awaitNode(add and isEnabled(), false, 20_000).performScrollTo().assertIsDisplayed()
        visible(hasTestTag("companion-character"), true)
        compose.onNode(stage, true).assertDoesNotExist()
        // Inspect the actual short gesture frame-by-frame. The business operation still runs in real time.
        compose.mainClock.autoAdvance = false
        try {
            button.performTouchInput { click(center) }
            compose.waitUntil(55_000) {
                compose.mainClock.advanceTimeByFrame()
                compose.onAllNodes(stage, true).fetchSemanticsNodes().size == 1
            }
            compose.onNode(stage, true).assertIsDisplayed()
        } finally { compose.mainClock.autoAdvance = true }
        awaitNode(days(1), true, 30_000).performScrollTo().assertIsDisplayed()
        awaitNode(done, child, 20_000).performScrollTo().assertIsDisplayed()
        val first = rows()
        val saved = first.facts.single()
        assertEquals(target, saved.habitUuid)
        assertEquals(1, saved.value)
        assertEquals(saved.uuid, first.queue.single().entityUuid)
        assertEquals(first.queue.single().operationId, first.origins.single().requestId)
        if (child) {
            compose.onNode(add).assertDoesNotExist()
            val status = SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, text(R.string.count_action_saved_add))
            awaitNode(status and hasAnyAncestor(card), true, 20_000)
            verifyCountCommands(listOf(goal), first)
        } else {
            awaitNode(done and isEnabled(), false, 20_000).performScrollTo().assertIsDisplayed().performTouchInput { click(center) }
            awaitNode(days(0), true, 30_000).performScrollTo().assertIsDisplayed()
            val undo = rows()
            assertTrue(undo.facts.isEmpty())
            assertEquals(listOf("upsert", "delete"), undo.queue.map { it.action })
            assertEquals(saved.uuid, undo.queue.last().entityUuid)
            awaitNode(add and isEnabled(), false, 20_000).performScrollTo().assertIsDisplayed().performTouchInput { click(center) }
            awaitNode(days(1), true, 30_000).performScrollTo().assertIsDisplayed()
            compose.onNode(stage, true).assertDoesNotExist()
            val repeated = rows()
            assertEquals(listOf("upsert", "delete", "upsert"), repeated.queue.map { it.action })
            assertNotEquals(saved.uuid, repeated.facts.single().uuid)
            assertEquals(repeated.facts.single().uuid, repeated.queue.last().entityUuid)
        }
    }

    @Test(timeout = 150_000) fun homeEighthCupTurnsTheTabAndNinthKeepsIt() = cups(false)
    @Test(timeout = 150_000) fun goalsEighthCupTurnsTheTabAndNinthKeepsIt() = cups(true)

    private fun cups(child: Boolean) = runBlocking<Unit> {
        val day = LocalDate.now()
        val counter = draft(target, HabitType.COUNTING).copy(targetCycles = 4, targetValue = 8, isCountdown = false)
        val actor = if (child) CompanionActor.PANDA else CompanionActor.CAT
        open(child, counter, if (child) draft(other, HabitType.CHECK_IN) else null,
            CompanionCast().withActor(actor).withTemperament(CompanionTemperament.CALM), day.minusDays(1))
        val card = hasTestTag(if (child) "nested-child-$target" else "dashboard-habit-$target")
        val add = hasAnyAncestor(card) and hasText(text(R.string.action_check_in)) and hasClickAction() and isEnabled()
        val saved = hasAnyAncestor(card) and SemanticsMatcher.expectValue(
            SemanticsProperties.StateDescription, text(R.string.count_action_saved_add))
        val stage = hasTestTag("companion-growth-HALF")
        fun cups(value: Int) = hasText(text(R.string.timer_countup_progress, value, 8)) and hasAnyAncestor(card)
        fun days(value: Int) = hasText(text(R.string.growth_days, value, 4)) and hasAnyAncestor(card)
        fun shown(matcher: SemanticsMatcher) = awaitNode(matcher, true, 20_000).performScrollTo().assertIsDisplayed()

        shown(cups(7))
        shown(days(1))
        val start = rows()
        assertEquals(2, start.facts.size)
        assertEquals(8, start.facts.single { it.recordedLocalDate == day.minusDays(1).toString() }.value)
        assertEquals(7, start.facts.single { it.recordedLocalDate == day.toString() }.value)
        assertEquals(2, start.queue.size)
        compose.onNode(stage, true).assertDoesNotExist()
        val eighth = awaitNode(add, false, 20_000).performScrollTo().assertIsDisplayed()
        compose.mainClock.autoAdvance = false
        try {
            eighth.performTouchInput { click(center) }
            compose.waitUntil(55_000) {
                compose.mainClock.advanceTimeByFrame()
                compose.onAllNodes(stage, true).fetchSemanticsNodes().size == 1
            }
            compose.onNode(stage, true).assertIsDisplayed()
        } finally { compose.mainClock.autoAdvance = true }
        shown(cups(8))
        shown(days(2))
        shown(saved)
        val midway = rows()
        assertEquals(3, midway.facts.size)
        assertEquals(3, midway.queue.size)
        val firstAdd = midway.facts.single { it !in start.facts }
        assertEquals(firstAdd.uuid, midway.queue.last().entityUuid)
        compose.waitUntil(12_000) { compose.onAllNodes(stage, true).fetchSemanticsNodes().isEmpty() }

        // An over-target count is still an authorized add. Observe every frame through
        // the second receipt and the end of its gesture window, including the summary.
        val ninth = awaitNode(add, false, 20_000).performScrollTo().assertIsDisplayed()
        compose.mainClock.autoAdvance = false
        try {
            ninth.performTouchInput { click(center) }
            fun frame() {
                compose.mainClock.advanceTimeByFrame()
                compose.onNode(stage, true).assertDoesNotExist()
            }
            compose.waitUntil(55_000) {
                frame()
                compose.onAllNodes(cups(9), true).fetchSemanticsNodes().size == 1 &&
                    compose.onAllNodes(saved, true).fetchSemanticsNodes().size == 1
            }
            val until = compose.mainClock.currentTime + 1_000L
            while (compose.mainClock.currentTime < until) frame()
        } finally { compose.mainClock.autoAdvance = true }
        shown(cups(9))
        shown(days(2))
        shown(saved)
        awaitNode(add, false, 20_000).performScrollTo().assertIsDisplayed()
        val last = rows()
        assertEquals(4, last.facts.size)
        assertEquals(4, last.queue.size)
        assertEquals(start.queue, last.queue.take(2))
        assertEquals(midway.queue, last.queue.take(3))
        assertEquals(midway.origins, last.origins.take(3))
        val secondAdd = last.facts.single { it !in midway.facts }
        val adds = listOf(firstAdd, secondAdd)
        assertEquals(2, adds.map { it.uuid }.distinct().size)
        assertTrue(adds.all { it.habitUuid == target && it.value == 1 && it.recordedLocalDate == day.toString() })
        assertEquals(adds.map { it.uuid }, last.queue.takeLast(2).map { it.entityUuid })
        assertTrue(last.queue.all { it.action == "upsert" })
        verifyAppliedAdds(adds.map { counter to it }, last)
        assertEquals(last, rows())
    }

    @Test(timeout = 150_000) fun homeShowsCommittedCheckThenRefreshesAndUndoesOnlyThatFact() = journey(false)
    @Test(timeout = 150_000) fun goalsShowCommittedChildCheckThenRefreshAndUndoOnlyThatFact() = journey(true)

    @Test(timeout = 150_000) fun homeChecksRemainIndependentWhileTheFirstReadIsHeld() = pair(false)
    @Test(timeout = 150_000) fun twoChildrenRemainIndependentWhileTheFirstReadIsHeld() = pair(true)

    @Test(timeout = 150_000) fun homeCheckThenCheck() = overlap(false, HabitType.CHECK_IN, HabitType.CHECK_IN)
    @Test(timeout = 150_000) fun homeCheckThenCount() = overlap(false, HabitType.CHECK_IN, HabitType.COUNTING)
    @Test(timeout = 150_000) fun homeCountThenCheck() = overlap(false, HabitType.COUNTING, HabitType.CHECK_IN)
    @Test(timeout = 150_000) fun homeCountThenCount() = overlap(false, HabitType.COUNTING, HabitType.COUNTING)
    @Test(timeout = 150_000) fun goalsCheckThenCheck() = overlap(true, HabitType.CHECK_IN, HabitType.CHECK_IN)
    @Test(timeout = 150_000) fun goalsCheckThenCount() = overlap(true, HabitType.CHECK_IN, HabitType.COUNTING)
    @Test(timeout = 150_000) fun goalsCountThenCheck() = overlap(true, HabitType.COUNTING, HabitType.CHECK_IN)
    @Test(timeout = 150_000) fun goalsCountThenCount() = overlap(true, HabitType.COUNTING, HabitType.COUNTING)

    private fun overlap(child: Boolean, first: HabitType, second: HabitType) = runBlocking<Unit> {
        val a = draft(target, first)
        val b = draft(other, second)
        val actor = if (child) CompanionActor.PANDA else CompanionActor.CAT
        val hurried = second == HabitType.COUNTING
        val style = if (hurried) CompanionTemperament.HURRIED else CompanionTemperament.CALM
        open(child, a, b, CompanionCast().withActor(actor).withTemperament(style))
        fun response(item: HabitDraft): Int {
            val counting = item.habitType == HabitType.COUNTING
            return when {
                child && hurried -> if (counting) R.string.cast_ask_count_hurried_panda else R.string.cast_ask_write_hurried_panda
                child -> if (counting) R.string.cast_ask_count_calm_panda else R.string.cast_ask_write_calm_panda
                hurried -> if (counting) R.string.cast_ask_count_hurried_cat else R.string.cast_ask_write_hurried_cat
                else -> if (counting) R.string.cast_ask_count_calm_cat else R.string.cast_ask_write_calm_cat
            }
        }
        fun card(item: HabitDraft) = hasTestTag(if (child) "nested-child-${item.id}" else "dashboard-habit-${item.id}")
        fun action(item: HabitDraft) = hasAnyAncestor(card(item)) and hasClickAction() and
            hasText(text(if (item.habitType == HabitType.CHECK_IN) R.string.habit_card_status_completed else R.string.action_check_in))
        fun control(matcher: SemanticsMatcher, unmerged: Boolean = false): SemanticsNodeInteraction {
            return awaitNode(matcher, unmerged, 20_000).performScrollTo().assertIsDisplayed()
        }
        fun answer(item: HabitDraft, message: Int) = hasTestTag("companion-list-answer-${item.id}") and
            hasContentDescription("${item.name} · ${text(message)}")
        val empty = Rows(emptyList(), emptyList(), emptyList())
        assertEquals(empty, rows())
        val panel = hasTestTag("companion-in-progress")
        // The app can verify each rendered row and admit both operations. Hold their
        // normal account coordinator before the writes. Do not intercept either result.
        epochs.sessions.exclusive {
            for (item in listOf(a, b)) {
                val add = hasAnyAncestor(card(item)) and hasText(text(R.string.action_check_in)) and hasClickAction()
                control(add).assertIsEnabled().performTouchInput { click(center) }
                control(hasTestTag("companion-ask-${item.id}")).assertIsEnabled()
            }
            tap(panel)
            // Query B and then return to A. Both rows must coexist and still lack a receipt.
            for (item in listOf(b, a)) {
                val ask = hasTestTag("companion-list-ask-${item.id}") and hasText(text(R.string.companion_ask_named, item.name))
                control(ask).assertIsEnabled().performTouchInput { click(center) }
                val receipt = answer(item, R.string.companion_recording)
                visible(receipt, true)
                visible(hasText(text(response(item))) and hasAnyAncestor(receipt), true)
            }
            for (item in listOf(a, b)) compose.onNodeWithTag("companion-list-ask-${item.id}").assertExists()
            assertEquals(empty, rows())
        }
        // The open answer belongs to the first command regardless of completion order.
        control(answer(a, R.string.companion_confirmed), true)
        compose.onNode(hasText(text(response(a))) and
            hasAnyAncestor(hasTestTag("companion-list-answer-${a.id}")), true).assertDoesNotExist()
        tap(panel)
        for (item in listOf(a, b)) {
            control(action(item) and isEnabled())
            if (item.habitType == HabitType.COUNTING) {
                val projected = if (item.isCountdown) text(R.string.timer_countdown_remaining, item.targetValue - 1)
                    else text(R.string.timer_countup_progress, 1, item.targetValue)
                control(hasText(projected) and hasAnyAncestor(card(item)), true)
                val saved = SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, text(R.string.count_action_saved_add))
                control(saved and hasAnyAncestor(card(item)), true)
            }
        }
        compose.onNode(panel).assertDoesNotExist()
        val result = rows()
        assertEquals(2, result.facts.size)
        assertEquals(setOf(target, other), result.facts.map { it.habitUuid }.toSet())
        assertTrue(result.facts.all { it.value == 1 })
        assertEquals(2, result.queue.size)
        assertTrue(result.queue.all { it.action == "upsert" })
        assertEquals(result.facts.map { it.uuid }.toSet(), result.queue.map { it.entityUuid }.toSet())
        assertEquals(2, result.origins.map { it.requestId }.toSet().size)
        verifyCountCommands(listOf(a, b).filter { it.habitType == HabitType.COUNTING }, result)
        assertEquals(result, rows())
    }

    // Two pages × four gesture combinations × four pairwise permutations of delivery.
    @Test(timeout = 150_000) fun homeCheckCheckAAA() = ordered(false, CHECK_IN, CHECK_IN, PairOrder.AAA)
    @Test(timeout = 150_000) fun homeCheckCheckABB() = ordered(false, CHECK_IN, CHECK_IN, PairOrder.ABB)
    @Test(timeout = 150_000) fun homeCheckCheckBAB() = ordered(false, CHECK_IN, CHECK_IN, PairOrder.BAB)
    @Test(timeout = 150_000) fun homeCheckCheckBBA() = ordered(false, CHECK_IN, CHECK_IN, PairOrder.BBA)
    @Test(timeout = 150_000) fun homeCheckCountAAA() = ordered(false, CHECK_IN, COUNTING, PairOrder.AAA)
    @Test(timeout = 150_000) fun homeCheckCountABB() = ordered(false, CHECK_IN, COUNTING, PairOrder.ABB)
    @Test(timeout = 150_000) fun homeCheckCountBAB() = ordered(false, CHECK_IN, COUNTING, PairOrder.BAB)
    @Test(timeout = 150_000) fun homeCheckCountBBA() = ordered(false, CHECK_IN, COUNTING, PairOrder.BBA)
    @Test(timeout = 150_000) fun homeCountCheckAAA() = ordered(false, COUNTING, CHECK_IN, PairOrder.AAA)
    @Test(timeout = 150_000) fun homeCountCheckABB() = ordered(false, COUNTING, CHECK_IN, PairOrder.ABB)
    @Test(timeout = 150_000) fun homeCountCheckBAB() = ordered(false, COUNTING, CHECK_IN, PairOrder.BAB)
    @Test(timeout = 150_000) fun homeCountCheckBBA() = ordered(false, COUNTING, CHECK_IN, PairOrder.BBA)
    @Test(timeout = 150_000) fun homeCountCountAAA() = ordered(false, COUNTING, COUNTING, PairOrder.AAA)
    @Test(timeout = 150_000) fun homeCountCountABB() = ordered(false, COUNTING, COUNTING, PairOrder.ABB)
    @Test(timeout = 150_000) fun homeCountCountBAB() = ordered(false, COUNTING, COUNTING, PairOrder.BAB)
    @Test(timeout = 150_000) fun homeCountCountBBA() = ordered(false, COUNTING, COUNTING, PairOrder.BBA)
    @Test(timeout = 150_000) fun goalsCheckCheckAAA() = ordered(true, CHECK_IN, CHECK_IN, PairOrder.AAA)
    @Test(timeout = 150_000) fun goalsCheckCheckABB() = ordered(true, CHECK_IN, CHECK_IN, PairOrder.ABB)
    @Test(timeout = 150_000) fun goalsCheckCheckBAB() = ordered(true, CHECK_IN, CHECK_IN, PairOrder.BAB)
    @Test(timeout = 150_000) fun goalsCheckCheckBBA() = ordered(true, CHECK_IN, CHECK_IN, PairOrder.BBA)
    @Test(timeout = 150_000) fun goalsCheckCountAAA() = ordered(true, CHECK_IN, COUNTING, PairOrder.AAA)
    @Test(timeout = 150_000) fun goalsCheckCountABB() = ordered(true, CHECK_IN, COUNTING, PairOrder.ABB)
    @Test(timeout = 150_000) fun goalsCheckCountBAB() = ordered(true, CHECK_IN, COUNTING, PairOrder.BAB)
    @Test(timeout = 150_000) fun goalsCheckCountBBA() = ordered(true, CHECK_IN, COUNTING, PairOrder.BBA)
    @Test(timeout = 150_000) fun goalsCountCheckAAA() = ordered(true, COUNTING, CHECK_IN, PairOrder.AAA)
    @Test(timeout = 150_000) fun goalsCountCheckABB() = ordered(true, COUNTING, CHECK_IN, PairOrder.ABB)
    @Test(timeout = 150_000) fun goalsCountCheckBAB() = ordered(true, COUNTING, CHECK_IN, PairOrder.BAB)
    @Test(timeout = 150_000) fun goalsCountCheckBBA() = ordered(true, COUNTING, CHECK_IN, PairOrder.BBA)
    @Test(timeout = 150_000) fun goalsCountCountAAA() = ordered(true, COUNTING, COUNTING, PairOrder.AAA)
    @Test(timeout = 150_000) fun goalsCountCountABB() = ordered(true, COUNTING, COUNTING, PairOrder.ABB)
    @Test(timeout = 150_000) fun goalsCountCountBAB() = ordered(true, COUNTING, COUNTING, PairOrder.BAB)
    @Test(timeout = 150_000) fun goalsCountCountBBA() = ordered(true, COUNTING, COUNTING, PairOrder.BBA)

    private fun awaitAdmittedCard(child: Boolean, item: HabitDraft, card: SemanticsMatcher,
        stop: CompanionPairSchedule.Stop) {
        val ask = hasTestTag("companion-ask-${item.id}")
        val panel = hasTestTag("companion-in-progress")
        val end = android.os.SystemClock.elapsedRealtime() + 20_000L
        fun remaining() = (end - android.os.SystemClock.elapsedRealtime()).also {
            if (it <= 0L) throw AssertionError("Missing original inquiry within 20 seconds")
        }
        fun counts(matcher: SemanticsMatcher) = listOf(false, true).map { unmerged ->
            compose.onAllNodes(matcher, unmerged).fetchSemanticsNodes().size
        }
        fun read() = compose.runOnIdle { requireNotNull(stop.read)(item.id) }
        val initial = read()
        try {
            assertTrue(initial.toString(), initial.correctCard && initial.registered && initial.currentPublication)
            // Ask the page before looking for a lazy child. A row can be disposed
            // after the two taps while the page still owns both source checks.
            awaitNode(panel, false, remaining()).assertIsDisplayed()
            val list = compose.onNode(hasScrollToIndexAction())
            list.performScrollToKey(if (child) parent else item.id)
            awaitNode(card, true, remaining()).performScrollTo().assertIsDisplayed()
            awaitNode(ask and hasAnyAncestor(card), false, remaining())
                .performScrollTo().assertIsDisplayed().assertIsEnabled()
            compose.onAllNodes(ask).assertCountEquals(1)
            assertEquals(CompletionDeliveryTiming.Admission(true, true, true, true), read())
            remaining()
        } catch (error: AssertionError) {
            // Inspect before releasing any outstanding source. Never include a
            // personal title, text, account or a full view hierarchy in the report.
            try {
                var window = "unavailable"
                requireNotNull(activity).onActivity { owner ->
                    val root = owner.window.decorView
                    val ime = androidx.core.view.ViewCompat.getRootWindowInsets(root)
                        ?.isVisible(androidx.core.view.WindowInsetsCompat.Type.ime())
                    window = "${owner.lifecycle.currentState} focus=${root.hasWindowFocus()} ime=$ime"
                }
                val viewport = counts(hasTestTag("companion-viewport"))
                val role = if (item.id == target) "target" else "other"
                val detail = "Admission row=$role child=$child $window viewport=$viewport " +
                    "panel=${counts(panel)} card=${counts(card)} ask=${counts(ask)} initial=$initial final=${read()}"
                android.util.Log.e("CompanionPair", detail)
                error.addSuppressed(AssertionError(detail))
            } catch (diagnostic: Exception) {
                error.addSuppressed(diagnostic)
            }
            throw error
        }
    }

    /** A goal expands as one lazy item. Its second child may be composed while
     * the button is still clipped. Resolve the requested row before the only tap. */
    private fun tapOriginalCard(child: Boolean, item: HabitDraft, card: SemanticsMatcher, action: SemanticsMatcher) {
        val end = android.os.SystemClock.elapsedRealtime() + 20_000L
        val row = if (item.id == target) "target" else "other"
        var last: Pair<Int, androidx.compose.ui.geometry.Rect>? = null
        fun remaining() = (end - android.os.SystemClock.elapsedRealtime()).also {
            if (it <= 0L) throw AssertionError("Original control timed out child=$child row=$row last=$last")
        }
        awaitNode(hasScrollToIndexAction(), false, remaining()).performScrollToKey(if (child) parent else item.id)
        awaitNode(card, true, remaining()).performScrollTo()
        val button = awaitNode(action, false, remaining()).performScrollTo()
        try {
            compose.waitUntil(remaining()) {
                val node = compose.onAllNodes(action).fetchSemanticsNodes().singleOrNull()
                val bounds = node?.boundsInRoot
                if (node == null || bounds == null || bounds.isEmpty ||
                    bounds.width < node.size.width - 1f || bounds.height < node.size.height - 1f) {
                    last = null
                    false
                } else {
                    val now = node.id to bounds
                    val stable = now == last
                    last = now
                    stable && button.isDisplayed()
                }
            }
        } catch (failure: ComposeTimeoutException) {
            throw AssertionError("Original control unavailable child=$child row=$row last=$last", failure)
        }
        button.assertIsDisplayed().assertIsEnabled()
        remaining()
        button.performTouchInput { click(center) }
    }

    private fun ordered(child: Boolean, first: HabitType, second: HabitType, plan: PairOrder) = runBlocking<Unit> {
        // A is always tapped first. Put it in the other row for BBA, including the countdown
        // direction for COUNT, so neither binding nor admission can rely on list position.
        val a = draft(if (plan == PairOrder.BBA) other else target, first)
        val b = draft(if (plan == PairOrder.BBA) target else other, second)
        val items = listOf(a, b)
        val speaker = plan.speaker(child, first)
        open(child, items.single { it.id == target }, items.single { it.id == other }, speaker.cast)
        val empty = Rows(emptyList(), emptyList(), emptyList())
        assertEquals(empty, rows())
        val steps = CompanionPairSchedule()
        fun order(reverse: Boolean) = if (reverse) items.reversed() else items
        fun card(item: HabitDraft) = hasTestTag(if (child) "nested-child-${item.id}" else "dashboard-habit-${item.id}")
        fun action(item: HabitDraft, label: Int) =
            hasAnyAncestor(card(item)) and hasText(text(label)) and hasClickAction() and isEnabled()
        fun control(matcher: SemanticsMatcher, unmerged: Boolean = false) =
            awaitNode(matcher, unmerged, 20_000).performScrollTo().assertIsDisplayed()
        fun ask(item: HabitDraft) = hasTestTag("companion-list-ask-${item.id}") and
            hasText(text(R.string.companion_ask_named, item.name))
        fun verifyAnswer(item: HabitDraft, message: Int, aside: Int?) {
            val named = "${item.name} · ${text(message)}"
            val answer = hasTestTag("companion-list-answer-${item.id}") and hasContentDescription(named)
            control(answer, true)
            val otherItem = if (item == a) b else a
            compose.onNodeWithTag("companion-list-answer-${otherItem.id}", true).assertDoesNotExist()
            val under = hasAnyAncestor(answer)
            if (aside == null) {
                val words = SemanticsMatcher.keyIsDefined(SemanticsProperties.Text) and !hasText(named)
                compose.onAllNodes(words and under, true).assertCountEquals(0)
            } else visible(hasText(text(aside)) and under, true)
        }
        val panel = hasTestTag("companion-in-progress")
        schedule = steps
        try {
            val sources = items.associateWith { item ->
                tapOriginalCard(child, item, card(item), action(item, R.string.action_check_in))
                steps.next(Stage.BEFORE_SOURCE)
            }
            assertTrue(sources.getValue(a).order < sources.getValue(b).order)
            compose.onNode(panel).assertDoesNotExist()
            val admitted = order(plan.admitB).associateWith { item ->
                val stop = steps.next(Stage.ADMITTED, sources.getValue(item))
                awaitAdmittedCard(child, item, card(item), stop)
                stop
            }
            tap(panel)
            for (item in listOf(b, a)) {
                control(ask(item)).performTouchInput { click(center) }
                verifyAnswer(item, R.string.companion_recording, speaker.reply(item.habitType))
            }
            assertEquals(empty, rows())

            // Each original write has returned and supplied its own early fact. Keep the final
            // result behind a separate boundary, never inside the original transaction.
            val writes = order(plan.commitB)
            var committed = empty
            val publications = writes.associateWith { item ->
                val stop = steps.next(Stage.BEFORE_PUBLICATION, admitted.getValue(item))
                val snapshot = rows()
                val expected = writes.take(committed.facts.size + 1)
                assertEquals(expected.map { it.id }, snapshot.facts.sortedBy { it.id }.map { it.habitUuid })
                assertEquals(snapshot.facts.sortedBy { it.id }.map { it.uuid }, snapshot.queue.map { it.entityUuid })
                assertEquals(committed.queue, snapshot.queue.take(committed.queue.size))
                assertEquals(committed.origins, snapshot.origins.take(committed.origins.size))
                val localA = a in expected
                verifyAnswer(a, if (localA) R.string.companion_count_saved_reading else R.string.companion_recording,
                    if (localA) speaker.waiting else speaker.reply(first))
                // B may commit while A is being read. Verify the named early receipt for B too,
                // then restore A as the focused answer for both final delivery orders.
                if (item == b) {
                    control(ask(b)).performTouchInput { click(center) }
                    verifyAnswer(b, R.string.companion_count_saved_reading, speaker.waiting)
                    control(ask(a)).performTouchInput { click(center) }
                }
                committed = snapshot
                stop
            }
            verifyAnswer(a, R.string.companion_count_saved_reading, speaker.waiting)
            for (item in order(plan.publishB)) {
                publications.getValue(item).release()
                if (item == b) {
                    if (second == CHECK_IN) {
                        // The latest gesture owns the card (or header) receipt even while A
                        // owns the answer. A completed list row alone is not this receipt.
                        val named = hasContentDescription("${b.name} · ${text(R.string.companion_confirmed)}")
                        val header = hasTestTag("companion-header-receipt")
                        val source = hasAnyAncestor(card(b))
                        val receipt = awaitNode(named and (source or header), true, 12_000)
                        if (header.matches(receipt.fetchSemanticsNode())) receipt.assertIsDisplayed()
                        else control(named and source, true)
                    }
                    compose.waitUntil(20_000) { compose.onAllNodes(ask(b)).fetchSemanticsNodes().isEmpty() }
                }
                val settled = item == a || !plan.publishB
                verifyAnswer(a, if (settled) R.string.companion_confirmed else R.string.companion_count_saved_reading,
                    if (settled) null else speaker.waiting)
                if (item == a && !plan.publishB) control(ask(b)).assertIsEnabled()
            }
            tap(panel)
            for (item in items) {
                val label = if (item.habitType == CHECK_IN) R.string.habit_card_status_completed else R.string.action_check_in
                control(action(item, label))
                if (item.habitType == COUNTING) {
                    val projected = if (item.isCountdown) text(R.string.timer_countdown_remaining, item.targetValue - 1)
                        else text(R.string.timer_countup_progress, 1, item.targetValue)
                    control(hasText(projected) and hasAnyAncestor(card(item)), true)
                    val saved = SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, text(R.string.count_action_saved_add))
                    control(saved and hasAnyAncestor(card(item)), true)
                }
            }
            compose.onNode(panel).assertDoesNotExist()
            steps.verifyDrained()
            val result = rows()
            assertEquals(committed, result)
            assertEquals(2, result.facts.size)
            assertEquals(2, result.facts.map { it.uuid }.distinct().size)
            assertTrue(result.facts.all { it.value == 1 })
            assertEquals(2, result.origins.map { it.requestId }.distinct().size)
            for ((row, origin) in result.queue.zip(result.origins)) {
                assertEquals("upsert", row.action)
                assertEquals(row.operationId, origin.requestId)
                assertEquals(NextRequestSql.sourceHash(row), origin.sourceHash)
                assertEquals(result.facts.single { it.uuid == row.entityUuid }.habitUuid, row.referenceUuid)
            }
            verifyCountCommands(items.filter { it.habitType == COUNTING }, result)
            assertEquals(result, rows())
        } finally {
            steps.cancel()
            schedule = null
        }
    }

    @Test(timeout = 150_000) fun homeRepeatedCountsKeepAnOlderCheckReachable() = runBlocking<Unit> {
        pressure(2, unknown = false) { }
    }

    @Test(timeout = 150_000) fun homeLastCountLostAtEndKeepsItsOwnInspection() = runBlocking<Unit> {
        pressure(2, unknown = true) { }
    }

    /** The standalone driver runs exactly this short journey with forty additions
     * in one visit. No test method changes the runner's ordinary timeout. */
    internal suspend fun pressure(total: Int, unknown: Boolean, progress: (String) -> Unit): org.json.JSONObject {
        val steps = CompanionPressureJourney(target, other, total, unknown)
        val a = draft(target, CHECK_IN)
        val b = draft(other, COUNTING).copy(isCountdown = false, targetValue = 50)
        val actor = if (unknown) CompanionActor.PANDA else CompanionActor.CAT
        val style = if (unknown) CompanionTemperament.HURRIED else CompanionTemperament.CALM
        fun card(item: HabitDraft) = hasTestTag("dashboard-habit-${item.id}")
        fun add(item: HabitDraft) = hasAnyAncestor(card(item)) and hasText(text(R.string.action_check_in)) and
            hasClickAction() and isEnabled()
        fun control(matcher: SemanticsMatcher, unmerged: Boolean = false) =
            awaitNode(matcher, unmerged, 20_000).performScrollTo().assertIsDisplayed()
        fun image() = visible(hasTestTag("companion-character")).captureToImage().toPixelMap()
        val keepScreen = android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
        var addedFlag = false
        // The immediate UI receipt can precede the original no-prompt follow-up read.
        // Do not start another gesture before the previous action has actually drained.
        fun settled(held: Boolean) = compose.waitUntil(20_000) {
            compose.runOnUiThread { steps.slotsSettled(held) }
        }
        val panel = hasTestTag("companion-in-progress")
        val answer = hasTestTag("companion-list-answer-$target")
        val bubble = hasTestTag("companion-bubble")
        progress("setup")
        fault.pressureTrace = steps.native
        schedule = steps
        try {
            open(false, a, b, CompanionCast().withActor(actor).withTemperament(style))
            assertEquals(Rows(emptyList(), emptyList(), emptyList()), rows())
            requireNotNull(activity).onActivity {
                addedFlag = it.window.attributes.flags and keepScreen == 0
                if (addedFlag) it.window.addFlags(keepScreen)
            }
            val label = text(R.string.count_action_saved_add)
            val saved = SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, label) or
                SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "${b.name} · $label")
            val review = hasText(text(R.string.companion_problems, 1))
            val idle = PressureIdleFrame(image(), actor)
            steps.native.arm()
            progress("check")
            tapOriginalCard(false, a, card(a), add(a))
            steps.admitted()
            steps.publication()
            steps.observedCheck()
            visible(panel)
            steps.observePose(idle, image(), waiting = true)
            for (i in 1..total) {
                progress("count-$i")
                val lost = unknown && i == total
                if (lost) steps.loseLastReceipt()
                tapOriginalCard(false, b, card(b), add(b))
                steps.admitted()
                if (lost) {
                    awaitNode(review, false, 45_000).assertIsDisplayed()
                    compose.onNode(saved and hasAnyAncestor(card(b)), true).assertDoesNotExist()
                } else {
                    steps.publication()
                    control(saved and hasAnyAncestor(card(b)), true)
                    // The held dashboard interaction defers the independent whole-page read.
                    // Prove the button, command and native commit now, then the total on release.
                    control(add(b))
                    compose.onNode(review).assertDoesNotExist()
                }
                settled(held = true)
                steps.observedCount(i)
                visible(panel)
                if (i == 1 || i % 10 == 0 || i == total) {
                    progress("ask-$i")
                    tap(panel)
                    compose.onNodeWithTag("companion-list-ask-$other").assertDoesNotExist()
                    val ask = hasTestTag("companion-list-ask-$target") and hasText(text(R.string.companion_ask_named, a.name))
                    control(ask).performTouchInput { click(center) }
                    control(answer and status(R.string.companion_count_saved_reading), true)
                    compose.onNodeWithTag("companion-list-answer-$other", true).assertDoesNotExist()
                    compose.onNode(bubble, true).assertDoesNotExist()
                    steps.asked(i)
                    if (i != total) tap(panel)
                }
            }

            progress("release")
            steps.releaseCheck()
            control(answer and status(R.string.companion_confirmed), true)
            settled(held = false)
            tap(panel)
            compose.onNode(panel).assertDoesNotExist()
            // No deferred success speech or count gestures after the last answer closes.
            // Sample immediately and again across the 700 ms aggregation / 750 ms beat.
            for (pause in listOf(0L, 250L, 600L)) {
                kotlinx.coroutines.delay(pause)
                compose.onNode(bubble, true).assertDoesNotExist()
                steps.observePose(idle, image(), waiting = false)
            }
            control(hasText(text(R.string.timer_countup_progress, total, b.targetValue)) and hasAnyAncestor(card(b)), true)
            if (unknown) {
                tap(review)
                visible(hasText("${b.name} · ${text(R.string.companion_verify)} · ${text(R.string.companion_inspect)}") and hasClickAction())
                    .assertIsEnabled()
                compose.onNodeWithText(text(R.string.companion_refresh_progress, b.name)).assertDoesNotExist()
            } else compose.onNode(review).assertDoesNotExist()

            progress("verify")
            val result = rows()
            val facts = result.facts.sortedBy { it.id }
            val ends = steps.native.ends.toList()
            assertEquals(total + 1, facts.size)
            assertEquals(listOf(target) + List(total) { other }, facts.map { it.habitUuid })
            assertTrue(facts.all { it.value == 1 })
            assertEquals(total + 1, facts.map { it.uuid }.distinct().size)
            assertEquals(total + 1, result.origins.map { it.requestId }.distinct().size)
            assertEquals(facts.map { it.uuid }, ends.map { it.factUuids.single() })
            assertEquals(facts.map { it.uuid }, result.queue.map { it.entityUuid })
            assertEquals(ends.map { it.originRequests.single() }, result.queue.map { it.operationId })
            for ((i, row) in result.queue.withIndex()) {
                assertEquals("upsert", row.action)
                assertEquals(facts[i].habitUuid, row.referenceUuid)
                assertEquals(row.operationId, result.origins[i].requestId)
                assertEquals(NextRequestSql.sourceHash(row), result.origins[i].sourceHash)
            }
            verifyAppliedAdds(facts.drop(1).map { b to it }, result, steps)
            assertEquals(result, rows())
            return steps.result()
        } finally {
            steps.cancel()
            schedule = null
            if (addedFlag) activity?.onActivity { it.window.clearFlags(keepScreen) }
        }
    }

    private suspend fun verifyCountCommands(counters: List<HabitDraft>, result: Rows) =
        verifyAppliedAdds(counters.map { item -> item to result.facts.single { it.habitUuid == item.id } }, result)

    private suspend fun verifyAppliedAdds(expected: List<Pair<HabitDraft, CompletionEntity>>, result: Rows,
        pressure: CompanionPressureJourney? = null) = epochs.current { graph ->
        val db = graph.database
        val commands: List<CountCommandRecords.Intent> = db.withTransaction {
            db.openHelper.writableDatabase.query("SELECT intentJson FROM count_command_intents").use { cursor ->
                buildList {
                    while (cursor.moveToNext()) {
                        val bytes = cursor.getString(0).toByteArray(Charsets.UTF_8)
                        add(CountCommandRecords.Intent.decode(bytes, bytes.size) {})
                    }
                }
            }
        }
        assertEquals(expected.size, commands.size)
        if (commands.isEmpty()) return@current
        val access = requireNotNull(epochs.tokens.localCoreWriteAccess())
        val namespace = CountCommandInputs.locator(db, access.session, access.capturedDeviceId)
        val store = CountCommandStore(db, epochs.tokens, epochs.sessions)
        for ((item, fact) in expected) {
            val queued = result.queue.single { it.entityUuid == fact.uuid }
            val origin = result.origins.single { it.requestId == queued.operationId }
            val intent = commands.single {
                it.body().getValue("input").jsonObject.getValue("reserved_fact_uuid").jsonPrimitive.content == fact.uuid
            }
            assertEquals(CountCommandRecords.Action.COUNT_ADD, intent.action)
            assertEquals(CountCommandRecords.Capture.EXECUTION_INPUT, intent.capture)
            assertEquals(namespace, intent.namespace)
            assertEquals(access.session.authentication.generation,
                intent.body().getValue("original_auth_generation").jsonPrimitive.content)
            assertEquals(item.id, intent.body().getValue("input").jsonObject.getValue("habit_uuid").jsonPrimitive.content)
            val ref = CountCommandStore.Reference(intent.commandId, intent.inputHash, namespace.hash, namespace.dataset)
            val located = store.resolve(ref)
            assertEquals(CountCommandStore.LocationScope.CURRENT, located.scope)
            val status = located.historical.status
            assertEquals(CountCommandRecords.Execution.APPLIED, status.execution)
            if (pressure?.unknown == true && fact.uuid == expected.last().second.uuid)
                assertEquals(CountCommandRecords.Delivery.FOLLOW_UP_PENDING, status.delivery)
            else assertEquals(CountCommandRecords.Delivery.CLOSED, status.delivery)
            pressure?.verifyResolved(fact.uuid, status)
            val outcome = requireNotNull(located.historical.outcome)
            assertEquals(CountCommandOutcome.Kind.APPLIED, outcome.kind)
            assertEquals(fact.uuid, outcome.primaryFactUuid)
            assertEquals(origin.requestId, outcome.primaryRequestId)
            assertEquals(NextRequestSql.sourceHash(queued), origin.sourceHash)
            assertEquals(NextRequestSql.immutableOriginHash(origin), outcome.origins.single().immutableOriginHash)
        }
    }

    private fun pair(child: Boolean) = runBlocking<Unit> {
        open(child, second = draft(other, HabitType.CHECK_IN))
        fun onCard(uuid: String, label: Int) = hasText(text(label)) and
            hasAnyAncestor(hasTestTag(if (child) "nested-child-$uuid" else "dashboard-habit-$uuid"))
        fun press(uuid: String) {
            val action = onCard(uuid, R.string.action_check_in) and hasClickAction()
            compose.waitUntil(12_000) { compose.onAllNodes(action).fetchSemanticsNodes().size == 1 }
            compose.onNode(action).performScrollTo().assertIsEnabled().assertIsDisplayed().performTouchInput { click(center) }
        }
        assertEquals(Rows(emptyList(), emptyList(), emptyList()), rows())
        fault.armed = true
        val original = try {
            press(target)
            val proof = withTimeout(35_000) { fault.reading.await() }
            visible(hasTestTag("companion-check-local-$target") and status(R.string.companion_count_saved_reading), true)
            press(other)
            // The original repository may serialize admission. The second tap has
            // already happened, and we never retry it or supply a synthetic receipt.
            assertFalse(fault.rejected)
            proof
        } finally { fault.releaseRead.countDown() }
        val problem = hasText(text(R.string.companion_problems, 1))
        visible(problem)
        assertTrue(fault.rejected)
        val second = onCard(other, R.string.habit_card_status_completed) and isEnabled()
        compose.waitUntil(20_000) { compose.onAllNodes(second).fetchSemanticsNodes().size == 1 }
        val beforeRefresh = rows()
        tap(problem)
        tap(hasText(text(R.string.companion_refresh_progress, name)))
        compose.waitUntil(15_000) { compose.onAllNodes(problem).fetchSemanticsNodes().isEmpty() }
        for (uuid in listOf(other, target)) {
            val completed = onCard(uuid, R.string.habit_card_status_completed) and isEnabled()
            compose.waitUntil(20_000) { compose.onAllNodes(completed).fetchSemanticsNodes().size == 1 }
            compose.onNode(completed).performScrollTo().assertIsDisplayed()
        }
        val result = rows()
        assertEquals(beforeRefresh, result)
        assertEquals(2, result.facts.size)
        assertEquals(setOf(target, other), result.facts.map { it.habitUuid }.toSet())
        assertTrue(result.facts.all { it.value == 1 })
        assertEquals(original.fact, result.facts.single { it.habitUuid == target }.uuid)
        assertEquals(2, result.queue.size)
        assertTrue(result.queue.all { it.action == "upsert" })
        assertEquals(result.facts.map { it.uuid }.toSet(), result.queue.map { it.entityUuid }.toSet())
        assertEquals(original.request, result.queue.single { it.entityUuid == original.fact }.operationId)
        assertEquals(2, result.origins.map { it.requestId }.toSet().size)
    }

    private fun journey(child: Boolean) = runBlocking<Unit> {
        val id = open(child)
        assertEquals(Rows(emptyList(), emptyList(), emptyList()), rows())
        val checkIn = hasText(text(R.string.action_check_in))
        val completed = hasText(text(R.string.habit_card_status_completed))
        val problems = hasText(text(R.string.companion_problems, 1))
        fault.armed = true
        val observed = try {
            tap(checkIn)
            val saved = withTimeout(35_000) { fault.reading.await() }
            visible(hasTestTag("companion-check-local-$target") and status(R.string.companion_count_saved_reading), true)
            compose.onNode(status(R.string.companion_verify), true).assertDoesNotExist()
            val ask = hasTestTag("companion-ask-$target")
            if (child) {
                // Compact mode still owns the original receipt, without the full-mode controls.
                compose.onNode(ask, useUnmergedTree = true).assertDoesNotExist()
                compose.onNodeWithTag("companion-in-progress", useUnmergedTree = true).assertDoesNotExist()
            } else {
                tap(ask)
                val answer = hasTestTag("companion-answer-$target")
                visible(answer and status(R.string.companion_count_saved_reading), true)
                tap(hasTestTag("companion-close-$target"))
                compose.onNode(answer, useUnmergedTree = true).assertDoesNotExist()
            }
            saved
        } finally { fault.releaseRead.countDown() }

        tap(problems)
        assertTrue("The original CHECK result read must have failed at the armed row", fault.rejected)
        visible(hasText("$name · ${text(R.string.companion_refresh)} · ${text(R.string.companion_inspect)}"))
        val original = rows()
        val fact = original.facts.single()
        assertEquals(id, fact.habitId)
        assertEquals(target, fact.habitUuid)
        assertEquals(1, fact.value)
        assertEquals(observed.fact, fact.uuid)
        val added = original.queue.single()
        assertEquals("upsert", added.action)
        assertEquals(fact.uuid, added.entityUuid)
        assertEquals(observed.request, added.operationId)
        tap(hasText(text(R.string.companion_refresh_progress, name)))
        compose.waitUntil(15_000) { compose.onAllNodes(problems).fetchSemanticsNodes().isEmpty() }
        visible(completed and isEnabled())
        assertEquals(original, rows())

        // The completed control removes this exact completion. It never toggles a new one.
        fault.watchUndo = true
        try {
            tap(completed)
            withTimeout(35_000) { fault.removing.await() }
            visible(status(R.string.companion_removing), true)
            compose.onNode(status(R.string.companion_removed), true).assertDoesNotExist()
        } finally { fault.releaseUndo.countDown() }
        visible(status(R.string.companion_removed), true)
        compose.onNode(status(R.string.companion_confirmed), true).assertDoesNotExist()
        compose.onNodeWithText(text(R.string.companion_check_saved), useUnmergedTree = true).assertDoesNotExist()
        compose.onNode(problems).assertDoesNotExist()
        visible(checkIn and isEnabled())
        val undone = rows()
        assertTrue(undone.facts.isEmpty())
        assertEquals(listOf("upsert", "delete"), undone.queue.map { it.action })
        assertEquals(added, undone.queue.first())
        assertEquals(original.origins.single(), undone.origins.first())
        assertEquals(fact.uuid, undone.queue.last().entityUuid)
        assertNotEquals(added.operationId, undone.queue.last().operationId)
    }

    @After fun close() = runBlocking<Unit> {
        fault.releaseRead.countDown()
        fault.releaseUndo.countDown()
        try { activity?.close() } finally {
            try {
                filter?.let { preferences.setFilterMode(it) }
                expanded?.let { preferences.setExpandedParentUuids(it) }
                if (::themes.isInitialized) withTimeout(5_000) { themes.close() }
            } finally { directory?.let { assertTrue(it.deleteRecursively()) } }
        }
    }
}
