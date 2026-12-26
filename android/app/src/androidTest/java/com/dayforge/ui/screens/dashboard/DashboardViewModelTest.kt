package com.dayforge.ui.screens.dashboard

import kotlinx.coroutines.launch

import androidx.test.ext.junit.runners.AndroidJUnit4
import android.content.Context
import android.widget.Toast
import androidx.lifecycle.viewModelScope
import androidx.test.core.app.ApplicationProvider
import com.dayforge.data.local.HabitDatabase
import com.dayforge.data.local.PreferencesManager
import com.dayforge.data.local.dao.CompletionDao
import com.dayforge.data.local.dao.HabitDao
import com.dayforge.data.local.dao.HabitMetricLinkDao
import com.dayforge.data.local.dao.MetricDao
import com.dayforge.data.local.dao.MetricLogDao
import com.dayforge.data.local.dao.TimeLogDao
import com.dayforge.data.local.entity.MetricEntity
import com.dayforge.data.local.entity.TimeLogEntity
import com.dayforge.data.model.FailMode
import com.dayforge.data.model.HabitSchedule
import com.dayforge.data.model.HabitType
import com.dayforge.data.repository.HabitRepository
import com.dayforge.data.repository.MetricRepository
import com.dayforge.domain.model.FilterMode
import com.dayforge.domain.service.CheckInService
import com.dayforge.domain.service.ActiveTimerStateProvider
import com.dayforge.domain.service.FailureChecker
import com.dayforge.domain.service.HabitCompletionCoordinator
import com.dayforge.domain.service.HabitDeletionCoordinator
import com.dayforge.domain.service.HabitStatusCalculator
import com.dayforge.domain.service.HabitLifecycleCoordinator
import com.dayforge.domain.service.HabitTimerCoordinator
import com.dayforge.domain.service.MetricOverviewProvider
import com.dayforge.domain.service.StructuralEditGuard
import com.dayforge.domain.service.TimerManager
import com.dayforge.ui.metrics.LinkedMetricCoordinator
import com.dayforge.util.DateTimeUtils
import com.dayforge.widget.WidgetRefreshScheduler
import app.cash.turbine.test
import io.mockk.every
import io.mockk.coEvery
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import io.mockk.verify
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
@OptIn(ExperimentalCoroutinesApi::class)
class DashboardViewModelTest {
    @get:org.junit.Rule val storage = com.dayforge.data.local.PhysicalDatabaseRule()

    private lateinit var viewModel: DashboardViewModel
    private lateinit var repository: HabitRepository
    private lateinit var habitDao: HabitDao
    private lateinit var completionDao: CompletionDao
    private lateinit var timeLogDao: TimeLogDao
    private lateinit var metricDao: MetricDao
    private lateinit var metricLogDao: MetricLogDao
    private lateinit var habitMetricLinkDao: HabitMetricLinkDao
    private lateinit var database: HabitDatabase
    private lateinit var context: Context
    private lateinit var checkInService: CheckInService
    private lateinit var mockPreferencesManager: PreferencesManager
    private lateinit var filterModeFlow: MutableStateFlow<String>
    private lateinit var pendingMetricHabitsFlow: MutableStateFlow<Set<Long>>
    private val testDispatcher = UnconfinedTestDispatcher()
    private val sourceProbe = com.dayforge.ui.CompanionSourceProbe()

