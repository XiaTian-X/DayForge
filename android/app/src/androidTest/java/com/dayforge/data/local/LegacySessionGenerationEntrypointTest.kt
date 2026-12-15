package com.dayforge.data.local

import android.content.Context
import android.net.ConnectivityManager
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.*
import androidx.room.RoomDatabase
import androidx.room.withTransaction
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.work.ListenableWorker.Result
import androidx.work.WorkerParameters
import com.dayforge.MainActivity
import com.dayforge.R
import com.dayforge.data.appearance.AccountIconHttp
import com.dayforge.data.appearance.MaterialSocketServer
import com.dayforge.data.repository.EmptyFirstReleaseJourneyPeer
import com.dayforge.data.local.entity.HabitEntity
import com.dayforge.data.model.HabitSchedule
import com.dayforge.data.model.HabitType
import com.dayforge.di.DatabaseModule
import com.dayforge.di.WidgetEntryPoint
import com.dayforge.domain.appearance.DeviceThemeMode
import com.dayforge.domain.service.AccountIconController
import com.dayforge.domain.service.AccountIconTransferService
import com.dayforge.domain.service.DeviceCalendar
import com.dayforge.domain.service.DeviceThemeController
import com.dayforge.domain.service.IconMaterialOutcome
import com.dayforge.domain.service.ReplicaPresentationState
import com.dayforge.reminder.HabitReminderController
import com.dayforge.reminder.ReminderDetailRequest
import com.dayforge.reminder.reminderScope
import com.dayforge.sync.AccountIconWorker
import com.dayforge.sync.AccountIconWorkerAccess
import com.dayforge.sync.AutoSyncWorker
import com.dayforge.widget.WidgetUpdateWorker
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.android.testing.HiltAndroidRule
import dagger.hilt.android.testing.HiltAndroidTest
import dagger.hilt.android.testing.UninstallModules
import dagger.hilt.components.SingletonComponent
import io.mockk.*
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout
import org.junit.rules.TestRule
import org.junit.runner.Description
import org.junit.runners.model.Statement
import org.junit.runner.RunWith

/** Actual production Host, default AutoSync/Widget worker dependencies and Activity control UI.
 * Material service is a counted terminal collaborator only; this class claims no material HTTP. */
@HiltAndroidTest @UninstallModules(DatabaseModule::class) @RunWith(AndroidJUnit4::class)
class LegacySessionGenerationEntrypointTest {
    @get:Rule(order = 0) val timeout: Timeout = Timeout.seconds(150)
    @get:Rule(order = 2) internal val preferences = LegacySessionHostPreferences()
    private val coldSchemaRead = CompletableDeferred<Unit>()
    private val releaseColdSchema = CountDownLatch(1)

    /** Covers setup, Activities, service cancellation, original Host drain and preferences.
     * A failed owner drain keeps isolation in place and blocks following fixture cleanup. */
    @get:Rule(order = 1) val widgets = TestRule { base: Statement, description: Description -> object : Statement() {
        override fun evaluate() {
            // Install the inline Room observer before the inner epoch rule captures its configuration.
            // The other methods retain their original, unwrapped database configuration.
            if (description.methodName == "currentLoginThemeChangeRecoversOnlyAfterExplicitActivityRetry") {
                epochs.queryCallback = object : RoomDatabase.QueryCallback {
                    override fun onQuery(sqlQuery: String, bindArgs: List<Any?>) {
                        if (sqlQuery.startsWith("SELECT type,CASE WHEN length(CAST(name AS BLOB))<=256") &&
                            coldSchemaRead.complete(Unit)) {
                            check(releaseColdSchema.await(45, TimeUnit.SECONDS)) { "Cold schema read was never released" }
                        }
                    }
                }
            }
            var failure: Throwable? = null
            mockkObject(com.dayforge.widget.WidgetRefreshScheduler)
            every { com.dayforge.widget.WidgetRefreshScheduler.request(any()) } returns null
            try { base.evaluate() } catch (error: Throwable) { failure = error }
            try {
                preferences.requireCleanupCompleted()
                unmockkObject(com.dayforge.widget.WidgetRefreshScheduler)
            } catch (error: Throwable) {
                preferences.preserve(error)
                failure = preserveLegacySessionMethodFailure(failure, error)
            }
            failure?.let { throw it }
        }
    } }
    @get:Rule(order = 3) val epochs = PhysicalDatabaseEpochFixture().also { preferences.bind(it) }
    @get:Rule(order = 4) val hilt = HiltAndroidRule(this)
    @get:Rule(order = 5) val compose = createEmptyComposeRule()
    @Inject lateinit var settings: PreferencesManager
    @Inject lateinit var reminders: HabitReminderController
    @Inject lateinit var themes: DeviceThemeController
    @Inject lateinit var sync: javax.inject.Provider<com.dayforge.domain.service.SyncManager>
    private val app get() = InstrumentationRegistry.getInstrumentation().targetContext
    private var activity: ActivityScenario<MainActivity>? = null
    private var timerActivity: ActivityScenario<androidx.activity.ComponentActivity>? = null
    private var timerServiceOwned = false
    private var consumersClosed = false
    private var consumerCleanupFailure: Throwable? = null
    init {
        val original = epochs.beforeCleanup
        epochs.beforeCleanup = { original?.invoke(); closeConsumers() }
    }
    private val generationKey = stringPreferencesKey("auth_session_generation")
    private suspend fun generation() = preferences.store.data.first()[generationKey]
    @Before fun start() { hilt.inject(); epochs.connect() }
    @After fun finish() = closeConsumers()
    private fun preparedTest(block: suspend CoroutineScope.() -> Unit) = preferences.ownedTest {
        withTimeout(45_000) { themes.current() }
        assertEquals(0, epochs.realRoomCreates); assertNull(generation())
        preferences.store.committedChanges.set(0)
        block()
    }

