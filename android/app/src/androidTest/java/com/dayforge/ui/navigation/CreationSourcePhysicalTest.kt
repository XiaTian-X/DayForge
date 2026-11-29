package com.dayforge.ui.navigation

import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.text.AnnotatedString
import androidx.room.RoomDatabase
import androidx.test.core.app.ActivityScenario
import com.dayforge.R
import com.dayforge.ui.screens.createmetric.CreateMetricScreen
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewModelScope
import androidx.room.withTransaction
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.dayforge.data.local.DatabaseCreationInput
import com.dayforge.data.local.PhysicalDatabaseEpochFixture
import com.dayforge.data.local.PreferencesManager
import com.dayforge.data.local.entity.HabitEntity
import com.dayforge.data.local.entity.MetricEntity
import com.dayforge.data.repository.FormalCountJourneyServer
import com.dayforge.domain.service.SyncManager
import com.dayforge.data.model.HabitSchedule
import com.dayforge.data.model.HabitType
import com.dayforge.ui.screens.createhabit.CreateHabitViewModel
import com.dayforge.ui.screens.createmetric.CreateMetricViewModel
import com.dayforge.ui.screens.createtemptask.CreateTempTaskViewModel
import com.dayforge.widget.IsolatedWidgetRefreshRule
import dagger.hilt.android.testing.HiltAndroidRule
import dagger.hilt.android.testing.HiltAndroidTest
import javax.inject.Inject
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout
import org.junit.runner.RunWith

/** Real production source-entry/VMs and Hilt Host; current() is setup/native oracle only. */
@HiltAndroidTest @RunWith(AndroidJUnit4::class)
class CreationSourcePhysicalTest {
    @get:Rule(order = 0) val timeout = Timeout.seconds(150)
    @get:Rule(order = 1) val widgets = IsolatedWidgetRefreshRule()
    private class NameQuery(val name: String) {
        val entered = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
    }
    @Volatile private var pendingName: NameQuery? = null
    private val metricNameSelect = Regex("""^SELECT \* FROM metrics WHERE name\s*=\s*\? AND\b""", RegexOption.IGNORE_CASE)
    @get:Rule(order = 2) val epochs = PhysicalDatabaseEpochFixture().also { fixture ->
        fixture.queryCallback = object : RoomDatabase.QueryCallback {
            override fun onQuery(sqlQuery: String, bindArgs: List<Any?>) {
                val gate = pendingName ?: return
                if (bindArgs == listOf(gate.name) && metricNameSelect.containsMatchIn(sqlQuery.trimStart()) &&
                    gate.entered.complete(Unit)) {
                    check(gate.release.await(45, TimeUnit.SECONDS)) { "Metric name lookup was never released" }
                }
            }
        }
    }
    @get:Rule(order = 3) val hilt = HiltAndroidRule(this)
    @get:Rule(order = 4) val compose = createEmptyComposeRule()
    @Inject lateinit var preferences: PreferencesManager
    @Inject lateinit var sync: SyncManager
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val models = ViewModelStore()
    private val retained = mutableListOf<ViewModel>()
    @Before fun start() = runBlocking<Unit> { hilt.inject(); epochs.connect(); epochs.login() }
    @After fun finish() = runBlocking<Unit> { withTimeout(5_000) {
        val jobs = withContext(Dispatchers.Main.immediate) {
            retained.mapNotNull { it.viewModelScope.coroutineContext[Job] }.also { models.clear() }
        }; jobs.joinAll()
    } }
    private suspend fun <T : ViewModel> retain(create: () -> T): T = withContext(Dispatchers.Main.immediate) {
        create().also { retained += it; models.put("vm-${retained.size}", it) }
    }
    private suspend fun source(): DatabaseCreationInput {
        val entry = retain { ObjectCreationSourceViewModel(epochs.host) }
        withContext(Dispatchers.Main.immediate) { entry.begin(null, false) }
        val result = withTimeout(5_000) { entry.state.first { it !is CreationSourceState.Loading } }
        assertTrue("Actual source entry failed: $result", result is CreationSourceState.Ready)
        return (result as CreationSourceState.Ready).input
    }
    private suspend fun completed(model: ViewModel, action: () -> Unit) {
        val jobs = withContext(Dispatchers.Main.immediate) {
            val parent = requireNotNull(model.viewModelScope.coroutineContext[Job]); val old = parent.children.toSet()
            action(); parent.children.filterNot { it in old }.toList()
        }; withTimeout(5_000) { jobs.joinAll() }
    }
    private fun metric() = MetricEntity(id = 71, name = "Original option", unit = "times", iconResId = 1,
        colorHex = "#123456", uuid = "bc195000-0000-4000-8000-000000000001")
    private fun habit() = HabitEntity(id = 72, name = "Original habit", habitType = HabitType.CHECK_IN,
        iconResId = 1, colorHex = "#123456", schedule = HabitSchedule.Daily, targetValue = 1,
        uuid = "bc195000-0000-4000-8000-000000000011")