    @Before
    fun setup() {
        Dispatchers.setMain(testDispatcher)
        context = ApplicationProvider.getApplicationContext()
        // Test persistence and dispatch here; real rendering belongs to the widget suites.
        // Queued workers must not escape this fixture's per-test database lifetime.
        mockkObject(WidgetRefreshScheduler)
        every { WidgetRefreshScheduler.request(any()) } returns null
        database = storage.database
        // Finish lazy Room initialization before starting ViewModel queries. Cancellation can
        // finish before a blocking query returns; closing while its first open is in progress
        // reverses Room's close lock / SQLite open lock order and can deadlock this fixture.
        runBlocking(Dispatchers.IO) { database.openHelper.writableDatabase }
        habitDao = database.habitDao()
        completionDao = database.completionDao()
        timeLogDao = database.timeLogDao()
        metricDao = database.metricDao()
        metricLogDao = database.metricLogDao()
        habitMetricLinkDao = database.habitMetricLinkDao()
        repository = HabitRepository(habitDao, completionDao, timeLogDao, database)
        filterModeFlow = MutableStateFlow(FilterMode.ALL.value)
        pendingMetricHabitsFlow = MutableStateFlow(emptySet())
        // Mock PreferencesManager - must mock dateChangeTrigger for combine to work
        mockPreferencesManager = mockk(relaxed = true) {
            every { hasShownBatteryGuidance } returns flowOf(false)
            every { dateChangeTrigger } returns flowOf(System.currentTimeMillis() / (24 * 60 * 60 * 1000L))
            every { filterMode } returns filterModeFlow
        }
        // Create a real CheckInService that uses the repository
        checkInService = io.mockk.spyk(CheckInService(repository, completionDao, timeLogDao))
        // Create HabitStatusCalculator
        val failureChecker = FailureChecker(completionDao, timeLogDao)
        val habitStatusCalculator = HabitStatusCalculator(failureChecker, completionDao, timeLogDao)
        val metricRepository = MetricRepository(
            database,
            metricDao,
            metricLogDao,
            habitDao,
            habitMetricLinkDao,
            mockk<StructuralEditGuard>(relaxed = true)
        )
        val habitPreferences = mockk<com.dayforge.data.repository.HabitPreferenceRepository> {
            every { pendingHabitIds } returns pendingMetricHabitsFlow
            coEvery { read(any()) } coAnswers {
                val habit = firstArg<com.dayforge.data.local.entity.HabitEntity>()
                com.dayforge.data.repository.HabitPreferenceSnapshot(
                    com.dayforge.data.repository.HabitPreferenceClaim(com.dayforge.data.local.LocalDataSession(
                        com.dayforge.data.local.AuthenticationSession("80000000-0000-4000-8000-000000000001",
                            "80000000-0000-4000-8000-000000000002"), null, null), habit.id, habit.uuid), true, false)
            }
            coEvery { publish<Unit>(any(), any()) } coAnswers { secondArg<suspend () -> Unit>().invoke() }
        }
        val linkedMetricCoordinator =
            LinkedMetricCoordinator(context, mockPreferencesManager, metricRepository, repository,
                habitPreferences = habitPreferences)
        val completionCoordinator =
            HabitCompletionCoordinator(context, checkInService, repository, metricRepository)
        // The real ticker computes midnight/window delays from the wall clock. runTest
        // must not skip those delays while Room is still reading on real threads: that
        // would repeatedly cancel mapLatest without the wall clock advancing at all.
        // Keep its real filter/DB sources and cancellation; only align its delay clock.
        // Screen sharing still uses testDispatcher for explicit offscreen expiry below.
        val realTicks = DashboardTimeWindowTicker(repository, mockPreferencesManager)
            .observe().flowOn(Dispatchers.Default)
        val wallClockTicker = mockk<DashboardTimeWindowTicker> {
            every { observe() } returns realTicks
        }
        viewModel = DashboardViewModel(
            context,
            repository,
            completionCoordinator,
            HabitDeletionCoordinator(context, repository),
            DashboardHabitListBuilder(habitStatusCalculator),
            wallClockTicker,
            HabitLifecycleCoordinator(context, repository),
            HabitTimerCoordinator(
                TimerManager(context, habitDao, timeLogDao),
                ActiveTimerStateProvider(timeLogDao, repository, context)
            ),
            timeLogDao,
            habitDao,
            mockPreferencesManager,
            completionDao,
            metricRepository,
            linkedMetricCoordinator,
            MetricOverviewProvider(metricRepository),
            deliveryTiming = sourceProbe
        )
    }

    @Test fun duplicateCheckAndStaleUndoReleaseOnlyTheirOwnSourceHint() = runTest {
        sourceProbe.verify(
            submit = { viewModel.checkIn(it.selection.id, selection = it.selection, feedback = it) },
            staleUndo = { viewModel.undoCompletion(42L, it.selection, it, displayed = null) }
        )
    }

    @After
    fun teardown() = runBlocking {
        try {
            if (::viewModel.isInitialized) {
                viewModel.viewModelScope.coroutineContext[Job]?.cancelAndJoin()
            }
            if (::database.isInitialized) database.close()
        } finally {
            unmockkObject(WidgetRefreshScheduler)
            Dispatchers.resetMain()
        }
    }

