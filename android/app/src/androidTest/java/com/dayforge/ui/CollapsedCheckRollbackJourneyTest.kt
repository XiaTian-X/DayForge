package com.dayforge.ui

import android.content.ComponentName
import android.content.Intent
import android.view.accessibility.AccessibilityNodeInfo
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

/** The real Goals screen can lose its child card before the original CHECK transaction ends. */
@HiltAndroidTest
@RunWith(AndroidJUnit4::class)
class CollapsedCheckRollbackJourneyTest {
    private val fault = CollapsedCheckNativeRollback()
    @get:Rule(order = 0) val widgets = IsolatedWidgetRefreshRule()
    @get:Rule(order = 1) val epochs = PhysicalDatabaseEpochFixture().also { it.nativeFactory = fault }
    @get:Rule(order = 2) val hilt = HiltAndroidRule(this)
    @get:Rule(order = 3) val compose = createEmptyComposeRule()
    @BindValue @JvmField val offlineScheduler: AutoSyncCoordinator = mockk(relaxed = true)
    @Inject lateinit var preferences: PreferencesManager
    @Inject internal lateinit var library: CompanionLibrary
    @Inject lateinit var themes: DeviceThemeController
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app get() = instrumentation.targetContext
    private val account = UUID.randomUUID().toString()
    private val parent = UUID.randomUUID().toString()
    private val target = UUID.randomUUID().toString()
    private val sibling = UUID.randomUUID().toString()
    private val group = "Evening reading"
    private val name = "Read the last chapter"
    private val other = "Keep the reading notes"
    private var activity: ActivityScenario<MainActivity>? = null
    private lateinit var resources: android.content.res.Resources
    private var directory: File? = null

    private fun label(id: Int, vararg args: Any) = resources.getString(id, *args)
    private fun node(matcher: SemanticsMatcher): SemanticsNodeInteraction {
        try { compose.waitUntil(12_000) { compose.onAllNodes(matcher).fetchSemanticsNodes().size == 1 } }
        catch (failure: ComposeTimeoutException) { throw AssertionError("Waiting for ${matcher.description}", failure) }
        return compose.onNode(matcher)
    }
    private fun visible(matcher: SemanticsMatcher) = node(matcher).assertIsDisplayed()
    private fun touch(matcher: SemanticsMatcher, scroll: Boolean = false) {
        val control = node(matcher and hasClickAction())
        if (scroll) control.performScrollTo()
        control.assertIsDisplayed().assertIsEnabled().performTouchInput { click(center) }
    }