    @Test fun originalHabitFormCannotSaveAfterActualClearAndASeparateFreshFormCanSave() = runBlocking<Unit> {
        val input = source(); val form = retain { CreateHabitViewModel(epochs.host, preferences, context) }
        withContext(Dispatchers.Main.immediate) { form.beginSource(input); form.updateName("Private old draft") }
        epochs.clearAndAwaitReplacement(); val before = epochs.exactMain()
        completed(form) { form.updateName("Late old callback"); form.saveHabit() }
        assertEquals("", form.uiState.value.name); assertNull(form.uiState.value.savedHabitId)
        assertEquals(before, epochs.exactMain())
        val fresh = retain { CreateHabitViewModel(epochs.host, preferences, context) }; val next = source()
        withContext(Dispatchers.Main.immediate) { fresh.beginSource(next); fresh.updateName("Fresh actual form") }
        completed(fresh) { fresh.saveHabit() }
        val id = requireNotNull(fresh.uiState.value.savedHabitId)
        epochs.current { assertEquals("Fresh actual form", it.habitRepository.getHabitById(id)?.name) }
    }

    @Test fun habitFormDoesNotRecaptureSelectedMetricUuidAfterSameReplicaIdReuse() = runBlocking<Unit> {
        val original = metric(); epochs.current { it.database.withTransaction { it.metricDao.insert(original) } }
        val input = source(); val form = retain { CreateHabitViewModel(epochs.host, preferences, context) }
        withContext(Dispatchers.Main.immediate) {
            form.beginSource(input); form.updateName("Child with selected metric"); form.loadMetricsIfNeeded()
        }
        withTimeout(5_000) { form.uiState.first { it.availableMetrics.any { row -> row.uuid == original.uuid } } }
        withContext(Dispatchers.Main.immediate) { form.toggleMetricSelection(original.id, original.uuid) }
        epochs.current { graph -> graph.database.withTransaction {
            graph.metricDao.delete(original)
            graph.metricDao.insert(original.copy(uuid = "bc195000-0000-4000-8000-000000000002", name = "Replacement"))
        } }
        val before = epochs.exactMain(); completed(form) { form.saveHabit() }
        assertNull(form.uiState.value.savedHabitId)
        assertTrue(requireNotNull(form.uiState.value.errorMessage).contains("OBJECT_WRITE_LINK_CHANGED"))
        assertEquals(before, epochs.exactMain())
    }

    @Test fun metricFormKeepsSelectedHabitUuidThroughRefreshAndActualReusedIdRejection() = runBlocking<Unit> {
        val original = habit(); epochs.current { it.database.withTransaction { it.habitDao.insert(original) } }
        val input = source(); val form = retain { CreateMetricViewModel(context, epochs.host) }
        withContext(Dispatchers.Main.immediate) {
            form.beginSource(input); form.updateName("New metric"); form.updateUnit("times"); form.loadHabitsIfNeeded()
        }
        withTimeout(5_000) { form.uiState.first { it.availableHabits.any { row -> row.uuid == original.uuid } } }
        withContext(Dispatchers.Main.immediate) { form.toggleHabitSelection(original.id, original.uuid) }
        epochs.current { graph -> graph.database.withTransaction {
            graph.habitDao.delete(original)
            graph.habitDao.insert(original.copy(uuid = "bc195000-0000-4000-8000-000000000012", name = "Replacement"))
        } }
        val before = epochs.exactMain(); completed(form) { form.saveMetric() }
        assertNull(form.uiState.value.savedMetricId)
        assertTrue(requireNotNull(form.uiState.value.errorMessage).contains("OBJECT_WRITE_LINK_CHANGED"))
        assertEquals(before, epochs.exactMain())
    }