    private fun startOwnedTimer(intent: android.content.Intent) {
        timerServiceOwned = true // Set before the actual platform call, including a lost return.
        app.startService(intent)
    }
    private suspend fun awaitTimerServiceGone(limit: Long) = withTimeout(limit) {
        while (true) {
            val descriptor = InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand(
                "dumpsys activity services ${app.packageName}/com.dayforge.domain.service.TimerService")
            val dump = android.os.ParcelFileDescriptor.AutoCloseInputStream(descriptor).bufferedReader().use { it.readText() }
            if (!dump.contains("ServiceRecord{")) break
            delay(50)
        }
    }
    private fun closeConsumers() = runBlocking<Unit> {
        consumerCleanupFailure?.let { throw it }
        if (consumersClosed) return@runBlocking
        var failure: Throwable? = null
        suspend fun finishOne(block: suspend () -> Unit) {
            try { block() } catch (error: Throwable) {
                if (failure == null) failure = error else if (failure !== error) failure!!.addSuppressed(error)
            }
        }
        finishOne { preferences.drainMethod() }
        finishOne {
            if (timerServiceOwned) {
                app.stopService(android.content.Intent(app, com.dayforge.domain.service.TimerService::class.java))
                awaitTimerServiceGone(5_000)
            }
        }
        // Independent disposal attempts: a service/drain failure cannot skip either Activity.
        finishOne { activity?.close(); activity = null }
        finishOne { timerActivity?.close(); timerActivity = null }
        finishOne { InstrumentationRegistry.getInstrumentation().waitForIdleSync() }
        // Ready/current did not end its eager DataStore consumer. Join the same injected
        // owned scope before the original Host/preferences actor disposal can proceed.
        finishOne { if (::themes.isInitialized) withTimeout(5_000) { themes.close() } }
        failure?.let {
            consumerCleanupFailure = it
            preferences.preserve(it)
            throw it
        }
        // Keep scheduler isolation through the following original tokens/Host drain as well.
        every { com.dayforge.widget.WidgetRefreshScheduler.request(any()) } returns null
        consumersClosed = true
    }
    private fun failOnce() { preferences.store.observeNextGenerationChange(afterTransform = { throw IOException("synthetic local preparation failure") }) }
    private suspend fun control() = epochs.host.withGraph(DatabaseRuntimeHost.Work.CONTROL) { it }

    private fun awaitLoginText(id: Int) = compose.waitUntil(45_000) {
        compose.onAllNodesWithText(app.getString(id)).fetchSemanticsNodes().isNotEmpty()
    }
    private fun submitFixtureCredentials() {
        compose.onNodeWithText(app.getString(R.string.login_username)).performScrollTo().performTextReplacement("member")
        compose.onNodeWithText(app.getString(R.string.login_password_label)).performScrollTo().performTextReplacement("TestPassword123!")
        compose.onNode(hasText(app.getString(R.string.login_button)) and hasClickAction()).performScrollTo().performClick()
    }

    @Test fun firstLoginSurvivesRevocationOfTheGuestDisplayAndKeepsTheInitialSyncChoice() = preparedTest {
        epochs.sessions.exclusive { epochs.tokens.clearTokens() }
        val user = legacyGenerationId(71)
        val instance = legacyGenerationId(72)
        val peer = EmptyFirstReleaseJourneyPeer(user, instance, legacyGenerationId(73))
        val panel = app.getString(R.string.count_recovery_open)
        val retained = peer.server.use { server ->
            activity = ActivityScenario.launch(MainActivity::class.java)
            awaitLoginText(R.string.login_formal_server_id)
            compose.onNodeWithText(app.getString(R.string.login_formal_server_id)).performScrollTo().performTextReplacement(instance)
            compose.onNodeWithText(app.getString(R.string.login_server_address_label)).performScrollTo()
                .performTextReplacement("127.0.0.1:${server.origin.port}")
            val original = requireNotNull(epochs.tokens.capturePersonalDisplayStamp())
            val release = CompletableDeferred<Unit>()
            val observer = object : PersonalDataDisplayMemory.Listener {
                val revoked = CompletableDeferred<Unit>()
                override fun transition(blocked: Boolean) {
                    if (blocked && server.requests.any { it.path == "/api/v2/auth/login" } && !revoked.isCompleted) {
                        // Hold the next real preference edit while the original guest display is revoked.
                        check(preferences.store.beforeTransform.compareAndSet(null) { release.await() })
                        revoked.complete(Unit)
                    }
                }
            }
            epochs.tokens.registerPersonalDisplay(observer)
            try {
                submitFixtureCredentials()
                compose.waitUntil(45_000) { compose.onAllNodesWithTag("confirm-device-registration").fetchSemanticsNodes().size == 1 }
                assertTrue(epochs.tokens.isCurrentPersonalDisplayStamp(original))
                assertNull(epochs.tokens.authenticationSnapshot())
                assertNull(epochs.tokens.syncDeviceId.first())
                assertFalse(observer.revoked.isCompleted)
                assertEquals(1, server.requests.count { it.path == "/api/v2/auth/login" })
                assertTrue(server.requests.none { it.path == "/api/v2/devices/register" || it.path.startsWith("/api/v2/sync/") })
                compose.onNodeWithTag("confirm-device-registration").performClick()
                withTimeout(45_000) { observer.revoked.await() }
                compose.runOnIdle { assertFalse(epochs.tokens.isCurrentPersonalDisplayStamp(original)) }
            } finally { release.complete(Unit) }

            waitForRecoveryPanel(panel)
            val firstSession = requireNotNull(epochs.tokens.authenticationSnapshot()).session
            assertEquals(user, firstSession.userId)
            assertEquals(user, epochs.tokens.syncAccountId.first())
            assertNotNull(epochs.tokens.syncDeviceId.first())
            val graph = control()
            assertTrue(graph.businessSyncRepository.firstReleaseReplicaReady(firstSession))
            assertEquals(1, graph.database.nextSyncStateDao().rows().single().challengeContract)
            val paths = server.requests.map { it.path }
            assertEquals(1, paths.count { it == "/api/v2/devices/register" })
            assertEquals(1, paths.count { it == "/api/v2/sync/rounds/bootstrap" })
            assertTrue(paths.indexOf("/api/v2/devices/register") < paths.indexOf("/api/v2/sync/rounds/bootstrap"))
            assertTrue(observer.revoked.isCompleted)
            compose.onNodeWithText(panel).assertIsDisplayed().performClick()
            compose.onNodeWithText(app.getString(R.string.count_recovery_explanation)).assertIsDisplayed()
            compose.onNodeWithText(app.getString(R.string.count_recovery_close)).performClick()
            compose.onNodeWithText(app.getString(R.string.count_recovery_explanation)).assertDoesNotExist()
            compose.onNodeWithText(panel).assertIsDisplayed()

            assertEquals(1, server.requests.count { it.path == "/api/v2/auth/login" })
            activity?.close()
            activity = null
            requireNotNull(epochs.tokens.authenticationSnapshot()).session
        }
        // The TLS listener is closed before this Activity starts.
        activity = ActivityScenario.launch(MainActivity::class.java)
        waitForRecoveryPanel(panel)
        compose.onNodeWithText(app.getString(R.string.login_username)).assertDoesNotExist()
        compose.onNodeWithText(app.getString(R.string.login_sync_data_title)).assertDoesNotExist()
        assertEquals(retained, requireNotNull(epochs.tokens.authenticationSnapshot()).session)
    }