    @Test
    fun initialHabits_isEmptyList() = runTest {
        val initialHabits = viewModel.habitsWithStats.value

        assertTrue("Initial habits should be empty list", initialHabits.isEmpty())
    }

    @Test fun completionEntryDistinguishesCommittedRefreshFailureFromWriteFailure() = runTest {
        io.mockk.mockkStatic(Toast::class)
        try {
            val id = repository.createHabit(name = "Error feedback count", description = "", habitType = HabitType.COUNTING,
                iconResId = 1, colorHex = "#123456", schedule = HabitSchedule.Daily)
            val subscription = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { viewModel.habitsWithStats.collect {} }
            awaitCondition { viewModel.habitsWithStats.value.any { it.habit.id == id } }
            val messages = mutableListOf<CharSequence>()
            every { Toast.makeText(context, capture(messages), Toast.LENGTH_LONG) } returns mockk(relaxed = true)
            coEvery { checkInService.incrementCount(context, id) } throws
                com.dayforge.domain.service.CommittedActionRefreshFailed(IllegalStateException("REFRESH_FAILED"))
            viewModel.incrementCount(id)
            awaitCondition { messages.size == 1 && id !in viewModel.busyHabitIds.value }
            assertEquals(context.getString(com.dayforge.R.string.record_saved_refresh_failed), messages.single())
            coEvery { checkInService.incrementCount(context, id) } throws IllegalStateException("WRITE_DENIED")
            viewModel.incrementCount(id)
            awaitCondition { messages.size == 2 && id !in viewModel.busyHabitIds.value }
            assertEquals(context.getString(com.dayforge.R.string.metric_error_record_failed, "WRITE_DENIED"), messages.last())
            val habit = requireNotNull(repository.getHabitById(id))
            val publication = com.dayforge.data.local.DatabaseEpochPublication(Any(), { true }, { it(); true }, { it() })
            val selection = com.dayforge.data.local.DatabaseObjectSelection.habit(habit, publication)
            val screen = com.dayforge.ui.companion.CompanionVisit { true }
            val attempt = requireNotNull(screen.request(selection, habit.name, com.dayforge.ui.companion.CompanionActivity.COUNT) {})
            // An unavailable optional form route does not revoke the originating dashboard.
            viewModel.companionMetricRouting = com.dayforge.ui.metrics.PageMetricRouting.Unavailable
            val before = messages.toList()
            viewModel.incrementCount(id, selection, null, attempt)
            awaitCondition { attempt in screen.problems && id !in viewModel.busyHabitIds.value }
            assertEquals(com.dayforge.ui.companion.CompanionPhase.UNKNOWN, attempt.phase)
            assertEquals(before, messages)
            viewModel.incrementCount(id, selection)
            awaitCondition { messages.size == before.size + 1 && id !in viewModel.busyHabitIds.value }
            assertEquals(context.getString(com.dayforge.R.string.companion_verify), messages.last())

            val missing = id + 1_000
            viewModel.incrementCount(missing, com.dayforge.data.local.DatabaseObjectSelection.habit(missing,
                java.util.UUID.randomUUID().toString(), publication))
            assertEquals(context.getString(com.dayforge.R.string.companion_not_recorded), messages.last())
            io.mockk.coVerify(exactly = 0) { checkInService.incrementCount(context, missing) }
            subscription.cancel()
        } finally { io.mockk.unmockkStatic(Toast::class) }
    }

