package com.dayforge.widget.configuration

import android.app.Activity
import android.appwidget.AppWidgetManager
import android.content.Context
import android.content.Intent
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.graphics.toArgb
import androidx.datastore.preferences.core.edit
import androidx.glance.GlanceId
import androidx.glance.appwidget.GlanceAppWidgetManager
import androidx.glance.appwidget.state.getAppWidgetState
import androidx.glance.appwidget.state.updateAppWidgetState
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.room.withTransaction
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.dayforge.R
import com.dayforge.data.local.PhysicalDatabaseRule
import com.dayforge.data.local.TokenManager
import com.dayforge.data.model.HabitSchedule
import com.dayforge.data.model.HabitType
import com.dayforge.data.repository.CountReadQualificationFixtureAssertions
import com.dayforge.data.repository.HabitRepository
import com.dayforge.data.repository.NextObjectCreator
import com.dayforge.data.repository.nextRestartDatabaseProof
import com.dayforge.domain.model.IconReference
import com.dayforge.domain.model.ObjectAppearance
import com.dayforge.domain.service.AccountSessionCoordinator
import com.dayforge.domain.service.DeviceThemeController
import com.dayforge.domain.service.CardColorResolver
import com.dayforge.domain.appearance.*
import com.dayforge.data.appearance.BuiltInTheme
import com.dayforge.data.appearance.DeviceThemeLoadState
import com.dayforge.domain.model.CardColorStyle
import com.dayforge.ui.theme.toComposeColors
import com.dayforge.widget.IsolatedWidgetRefreshRule
import com.dayforge.widget.checkin.CheckInWidget
import com.dayforge.widget.checkin.CheckInWidgetConfigActivity
import com.dayforge.widget.counting.CountingWidget
import com.dayforge.widget.counting.CountingWidgetConfigActivity
import com.dayforge.widget.timer.TimerWidget
import com.dayforge.widget.timer.TimerWidgetConfigActivity
import dagger.hilt.android.testing.HiltAndroidRule
import dagger.hilt.android.testing.HiltAndroidTest
import io.mockk.*
import java.io.IOException
import javax.inject.Inject
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith

