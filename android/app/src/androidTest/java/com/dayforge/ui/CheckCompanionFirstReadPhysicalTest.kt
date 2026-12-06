package com.dayforge.ui

import android.content.ComponentName
import android.content.Intent
import android.content.res.Resources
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
import com.dayforge.data.repository.NEXT_OPERATION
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
import java.util.UUID
import javax.inject.Inject
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Original recurring CHECK buttons, first result read, named read-only refresh and exact-id
 * undo in the real app. There is no test result publisher or replacement business service. */
@HiltAndroidTest
@RunWith(AndroidJUnit4::class)
class CheckCompanionFirstReadPhysicalTest {
    private val app get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val account = UUID.randomUUID().toString()
    private val server = UUID.randomUUID().toString()
    private val epoch = UUID.randomUUID().toString()
    private val parent = UUID.randomUUID().toString()
    private val target = UUID.randomUUID().toString()
    private val name = "Reading"
    private val fault = CheckCompanionFirstReadFault(target)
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
    private fun visible(matcher: SemanticsMatcher, unmerged: Boolean = false): SemanticsNodeInteraction {
        try { compose.waitUntil(12_000) { compose.onAllNodes(matcher, unmerged).fetchSemanticsNodes().size == 1 } }
        catch (failure: ComposeTimeoutException) { throw AssertionError("Waiting for ${matcher.description}", failure) }
        return compose.onNode(matcher, unmerged).assertIsDisplayed()
    }
    private fun tap(matcher: SemanticsMatcher) {
        visible(matcher and hasClickAction()).assertIsEnabled().performTouchInput { click(center) }
    }

    private suspend fun open(child: Boolean): Long {
        check(app.packageName == "com.dayforge.testbed")
        hilt.inject()
        themes.current()
        epochs.connect()
        epochs.login(account)
        epochs.sessions.exclusive {
            epochs.tokens.saveServerIdentity(server, epoch)
            epochs.tokens.getOrCreateInstallationId()
            epochs.tokens.saveDeviceRegistration(UUID.randomUUID().toString(),
                setOf("sync.read", "structure.write", "facts.append", "timer.control"), true, 1)
        }
        val id = epochs.current { graph ->
            fun art(role: String) = ObjectAppearance(IconReference.Role(role), "#476476", "object")
            val authority = graph.nextObjectCreator.capture()
            if (child) graph.habitRepository.createGoal(
                HabitDraft(id = parent, name = "Books", habitType = HabitType.GOAL, appearance = art("goal.custom")),
                listOf(HabitDraft(id = target, name = name, habitType = HabitType.CHECK_IN,
                    appearance = art("habit.custom"), completionPolicy = "recurring")), creationAuthority = authority)
            else graph.habitRepository.createHabit(name, "", HabitType.CHECK_IN, 0, "#476476", HabitSchedule.Daily,
                predefinedUuid = target, appearance = art("habit.custom"), completionPolicy = "recurring", creationAuthority = authority)
            requireNotNull(graph.habitDao.getHabitByUuid(target)).id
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
            if (child) CompanionMode.COMPACT else CompanionMode.FULL)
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
        visible(hasText(name))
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

    @Test(timeout = 150_000) fun homeShowsCommittedCheckThenRefreshesAndUndoesOnlyThatFact() = journey(false)
    @Test(timeout = 150_000) fun goalsShowCommittedChildCheckThenRefreshAndUndoOnlyThatFact() = journey(true)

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
