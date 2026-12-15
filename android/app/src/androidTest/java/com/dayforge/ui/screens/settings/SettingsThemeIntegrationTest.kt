package com.dayforge.ui.screens.settings

import android.content.Context
import android.net.Uri
import android.os.SystemClock
import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.lifecycle.ViewModelStore
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.dayforge.R
import com.dayforge.data.api.NetworkMonitor
import com.dayforge.data.appearance.*
import com.dayforge.data.local.DataStoreProvider
import com.dayforge.data.local.PhysicalDatabaseRule
import com.dayforge.data.local.PreferencesManager
import com.dayforge.data.local.TokenManager
import com.dayforge.data.model.SyncProgress
import com.dayforge.data.repository.HabitRepository
import com.dayforge.di.DeviceThemeControllerEntryPoint
import com.dayforge.domain.appearance.*
import com.dayforge.domain.service.*
import com.dayforge.ui.theme.DayForgeTheme
import com.dayforge.ui.screens.recovery.LocalReplicaRecoveryEntry
import com.dayforge.widget.IsolatedWidgetRefreshRule
import io.mockk.every
import io.mockk.coEvery
import io.mockk.mockk
import java.io.File
import java.util.UUID
import javax.inject.Inject
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import dagger.hilt.android.testing.HiltAndroidRule
import dagger.hilt.android.testing.HiltAndroidTest

/** Real settings screen -> ViewModel -> injected workflow/controller -> production DataStore/files.
 * Sync observation and refresh dispatch are boundaries; no real network or background Room work.
 */