    private suspend fun open(): CollapsedCheckNativeRollback.Source {
        check(app.packageName == "com.dayforge.testbed")
        hilt.inject()
        themes.current()
        epochs.connect()
        epochs.login(account)
        epochs.sessions.exclusive {
            epochs.tokens.saveServerIdentity(UUID.randomUUID().toString(), UUID.randomUUID().toString())
            epochs.tokens.getOrCreateInstallationId()
            epochs.tokens.saveDeviceRegistration(UUID.randomUUID().toString(),
                setOf("sync.read", "structure.write", "facts.append", "timer.control"), true, 1)
        }
        val id = epochs.current { graph ->
            val appearance = ObjectAppearance(IconReference.Role("habit.custom"), "#476476", "object")
            fun child(uuid: String, title: String) = HabitDraft(id = uuid, name = title, habitType = HabitType.CHECK_IN,
                appearance = appearance, completionPolicy = "recurring")
            graph.habitRepository.createGoal(HabitDraft(id = parent, name = group, habitType = HabitType.GOAL,
                appearance = ObjectAppearance(IconReference.Role("goal.custom"), "#476476", "object")),
                listOf(child(target, name), child(sibling, other)), creationAuthority = graph.nextObjectCreator.capture())
            val rows = graph.habitDao.getChildrenByParentUuidOnce(parent)
            assertEquals(setOf(target, sibling), rows.map { it.uuid }.toSet())
            rows.single { it.uuid == target }.id
        }
        val access = library.capture(requireNotNull(epochs.tokens.localFactAccess()).session) { true }
        directory = File(File(app.noBackupFilesDir, "companion-library-v1"), access.owner).also { check(!it.exists()) }
        library.apply(access, library.catalog(access).generation, null, null, CompanionMode.FULL)
        activity = ActivityScenario.launch<MainActivity>(Intent.makeMainActivity(ComponentName(app, MainActivity::class.java))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)).also { scenario ->
            scenario.onActivity { resources = it.resources }
        }
        val tab = hasText(label(R.string.tab_nested)) and SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Tab)
        touch(tab)
        visible(tab and isSelected())
        visible(hasTestTag("companion-character"))
        visible(hasScrollToIndexAction()).performScrollToKey(parent)
        visible(hasText(group))
        return CollapsedCheckNativeRollback.Source(account, requireNotNull(access.session.serverInstanceId),
            requireNotNull(access.session.syncEpoch), id, target)
    }

    private data class Rows(val facts: List<CompletionEntity>, val sources: List<SyncOutboxEntity>,
        val origins: List<NextRequestOriginEntity>, val metrics: Int)
    private suspend fun rows(): Rows = epochs.current { graph -> graph.database.withTransaction {
        val sources = graph.syncOutboxDao.getAll().sortedBy { it.id }
        Rows(graph.completionDao.getAllCompletionsOnce().sortedBy { it.id }, sources,
            graph.database.nextRequestDao().origins(NEXT_OPERATION, sources.map { it.operationId }).sortedBy { it.requestId },
            graph.metricLogDao.countAll())
    } }

    /** Read the Android accessibility window used by screen readers, including merged button text. */
    private fun offers(node: AccessibilityNodeInfo, text: String, clickableParent: Boolean = false): Boolean {
        val clickable = clickableParent || node.isClickable && node.isEnabled
        if (clickable && node.isVisibleToUser && (node.text?.toString() == text || node.contentDescription?.toString() == text)) return true
        return (0 until node.childCount).any { i -> node.getChild(i)?.let { offers(it, text, clickable) } == true }
    }

    private fun awaitAccessibleControl(text: String) {
        compose.waitUntil(12_000) {
            instrumentation.uiAutomation.rootInActiveWindow?.let { root ->
                root.packageName == app.packageName && offers(root, text)
            } == true
        }
    }

    @Test(timeout = 150_000) fun failedChildCheckAfterRealCollapseKeepsItsNamedAccessibleRouteAndRollsBackItsOriginalFact() = runBlocking<Unit> {
        val source = open()
        fun arrow(id: Int) = hasContentDescription(label(id)) and hasAnyAncestor(hasText(group) and hasClickAction())
        fun checkButton(uuid: String) = hasText(label(R.string.action_check_in)) and hasAnyAncestor(hasTestTag("nested-child-$uuid"))
        assertFalse(parent in preferences.expandedParentUuids.first())
        touch(arrow(R.string.content_description_expand), scroll = true)
        withTimeout(12_000) { preferences.expandedParentUuids.first { parent in it } }
        touch(checkButton(sibling), scroll = true)
        node(hasText(label(R.string.habit_card_status_completed)) and hasAnyAncestor(hasTestTag("nested-child-$sibling")))
            .performScrollTo().assertIsDisplayed()
        val original = rows()
        val existing = original.facts.single()
        assertEquals(sibling, existing.habitUuid)
        val queued = original.sources.single { it.recordType == "completion" }
        assertEquals(existing.uuid, queued.entityUuid)
        assertEquals(queued.id, original.origins.single { it.requestId == queued.operationId }.queueId)

        fault.arm(source)
        val attempted = try {
            touch(checkButton(target), scroll = true)
            val witness = withTimeout(25_000) { fault.entered.await() }
            assertEquals(source, witness.source)
            assertNotEquals(existing.uuid, witness.factUuid)
            assertNotEquals(queued.operationId, witness.requestId)
            touch(arrow(R.string.content_description_collapse), scroll = true)
            withTimeout(12_000) { preferences.expandedParentUuids.first { parent !in it } }
            visible(arrow(R.string.content_description_expand))
            compose.waitUntil(12_000) { compose.onAllNodes(hasTestTag("nested-child-$target")).fetchSemanticsNodes().isEmpty() }
            assertFalse(fault.rolledBack.isCompleted)
            witness
        } finally { fault.release() }
        assertEquals(attempted, withTimeout(12_000) { fault.rolledBack.await() })
        val review = label(R.string.companion_review_child, name)
        node(hasText(review) and hasClickAction() and hasAnyAncestor(hasText(group) and hasClickAction()))
            .performScrollTo().assertIsDisplayed()
        awaitAccessibleControl(review)
        compose.onNodeWithText(label(R.string.companion_review_child, other)).assertDoesNotExist()
        compose.onNodeWithTag("companion-header-receipt", useUnmergedTree = true).assertDoesNotExist()
        compose.onNodeWithContentDescription("$name · ${label(R.string.companion_confirmed)}", useUnmergedTree = true).assertDoesNotExist()
        assertEquals(original, rows())

        touch(hasText(label(R.string.companion_problems, 1)))
        val inspect = "$name · ${label(R.string.companion_verify)} · ${label(R.string.companion_inspect)}"
        visible(hasText(inspect) and hasClickAction())
        awaitAccessibleControl(inspect)
        compose.onNodeWithText(label(R.string.action_check_in)).assertDoesNotExist()
        compose.onNodeWithText(label(R.string.companion_refresh_progress, name)).assertDoesNotExist()
        compose.onNodeWithText(label(R.string.action_retry)).assertDoesNotExist()
        compose.onNodeWithText(label(R.string.companion_refresh), substring = true).assertDoesNotExist()
        touch(hasText(inspect))
        visible(hasTestTag("companion-quiet"))
        visible(hasText(name))
        visible(hasContentDescription(label(R.string.content_description_back)))
        visible(hasContentDescription(label(R.string.content_description_edit)))
        compose.onNodeWithText(other).assertDoesNotExist()
        assertEquals(original, rows())
        epochs.current { graph ->
            assertNull(graph.database.nextRequestDao().origin(NEXT_OPERATION, attempted.requestId))
            assertNull(graph.syncOutboxDao.getByOperationId(attempted.requestId))
            assertTrue(graph.completionDao.getByHabitOnce(source.habitId).isEmpty())
        }
    }

    @After fun clean() = runBlocking<Unit> {
        fault.release()
        try { activity?.close() } finally {
            try {
                if (::preferences.isInitialized) {
                    val expanded = preferences.expandedParentUuids.first()
                    if (parent in expanded) preferences.setExpandedParentUuids(expanded - parent)
                }
                if (::themes.isInitialized) withTimeout(5_000) { themes.close() }
            } finally { directory?.let { assertTrue(it.deleteRecursively()) } }
        }
    }
}