    @Test fun acceptedIncrementRetainsGoalAndMetricPromptAfterVisibleListExpires() = runTest {
        val metricId = metricDao.insert(MetricEntity(name = "Linked", unit = "kg", iconResId = 1, colorHex = "#123456"))
        val habitId = repository.createHabit(name = "Offscreen count", description = "", habitType = HabitType.COUNTING,
            iconResId = 1, colorHex = "#123456", schedule = HabitSchedule.Daily, targetValue = 1,
            targetCycles = 1, failMode = FailMode.STRICT, selectedMetricIds = setOf(metricId))
        val source = requireNotNull(habitDao.getHabitById(habitId))
        assertEquals(false, viewModel.companionMetricRouting.invitations())
        val release = kotlinx.coroutines.CompletableDeferred<Unit>()
        val actual = CheckInService(repository, completionDao, timeLogDao)
        coEvery { checkInService.incrementCount(context, habitId) } coAnswers {
            release.await()
            actual.incrementCount(context, habitId)
        }
        viewModel.habitsWithStats.test {
            while (awaitItem().none { it.habit.id == habitId }) { }
            viewModel.incrementCount(habitId)
            assertTrue(habitId in viewModel.busyHabitIds.value)
            cancelAndIgnoreRemainingEvents()
        }
        testDispatcher.scheduler.advanceTimeBy(1_001)
        testDispatcher.scheduler.runCurrent()
        assertTrue(viewModel.habitsWithStats.value.isEmpty())
        release.complete(Unit)
        awaitCondition { habitId !in viewModel.busyHabitIds.value }
        assertEquals(1, completionDao.getByHabitOnce(habitId).size)
        assertTrue(viewModel.showGoalDialog.value)
        assertEquals(habitId, viewModel.goalHabitId.value)
        assertEquals(1, viewModel.goalTarget.value)
        assertEquals(source.uuid, viewModel.fixedGoalState.value?.habitUuid)
        assertNull(viewModel.postCheckInState.value)
        assertTrue(viewModel.fixedInvitations.value.isEmpty())
        viewModel.habitsWithStats.test {
            while (awaitItem().none { it.habit.id == habitId && it.completedToday }) { }
            cancelAndIgnoreRemainingEvents()
        }
        assertTrue(viewModel.showGoalDialog.value)
        testDispatcher.scheduler.advanceTimeBy(1_001)
        testDispatcher.scheduler.runCurrent()
        assertTrue(viewModel.habitsWithStats.value.isEmpty())

        // OFF and the original panda keep the automatic form once the required goal decision succeeds.
        viewModel.dismissGoalDialog()
        awaitGoalDialogVisibility(visible = false)
        awaitCondition { habitId !in viewModel.busyHabitIds.value }
        assertEquals(FailMode.LOOSE, habitDao.getHabitById(habitId)?.failMode)
        val form = requireNotNull(viewModel.postCheckInState.value)
        assertTrue(form.show)
        assertEquals(habitId, form.habitId)
        assertEquals(source.uuid, form.habitUuid)
        assertEquals(metricId, form.linkedMetrics.single().metricId)
        assertEquals(requireNotNull(metricDao.getMetricById(metricId)).uuid, form.linkedMetrics.single().metricUuid)
        assertTrue(viewModel.fixedInvitations.value.isEmpty())
        assertEquals(1, completionDao.getByHabitOnce(habitId).size)
    }

    @Test
    fun whenRepositoryEmitsHabits_viewModelHabitsEmitsUpdatedList() = runTest {
        viewModel.habitsWithStats.test {
            // Initial emission should be empty list
            val initialHabits = awaitItem()
            assertTrue("Initial habits should be empty", initialHabits.isEmpty())

            // Insert a habit via repository
            repository.createHabit(
                name = "Test Habit",
                description = "Test Description",
                habitType = HabitType.CHECK_IN,
                iconResId = 1,
                colorHex = "#2196F3",
                schedule = HabitSchedule.Daily,
                targetValue = 1
            )

            // Should receive updated emission
            val updatedHabits = awaitItem()
            assertEquals("Should have one habit after insert", 1, updatedHabits.size)
            assertEquals("Habit name should match", "Test Habit", updatedHabits[0].habit.name)
        }
    }

    @Test
    fun viewModelHabitsFlow_usesWhileSubscribedSharing() = runTest {
        viewModel.habitsWithStats.test {
            // Initial emission should be empty list
            val initialHabits = awaitItem()
            assertTrue("Initial habits should be empty", initialHabits.isEmpty())

            // Insert a habit
            repository.createHabit(
                name = "Test Habit",
                description = "",
                habitType = HabitType.CHECK_IN,
                iconResId = 1,
                colorHex = "#2196F3",
                schedule = HabitSchedule.Daily,
                targetValue = 1
            )

            // Should receive updated emission
            val updatedHabits = awaitItem()
            assertEquals("Should have one habit", 1, updatedHabits.size)
        }
    }