    @Test fun visibleMetricCreationKeepsNewEditsAcrossEachRealNameLookup() = runBlocking<Unit> {
        val previousLocal = preferences.serverUrl.first()
        val previousRemote = preferences.remoteServerUrl.first()
        val previousActive = preferences.activeServerUrl.first()
        FormalCountJourneyServer(false).use { peer ->
            try {
                preferences.setServerUrl(peer.server.origin.toString())
                preferences.setRemoteServerUrl(null)
                sync.sync().getOrThrow()
                assertEquals(1, peer.server.requests.count { it.path == "/api/v2/devices/register" })
                assertEquals(1, peer.server.requests.count { it.path == "/api/v2/sync/rounds/bootstrap" })
                val access = requireNotNull(epochs.tokens.localSyncAccess())
                val cursor = epochs.current { it.database.nextSyncStateDao().rows().single() }
                assertEquals(1, cursor.challengeContract)
                assertEquals(access.session.authentication.userId, cursor.accountId)
                assertEquals(access.session.serverInstanceId, cursor.serverInstanceId)
                assertEquals(access.session.syncEpoch, cursor.syncEpoch)
                assertEquals(access.deviceId, cursor.deviceId)
                exerciseMetricCreationForm()
            } finally {
                preferences.setServerUrl(previousLocal)
                preferences.setRemoteServerUrl(previousRemote)
                preferences.setActiveServerUrl(previousActive)
            }
        }
    }

