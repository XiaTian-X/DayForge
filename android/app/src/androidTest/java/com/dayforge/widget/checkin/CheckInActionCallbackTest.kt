package com.dayforge.widget.checkin

import dagger.hilt.android.testing.HiltAndroidRule
import dagger.hilt.android.testing.HiltAndroidTest
import android.appwidget.AppWidgetManager
import android.content.Context
import android.content.Intent
import androidx.glance.GlanceId
import androidx.glance.appwidget.GlanceAppWidgetManager
import androidx.glance.action.ActionParameters
import androidx.glance.action.actionParametersOf
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequest
import androidx.work.WorkManager
import androidx.test.core.app.ApplicationProvider
import androidx.room.withTransaction
import com.dayforge.data.local.HabitDatabase
import com.dayforge.data.local.dao.CompletionDao
import com.dayforge.data.local.dao.HabitDao
import com.dayforge.data.local.entity.HabitEntity
import com.dayforge.data.model.HabitSchedule
import com.dayforge.data.model.HabitType
import com.dayforge.data.repository.HabitRepository
import com.dayforge.data.local.TokenManager
import com.dayforge.data.repository.LegacyWidgetFactClaim
import com.dayforge.data.repository.LegacyWidgetFactWorkflow
import com.dayforge.data.repository.NextReplicaStorageProof
import com.dayforge.data.repository.LegacyWidgetRestartClaim
import com.dayforge.domain.service.AccountSessionCoordinator
import com.dayforge.widget.WidgetRefreshScheduler
import io.mockk.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.runBlocking
import javax.inject.Inject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.runner.RunWith

/**
 * CHECK uses the original display claim. A cached COUNT callback can only request a
 * refresh. A fresh user action must enter the real per-tap task before Room changes.
 */
@HiltAndroidTest
@RunWith(AndroidJUnit4::class)
class CheckInActionCallbackTest : CountWidgetTaskObserver() {
    @get:org.junit.Rule(order = 0) val hilt = HiltAndroidRule(this)
    @get:org.junit.Rule(order = 1) val storage = com.dayforge.data.local.PhysicalDatabaseRule()

    private lateinit var database: HabitDatabase
    private lateinit var habitDao: HabitDao
    private lateinit var completionDao: CompletionDao
    private lateinit var repository: HabitRepository
    private lateinit var callback: CheckInActionCallback
    private lateinit var context: Context
    private val workManager = mockk<WorkManager>(relaxed = true)
    @Inject lateinit var tokens: TokenManager
    @Inject lateinit var sessions: AccountSessionCoordinator
    @Inject lateinit var workflow: LegacyWidgetFactWorkflow

    @Before
    fun setup() = runBlocking<Unit> {
        context = ApplicationProvider.getApplicationContext()
        mockkStatic(WorkManager::class)
        every { WorkManager.getInstance(context) } returns workManager

        database = storage.database
        hilt.inject()
        sessions.exclusive {
            tokens.clearTokens()
            tokens.saveLoginSession("synthetic-widget", "synthetic-refresh", "member",
                "ab410000-0000-4000-8000-000000000001", false)
        }

        habitDao = database.habitDao()
        completionDao = database.completionDao()

        repository = HabitRepository(habitDao, completionDao, database.timeLogDao(), database)
        callback = CheckInActionCallback()
    }

    @After
    fun teardown() = runBlocking<Unit> {
        if (::tokens.isInitialized) sessions.exclusive { tokens.clearTokens() }
        unmockkStatic(WorkManager::class)
        database.close()
    }

    private suspend fun capture(habitId: Long, action: String): LegacyWidgetFactClaim {
        val identity = sessions.exclusive { database.withTransaction {
            LegacyWidgetRestartClaim.displayed(requireNotNull(habitDao.getVisibleHabitById(habitId)),
                requireNotNull(tokens.localCoreWriteAccess()), com.dayforge.data.local.LocalReplicaIdentity.readInTransaction(database))
        } }
        return workflow.capture(identity).forAction(action)
    }

    private suspend fun parameters(habitId: Long, action: String, includeAction: Boolean = true): ActionParameters {
        val proof = capture(habitId, action).encode()
        return if (includeAction) actionParametersOf(ActionParameters.Key<Long>("habitId") to habitId,
            ActionParameters.Key<String>("action") to action, CheckInActionCallback.LEGACY_PROOF to proof)
        else actionParametersOf(ActionParameters.Key<Long>("habitId") to habitId, CheckInActionCallback.LEGACY_PROOF to proof)
    }

    // ==================== CHECK-04: Toggle action ====================