    @Test fun establishedFormalAccountMayDeferSyncWithoutChangingItsRegisteredReplicaOrCalendarContract() = preparedTest {
        val peer = EmptyFirstReleaseJourneyPeer(legacyGenerationId(71), legacyGenerationId(72), legacyGenerationId(73))
        val panel = app.getString(R.string.count_recovery_open)
        val calendarKey = longPreferencesKey("last_seen_date")
        peer.server.use { server ->
            epochs.loginAt(peer)
            epochs.confirmPeer(sync.get())
            val source = requireNotNull(epochs.tokens.authenticationSnapshot()).session
            assertTrue(control().businessSyncRepository.firstReleaseReplicaReady(source))
            // Reauthenticate the already prepared replica. The dashboard's next calendar write
            // must be the only preference change after choosing to defer synchronization.
            epochs.sessions.exclusive { epochs.tokens.clearAuthenticationTokens() }
            preferences.store.edit { it.remove(calendarKey) }
            activity = ActivityScenario.launch(MainActivity::class.java)
            awaitLoginText(R.string.login_username)
            submitFixtureCredentials()
            awaitLoginText(R.string.login_sync_data_title)
            compose.onNodeWithText(app.getString(R.string.login_sync_button)).assertIsDisplayed()
            assertNull(preferences.store.data.first()[calendarKey])
            val before = preferences.store.data.first()
            val changesBefore = preferences.store.committedChanges.get()
            compose.onNodeWithText(app.getString(R.string.login_skip)).performClick()
            waitForRecoveryPanel(panel)
            val today = settings.calendar.changes.value.date.toEpochDay()
            val last = withTimeout(45_000) {
                while (preferences.store.committedChanges.get() == changesBefore) delay(10)
                preferences.store.data.first { it[calendarKey] == today }
            }
            assertEquals(before.asMap(), last.asMap().filterKeys { it != calendarKey })
            assertEquals(1, preferences.store.committedChanges.get() - changesBefore)
            assertEquals(2, server.requests.count { it.path == "/api/v2/auth/login" })
            assertEquals(1, server.requests.count { it.path == "/api/v2/devices/register" })
            assertEquals(1, server.requests.count { it.path == "/api/v2/sync/rounds/bootstrap" })
            activity?.close()
            activity = null
        }
    }

    @Test fun actualDefaultAutoSyncWorkerCannotTreatLocalPreparationFailureAsNetworkRetryOrSuccess() = preparedTest {
        MaterialSocketServer { _, _ -> error("Preparation failure must not open a network request") }.use { server ->
            settings.setServerUrl(server.origin.toString())
            failOnce()
            assertEquals(Result.failure(), AutoSyncWorker(app, mockk<WorkerParameters>(relaxed = true)).doWork())
            assertTrue(epochs.host.sessionPreparation.value is SessionPreparationState.RetryableFailure)
            assertNull(generation()); assertTrue(server.requests.isEmpty())
            assertEquals(Result.failure(), AutoSyncWorker(app, mockk<WorkerParameters>(relaxed = true)).doWork())
            assertTrue(server.requests.isEmpty()); control()
        }
    }