    private suspend fun exerciseMetricCreationForm() {
        val duplicate = "Existing metric"
        val currentName = "New household measure"
        val description = "Edited during name lookup"
        val seedInput = source()
        val seedTicket = requireNotNull(seedInput.authority)
        assertNotNull(seedTicket.rounds)
        epochs.host.withSourceGraph(seedInput.publication) { graph ->
            graph.metricRepository.createMetric(metric().copy(id = 0L, name = duplicate,
                appearance = com.dayforge.domain.model.ObjectAppearance(
                    com.dayforge.domain.model.IconReference.Role("metric.custom"), "#123456", "object")),
                creationAuthority = seedTicket)
        }
        val before = epochs.current { it.database.syncOutboxDao().getAll() }
        val existingMetrics = epochs.current { it.metricDao.getAllMetricsOnce().associateBy { row -> row.uuid } }
        val original = source()
        val formTicket = requireNotNull(original.authority)
        assertNotNull(formTicket.rounds)
        assertNotSame(seedTicket, formTicket)
        val form = retain { CreateMetricViewModel(context, epochs.host) }
        val navigated = CompletableDeferred<Unit>()
        fun node(id: Int) = compose.onNodeWithText(context.getString(id))
        fun button(id: Int) = compose.onNode(hasText(context.getString(id)) and hasClickAction())
        fun type(id: Int, value: String) = node(id).performScrollTo().assertIsEnabled().performTextReplacement(value)
        fun expectInput(id: Int, value: String) = node(id).performScrollTo().assert(
            SemanticsMatcher.expectValue(SemanticsProperties.EditableText, AnnotatedString(value)))
        suspend fun checkNameWhile(name: String, edit: () -> Unit) {
            val gate = NameQuery(name)
            val owner = requireNotNull(form.viewModelScope.coroutineContext[Job])
            val priorJobs = withContext(Dispatchers.Main.immediate) { owner.children.toSet() }
            pendingName = gate
            val requestJobs = try {
                button(R.string.create_metric_next).performScrollTo().assertIsEnabled().performClick()
                withTimeout(10_000) { gate.entered.await() }
                val jobs = withContext(Dispatchers.Main.immediate) { owner.children.filterNot { it in priorJobs }.toList() }
                assertTrue("The normal Next click must have a pending name query", jobs.isNotEmpty())
                edit()
                jobs
            } finally { pendingName = null; gate.release.countDown() }
            withTimeout(15_000) { requestJobs.joinAll() }
            compose.waitForIdle()
        }

        ActivityScenario.launch(ComponentActivity::class.java).use { screen ->
            screen.onActivity { activity -> activity.setContent { MaterialTheme {
                CreateMetricScreen(viewModel = form, creationInput = original, onNavigateBack = { navigated.complete(Unit) })
            } } }
            type(R.string.edit_metric_name_required, duplicate)
            assertSame(formTicket, form.uiState.value.creationAuthority)
            assertNotNull(form.uiState.value.appearance)
            node(R.string.edit_metric_unit_required).performScrollTo().performClick()
            compose.onNode(hasText("kg") and hasAnyAncestor(isDialog())).performClick()
            node(R.string.edit_metric_target_increase).performScrollTo().performClick()
            type(R.string.edit_metric_target_value, "12")

            checkNameWhile(duplicate) { type(R.string.edit_metric_name_required, currentName) }
            assertEquals(1, form.uiState.value.currentStep); assertFalse(form.uiState.value.showDuplicateDialog)
            compose.onAllNodes(isDialog()).assertCountEquals(0)
            expectInput(R.string.edit_metric_name_required, currentName)

            checkNameWhile(currentName) { type(R.string.edit_metric_target_value, "-") }
            assertEquals(1, form.uiState.value.currentStep)
            expectInput(R.string.edit_metric_target_value, "-")
            button(R.string.create_metric_next).performScrollTo().assertIsNotEnabled()
            assertEquals(before, epochs.current { it.database.syncOutboxDao().getAll() })

            type(R.string.edit_metric_target_value, "20")
            checkNameWhile(currentName) {
                type(R.string.edit_metric_target_value, "21")
                type(R.string.edit_metric_description_label, description)
            }
            assertEquals(2, form.uiState.value.currentStep)
            node(R.string.create_metric_appearance_step).assertIsDisplayed()
            button(R.string.create_metric_screen_title).performScrollTo().assertIsEnabled().performClick()
            compose.waitUntil(45_000) { navigated.isCompleted }
        }
        epochs.current { graph ->
            val rows = graph.metricDao.getAllMetricsOnce()
            val saved = rows.single { it.name == currentName }
            assertEquals(1, rows.count { it.name == duplicate })
            assertEquals(existingMetrics, rows.filterNot { it.uuid == saved.uuid }.associateBy { it.uuid })
            assertEquals("kg", saved.unit); assertEquals("increase", saved.targetDirection)
            assertEquals(21.0, requireNotNull(saved.targetValue), 0.0); assertEquals(description, saved.description)
            assertNotNull(saved.appearance)
            val after = graph.database.syncOutboxDao().getAll()
            val added = after.single { it.recordType == "metric" && it.entityUuid == saved.uuid }
            assertEquals(before, after.filterNot { it.id == added.id })
        }
    }

    @Test fun temporaryTaskFormCannotRebindItsOldDraftAfterSameDatabaseRelogin() = runBlocking<Unit> {
        val input = source(); val form = retain { CreateTempTaskViewModel(epochs.host, context) }
        withContext(Dispatchers.Main.immediate) { form.beginSource(input); form.updateName("Private old draft") }
        val database = epochs.current { it.database }; epochs.login(); epochs.current { assertSame(database, it.database) }
        val before = epochs.exactMain(); completed(form) { form.updateName("Late text"); form.saveTempTask() }
        assertEquals("", form.uiState.value.name); assertNull(form.uiState.value.savedHabitId)
        val next = source()
        val failure = withContext(Dispatchers.Main.immediate) { runCatching { form.beginSource(next) }.exceptionOrNull() }
        assertEquals("DATABASE_EPOCH_SELECTION_CHANGED", failure?.message); assertEquals(before, epochs.exactMain())
    }
}