    @Test
    fun multipleHabits_areOrderedCorrectly() = runTest {
        viewModel.habitsWithStats.test {
            // Skip initial empty emission
            awaitItem()

            // Create multiple habits
            repository.createHabit(
                name = "Habit B",
                description = "",
                habitType = HabitType.CHECK_IN,
                iconResId = 1,
                colorHex = "#2196F3",
                schedule = HabitSchedule.Daily,
                targetValue = 1
            )

            // Wait for first habit
            awaitItem()

            repository.createHabit(
                name = "Habit A",
                description = "",
                habitType = HabitType.CHECK_IN,
                iconResId = 1,
                colorHex = "#FF0000",
                schedule = HabitSchedule.Daily,
                targetValue = 1
            )

            // Wait for second habit
            val habits = awaitItem()
            assertEquals("Should have two habits", 2, habits.size)
            // Habits are ordered by createdAt DESC, so Habit B (created first) should be second
            assertEquals("First habit should be Habit A (most recently created)", "Habit A", habits[0].habit.name)
            assertEquals("Second habit should be Habit B (created first)", "Habit B", habits[1].habit.name)
        }
    }

    @Test
    fun initialTodayProgress_isZero() = runTest {
        val progress = viewModel.todayProgress.value
        assertEquals("Initial completed should be 0", 0, progress.first)
        assertEquals("Initial total should be 0", 0, progress.second)
    }

    @Test
    fun todayProgress_updatesWhenCompletionLogged() = runTest {
        viewModel.todayProgress.test {
            // Initial progress should be (0, 0)
            var progress = awaitItem()
            assertEquals("Initial completed should be 0", 0, progress.first)
            assertEquals("Initial total should be 0", 0, progress.second)

            // Create a habit
            val habitId = repository.createHabit(
                name = "Test Habit",
                description = "",
                habitType = HabitType.CHECK_IN,
                iconResId = 1,
                colorHex = "#2196F3",
                schedule = HabitSchedule.Daily,
                targetValue = 1
            )

            // Progress should show 0 completed, 1 total
            progress = awaitItem()
            assertEquals("Completed should be 0 initially", 0, progress.first)
            assertEquals("Total should be 1", 1, progress.second)

            // Log completion
            repository.logCompletion(context, habitId, 1)

            // Progress should now show 1 completed
            progress = awaitItem()
            assertEquals("Completed should be 1 after logging", 1, progress.first)
            assertEquals("Total should still be 1", 1, progress.second)
            verify(exactly = 1) { WidgetRefreshScheduler.request(context) }
        }
    }

    @Test
    fun todayProgress_countsOnlyHabitsWithCompletions() = runTest {
        viewModel.todayProgress.test {
            // Skip initial emission
            awaitItem()

            // Create two habits
            val habitId1 = repository.createHabit(
                name = "Habit 1",
                description = "",
                habitType = HabitType.CHECK_IN,
                iconResId = 1,
                colorHex = "#2196F3",
                schedule = HabitSchedule.Daily,
                targetValue = 1
            )

            awaitItem() // Wait for first habit

            repository.createHabit(
                name = "Habit 2",
                description = "",
                habitType = HabitType.CHECK_IN,
                iconResId = 1,
                colorHex = "#FF0000",
                schedule = HabitSchedule.Daily,
                targetValue = 1
            )

            // Total should be 2, completed 0
            var progress = awaitItem()
            assertEquals("Total should be 2", 2, progress.second)

            // Log completion for only one habit
            repository.logCompletion(context, habitId1, 1)

            progress = awaitItem()
            assertEquals("Completed should be 1 (only one habit completed)", 1, progress.first)
            assertEquals("Total should be 2", 2, progress.second)
        }
    }