    @Test fun realIconWorkerEntryNeverInitializesMaterialRuntimeFromFailedControlOrNestedControl() = preparedTest {
        failOnce(); control()
        val materials = AtomicInteger()
        val dependencies = object : AccountIconWorker.Dependencies {
            override fun iconWorkerAccess() = AccountIconWorkerAccess(epochs.host)
            override fun materials(): AccountIconTransferService {
                materials.incrementAndGet(); error("Material provider must remain unopened")
            }
        }
        val worker = AccountIconWorker(app, mockk<WorkerParameters>(relaxed = true)) { AccountIconWorker.synchronize(dependencies) }
        assertEquals(Result.failure(androidx.work.workDataOf(AccountIconWorker.STATUS to "ATTENTION")), worker.doWork())
        epochs.host.withGraph(DatabaseRuntimeHost.Work.CONTROL) {
            assertEquals(IconMaterialOutcome.ATTENTION, AccountIconWorker.synchronize(dependencies))
        }
        assertEquals(0, materials.get()); assertNull(generation())
    }

    @Test fun defaultWidgetWorkerAndReminderEntryCannotRunOrdinaryWorkWhilePreparationFailed() = preparedTest {
        failOnce(); control()
        clearMocks(com.dayforge.widget.WidgetRefreshScheduler, answers = false)
        every { com.dayforge.widget.WidgetRefreshScheduler.request(any()) } answers { error("Unprepared worker cannot enqueue") }
        assertEquals(Result.failure(), WidgetUpdateWorker(app, mockk<WorkerParameters>(relaxed = true)).doWork())
        verify(exactly = 0) { com.dayforge.widget.WidgetRefreshScheduler.request(any()) }
        assertTrue(runCatching { WidgetEntryPoint.withGraph(app) { fail("Widget body must not run") } }.exceptionOrNull() is
            DatabaseRuntimeHost.SessionPreparationUnavailable)
        assertTrue(runCatching { reminders.rescheduleAll() }.exceptionOrNull() is DatabaseRuntimeHost.SessionPreparationUnavailable)
        assertNull(generation()); control()
    }

    @Test fun foregroundWidgetMaterialAndReminderConcurrentFirstEntriesShareOnePersistentGeneration() = preparedTest {
        // Only the terminal material collaborator is signed out. The four entries still
        // compete for the original on-disk legacy account and its first preparation.
        val materialTokens = TokenManager(object : DataStore<Preferences> {
            override val data = flowOf(emptyPreferences())
            override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences =
                throw AssertionError("Inactive material credentials must not change")
        })
        val material = AccountIconTransferService(
            AccountIconController({ throw AssertionError("Inactive material opened its storage") }, materialTokens),
            AccountIconHttp(OkHttpClient.Builder().addInterceptor {
                throw AssertionError("Inactive material attempted HTTP")
            }.build(), materialTokens, "http://127.0.0.1/".toHttpUrl())
        )
        val materialEntries = AtomicInteger()
        val captures = java.util.concurrent.CopyOnWriteArrayList<String>()
        coroutineScope {
            listOf(
                async(Dispatchers.IO) { epochs.host.withGraph { captures += requireNotNull(generation()) } },
                async(Dispatchers.IO) { WidgetEntryPoint.withGraph(app) { captures += requireNotNull(generation()) } },
                async(Dispatchers.IO) {
                    val result = AccountIconWorkerAccess(epochs.host).synchronize {
                        materialEntries.incrementAndGet()
                        material
                    }
                    assertEquals(IconMaterialOutcome.INACTIVE, result)
                    captures += requireNotNull(generation())
                },
                async(Dispatchers.IO) { reminders.rescheduleAll(); captures += requireNotNull(generation()) }
            ).awaitAll()
        }
        assertEquals(4, captures.size); assertEquals(1, captures.toSet().size)
        assertEquals(1, preferences.store.committedChanges.get()); assertEquals(1, epochs.realRoomCreates)
        assertEquals(captures.singleOrNull() ?: captures.first(), generation())
        assertEquals(1, materialEntries.get())
        epochs.current { graph ->
            assertEquals(0, graph.database.completionDao().countAll())
            assertTrue(graph.database.syncOutboxDao().getAll().isEmpty())
        }
    }

    @Test fun oldRealReminderScopeCannotNavigateAfterMigrationAndNewCaptureUsesCurrentScope() = preparedTest {
        val old = requireNotNull(epochs.tokens.localFactAccess()).session
        assertEquals("legacy", old.authentication.generation)
        epochs.host.withGraph { }
        val row = HabitEntity(name = "Reminder after preparation", habitType = HabitType.CHECK_IN,
            iconResId = 1, colorHex = "#123456", schedule = HabitSchedule.Daily, uuid = legacyGenerationId(80))
        val id = epochs.current { it.habitDao.insert(row) }
        val stale = ReminderDetailRequest(id, row.uuid, reminderScope(old))
        var navigations = 0
        assertFalse(reminders.openDetailSelection(stale) { navigations++ })
        val current = requireNotNull(epochs.tokens.localFactAccess()).session
        assertNotEquals(reminderScope(old), reminderScope(current))
        assertTrue(reminders.openDetailSelection(stale.copy(scope = reminderScope(current))) {
            assertEquals(id, it.id); assertEquals(row.uuid, it.uuid); navigations++
        })
        assertEquals(1, navigations); epochs.current { assertEquals(0, it.database.completionDao().countAll()) }
    }