@HiltAndroidTest
@RunWith(AndroidJUnit4::class)
class SettingsThemeIntegrationTest {
    @get:Rule(order = 0) val widgets = IsolatedWidgetRefreshRule()
    @get:Rule(order = 1) val hilt = HiltAndroidRule(this)
    @get:Rule(order = 2) val storage = PhysicalDatabaseRule()
    @get:Rule(order = 3) val compose = createAndroidComposeRule<ComponentActivity>()
    @Inject lateinit var controller: DeviceThemeController
    @Inject lateinit var appearance: SettingsAppearanceWorkflow
    @Inject lateinit var preferences: DataStore<Preferences>
    private val app = InstrumentationRegistry.getInstrumentation()
    private val context: Context get() = app.targetContext
    private val models = ViewModelStore()
    private val authScope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + Dispatchers.IO)
    private val sessions = AccountSessionCoordinator()
    private lateinit var authPreferences: DataStore<Preferences>
    private lateinit var authDir: File
    private lateinit var tokens: TokenManager
    private lateinit var model: SettingsViewModel
    private lateinit var original: DeviceThemeSelection
    private var imported: ThemeVersionRef? = null
    private val ownedThemes = mutableListOf<ThemeVersionRef>()
    private var source: File? = null
    private var renderedBackground: Int? = null
    private val recoveryEntry = mutableStateOf<(() -> Unit)?>(null)

    private fun text(id: Int) = context.getString(id)
    private fun click(id: Int) = compose.onNodeWithText(text(id)).performClick()
    private fun settingsClick(id: Int) {
        val entry = hasText(text(id)) and hasClickAction()
        compose.onNodeWithTag("settings-list").performScrollToNode(entry)
        compose.onNode(entry).performClick()
    }

    private suspend fun awaitDeviceSwitch(reader: PreferencesManager, enabled: Boolean): SemanticsNodeInteraction {
        val deadline = SystemClock.elapsedRealtime() + 5_000
        withTimeout(5_000) { reader.countCompanionEnabled.first { it == enabled } }
        val state = if (enabled) ToggleableState.On else ToggleableState.Off
        val rendered = hasTestTag("settings-count-companion") and
            SemanticsMatcher.expectValue(SemanticsProperties.ToggleableState, state)
        val remaining = deadline - SystemClock.elapsedRealtime()
        assertTrue("Device preference consumed the entire 5 s switch deadline", remaining > 0)
        compose.waitUntil(remaining) { compose.onAllNodes(rendered).fetchSemanticsNodes().size == 1 }
        val toggle = compose.onNode(rendered).assertIsDisplayed()
        assertTrue("The $state switch was not visible within 5 s", SystemClock.elapsedRealtime() <= deadline)
        return toggle
    }
    private fun awaitChoice(expected: String, check: (DeviceThemeSelection) -> Boolean) = runBlocking<Unit> {
        val observed = withTimeoutOrNull(5_000) {
            combine(controller.state, model.themeActionError) { status, error ->
                error?.let { throw AssertionError("Changing theme to $expected failed", it) }
                when (status) {
                    is DeviceThemeLoadState.Ready -> check(status.theme.saved.selection)
                    is DeviceThemeLoadState.Failed -> throw AssertionError("Resolving theme for $expected failed", status.error)
                    DeviceThemeLoadState.Loading -> false
                }
            }.first { it }
        }
        if (observed == null) {
            val status = controller.state.value
            val saved = (status as? DeviceThemeLoadState.Ready)?.theme?.saved
            val requestsAtTimeout = widgets.requestCount
            val committed = withTimeoutOrNull(1_000) {
                DeviceThemeStore(preferences, ThemeFileRepository(context.filesDir)).read()
            }
            val pickerOpen = compose.onAllNodesWithTag("theme-selection-list").fetchSemanticsNodes().isNotEmpty()
            throw AssertionError("Theme $expected was not observed within 5000 ms. " +
                "Observed=$saved, status=${status.javaClass.simpleName}, widgetRequestsAtTimeout=$requestsAtTimeout. " +
                "Committed after timeout=$committed, pickerOpen=$pickerOpen, widgetRequestsAfterTimeout=${widgets.requestCount}")
        }
    }

    private fun awaitEditor(action: String, check: (ThemeEditorState) -> Boolean): ThemeEditorState = runBlocking {
        withTimeoutOrNull(5_000) {
            model.themeEditorState.first { state ->
                state.error?.let { throw AssertionError("Theme editor $action failed", it) }
                check(state)
            }
        } ?: model.themeEditorState.value.let { state ->
            val slot = withTimeoutOrNull(1_000) { controller.catalog()?.slots?.singleOrNull { it.ref == imported } }
            throw AssertionError("Theme editor $action was not observed within 5000 ms. " +
                "Open=${state.open}, busy=${state.busy}, preview=${state.preview != null}, locked=${state.locked}, " +
                "saved=${state.saved}. Catalog phase after timeout=${slot?.phase}")
        }
    }

    @Before fun start() = runBlocking<Unit> {
        check(context.packageName == "com.dayforge.testbed")
        hilt.inject()
        assertSame(controller, DeviceThemeControllerEntryPoint.from(context).themeController())
        assertSame(preferences, DataStoreProvider.get(context))
        val saved = withTimeout(5000) { controller.current() }.saved
        original = saved.selection
        val initial = controller.select(saved.revision, DeviceThemeSelection(
            ThemeVersionRef(BuiltInTheme.OCEAN.themeId, 1), ThemeVersionRef(BuiltInTheme.DUSK.themeId, 1),
            DeviceThemeMode.LIGHT, DeviceCardStyle.FOLLOW_THEME))
        withTimeout(5000) { controller.state.first { it is DeviceThemeLoadState.Ready && it.theme.saved == initial.saved } }
        appearance.refreshLibrary()
        val sync = mockk<SyncManager>()
        every { sync.syncProgress } returns MutableStateFlow(SyncProgress.Idle)
        every { sync.getLastSyncTime() } returns flowOf(null)
        every { sync.canEditStructure() } returns flowOf(true)
        every { sync.isPrimaryEditor() } returns flowOf(false)
        every { sync.observeRejectedChanges() } returns flowOf(emptyList())
        every { sync.observeConflicts() } returns flowOf(emptyList())
        every { sync.observeRejectedTimerCommands() } returns flowOf(emptyList())
        every { sync.problemChanges() } returns flowOf(Unit)
        coEvery { sync.readProblems() } throws IllegalStateException("Synthetic unavailable problem scan")
        val network = mockk<NetworkMonitor>()
        every { network.state } returns MutableStateFlow(NetworkMonitor.Snapshot())
        authDir = java.nio.file.Files.createTempDirectory(context.filesDir.toPath(), "theme-auth-").toFile()
        authPreferences = androidx.datastore.preferences.core.PreferenceDataStoreFactory.create(scope = authScope,
            produceFile = { File(authDir, "session.preferences_pb") })
        tokens = TokenManager(authPreferences)
        val db = storage.database
        val config = SettingsConfigWorkflow(context, db.habitDao(), db.metricDao(), db.timeLogDao(),
            db.completionDao(), db.metricLogDao(), ConfigExportService(db.habitDao(), db.metricDao(), db.habitMetricLinkDao()),
            ConfigImportService(db.habitDao(), db.metricDao(), db.habitMetricLinkDao(), db))
        withContext(Dispatchers.Main) {
            model = SettingsViewModel(context, sync, tokens, PreferencesManager(preferences),
                network, HabitRepository(db.habitDao(), db.completionDao(), db.timeLogDao(), db),
                db.habitDao(), db.timeLogDao(), config, appearance, sessions)
            models.put("settings", model)
        }
        compose.setContent {
            val status by controller.state.collectAsState()
            val theme = (status as? DeviceThemeLoadState.Ready)?.theme
            if (theme != null) DayForgeTheme(theme) {
                val background = MaterialTheme.colorScheme.background.toArgb()
                SideEffect { renderedBackground = background }
                CompositionLocalProvider(LocalReplicaRecoveryEntry provides recoveryEntry.value) {
                    SettingsScreen(model, onNavigateBack = {})
                }
            }
        }
    }

    @After fun finish() = runBlocking<Unit> {
        if (::model.isInitialized) withContext(Dispatchers.Main) { models.clear() }
        authScope.coroutineContext[kotlinx.coroutines.Job]!!.cancelAndJoin()
        if (::authDir.isInitialized) assertTrue(authDir.deleteRecursively())
        if (::original.isInitialized) {
            val current = controller.current().saved
            controller.select(current.revision, original)
        }
        (listOfNotNull(imported) + ownedThemes).distinct().forEach { ref ->
            val catalog = controller.catalog()!!
            if (catalog.slots.any { it.ref == ref }) controller.delete(ref, catalog.revision)
        }
        if (::controller.isInitialized) controller.close()
        source?.let { assertTrue(it.delete()) }
    }

    @Test fun countCompanionStartsOffAndTheAppearanceSwitchPersistsOnlyTheDeviceChoice() = runBlocking<Unit> {
        val key = androidx.datastore.preferences.core.booleanPreferencesKey("count_companion_enabled")
        val old = preferences.data.first()[key]
        try {
            tokens.saveLoginSession("synthetic-access", "synthetic-refresh", "member", UUID.randomUUID().toString(), false)
            assertNull(tokens.localFactAccess()?.session?.serverInstanceId)
            assertNull(tokens.localFactAccess()?.session?.syncEpoch)
            preferences.edit { it.remove(key) }
            compose.waitUntil(5_000) { model.legacyCompanionSession.value != null }
            val reader = PreferencesManager(preferences)
            assertFalse(reader.countCompanionEnabled.first())
            val switch = compose.onNodeWithTag("settings-count-companion")
            compose.onNodeWithTag("settings-list").performScrollToNode(hasTestTag("settings-count-companion"))
            switch.assertIsOff().performClick()
            awaitDeviceSwitch(reader, true).assertIsOn().performClick()
            awaitDeviceSwitch(PreferencesManager(preferences), false).assertIsOff()
        } finally {
            preferences.edit { if (old == null) it.remove(key) else it[key] = old }
        }
    }

    private suspend fun displayForDeviceTest(): com.dayforge.ui.companion.CompanionDisplayModel {
        val library = com.dayforge.data.companion.CompanionLibrary(authDir, tokens, sessions) { _, _ ->
            error("Device-only session must not open a companion document")
        }
        return withContext(Dispatchers.Main) {
            com.dayforge.ui.companion.CompanionDisplayModel(tokens, library).also { models.put("companion", it) }
        }
    }

    @Test fun authenticatedOpaqueBindingsKeepTheOriginalHomeCountOptionAndNeverOpenAnAccountLibrary() = runBlocking<Unit> {
        val key = androidx.datastore.preferences.core.booleanPreferencesKey("count_companion_enabled")
        val old = preferences.data.first()[key]
        try {
            preferences.edit { it[key] = true }
            val display = displayForDeviceTest()
            val reader = PreferencesManager(preferences)
            for ((user, server, epoch) in listOf(
                Triple("account-a", UUID.randomUUID().toString(), UUID.randomUUID().toString()),
                Triple(UUID.randomUUID().toString(), "server-a", "epoch-a"))) {
                tokens.saveLoginSession("synthetic-access", "synthetic-refresh", "member", user, false)
                tokens.saveServerIdentity(server, epoch)
                tokens.saveDeviceRegistration("old-device", setOf("sync.read"), false, 1)
                val expected = requireNotNull(tokens.currentOrdinaryDisplaySession())
                assertFalse(requireNotNull(tokens.localFactAccess()).canAppend)
                compose.waitUntil(5_000) { model.legacyCompanionSession.value == expected && display.display.value?.live?.invoke() == true }
                assertTrue(requireNotNull(display.display.value).legacyAllowed)
                assertNull(requireNotNull(display.display.value).access)
                assertNull(requireNotNull(display.display.value).mode)
                compose.onNodeWithTag("settings-list").performScrollToNode(hasTestTag("settings-count-companion"))
                awaitDeviceSwitch(reader, true).assertIsOn().performClick()
                awaitDeviceSwitch(reader, false).assertIsOff().performClick()
                awaitDeviceSwitch(reader, true).assertIsOn()
                val denied = try { display.library.capture(expected) { true }; false }
                    catch (error: IllegalStateException) { error.message == "COMPANION_BINDING_REQUIRED" }
                assertTrue(denied)
            }
            assertFalse(File(authDir, "companion-library-v1").exists())
        } finally { preferences.edit { if (old == null) it.remove(key) else it[key] = old } }
    }

    @Test fun partialBlankAndSignedOutBindingsDoNotEnableTheOldSwitchOrAcceptItsStaleTap() = runBlocking<Unit> {
        val key = androidx.datastore.preferences.core.booleanPreferencesKey("count_companion_enabled")
        val old = preferences.data.first()[key]
        try {
            preferences.edit { it[key] = true }
            tokens.saveLoginSession("synthetic-access", "synthetic-refresh", "member", "account-a", false)
            tokens.saveServerIdentity("server-a", "epoch-a")
            val expected = requireNotNull(tokens.currentOrdinaryDisplaySession())
            val display = displayForDeviceTest()
            compose.waitUntil(5_000) { model.legacyCompanionSession.value == expected && display.display.value?.legacyAllowed == true }
            val epoch = androidx.datastore.preferences.core.stringPreferencesKey("sync_epoch")
            authPreferences.edit { it.remove(epoch) }
            suspend fun denied() {
                compose.waitUntil(5_000) { model.legacyCompanionSession.value == null && display.display.value == null }
                withContext(Dispatchers.Main.immediate) { model.setLegacyCompanion(expected, false) }
                sessions.exclusive { assertTrue(PreferencesManager(preferences).countCompanionEnabled.first()) }
            }
            denied()
            tokens.saveServerIdentity("server-a", "")
            denied()
            tokens.saveServerIdentity(" ", "epoch-a")
            denied()
            tokens.clearAuthenticationTokens()
            denied()
            assertFalse(File(authDir, "companion-library-v1").exists())
        } finally { preferences.edit { if (old == null) it.remove(key) else it[key] = old } }
    }

    @Test fun settingsTouchesPersistCompleteChoicesAndShareTheHiltWidgetSource() {
        settingsClick(R.string.settings_theme)
        click(R.string.settings_theme_dark)
        awaitChoice("dark mode") { it.mode == DeviceThemeMode.DARK }
        settingsClick(R.string.settings_dark_theme)
        click(R.string.theme_name_oled)
        awaitChoice("OLED dark palette") { it.dark.themeId == BuiltInTheme.OLED.themeId }
        settingsClick(R.string.card_color_style_title)
        click(R.string.card_color_style_personalized)
        awaitChoice("personalized card style") { it.cardStyle == DeviceCardStyle.PERSONALIZED }
        compose.runOnIdle { assertEquals(0xff000000.toInt(), renderedBackground) }
        runBlocking {
            val cold = DeviceThemeRepository(preferences, ThemeFileRepository(context.filesDir), BuiltInThemes(context.assets)).load()
            assertEquals(controller.current().saved, cold.saved)
            val colors = com.dayforge.widget.base.WidgetColorResolver(context,
                DeviceThemeControllerEntryPoint.from(context).themeController()).resolveWidgetColors("#FF123456")
            assertEquals(0xff123456.toInt(), colors.backgroundColorArgb)
        }
        assertEquals(3, widgets.requestCount)
    }

    @Test fun unavailableProblemScanDoesNotHideTheIndependentExplicitRecoveryEntry() {
        compose.waitUntil(5_000) { model.syncProblems.value is com.dayforge.data.model.SyncProblems.Unavailable }
        compose.onNodeWithTag("settings-replica-recovery").assertDoesNotExist()
        var opened = 0
        compose.runOnIdle { recoveryEntry.value = { opened++ } }
        compose.onNodeWithTag("settings-list").performScrollToNode(hasTestTag("settings-replica-recovery"))
        compose.onNodeWithTag("settings-replica-recovery").performClick()
        compose.runOnIdle { assertEquals(1, opened); recoveryEntry.value = null }
        compose.onNodeWithTag("settings-replica-recovery").assertDoesNotExist()
    }

    @Test fun settingsPreviewConfirmationAndDeleteCancellationReachDurableCatalog() {
        val id = UUID.randomUUID().toString()
        val bytes = app.context.assets.open("next/theme.json").use { it.readBytes() }
            .toString(Charsets.UTF_8).replace("50000000-0000-0000-0000-000000000001", id)
        source = File(context.cacheDir, "settings-theme-$id.json").also { it.writeText(bytes) }
        compose.runOnIdle { model.importTheme(Uri.fromFile(checkNotNull(source))) }
        compose.waitUntil(5000) { model.themePreview.value != null }
        imported = ThemeVersionRef(id, 1)
        val target = File(context.filesDir, "theme-definitions-v1/$id-1.json")
        assertFalse(target.exists())
        click(R.string.action_cancel)
        compose.waitUntil(5000) { model.themePreview.value == null }
        assertFalse(target.exists())
        compose.runOnIdle { model.importTheme(Uri.fromFile(checkNotNull(source))) }
        compose.waitUntil(5000) { model.themePreview.value != null }
        val name = model.themePreview.value!!.definition.name
        click(R.string.action_confirm)
        compose.waitUntil(5000) { model.themeImportResult.value?.isSuccess == true }
        assertArrayEquals(bytes.toByteArray(), target.readBytes())
        click(R.string.common_ok)
        compose.waitUntil(5000) { model.themeChoices.value.any { it.ref == imported } }
        settingsClick(R.string.settings_light_theme)
        // Find the custom row's actual action, avoiding similarly named preset/export controls.
        compose.onNodeWithTag("theme-selection-list").performScrollToNode(hasText(name))
        val deletion = "theme-delete-$id:1"
        compose.onNodeWithTag("theme-actions-$id:1").performClick()
        compose.onNodeWithTag(deletion).performClick()
        click(R.string.action_cancel)
        assertTrue(target.exists())
        compose.onNodeWithTag("theme-actions-$id:1").performClick()
        compose.onNodeWithTag(deletion).performClick()
        click(R.string.action_delete)
        compose.waitUntil(5000) { model.themeDeleteResult.value?.isSuccess == true }
        assertFalse(target.exists())
        runBlocking { assertFalse(controller.catalog()!!.slots.any { it.ref == imported }) }
        assertEquals(0, widgets.requestCount)
    }

    @Test fun actualEditorTouchesSaveCompleteColorsWithoutReplacingSelectionOrRefreshingWidgets() {
        val selected = runBlocking { controller.current().saved }
        val sourceRef = ThemeVersionRef(BuiltInTheme.OCEAN.themeId, 1)
        val originalBytes = runBlocking { controller.export(sourceRef).exportBytes() }
        settingsClick(R.string.settings_light_theme)
        compose.onNodeWithTag("theme-actions-${sourceRef.choiceKey()}").performClick()
        compose.onNodeWithTag("theme-edit-${sourceRef.choiceKey()}").performClick()
        compose.waitUntil(5000) { model.themeEditorState.value.draft != null }
        imported = model.themeEditorState.value.draft!!.target
        fun input(tag: String): SemanticsNodeInteraction {
            compose.onNodeWithTag("theme-edit-fields").performScrollToNode(hasTestTag(tag))
            return compose.onNodeWithTag(tag)
        }
        input("theme-edit-name").performTextReplacement("Personal complete palette")
        input("theme-edit-color-light.material.primary").performTextReplacement("#112233")
        fun editorAction(label: Int) = compose.onNode(
            hasTestTag("theme-edit-save") and hasText(text(label)) and hasClickAction() and isEnabled())
        editorAction(R.string.theme_editor_preview).assertIsDisplayed().performTouchInput { click(center) }
        val previewDeadline = SystemClock.elapsedRealtime() + 5_000
        val candidate = checkNotNull(awaitEditor("preview") { it.preview != null && !it.busy }.preview)
        // The preview can publish before the dialog finishes relayout after text input.
        // The actual enabled Save button must also appear within the same five seconds.
        val remaining = previewDeadline - SystemClock.elapsedRealtime()
        assertTrue("Preview consumed the editor deadline", remaining > 0)
        try {
            compose.waitUntil(remaining) { editorAction(R.string.theme_editor_save).isDisplayed() }
        } catch (timeout: ComposeTimeoutException) {
            throw AssertionError("Save was not displayed within 5 s. Observed after timeout (${editorSaveDiagnostics()})", timeout)
        }
        assertTrue("Save was not displayed within 5 s", SystemClock.elapsedRealtime() <= previewDeadline)
        assertEquals(selected, runBlocking { controller.current().saved })
        editorAction(R.string.theme_editor_save).assertIsDisplayed().performTouchInput { click(center) }
        assertEquals(imported, awaitEditor("save") { it.saved != null }.saved)
        val exported = runBlocking { controller.export(checkNotNull(imported)) }
        assertEquals(candidate.definition, exported.definition)
        assertEquals("#112233", exported.definition.light.material["primary"])
        assertEquals(104, ThemeColorField.all.size)
        assertEquals(selected, runBlocking { controller.current().saved })
        assertArrayEquals(originalBytes, runBlocking { controller.export(sourceRef).exportBytes() })
        assertEquals(0, widgets.requestCount)
        click(R.string.common_ok)
        compose.waitUntil(5000) { model.themeChoices.value.any { it.ref == imported && it.available } }
    }

    /** Inspect only the tagged action after the deadline. Never print editor fields or the semantics tree. */
    @OptIn(ExperimentalComposeUiApi::class)
    private fun editorSaveDiagnostics(): String {
        val state = model.themeEditorState.value
        val expected = hasText(text(R.string.theme_editor_save))
        fun tagged(unmerged: Boolean): List<String> {
            val nodes = compose.onAllNodesWithTag("theme-edit-save", useUnmergedTree = unmerged)
                .fetchSemanticsNodes(atLeastOneRootRequired = false)
            return compose.runOnUiThread {
                nodes.map { node ->
                    val view = (node.root as? ViewRootForTest)?.view
                    val visible = android.graphics.Rect().takeIf { view?.getGlobalVisibleRect(it) == true }
                    val placed = generateSequence(node.layoutInfo) { it.parentInfo }.all { it.isPlaced }
                    "expectedText=${expected.matches(node)}, childTextMatches=${hasAnyDescendant(expected).matches(node)}, " +
                        "enabled=${isEnabled().matches(node)}, clickable=${hasClickAction().matches(node)}, " +
                        "placed=$placed, shown=${view?.isShown}, rootBounds=${node.boundsInRoot}, " +
                        "windowBounds=${node.boundsInWindow}, visibleBounds=$visible"
                }
            }
        }
        return "theme-edit-save preview=${state.preview != null}, busy=${state.busy}, valid=${state.draft?.valid}, " +
            "merged=${tagged(false)}, unmerged=${tagged(true)}"
    }

    @Test fun sameNameVersionsSelectAndPersistExactReferencesAndDisplayCurrentVersion() {
        val id = UUID.randomUUID().toString()
        val source = runBlocking { ValidatedTheme.read { app.context.assets.open("next/theme.json") } }.definition
            .copy(themeId = id, name = "Same named palette")
        val refs = listOf(ThemeVersionRef(id, 1), ThemeVersionRef(id, 2))
        ownedThemes += refs
        runBlocking {
            controller.install(ValidatedTheme.read { Json.encodeToString(source).byteInputStream() })
            val updated = source.copy(revision = 2, light = source.light.copy(status = source.light.status + ("success" to "#123456")))
            controller.install(ValidatedTheme.read { Json.encodeToString(updated).byteInputStream() })
            appearance.refreshLibrary()
        }
        compose.waitUntil(5000) { model.themeChoices.value.count { it.ref in refs } == 2 }
        fun select(ref: ThemeVersionRef) {
            settingsClick(R.string.settings_light_theme)
            compose.onNodeWithTag("theme-selection-list").performScrollToNode(hasTestTag("theme-choice-${ref.choiceKey()}"))
            compose.onNodeWithTag("theme-choice-${ref.choiceKey()}").assertIsEnabled().assertIsNotSelected()
            compose.onNodeWithTag("theme-label-${ref.choiceKey()}", useUnmergedTree = true)
                .performScrollTo().assertIsDisplayed().performTouchInput { click(center) }
            awaitChoice(ref.choiceKey()) { it.light == ref }
            compose.onNodeWithTag("theme-selection-list").assertDoesNotExist()
            compose.onNodeWithTag("theme-selected-light-identity", useUnmergedTree = true).assertIsDisplayed()
                .assertTextEquals(context.getString(R.string.theme_custom_version, ref.revision, id.replace("-", "").takeLast(8)))
        }
        select(refs[1])
        assertEquals(0xff123456.toInt(), runBlocking { controller.current().light.status["success"] })
        select(refs[0])
        runBlocking {
            val cold = DeviceThemeRepository(preferences, ThemeFileRepository(context.filesDir), BuiltInThemes(context.assets)).load()
            assertEquals(refs[0], cold.saved.selection.light)
            assertEquals(controller.current().saved, cold.saved)
        }
        compose.waitUntil(5000) { widgets.requestCount == 2 }
        assertEquals(2, widgets.requestCount)
        assertEquals(source, runBlocking { controller.export(refs[0]).definition })
    }
}