    @Test
    fun todayProgress_countsCountingHabitAsCompletedOnlyWhenTargetReached() = runTest {
        viewModel.habitsWithStats.test {
            // Skip initial empty emission
            awaitItem()

            // Create a counting habit with targetValue=3
            val habitId = repository.createHabit(
                name = "Counting Habit",
                description = "",
                habitType = HabitType.COUNTING,
                iconResId = 1,
                colorHex = "#2196F3",
                schedule = HabitSchedule.Daily,
                targetValue = 3
            )

            // Wait for habit to be emitted
            var habits = awaitItem()
            assertEquals("Should have one habit", 1, habits.size)
            assertEquals("Initial todayCount should be 0", 0, habits[0].todayCount)
            assertFalse("Should not be completed initially", habits[0].completedToday)

            // Log 2 completions (count = 2, target = 3, not yet completed)
            repository.logCompletion(context, habitId, 1)
            do {
                habits = awaitItem()
            } while (habits[0].todayCount < 1)
            assertEquals("todayCount should be 1", 1, habits[0].todayCount)
            assertFalse("Should not be completed with count 1", habits[0].completedToday)

            repository.logCompletion(context, habitId, 1)
            do {
                habits = awaitItem()
            } while (habits[0].todayCount < 2)
            assertEquals("todayCount should be 2", 2, habits[0].todayCount)
            assertFalse("Should not be completed with count 2 < target 3", habits[0].completedToday)

            // Log 1 more completion (count = 3, target = 3, now completed)
            repository.logCompletion(context, habitId, 1)
            do {
                habits = awaitItem()
            } while (habits[0].todayCount < 3)
            assertEquals("todayCount should be 3", 3, habits[0].todayCount)
            assertTrue("Should be completed with count 3 >= target 3", habits[0].completedToday)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun todayProgress_countsCheckInHabitAsCompletedWithAnyCompletion() = runTest {
        viewModel.todayProgress.test {
            // Skip initial emission
            awaitItem()

            // Create a check-in habit
            val habitId = repository.createHabit(
                name = "Check-in Habit",
                description = "",
                habitType = HabitType.CHECK_IN,
                iconResId = 1,
                colorHex = "#2196F3",
                schedule = HabitSchedule.Daily,
                targetValue = 1
            )

            // Initial progress: 0 completed, 1 total
            var progress = awaitItem()
            assertEquals("Completed should be 0 initially", 0, progress.first)
            assertEquals("Total should be 1", 1, progress.second)

            // Log 1 completion for check-in habit
            repository.logCompletion(context, habitId, 1)

            progress = awaitItem()
            assertEquals("Completed should be 1 after logging", 1, progress.first)
            assertEquals("Total should be 1", 1, progress.second)
        }
    }

    @Test
    fun habitsWithStats_includesTodayCount() = runTest {
        viewModel.habitsWithStats.test {
            // Skip initial empty emission
            awaitItem()

            // Create a counting habit
            val habitId = repository.createHabit(
                name = "Counting Habit",
                description = "",
                habitType = HabitType.COUNTING,
                iconResId = 1,
                colorHex = "#2196F3",
                schedule = HabitSchedule.Daily,
                targetValue = 5
            )

            // Wait for habit to be emitted
            var habits = awaitItem()
            assertEquals("Initial todayCount should be 0", 0, habits[0].todayCount)

            // Log 3 completions
            repository.logCompletion(context, habitId, 1)
            repository.logCompletion(context, habitId, 1)
            repository.logCompletion(context, habitId, 1)

            // Verify todayCount is 3
            do {
                habits = awaitItem()
            } while (habits[0].todayCount < 3)
            assertEquals("todayCount should be 3 after 3 completions", 3, habits[0].todayCount)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun activeHabitsSortedFirst() = runTest {
        viewModel.habitsWithStats.test {
            // Skip initial empty emission
            awaitItem()

            // Create an inactive habit first
            habitDao.insert(
                com.dayforge.data.local.entity.HabitEntity(
                    name = "Inactive Habit",
                    description = "",
                    habitType = HabitType.CHECK_IN,
                    iconResId = 1,
                    colorHex = "#FF0000",
                    schedule = HabitSchedule.Daily,
                    targetValue = 1,
                    isActive = false
                )
            )

            awaitItem()

            // Create an active habit after
            habitDao.insert(
                com.dayforge.data.local.entity.HabitEntity(
                    name = "Active Habit",
                    description = "",
                    habitType = HabitType.CHECK_IN,
                    iconResId = 1,
                    colorHex = "#00FF00",
                    schedule = HabitSchedule.Daily,
                    targetValue = 1,
                    isActive = true
                )
            )

            val habits = awaitItem()
            assertEquals("Should have two habits", 2, habits.size)
            assertTrue("First habit should be active", habits[0].habit.isActive)
            assertFalse("Second habit should be inactive", habits[1].habit.isActive)
            assertEquals("Active habit should be first", "Active Habit", habits[0].habit.name)
            assertEquals("Inactive habit should be last", "Inactive Habit", habits[1].habit.name)
        }
    }

    @Test
    fun pendingMetricChange_recomputesCheckableTimerVisibility() = runTest {
        filterModeFlow.value = FilterMode.CHECKABLE.value

        viewModel.habitsWithStats.test {
            assertTrue(awaitItem().isEmpty())

            val habitId = repository.createHabit(
                name = "Timer Habit",
                description = "",
                habitType = HabitType.TIMER,
                iconResId = 1,
                colorHex = "#2196F3",
                schedule = HabitSchedule.Daily,
                targetValue = 1
            )
            assertEquals(listOf(habitId), awaitItem().map { it.habit.id })

            val now = System.currentTimeMillis()
            timeLogDao.insert(
                TimeLogEntity(
                    habitId = habitId,
                    startTime = now - 60_000,
                    endTime = now,
                    durationSeconds = 60,
                    date = DateTimeUtils.startOfDayMillis()
                )
            )
            assertTrue(awaitItem().isEmpty())

            pendingMetricHabitsFlow.value = setOf(habitId)
            assertEquals(listOf(habitId), awaitItem().map { it.habit.id })
        }
    }

    @Test
    fun goalAndReactivationDialogs_preserveLifecycleState() = runTest {
        viewModel.habitsWithStats.test {
            awaitItem()
            val habitId = repository.createHabit(
                name = "Target habit",
                description = "",
                habitType = HabitType.CHECK_IN,
                iconResId = 1,
                colorHex = "#2196F3",
                schedule = HabitSchedule.Daily,
                targetValue = 1,
                targetCycles = 1
            )
            while (awaitItem().none { it.habit.id == habitId }) {
                // Wait until the lazily shared dashboard state contains the new habit.
            }

            viewModel.checkIn(habitId)
            awaitGoalDialogVisibility(visible = true)
            assertEquals(habitId, viewModel.goalHabitId.value)
            assertEquals(1, viewModel.goalProgress.value)
            assertEquals(1, viewModel.goalTarget.value)

            // The real dialog disables actions until the originating check-in has finished.
            awaitCondition { habitId !in viewModel.busyHabitIds.value }
            viewModel.dismissGoalDialog()
            awaitGoalDialogVisibility(visible = false)
            assertEquals(FailMode.LOOSE, repository.getHabitById(habitId)?.failMode)

            awaitCondition { habitId !in viewModel.busyHabitIds.value }
            viewModel.showReactivationDialog(habitId)
            viewModel.showReactivationDialog.first { it }
            assertTrue(viewModel.showReactivationDialog.value)
            assertEquals(habitId, viewModel.reactivationHabitId.value)
            assertEquals("Target habit", viewModel.reactivationHabitName.value)

            viewModel.dismissReactivationDialog()
            assertFalse(viewModel.showReactivationDialog.value)
            assertNull(viewModel.reactivationHabitId.value)
            assertEquals("", viewModel.reactivationHabitName.value)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun temporaryTaskWithoutPromptMetrics_isDeletedAfterCheckIn() = runTest {
        viewModel.habitsWithStats.test {
            awaitItem()
            val habitId = createTemporaryTask()
            while (awaitItem().none { it.habit.id == habitId }) {
                // Wait until the task is visible before invoking the ViewModel action.
            }

            viewModel.checkIn(habitId)
            withContext(Dispatchers.Default.limitedParallelism(1)) {
                withTimeout(5_000) {
                    while (repository.getHabitById(habitId) != null) {
                        delay(10)
                    }
                }
            }

            assertNull(repository.getHabitById(habitId))
            assertFalse(viewModel.showGoalDialog.value)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun temporaryTaskWithPromptMetric_isKeptForMetricDialog() = runTest {
        viewModel.habitsWithStats.test {
            awaitItem()
            val metricId = metricDao.insert(
                MetricEntity(
                    name = "Weight",
                    unit = "kg",
                    decimalPlaces = 1,
                    iconResId = 1,
                    colorHex = "#4CAF50"
                )
            )
            val habitId = createTemporaryTask(selectedMetricIds = setOf(metricId))
            while (awaitItem().none { it.habit.id == habitId }) {
                // Wait until the task is visible before invoking the ViewModel action.
            }

            viewModel.checkIn(habitId)
            val prompt = withContext(Dispatchers.Default.limitedParallelism(1)) {
                withTimeout(5_000) {
                    viewModel.postCheckInState.first { it?.habitId == habitId }
                }
            }

            assertTrue(prompt?.isTempTask == true)
            assertNotNull(repository.getHabitById(habitId))
            assertFalse(viewModel.showGoalDialog.value)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun deleteLeafHabit_removesImmediatelyWithoutDialog() = runTest {
        val habitId = repository.createHabit(
            name = "Leaf habit",
            description = "",
            habitType = HabitType.CHECK_IN,
            iconResId = 1,
            colorHex = "#2196F3",
            schedule = HabitSchedule.Daily
        )
        val habit = requireNotNull(repository.getHabitById(habitId))

        viewModel.deleteHabit(habit)
        awaitCondition { repository.getHabitById(habitId) == null }

        assertNull(viewModel.showChildrenDialog.value)
    }

    @Test
    fun deleteParentKeepChildren_orphansChildAndClearsDialog() = runTest {
        val parentUuid = "parent-keep"
        val parentId = createDeletionHabit("Parent", predefinedUuid = parentUuid, habitType = HabitType.GOAL)
        val childId = createDeletionHabit("Child", parentHabitId = parentUuid)
        val parent = requireNotNull(repository.getHabitById(parentId))

        viewModel.deleteHabit(parent)
        val pending = awaitDeleteDialog(parentId)
        assertEquals(1, pending.childCount)

        viewModel.deleteHabitKeepChildren()
        awaitCondition {
            repository.getHabitById(parentId) == null &&
                repository.getHabitById(childId)?.parentHabitId == null &&
                viewModel.showChildrenDialog.value == null
        }

        assertNull(viewModel.showChildrenDialog.value)
    }

    @Test
    fun deleteParentWithChildren_removesDescendantsAndClearsDialog() = runTest {
        val parentUuid = "parent-cascade"
        val childUuid = "child-cascade"
        val parentId = createDeletionHabit("Parent", predefinedUuid = parentUuid, habitType = HabitType.GOAL)
        val childId = createDeletionHabit(
            "Child",
            predefinedUuid = childUuid,
            parentHabitId = parentUuid
        )
        val secondChildId = createDeletionHabit("Second child", parentHabitId = parentUuid)
        val parent = requireNotNull(repository.getHabitById(parentId))

        viewModel.deleteHabit(parent)
        val pending = awaitDeleteDialog(parentId)
        assertEquals(2, pending.childCount)

        viewModel.deleteHabitWithChildren()
        awaitCondition {
            repository.getHabitById(parentId) == null &&
                repository.getHabitById(childId) == null &&
                repository.getHabitById(secondChildId) == null &&
                viewModel.showChildrenDialog.value == null
        }

        assertNull(viewModel.showChildrenDialog.value)
    }

    private suspend fun createTemporaryTask(selectedMetricIds: Set<Long> = emptySet()): Long =
        repository.createHabit(
            name = "Temporary task",
            description = "",
            habitType = HabitType.CHECK_IN,
            iconResId = 53,
            colorHex = "#2196F3",
            schedule = HabitSchedule.Daily,
            targetValue = 1,
            targetCycles = 1,
            failMode = FailMode.LOOSE,
            selectedMetricIds = selectedMetricIds
        )

    private suspend fun createDeletionHabit(
        name: String,
        predefinedUuid: String? = null,
        parentHabitId: String? = null,
        habitType: HabitType = HabitType.CHECK_IN
    ): Long = repository.createHabit(
        name = name,
        description = "",
        habitType = habitType,
        iconResId = 1,
        colorHex = "#2196F3",
        schedule = HabitSchedule.Daily,
        predefinedUuid = predefinedUuid,
        parentHabitId = parentHabitId
    )

    private suspend fun awaitDeleteDialog(habitId: Long) =
        withContext(Dispatchers.Default.limitedParallelism(1)) {
            withTimeout(5_000) {
                requireNotNull(viewModel.showChildrenDialog.first { it?.habit?.id == habitId })
            }
        }

    private suspend fun awaitCondition(condition: suspend () -> Boolean) {
        withContext(Dispatchers.Default.limitedParallelism(1)) {
            withTimeout(5_000) {
                while (!condition()) delay(10)
            }
        }
    }

    private suspend fun awaitGoalDialogVisibility(visible: Boolean) {
        withContext(Dispatchers.Default.limitedParallelism(1)) {
            withTimeout(5_000) {
                viewModel.showGoalDialog.first { it == visible }
            }
        }
    }
}