    @Test fun actualReminderReceiverFirstEntryPreparesThenRejectsItsOldGenerationWake() = preparedTest {
        val old = requireNotNull(epochs.tokens.localFactAccess()).session
        val date = java.time.LocalDate.now(java.time.ZoneId.of("Asia/Shanghai"))
        val zone = java.time.ZoneId.of("Asia/Shanghai")
        val intent = com.dayforge.reminder.AndroidReminderAlarms.alarmIntent(app, 1).apply {
            putExtra("habitUuid", legacyGenerationId(81)); putExtra("scope", reminderScope(old))
            putExtra("stamp", "old-claim"); putExtra("date", date.toString()); putExtra("zone", zone.id)
            putExtra("minute", -1); putExtra("trigger", date.atStartOfDay(zone).toInstant().toEpochMilli())
            putExtra("firstSlot", -1); putExtra("lastSlot", -1)
        }
        assertNotNull(com.dayforge.reminder.AndroidReminderAlarms.decode(intent))
        val finished = CompletableDeferred<Unit>()
        val receiver = spyk(com.dayforge.reminder.HabitReminderReceiver())
        val pending = mockk<android.content.BroadcastReceiver.PendingResult>()
        every { receiver.goAsync() } returns pending
        every { pending.finish() } answers { finished.complete(Unit); Unit }
        withContext(Dispatchers.Main) { receiver.onReceive(app, intent) }
        withTimeout(45_000) { finished.await() }
        assertNotNull(generation()); assertNotEquals("legacy", generation())
        assertEquals(1, preferences.store.committedChanges.get())
        epochs.current { graph ->
            assertEquals(0, graph.database.completionDao().countAll())
            assertTrue(graph.database.syncOutboxDao().getAll().isEmpty())
        }
        verify(exactly = 1) { pending.finish() }
    }

    private fun waitForRecoveryPanel(recoveryLabel: String) {
        var recoveryMatches = 0
        try {
            compose.waitUntil(45_000) {
                recoveryMatches = compose.onAllNodesWithText(recoveryLabel).fetchSemanticsNodes().size
                recoveryMatches == 1
            }
        } catch (timeout: ComposeTimeoutException) {
            // Preserve the original deadline and exception. Report only screen states/counts.
            timeout.addSuppressed(AssertionError("Recovery label matches on last poll: $recoveryMatches"))
            try {
                val labels = mutableMapOf<String, String>()
                requireNotNull(activity).onActivity { screen ->
                    val replica = screen.replicaPresentation.state.value
                    val permit = (replica as? ReplicaPresentationState.Open)?.permit
                    val problem = (replica as? ReplicaPresentationState.Pending)?.check?.problem
                    val session = epochs.host.sessionPreparation.value
                    val sameLabel = screen.getString(R.string.count_recovery_open) == recoveryLabel
                    timeout.addSuppressed(AssertionError(
                        "session=${session.javaClass.simpleName}, replica=${replica.javaClass.simpleName}, " +
                            "problem=$problem, canRender=${permit?.canRender()}, theme=${themes.state.value.javaClass.simpleName}, " +
                            "activityLabelMatches=$sameLabel"
                    ))
                    labels["login"] = screen.getString(R.string.login_username)
                    labels["mainTab"] = screen.getString(R.string.dashboard_tab_habits)
                    labels["replicaGate"] = screen.getString(R.string.replica_display_title)
                    labels["recovery"] = screen.getString(R.string.count_recovery_open)
                }
                val matches = labels.mapValues { (_, text) ->
                    compose.onAllNodesWithText(text).fetchSemanticsNodes().size
                }
                timeout.addSuppressed(AssertionError("Screen label counts: $matches"))
            } catch (diagnostic: Exception) {
                timeout.addSuppressed(diagnostic)
            }
            throw timeout
        }
    }