    @Test
    fun testOnAction_toggleAction_togglesCheckInAndRefreshes() = runTest {
        // Create a test CHECK_IN habit
        val habitId = habitDao.insert(HabitEntity(
            name = "Test Habit",
            description = "Test",
            habitType = HabitType.CHECK_IN,
            iconResId = 1,
            colorHex = "#4CAF50",
            schedule = HabitSchedule.Daily,
            targetValue = 1
        ))

        // Create mock GlanceId and ActionParameters
        val glanceId = mockk<GlanceId>(relaxed = true)
        val parameters = parameters(habitId, "toggle")

        // Execute callback
        callback.onAction(context, glanceId, parameters)

        // Verify completion was created (toggle on empty = check in)
        // We check through the same database to verify the side effect
        val count = repository.getTodayCompletionCount(habitId)
        assertEquals("Should have 1 completion after toggle", 1, count)
    }

    private suspend fun countingHabit() = habitDao.insert(HabitEntity(
        name = "Counting Habit", description = "Test", habitType = HabitType.COUNTING,
        iconResId = 1, colorHex = "#2196F3", schedule = HabitSchedule.Daily,
        targetValue = 5, isCountdown = false
    ))

    private suspend fun databaseHash() = database.withTransaction {
        NextReplicaStorageProof(database).readInTransaction().hash
    }