/** Actual selectors/ViewModel/workflow/Hilt/Room/Glance. Only launcher discovery and host submission replaced. */
@HiltAndroidTest
@RunWith(AndroidJUnit4::class)
@OptIn(ExperimentalTestApi::class, ExperimentalCoroutinesApi::class)
class WidgetConfigurationEntryTest {
    @get:Rule(order = 0) val widgets = IsolatedWidgetRefreshRule()
    @get:Rule(order = 1) val storage = PhysicalDatabaseRule()
    @get:Rule(order = 2) val hilt = HiltAndroidRule(this)
    private val effects = kotlinx.coroutines.test.StandardTestDispatcher()
    @get:Rule(order = 3) val compose = createEmptyComposeRule(effectContext = effects)
    @Inject lateinit var habits: HabitRepository
    @Inject lateinit var creator: NextObjectCreator
    @Inject lateinit var tokens: TokenManager
    @Inject lateinit var sessions: AccountSessionCoordinator
    @Inject lateinit var themes: DeviceThemeController
    private var originalTheme: DeviceThemeSelection? = null
    private val app get() = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext
    private val platform = mockk<AppWidgetManager>()
    private val ids = mutableMapOf<Int, GlanceId>()
    private val jobs = mutableListOf<Job>()
    private val names = listOf(CheckInWidget.PREFS_NAME, CountingWidget.PREFS_NAME, TimerWidget.PREFS_NAME)
    private fun id(n: Int) = "ab360000-0000-4000-8000-${n.toString(16).padStart(12, '0')}"
    private fun prefs(n: Int) = app.getSharedPreferences(names[n], Context.MODE_PRIVATE)
    private suspend fun proof() = storage.database.withTransaction { nextRestartDatabaseProof(storage.database) }
    private suspend fun create(type: HabitType): Long = habits.createHabit("Entry configuration $type", "", type,
        0, "#123456", HabitSchedule.Daily, targetValue = 1, completionPolicy = "recurring",
        appearance = ObjectAppearance(IconReference.Role("habit.custom"), "#123456", "theme"), creationAuthority = creator.capture())
    @Before fun setup() = runBlocking<Unit> {
        hilt.inject()
        originalTheme = withTimeout(5000) { themes.current() }.saved.selection
        sessions.exclusive { tokens.clearTokens(); tokens.saveLoginSession("synthetic-widget", "synthetic-refresh", "member", id(1), false) }
        val real = GlanceAppWidgetManager(app)
        for (n in 0..2) {
            ids[74301 + n] = requireNotNull(real.getGlanceIdBy(Intent().putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID,
                (System.nanoTime() and 0x1fffffff).toInt() + 1)))
            assertTrue(prefs(n).edit().clear().commit())
        }
        mockkStatic(AppWidgetManager::class)
        every { AppWidgetManager.getInstance(any()) } returns platform
        every { platform.getAppWidgetIds(any()) } returns intArrayOf()
        mockkConstructor(GlanceAppWidgetManager::class, CheckInWidget::class, CountingWidget::class, TimerWidget::class)
        every { anyConstructed<GlanceAppWidgetManager>().getGlanceIdBy(any<Int>()) } answers { requireNotNull(ids[firstArg()]) }
        coEvery { anyConstructed<CheckInWidget>().update(any(), any()) } just Runs
        coEvery { anyConstructed<CountingWidget>().update(any(), any()) } just Runs
        coEvery { anyConstructed<TimerWidget>().update(any(), any()) } just Runs
    }
    @After fun cleanup() = runBlocking<Unit> {
        // ActivityScenario.close() destroys Android views, but Compose effect cancellation
        // can remain queued. Drain it on Main before the rule tears down its test scheduler.
        InstrumentationRegistry.getInstrumentation().waitForIdleSync()
        InstrumentationRegistry.getInstrumentation().runOnMainSync { effects.scheduler.runCurrent() }
        jobs.forEach { withTimeout(5000) { it.cancelAndJoin() } }
        unmockkStatic(AppWidgetManager::class)
        unmockkConstructor(GlanceAppWidgetManager::class, CheckInWidget::class, CountingWidget::class, TimerWidget::class)
        ids.values.forEach { updateAppWidgetState(app, it) { state -> state.clear() } }
        names.forEach { assertTrue(app.getSharedPreferences(it, Context.MODE_PRIVATE).edit().clear().commit()) }
        if (::tokens.isInitialized) sessions.exclusive { tokens.clearTokens() }
        originalTheme?.let { choice ->
            val current = themes.current().saved
            val restored = themes.select(current.revision, choice)
            withTimeout(5000) { themes.state.first { it is DeviceThemeLoadState.Ready && it.theme.saved == restored.saved } }
        }
    }
    private fun launch(n: Int): ActivityScenario<WidgetConfigurationActivity> {
        val component = when (n) { 0 -> CheckInWidgetConfigActivity::class.java; 1 -> CountingWidgetConfigActivity::class.java; else -> TimerWidgetConfigActivity::class.java }
        return ActivityScenario.launchActivityForResult<WidgetConfigurationActivity>(Intent(app, component)
            .putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, 74301 + n)).also { scenario ->
            scenario.onActivity { activity -> jobs.add(requireNotNull(ViewModelProvider(activity)[WidgetConfigurationViewModel::class.java].viewModelScope.coroutineContext[Job])) }
        }
    }
    private fun waitForText(text: String) = compose.waitUntil(5000) {
        compose.onAllNodesWithText(text).fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty()
    }
    private suspend fun await(condition: () -> Boolean) = withTimeout(5000) { while (!condition()) delay(20) }

    /** Observe the successful source read while the actual launcher submission is still
     * suspended. Neither an error, a retry nor a session change can establish a new baseline. */
    private inner class SelectorProof {
        private var qualification = CountReadQualificationFixtureAssertions(storage.database, tokens, sessions)
        private lateinit var image: CountReadQualificationFixtureAssertions.Image
        private lateinit var digest: String

        suspend fun begin() {
            image = qualification.beginBeforeFirstRead()
            digest = proof()
        }

        suspend fun checkInReady(habitId: Long) {
            val state = CheckInWidget().getAppWidgetState<androidx.datastore.preferences.core.Preferences>(
                app, requireNotNull(ids[74301]))
            assertEquals(habitId, state[CheckInWidget.HABIT_ID_KEY])
            assertEquals("Entry configuration CHECK_IN", state[CheckInWidget.HABIT_NAME_KEY])
            assertEquals(true, state[CheckInWidget.DATA_LOADED_KEY])
            assertEquals(false, state[CheckInWidget.READ_FAILED_KEY])
            assertNotNull(state[CheckInWidget.ACTION_PROOF_KEY])
            val issued = qualification.verifyFirstRetry(image)
            val current = proof()
            if (issued == image) assertEquals(digest, current)
            image = issued
            digest = current
        }

        suspend fun countReady(habitId: Long) {
            val state = CountingWidget().getAppWidgetState<androidx.datastore.preferences.core.Preferences>(
                app, requireNotNull(ids[74302]))
            assertEquals(habitId, state[CountingWidget.HABIT_ID_KEY])
            assertEquals("Entry configuration COUNTING", state[CountingWidget.HABIT_NAME_KEY])
            assertEquals(true, state[CountingWidget.DATA_LOADED_KEY])
            assertEquals(false, state[CountingWidget.READ_FAILED_KEY])
            assertNotNull(state[CountingWidget.ACTION_PROOF_KEY])
            assertUnchanged()
        }

        suspend fun beforeTimer() {
            // Authenticate the prior clean directory before TIMER can extend it.
            val extension = CountReadQualificationFixtureAssertions(storage.database, tokens, sessions)
            val initial = extension.beginBeforeFirstRead()
            assertEquals(image, initial)
            qualification = extension
            image = initial
        }

        suspend fun firstTimerReady(timerId: Long) {
            val state = TimerWidget().getAppWidgetState<androidx.datastore.preferences.core.Preferences>(
                app, requireNotNull(ids[74303]))
            assertEquals(timerId, state[TimerWidget.HABIT_ID_KEY])
            assertEquals(true, state[TimerWidget.DATA_LOADED_KEY])
            assertEquals(false, state[TimerWidget.READ_FAILED_KEY])
            assertNotNull(state[TimerWidget.ACTION_PROOF_KEY])
            image = qualification.verifyFirstEmptyTimerExtension(image, timerId)
            digest = proof()
        }

        suspend fun assertUnchanged() {
            qualification.assertUnchanged(image)
            assertEquals(digest, proof())
        }
    }

    @Test fun allThreeProductionSelectorsConfigureOnceOnDoubleClickWithActualTypedDisplay() = runBlocking<Unit> {
        val types = listOf(HabitType.CHECK_IN, HabitType.COUNTING, HabitType.TIMER)
        val rows = types.map { create(it) }
        val evidence = SelectorProof().apply { begin() }
        for (n in 0..2) {
            val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
            when (n) {
                0 -> coEvery { anyConstructed<CheckInWidget>().update(app, requireNotNull(ids[74301])) } coAnswers { entered.complete(Unit); release.await() }
                1 -> coEvery { anyConstructed<CountingWidget>().update(app, requireNotNull(ids[74302])) } coAnswers { entered.complete(Unit); release.await() }
                else -> coEvery { anyConstructed<TimerWidget>().update(app, requireNotNull(ids[74303])) } coAnswers { entered.complete(Unit); release.await() }
            }
            launch(n).use { scenario ->
                try {
                    val text = "Entry configuration ${types[n]}"; waitForText(text)
                    types.filter { it != types[n] }.forEach { compose.onNodeWithText("Entry configuration $it").assertDoesNotExist() }
                    evidence.assertUnchanged()
                    if (n == 2) evidence.beforeTimer()
                    compose.onNodeWithText(text).performClick()
                    withTimeout(5000) { entered.await() }
                    compose.onNodeWithText(text).performClick()
                    when (n) {
                        0 -> evidence.checkInReady(rows[n])
                        1 -> evidence.countReady(rows[n])
                        2 -> evidence.firstTimerReady(rows[n])
                    }
                    release.complete(Unit); await { scenario.state == androidx.lifecycle.Lifecycle.State.DESTROYED }
                    assertEquals(Activity.RESULT_OK, scenario.result.resultCode)
                    assertEquals(74301 + n, scenario.result.resultData.getIntExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, -1))
                    assertEquals(rows[n], prefs(n).getLong("habit_id_${74301 + n}", -1))
                    val state = CheckInWidget().getAppWidgetState<androidx.datastore.preferences.core.Preferences>(app, requireNotNull(ids[74301 + n]))
                    val nameKey = when (n) { 0 -> CheckInWidget.HABIT_NAME_KEY; 1 -> CountingWidget.HABIT_NAME_KEY; else -> TimerWidget.HABIT_NAME_KEY }
                    assertEquals(text, state[nameKey])
                    evidence.assertUnchanged()
                } finally { release.complete(Unit) }
            }
        }
        coVerify(exactly = 1) { anyConstructed<CheckInWidget>().update(any(), any()) }
        coVerify(exactly = 1) { anyConstructed<CountingWidget>().update(any(), any()) }
        coVerify(exactly = 1) { anyConstructed<TimerWidget>().update(any(), any()) }
        assertEquals(3, widgets.requestCount); evidence.assertUnchanged()
    }

    @Test fun actualHostFailureShowsRetryInsteadOfResultOkAndRetryReloadsRealChoices() = runBlocking<Unit> {
        val habitId = create(HabitType.CHECK_IN)
        val evidence = SelectorProof().apply { begin() }
        val entered = CompletableDeferred<Unit>()
        val reject = CompletableDeferred<Unit>()
        coEvery { anyConstructed<CheckInWidget>().update(any(), any()) } coAnswers {
            entered.complete(Unit)
            reject.await()
            throw IOException("host rejected")
        }
        launch(0).use { scenario ->
            val text = "Entry configuration CHECK_IN"; waitForText(text)
            evidence.assertUnchanged()
            try {
                compose.onNodeWithText(text).performClick()
                withTimeout(5000) { entered.await() }
                evidence.checkInReady(habitId)
            } finally { reject.complete(Unit) }
            waitForText(app.getString(R.string.widget_configuration_error))
            assertNotEquals(androidx.lifecycle.Lifecycle.State.DESTROYED, scenario.state)
            assertEquals(-1L, prefs(0).getLong("habit_id_74301", -1))
            evidence.assertUnchanged()
            coEvery { anyConstructed<CheckInWidget>().update(any(), any()) } just Runs
            compose.onNodeWithText(app.getString(R.string.action_retry)).performClick()
            waitForText(text); compose.onNodeWithText(text).performClick()
            await { scenario.state == androidx.lifecycle.Lifecycle.State.DESTROYED }
            assertEquals(Activity.RESULT_OK, scenario.result.resultCode)
            assertEquals(habitId, prefs(0).getLong("habit_id_74301", -1))
            coVerify(exactly = 2) { anyConstructed<CheckInWidget>().update(app, requireNotNull(ids[74301])) }
            evidence.assertUnchanged()
        }
    }

    @Test fun accountChangeDuringConfigurationCancelsOldPageWithoutTouchingNewBindingOrDisplay() = runBlocking<Unit> {
        val habitId = create(HabitType.CHECK_IN)
        val evidence = SelectorProof().apply { begin() }
        val entered = CompletableDeferred<Unit>()
        coEvery { anyConstructed<CheckInWidget>().update(any(), any()) } coAnswers { entered.complete(Unit); awaitCancellation() }
        launch(0).use { scenario ->
            val text = "Entry configuration CHECK_IN"; waitForText(text)
            evidence.assertUnchanged()
            compose.onNodeWithText(text).performClick()
            withTimeout(5000) { entered.await() }
            evidence.checkInReady(habitId)
            sessions.exclusive {
                tokens.saveLoginSession("synthetic-other", "synthetic-refresh", "other", id(2), false)
                assertTrue(prefs(0).edit().putLong("habit_id_74301", 999).commit())
                updateAppWidgetState(app, requireNotNull(ids[74301])) { it.clear(); it[CheckInWidget.HABIT_NAME_KEY] = "new account" }
            }
            await { scenario.state == androidx.lifecycle.Lifecycle.State.DESTROYED }
            jobs.forEach { withTimeout(5000) { it.join() } }
            assertEquals(Activity.RESULT_CANCELED, scenario.result.resultCode)
            assertEquals(999L, prefs(0).getLong("habit_id_74301", -1))
            val state = CheckInWidget().getAppWidgetState<androidx.datastore.preferences.core.Preferences>(app, requireNotNull(ids[74301]))
            assertEquals("new account", state[CheckInWidget.HABIT_NAME_KEY])
            evidence.assertUnchanged()
        }
    }

    @Test fun closingConfigurationCancelsOwnedWorkAndRestoresPreviousBinding() = runBlocking<Unit> {
        val selected = create(HabitType.TIMER)
        assertTrue(prefs(2).edit().putLong("habit_id_74303", 88).commit())
        val previousBinding = prefs(2).all.toMap()
        val qualification = CountReadQualificationFixtureAssertions(storage.database, tokens, sessions)
        val initial = qualification.beginBeforeFirstRead()
        val original = proof()
        val widgetId = requireNotNull(ids[74303])
        val entered = CompletableDeferred<Unit>()
        val cancelled = CompletableDeferred<Unit>()
        coEvery { anyConstructed<TimerWidget>().update(app, widgetId) } coAnswers {
            assertTrue(entered.complete(Unit))
            try { awaitCancellation() } catch (error: CancellationException) {
                cancelled.complete(Unit)
                throw error
            }
        }
        launch(2).use { scenario ->
            val text = "Entry configuration TIMER"; waitForText(text); compose.onNodeWithText(text).performClick()
            withTimeout(5000) { entered.await() }
            // The actual typed timer source has finished. Only this first read
            // may issue authenticated derived proof, never cancellation/rollback.
            assertEquals(selected, prefs(2).getLong("habit_id_74303", -1))
            val displayed = TimerWidget().getAppWidgetState<androidx.datastore.preferences.core.Preferences>(app, widgetId)
            assertEquals(selected, displayed[TimerWidget.HABIT_ID_KEY])
            assertEquals(text, displayed[TimerWidget.HABIT_NAME_KEY])
            assertEquals(true, displayed[TimerWidget.DATA_LOADED_KEY])
            assertEquals(false, displayed[TimerWidget.READ_FAILED_KEY])
            val issued = qualification.verifyFirstRetry(initial)
            val before = proof()
            if (issued == initial) assertEquals(original, before)
            scenario.close()
            jobs.forEach { withTimeout(5000) { it.join() } }
            assertTrue("Closing must cancel the outstanding host submission", cancelled.isCompleted)
            coVerify(exactly = 1) { anyConstructed<TimerWidget>().update(app, widgetId) }
            assertEquals(88L, prefs(2).getLong("habit_id_74303", -1))
            assertEquals(previousBinding, prefs(2).all)
            qualification.assertUnchanged(issued)
            assertEquals(before, proof())
        }
    }

    @Test fun allThreeActualSelectorsUseSavedOledAndBothCardStylesWithoutChangingFacts() = runBlocking<Unit> {
        assertSame(themes, com.dayforge.di.DeviceThemeControllerEntryPoint.from(app).themeController())
        val types = listOf(HabitType.CHECK_IN, HabitType.COUNTING, HabitType.TIMER)
        val rows = types.map { create(it) }; val before = proof()
        for (n in 0..2) launch(n).use {
            val text = "Entry configuration ${types[n]}"; waitForText(text)
            for (style in DeviceCardStyle.entries) {
                val current = themes.current().saved
                val loaded = themes.select(current.revision, current.selection.copy(mode = DeviceThemeMode.DARK,
                    dark = ThemeVersionRef(BuiltInTheme.OLED.themeId, 1), cardStyle = style))
                withTimeout(5000) { themes.state.first { it is DeviceThemeLoadState.Ready && it.theme.saved == loaded.saved } }
                val resolved = loaded.resolve(false).toComposeColors()
                val colors = CardColorResolver.resolveCardColors(if (style == DeviceCardStyle.FOLLOW_THEME)
                    CardColorStyle.FOLLOW_THEME else CardColorStyle.PERSONALIZED, "#123456",
                    resolved.primaryContainer.toArgb(), resolved.onPrimaryContainer.toArgb(), resolved.onPrimary.toArgb())
                // A committed controller snapshot is not proof that the Activity collector and
                // frame have consumed it. Await the actual rendered card, not arbitrary sleep.
                compose.waitUntil(5000) {
                    val pixels = compose.onNodeWithTag("widget-configuration-card-${rows[n]}").captureToImage().toPixelMap()
                    pixels[1, pixels.height / 2].toArgb() == colors.backgroundColor.toArgb()
                }
                val card = compose.onNodeWithTag("widget-configuration-card-${rows[n]}").captureToImage().toPixelMap()
                assertEquals(colors.backgroundColor.toArgb(), card[1, card.height / 2].toArgb())
                val screen = compose.onRoot().captureToImage().toPixelMap()
                assertEquals(0xff000000.toInt(), screen[screen.width / 2, screen.height - 2].toArgb())
                val label = compose.onNodeWithText(text).captureToImage().toPixelMap()
                assertTrue((0 until label.width).any { x -> (0 until label.height).any { y -> label[x, y].toArgb() == colors.textColor.toArgb() } })
            }
            assertEquals(-1L, prefs(n).getLong("habit_id_${74301 + n}", -1))
        }
        assertEquals(before, proof())
        coVerify(exactly = 0) { anyConstructed<CheckInWidget>().update(any(), any()) }
        coVerify(exactly = 0) { anyConstructed<CountingWidget>().update(any(), any()) }
        coVerify(exactly = 0) { anyConstructed<TimerWidget>().update(any(), any()) }
    }

    @Test fun actualBrokenSavedThemeBlocksSelectionAndExplicitRepairRestoresTheSamePage() = runBlocking<Unit> {
        create(HabitType.CHECK_IN); val before = proof()
        val store = com.dayforge.data.local.DataStoreProvider.get(app)
        val key = androidx.datastore.preferences.core.stringPreferencesKey("appearance_theme_selection_v1")
        val saved = requireNotNull(store.data.first()[key])
        launch(0).use {
            val text = "Entry configuration CHECK_IN"; waitForText(text)
            try {
                store.edit { it[key] = "damaged configuration theme" }
                withTimeout(5000) { themes.state.first { it is DeviceThemeLoadState.Failed } }
                waitForText(app.getString(R.string.theme_load_failed))
                compose.onNodeWithText(text).assertDoesNotExist()
                compose.onNodeWithText(app.getString(R.string.action_retry)).performClick()
                waitForText(app.getString(R.string.theme_load_failed))
                assertEquals(-1L, prefs(0).getLong("habit_id_74301", -1))
                assertEquals(before, proof())
            } finally {
                store.edit { it[key] = saved }; themes.retry()
                withTimeout(5000) { themes.state.first { it is DeviceThemeLoadState.Ready } }
            }
            waitForText(text)
            assertEquals(-1L, prefs(0).getLong("habit_id_74301", -1)); assertEquals(before, proof())
        }
    }

}