    @Test fun actualActivityShowsPreparationFailureAndExplicitRetryWithoutSubmittingBusiness() = preparedTest {
        val preferencesBefore = preferences.store.data.first()
        val lastSeenDateKey = longPreferencesKey("last_seen_date")
        assertNull(generation()); assertNull(preferencesBefore[lastSeenDateKey])
        val generationTransforms = AtomicInteger()
        val persisted = java.util.concurrent.atomic.AtomicReference<Pair<Preferences, Int>>()
        failOnce()
        activity = ActivityScenario.launch(MainActivity::class.java)
        compose.waitUntil(45_000) { epochs.host.sessionPreparation.value is SessionPreparationState.RetryableFailure }
        compose.onNodeWithTag("session-preparation").assertIsDisplayed()
        assertEquals(preferencesBefore, preferences.store.data.first())
        assertEquals(0, preferences.store.committedChanges.get())
        preferences.store.observeNextGenerationChange(afterTransform = {
            generationTransforms.incrementAndGet()
        }, afterPersistence = {
            // Actual delegate END has returned, but Host has not published Satisfied yet.
            // Capture only; all assertions stay on the owned JUnit coroutine.
            persisted.set(preferences.store.data.first() to preferences.store.committedChanges.get())
        })
        compose.onNodeWithTag("session-preparation-retry").performClick()
        compose.waitUntil(45_000) { epochs.host.sessionPreparation.value is SessionPreparationState.Satisfied }
        val (generationPreferences, generationCommits) = requireNotNull(persisted.get())
        val createdGeneration = requireNotNull(generationPreferences[generationKey])
        assertTrue(com.dayforge.domain.model.isContractUuid(createdGeneration))
        assertEquals(1, generationTransforms.get()); assertEquals(1, generationCommits)
        assertEquals(preferencesBefore.asMap(), generationPreferences.asMap().filterKeys { it != generationKey })
        assertNull(generationPreferences[lastSeenDateKey])
        compose.onNodeWithTag("session-preparation").assertDoesNotExist()
        // Preparation preserves the legacy generation but cannot grant a formal account a business screen.
        compose.waitUntil(45_000) { compose.onAllNodesWithText(app.getString(R.string.login_username)).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText(app.getString(R.string.count_recovery_open)).assertDoesNotExist()
        val graph = control()
        assertEquals(0, graph.database.completionDao().countAll())
        assertTrue(graph.database.syncOutboxDao().getAll().isEmpty())
        assertNull(settings.trustedServer.first())
        assertEquals(generationPreferences, preferences.store.data.first())
        assertNull(preferences.store.data.first()[lastSeenDateKey])
        assertEquals(createdGeneration, generation())
        assertEquals(1, generationTransforms.get())
        assertEquals(generationCommits, preferences.store.committedChanges.get())
    }

    @Test fun currentLoginThemeChangeRecoversOnlyAfterExplicitActivityRetry() = preparedTest {
        // Persist a normal current login through the real token API, without first opening Room.
        val user = legacyGenerationId(1)
        epochs.sessions.exclusive {
            epochs.tokens.saveLoginSession("synthetic-current-access", "synthetic-current-refresh", "synthetic", user, false)
        }
        val session = requireNotNull(epochs.tokens.authenticationSnapshot()).session
        assertEquals(user, session.userId)
        assertEquals(session.generation, generation())
        assertEquals(0, epochs.realRoomCreates)
        val initialPrefs = preferences.store.data.first()
        val originalTheme = themes.current().saved
        val newMode = if (originalTheme.selection.mode == DeviceThemeMode.DARK) DeviceThemeMode.LIGHT else DeviceThemeMode.DARK
        val choice = originalTheme.selection.copy(mode = newMode)

        // The first control entry opens the actual Host and binds its schema. The theme writer
        // uses the independent device store while the read is held; it never acquires the Host.
        val coldOpen = async(Dispatchers.IO) { control() }
        val committedTheme = try {
            withTimeout(45_000) {
                coldSchemaRead.await()
                themes.select(originalTheme.revision, choice).saved
            }
        } finally {
            releaseColdSchema.countDown()
        }
        coldOpen.await()
        assertEquals(originalTheme.revision + 1, committedTheme.revision)
        assertEquals(choice, committedTheme.selection)
        val themeKey = stringPreferencesKey("appearance_theme_selection_v1")
        val changedPrefs = preferences.store.data.first()
        assertTrue("Only the device theme may change during preparation",
            initialPrefs.asMap().filterKeys { it != themeKey } ==
                changedPrefs.asMap().filterKeys { it != themeKey })
        assertNotEquals(initialPrefs[themeKey], changedPrefs[themeKey])

        val refused = epochs.host.sessionPreparation.value as SessionPreparationState.RetryableFailure
        assertEquals("LEGACY_SESSION_PREPARATION_CHANGED", refused.cause.message)
        val obsolete = requireNotNull(refused.attempt.snapshot)
        assertFalse("The original attempt must retain the actual superseded input", epochs.sessions.exclusive {
            epochs.tokens.isCurrentLegacySessionPreparationWhileAccountLocked(obsolete)
        })
        suspend fun requireOriginalRefusal() {
            var entered = false
            val failure = try {
                epochs.host.withGraph(DatabaseRuntimeHost.Work.COMMAND) { entered = true }
                null
            } catch (error: DatabaseRuntimeHost.SessionPreparationUnavailable) {
                error
            }
            assertFalse("Ordinary command entered before explicit retry", entered)
            assertSame(refused, requireNotNull(failure).preparation)
        }
        suspend fun noEffects() = epochs.current { graph ->
            graph.database.withTransaction {
                assertEquals(0, graph.database.completionDao().countAll())
                assertEquals(0, graph.database.metricLogDao().countAll())
                assertEquals(0, graph.database.timeLogDao().countAll())
                assertTrue(graph.database.syncOutboxDao().getAll().isEmpty())
                graph.database.openHelper.writableDatabase.query(
                    "SELECT (SELECT COUNT(*) FROM count_command_intents), (SELECT COUNT(*) FROM count_command_status)"
                ).use { rows ->
                    assertTrue(rows.moveToFirst())
                    assertEquals(0L, rows.getLong(0))
                    assertEquals(0L, rows.getLong(1))
                }
            }
        }
        requireOriginalRefusal()
        noEffects()
        activity = ActivityScenario.launch(MainActivity::class.java)
        compose.waitUntil(45_000) {
            compose.onAllNodesWithTag("session-preparation-retry").fetchSemanticsNodes().size == 1
        }
        requireOriginalRefusal()
        compose.onNodeWithTag("session-preparation-retry").assertIsDisplayed().performClick()
        val ready = withTimeout(45_000) {
            epochs.host.sessionPreparation.first { it is SessionPreparationState.Satisfied }
        } as SessionPreparationState.Satisfied
        assertEquals(SessionPreparationDisposition.CURRENT_GENERATION, ready.disposition)
        assertNotSame(refused.attempt, ready.attempt)
        compose.waitUntil(45_000) { compose.onAllNodesWithText(app.getString(R.string.login_username)).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText(app.getString(R.string.count_recovery_open)).assertDoesNotExist()
        compose.onNodeWithTag("session-preparation").assertDoesNotExist()
        epochs.host.withGraph(DatabaseRuntimeHost.Work.COMMAND) {
            assertEquals(session, requireNotNull(epochs.tokens.authenticationSnapshot()).session)
        }
        noEffects()
        assertEquals(committedTheme, themes.current().saved)
        val calendarKey = longPreferencesKey("last_seen_date")
        val finalPrefs = preferences.store.data.first()
        assertNull(finalPrefs[calendarKey])
        assertEquals("Explicit preparation changed existing credentials or another preference", changedPrefs, finalPrefs)
    }

    @Test fun actualActivityPreparationFailureKeepsOriginalLoginAndRecoveryScreensReachable() = preparedTest {
        failOnce(); activity = ActivityScenario.launch(MainActivity::class.java)
        compose.waitUntil(45_000) { epochs.host.sessionPreparation.value is SessionPreparationState.RetryableFailure }
        compose.onNodeWithTag("session-preparation-login").performClick()
        compose.onNodeWithText(app.getString(R.string.login_username)).assertExists()
        activity!!.onActivity { it.onBackPressedDispatcher.onBackPressed() }
        compose.onNodeWithTag("session-preparation-recovery").performClick()
        compose.onNodeWithTag("replica-recovery-list").assertExists()
        assertNull(generation())
    }

    private suspend fun seedPausedTimer(): com.dayforge.data.local.entity.TimeLogEntity {
        val failed = epochs.host.sessionPreparation.value
        assertTrue(failed is SessionPreparationState.RetryableFailure)
        val preferencesBefore = preferences.store.data.first()
        assertNull(generation()); assertNull(epochs.tokens.localCoreWriteAccess())
        val pausedAt = System.currentTimeMillis(); val began = pausedAt - 2_000L
        val zone = java.time.ZoneId.of("Asia/Shanghai")
        // Test-private historical INPUT through the original atomic DAO transition storage.
        // This is not an ordinary user operation or an authorization grant under CONTROL.
        // START and PAUSE, their commands and the closed running segment all precede recovery;
        // no completed timer result, acceptance or duration allocation is manufactured.
        val original = epochs.host.withGraph(DatabaseRuntimeHost.Work.CONTROL) { current -> current.database.withTransaction {
            current.database.openHelper.writableDatabase.execSQL("UPDATE sync_control SET suppressOutbox=1 WHERE id=1")
            val habit = HabitEntity(name = "Retained paused timer", habitType = HabitType.TIMER,
                iconResId = 1, colorHex = "#123456", schedule = HabitSchedule.Daily, targetValue = 10,
                uuid = legacyGenerationId(82))
            val habitId = current.habitDao.insert(habit)
            val session = legacyGenerationId(83)
            val start = com.dayforge.data.local.entity.TimerCommandEntity(commandId = legacyGenerationId(84),
                sessionUuid = session, sequence = 1, commandType = "start", occurredAt = began,
                expectedControlGeneration = 0, activityUuid = habit.uuid, timezone = zone.id, createdAt = began)
            val row = com.dayforge.data.local.entity.TimeLogEntity(habitId = habitId, startTime = began,
                endTime = null, durationSeconds = 0, isPaused = false, pausedAt = null,
                timerNextCommandSequence = 2, timerControlGeneration = 1, timerLastCommandAt = began,
                timerTimezone = zone.id, timerActiveElapsedMillis = 0,
                date = java.time.Instant.ofEpochMilli(began).atZone(zone).toLocalDate().atStartOfDay(zone).toInstant().toEpochMilli(),
                uuid = session, createdAt = began, updatedAt = began)
            val id = current.timeLogDao.insertSyncedTimer(row, start,
                com.dayforge.data.local.entity.TimerSegmentEntity(sessionUuid = session, sequence = 1, startedAt = began))
            current.timeLogDao.updatePauseAndQueue(id, true, pausedAt, 0L, 3, pausedAt,
                pausedAt - began, null, null,
                com.dayforge.data.local.entity.TimerCommandEntity(commandId = legacyGenerationId(85), sessionUuid = session,
                    sequence = 2, commandType = "pause", occurredAt = pausedAt, expectedControlGeneration = 1,
                    activeElapsedMillis = pausedAt - began, createdAt = pausedAt))
            current.database.openHelper.writableDatabase.execSQL("UPDATE sync_control SET suppressOutbox=0 WHERE id=1")
            requireNotNull(current.timeLogDao.getById(id))
        } }
        // Independent read AFTER actual setup END checks the complete prior state, not just a
        // larger nextSequence. The original pending command list is later compared unchanged.
        epochs.host.withGraph(DatabaseRuntimeHost.Work.CONTROL) { current -> current.database.withTransaction {
            val saved = requireNotNull(current.timeLogDao.getActiveTimeLog())
            assertEquals(original, saved)
            val commands = current.timeLogDao.getPendingTimerCommands()
            assertEquals(2, current.timeLogDao.countPendingTimerCommands())
            assertTrue(current.timeLogDao.getRejectedTimerCommands().isEmpty())
            assertEquals(listOf("start", "pause"), commands.map { it.commandType })
            assertEquals(listOf(1, 2), commands.map { it.sequence })
            assertEquals(2, commands.map { it.commandId }.toSet().size)
            assertTrue(commands.all { it.sessionUuid == saved.uuid && it.attemptCount == 0 && it.deadLetteredAt == null })
            assertEquals(listOf(0, 1), commands.map { it.expectedControlGeneration })
            assertEquals(saved.startTime, commands.first().occurredAt)
            assertEquals(saved.timerTimezone, commands.first().timezone)
            assertEquals(requireNotNull(current.habitDao.getHabitById(saved.habitId)).uuid, commands.first().activityUuid)
            assertTrue(commands.last().occurredAt > commands.first().occurredAt)
            assertEquals(commands.last().sequence + 1, saved.timerNextCommandSequence)
            assertEquals(commands.last().expectedControlGeneration, saved.timerControlGeneration)
            assertEquals(commands.last().occurredAt, saved.timerLastCommandAt)
            assertTrue(saved.isPaused); assertEquals(commands.last().occurredAt, saved.pausedAt)
            val segments = current.timeLogDao.getTimerSegments(saved.uuid)
            assertEquals(1, segments.size)
            val segment = segments.single()
            assertEquals(saved.uuid, segment.sessionUuid); assertEquals(1, segment.sequence)
            assertEquals(commands.first().occurredAt, segment.startedAt)
            assertEquals(commands.last().occurredAt, segment.endedAt)
            val active = requireNotNull(segment.endedAt) - segment.startedAt
            assertEquals(active, commands.last().activeElapsedMillis); assertEquals(active, saved.timerActiveElapsedMillis)
            assertNull(saved.endTime); assertEquals(0, saved.durationSeconds)
            assertNull(saved.timerElapsedRealtimeAnchor); assertTrue(current.timeLogDao.getDayAllocations(saved.uuid).isEmpty())
        } }
        assertSame(failed, epochs.host.sessionPreparation.value)
        assertNull(generation()); assertNull(epochs.tokens.localCoreWriteAccess())
        assertEquals(preferencesBefore, preferences.store.data.first())
        var entered = false
        val denied = try { epochs.host.withGraph { entered = true }; null }
        catch (error: DatabaseRuntimeHost.SessionPreparationUnavailable) { error }
        assertNotNull(denied); assertFalse(entered)
        return original
    }

    @Test fun actualNullActionTimerServiceWaitsForExplicitPreparationThenRestoresSamePersistedSession() = preparedTest {
        failOnce(); val graph = control()
        val failed = epochs.host.sessionPreparation.value as SessionPreparationState.RetryableFailure
        val original = seedPausedTimer()
        val commands = graph.timeLogDao.getPendingTimerCommands()
        val requests = AtomicInteger()
        clearMocks(com.dayforge.widget.WidgetRefreshScheduler, answers = false)
        every { com.dayforge.widget.WidgetRefreshScheduler.request(any()) } answers { requests.incrementAndGet(); null }
        timerActivity = ActivityScenario.launch(androidx.activity.ComponentActivity::class.java)
        val intent = android.content.Intent(app, com.dayforge.domain.service.TimerService::class.java)
        if (android.os.Build.VERSION.SDK_INT >= 33) InstrumentationRegistry.getInstrumentation().uiAutomation
                .grantRuntimePermission(app.packageName, "android.permission.POST_NOTIFICATIONS")
        startOwnedTimer(intent) // Original unclaimed null-action system recovery path.
        withTimeout(45_000) {
            while (app.getSystemService(android.app.NotificationManager::class.java).activeNotifications.none {
                it.id == com.dayforge.domain.service.TimerService.NOTIFICATION_ID }) delay(50)
        }
        assertEquals(original, graph.timeLogDao.getActiveTimeLog()); assertEquals(commands, graph.timeLogDao.getPendingTimerCommands())
        assertNull(generation()); assertEquals(0, requests.get())
        epochs.host.retrySessionPreparation(failed.attempt)
        withTimeout(45_000) {
            while (requests.get() == 0 || app.getSystemService(android.app.NotificationManager::class.java).activeNotifications.none {
                it.id == com.dayforge.domain.service.TimerService.NOTIFICATION_ID &&
                    it.notification.extras.getCharSequence(android.app.Notification.EXTRA_TITLE)?.toString() ==
                    app.getString(R.string.timer_notification_title_paused) }) delay(50)
        }
        assertEquals(original, graph.timeLogDao.getActiveTimeLog())
        assertEquals(commands, graph.timeLogDao.getPendingTimerCommands()); assertNotNull(generation())
    }

    @Test fun malformedClaimedNullTimerIntentsCannotQueueSystemRecoveryAcrossPreparationFailure() = preparedTest {
        failOnce(); val graph = control(); val original = seedPausedTimer()
        val failed = epochs.host.sessionPreparation.value as SessionPreparationState.RetryableFailure
        val commands = graph.timeLogDao.getPendingTimerCommands()
        timerActivity = ActivityScenario.launch(androidx.activity.ComponentActivity::class.java)
        clearMocks(com.dayforge.widget.WidgetRefreshScheduler, answers = false)
        every { com.dayforge.widget.WidgetRefreshScheduler.request(any()) } answers { error("Rejected claim cannot publish a timer") }
        for (key in listOf("com.dayforge.widget.timer.legacy_claim", "com.dayforge.timer.authority")) {
            val intent = android.content.Intent(app, com.dayforge.domain.service.TimerService::class.java)
                .putExtra(key, "malformed")
            startOwnedTimer(intent)
            InstrumentationRegistry.getInstrumentation().waitForIdleSync()
            awaitTimerServiceGone(45_000)
            assertNull(generation()); assertEquals(original, graph.timeLogDao.getActiveTimeLog())
        }
        epochs.host.retrySessionPreparation(failed.attempt)
        assertTrue(app.getSystemService(android.app.NotificationManager::class.java).activeNotifications.none {
            it.id == com.dayforge.domain.service.TimerService.NOTIFICATION_ID })
        assertEquals(original, graph.timeLogDao.getActiveTimeLog()); assertEquals(commands, graph.timeLogDao.getPendingTimerCommands())
        verify(exactly = 0) { com.dayforge.widget.WidgetRefreshScheduler.request(any()) }
    }

    @Module @InstallIn(SingletonComponent::class)
    object PreferencesModule {
        @Provides @Singleton fun data(): DataStore<Preferences> = LegacySessionHostPreferences.active().store
        @Provides @Singleton fun cipher(): TokenCipher = LegacySessionHostPreferences.active().cipher
        @Provides @Singleton fun preferences(data: DataStore<Preferences>, calendar: DeviceCalendar, tokens: TokenManager) =
            PreferencesManager(data, calendar, tokens)
        @Provides @Singleton fun connectivity(@ApplicationContext context: Context): ConnectivityManager =
            context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    }
}