    // The old action is reusable, so even a valid proof must leave facts, outbox and
    // command storage unchanged. Check the actual scheduler request separately from
    // the later tap. LegacyWidgetCallbackMigrationTest also checks the visible notice.
    private suspend fun rejectCachedCount(habitId: Long, action: String) {
        val params = parameters(habitId, action)
        // A malformed payload takes the generic expiry path, which also requests refresh.
        val rendered = LegacyWidgetFactClaim.decode(requireNotNull(params[CheckInActionCallback.LEGACY_PROOF]))
        assertEquals(habitId, rendered.identity.habitId)
        assertEquals(action, rendered.action)
        val glanceId = requireNotNull(GlanceAppWidgetManager(context).getGlanceIdBy(
            Intent().putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, 73)
        ))
        val before = databaseHash()
        clearMocks(workManager, answers = false)
        callback.onAction(context, glanceId, params)
        instrumentation.waitForIdleSync()
        assertEquals("Cached COUNT changed the database", before, databaseHash())
        assertEquals("Cached COUNT started a task or follow-up", 0, size())
        verify(exactly = 1) {
            workManager.enqueueUniqueWork(WidgetRefreshScheduler.WORK_NAME,
                ExistingWorkPolicy.APPEND_OR_REPLACE, any<OneTimeWorkRequest>())
        }
    }

    private suspend fun rejectThenRunFreshCount(habitId: Long, action: String) = withContext(Dispatchers.Default) {
        // Use real time for Android lifecycle waits inside runTest.
        observeTasks()
        try {
            rejectCachedCount(habitId, action)
            val fresh = capture(habitId, action)
            clearMocks(workManager, answers = false)
            val known = completeFresh(CountWidgetActionActivity.legacyIntent(context, fresh),
                expectPrompt = action == "increment")
            val commandId = requireNotNull(known.intent.data?.authority)
            database.withTransaction {
                for (table in listOf("count_command_intents", "count_command_results")) {
                    database.openHelper.writableDatabase.query("SELECT commandId FROM `$table`").use {
                        assertTrue(it.moveToFirst())
                        assertEquals(commandId, it.getString(0))
                        assertFalse(it.moveToNext())
                    }
                }
            }
            verify(atLeast = 1) {
                workManager.enqueueUniqueWork(WidgetRefreshScheduler.WORK_NAME,
                    ExistingWorkPolicy.APPEND_OR_REPLACE, any<OneTimeWorkRequest>())
            }
        } finally {
            withContext(NonCancellable) { finishObservedTasks() }
        }
    }

    @Test
    fun testOnAction_incrementAction_incrementsCountAndRefreshes() = runTest {
        val habitId = countingHabit()
        assertEquals(0, repository.getTodayCompletionCount(habitId))
        rejectThenRunFreshCount(habitId, "increment")
        val count = repository.getTodayCompletionCount(habitId)
        assertEquals("Should have count of 1 after increment", 1, count)
        val added = completionDao.getAllCompletionsOnce().single()
        val queued = database.syncOutboxDao().getAll().single { it.recordType == "completion" }
        assertEquals("upsert", queued.action)
        assertEquals(added.uuid, queued.entityUuid)
    }

    @Test
    fun testOnAction_decrementAction_decrementsCountAndRefreshes() = runTest {
        val habitId = countingHabit()
        repository.logCompletion(context, habitId, 1)
        assertEquals(1, repository.getTodayCompletionCount(habitId))
        val original = completionDao.getAllCompletionsOnce().single().uuid
        // Ordinary legacy COUNT removes the displayed completion. A countdown minus
        // would instead record progress and is covered by CountWidgetTaskEntryTest.
        rejectThenRunFreshCount(habitId, "decrement")
        val count = repository.getTodayCompletionCount(habitId)
        assertEquals("Should have count of 0 after decrement", 0, count)
        assertTrue(completionDao.getAllCompletionsOnce().isEmpty())
        val queued = database.syncOutboxDao().getAll().filter { it.recordType == "completion" }
        assertEquals(2, queued.size)
        assertEquals(original, queued.single { it.action == "upsert" }.entityUuid)
        assertEquals(original, queued.single { it.action == "delete" }.entityUuid)
    }

    // ==================== Edge case: Missing habitId ====================

    @Test
    fun testOnAction_missingHabitId_returnsEarlyWithoutError() = runTest {
        // Create mock GlanceId and ActionParameters WITHOUT habitId
        val glanceId = mockk<GlanceId>(relaxed = true)
        val parameters = actionParametersOf(
            ActionParameters.Key<String>("action") to "toggle"
        )

        // Execute callback - should not throw
        callback.onAction(context, glanceId, parameters)

        assertEquals(0, completionDao.countAll())
        assertEquals(0, database.syncOutboxDao().count())
        verify(exactly = 0) { workManager.enqueueUniqueWork(any(), any(), any<OneTimeWorkRequest>()) }
    }

    // ==================== Edge case: Missing action defaults to toggle ====================

    @Test
    fun testOnAction_missingAction_defaultsToToggle() = runTest {
        // Create a test CHECK_IN habit
        val habitId = habitDao.insert(HabitEntity(
            name = "Test Habit",
            description = "Test",
            habitType = HabitType.CHECK_IN,
            iconResId = 1,
            colorHex = "#4CAF50",
            schedule = HabitSchedule.Daily,
            targetValue = 1
        ))

        // Create mock GlanceId and ActionParameters WITHOUT action (should default to toggle)
        val glanceId = mockk<GlanceId>(relaxed = true)
        val parameters = parameters(habitId, "toggle", includeAction = false)

        // Execute callback
        callback.onAction(context, glanceId, parameters)

        // Verify completion was created (default toggle = check in)
        val count = repository.getTodayCompletionCount(habitId)
        assertEquals("Should have 1 completion after default toggle", 1, count)
    }

    @Test
    fun real_toggle_commits_data_and_queues_exactly_one_cross_widget_refresh() = runTest {
        val habitId = habitDao.insert(HabitEntity(
            name = "Test Habit",
            description = "Test",
            habitType = HabitType.CHECK_IN,
            iconResId = 1,
            colorHex = "#4CAF50",
            schedule = HabitSchedule.Daily,
            targetValue = 1
        ))

        callback.onAction(context, mockk<GlanceId>(relaxed = true), parameters(habitId, "toggle"))
        assertEquals(1, repository.getTodayCompletionCount(habitId))
        assertEquals(2, database.syncOutboxDao().count())
        val reopened = storage.reopen()
        assertEquals(1, reopened.completionDao().countAll())
        assertEquals(2, reopened.syncOutboxDao().count())
        verify(exactly = 1) {
            workManager.enqueueUniqueWork(WidgetRefreshScheduler.WORK_NAME,
                ExistingWorkPolicy.APPEND_OR_REPLACE, any<OneTimeWorkRequest>())
        }
    }

    @Test fun missingProofAndRejectedRefreshCannotWriteRetainedLegacyRows() = runTest {
        val habitId = habitDao.insert(HabitEntity(name = "Bound check", habitType = HabitType.CHECK_IN,
            iconResId = 1, colorHex = "#123456", schedule = HabitSchedule.Daily, targetValue = 1))
        val original = parameters(habitId, "toggle")
        val queued = database.syncOutboxDao().getAll()
        callback.onAction(context, mockk(relaxed = true), actionParametersOf(ActionParameters.Key<Long>("habitId") to habitId))
        assertEquals(0, completionDao.countAll())
        assertEquals(queued, database.syncOutboxDao().getAll())
        tokens.clearRejectedRefresh(requireNotNull(tokens.authenticationSnapshot()))
        callback.onAction(context, mockk(relaxed = true), original)
        assertEquals(0, completionDao.countAll())
        assertEquals(queued, database.syncOutboxDao().getAll())
        assertNotNull(habitDao.getVisibleHabitById(habitId))
    }

    @Test fun originalCallbackCannotAdoptNewAccountOrReusedNumericHabitId() = runTest {
        val habitId = habitDao.insert(HabitEntity(name = "Original check", habitType = HabitType.CHECK_IN,
            iconResId = 1, colorHex = "#123456", schedule = HabitSchedule.Daily, targetValue = 1))
        val original = parameters(habitId, "toggle")
        val before = requireNotNull(habitDao.getVisibleHabitById(habitId))
        sessions.exclusive {
            tokens.saveLoginSession("new-access", "new-refresh", "other",
                "ab410000-0000-4000-8000-000000000002", false)
            database.withTransaction { habitDao.update(before.copy(uuid = "ab410000-0000-4000-8000-000000000003")) }
        }
        val queued = database.syncOutboxDao().getAll()
        callback.onAction(context, mockk(relaxed = true), original)
        assertEquals(0, completionDao.countAll())
        assertEquals(queued, database.syncOutboxDao().getAll())
    }
}
