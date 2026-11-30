package com.dayforge.ui.screens.settings.companion

import android.content.res.AssetFileDescriptor
import android.content.Intent
import android.net.Uri
import android.os.ParcelFileDescriptor
import androidx.activity.ComponentActivity
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.core.app.ActivityOptionsCompat
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.lifecycle.ViewModelStore
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.dayforge.R
import com.dayforge.data.companion.CompanionKind
import com.dayforge.data.companion.CompanionLibrary
import com.dayforge.data.companion.CompanionLibraryAccess
import com.dayforge.data.companion.CompanionMode
import com.dayforge.data.local.DatabaseEpochPublication
import com.dayforge.data.local.DatabaseEpochValue
import com.dayforge.data.local.PreferencesManager
import com.dayforge.data.local.TokenManager
import com.dayforge.domain.service.AccountSessionCoordinator
import com.dayforge.domain.service.ReplicaDisplayPermit
import java.io.File
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.first
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CompanionSettingsTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val models = ViewModelStore()
    private val sessions = AccountSessionCoordinator()
    private val openedDocuments = CopyOnWriteArrayList<String>()
    private val permit = ReplicaDisplayPermit(1) { true }
    private val publication = DatabaseEpochPublication(Any(), { true }, { it(); true }, { it() })
    private lateinit var dir: File
    private lateinit var tokens: TokenManager
    private lateinit var prefs: PreferencesManager
    private lateinit var library: CompanionLibrary
    private lateinit var model: CompanionSettingsViewModel
    private val account = UUID.randomUUID().toString()
    private val server = UUID.randomUUID().toString()
    private val epoch = UUID.randomUUID().toString()
    private suspend fun login(user: String) = sessions.exclusive {
        tokens.saveLoginSession("synthetic-access", "synthetic-refresh", "member", user, false)
        tokens.saveServerIdentity(server, epoch)
    }

    @Before fun start() = runBlocking<Unit> {
        val app = instrumentation.targetContext
        check(app.packageName == "com.dayforge.testbed")
        dir = Files.createTempDirectory(app.noBackupFilesDir.toPath(), "companion-trial-").toFile()
        val store = PreferenceDataStoreFactory.create(scope = scope, produceFile = { File(dir, "session.preferences_pb") })
        prefs = PreferencesManager(store)
        prefs.setCountCompanionEnabled(true)
        tokens = TokenManager(store)
        login(account)
        library = CompanionLibrary(dir, tokens, sessions) { uri, _ ->
            val name = requireNotNull(uri.lastPathSegment)
            openedDocuments.add(name)
            val file = File(dir, name)
            AssetFileDescriptor(ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY), 0, file.length())
        }
        model = CompanionSettingsViewModel(library, tokens, prefs) {
            DatabaseEpochValue(requireNotNull(tokens.localFactAccess()).session, publication)
        }
        withContext(Dispatchers.Main) { models.put("companion", model); model.enter(permit) }
    }
    @After fun finish() = runBlocking<Unit> {
        withContext(Dispatchers.Main) { models.clear() }
        scope.coroutineContext[Job]!!.cancelAndJoin()
        if (::dir.isInitialized) assertTrue(dir.deleteRecursively())
    }
    private suspend fun form(condition: (CompanionForm) -> Boolean = { true }): CompanionForm = withTimeout(12_000) {
        model.screen.filterIsInstance<CompanionSettingsState.Editing>().first { !it.form.busy && condition(it.form) }.form
    }
    private suspend fun pick(kind: CompanionKind): CompanionPicker {
        val state = form()
        withContext(Dispatchers.Main) { model.pick(state, kind) }
        return requireNotNull(form { it.picker != null }.picker)
    }
    private fun source(name: String): Uri {
        val file = File(dir, name)
        file.outputStream().use { sink ->
            instrumentation.context.assets.open("check-in-companion-v2/$name").use { it.copyTo(sink) }
        }
        return Uri.parse("content://companion.test/$name")
    }

    private fun showSettings(picker: ActivityResultRegistryOwner = compose.activity) {
        compose.setContent {
            MaterialTheme {
                CompositionLocalProvider(LocalActivityResultRegistryOwner provides picker) {
                    val nav = rememberNavController()
                    NavHost(nav, startDestination = "settings") {
                        composable("settings") {
                            Button({ nav.navigate("companion") }) { Text(stringResource(R.string.companion_title)) }
                        }
                        composable("companion") { entry ->
                            CompanionSettingsScreen(nav, entry, permit, onBack = { nav.popBackStack() }, model = model)
                        }
                    }
                }
            }
        }
        enterSettings()
    }

    private fun enterSettings() {
        val open = hasText(compose.activity.getString(R.string.companion_title)) and hasClickAction()
        compose.onNode(open).assertIsDisplayed().performTouchInput { click(center) }
        compose.waitUntil(12_000) {
            compose.onAllNodesWithTag("trial-scene-FOCUS").fetchSemanticsNodes().size == 1
        }
    }

    private fun leaveSettings() {
        val back = compose.activity.getString(R.string.action_back)
        compose.onNodeWithContentDescription(back).assertIsDisplayed().performTouchInput { click(center) }
        compose.waitUntil(12_000) { compose.onAllNodesWithContentDescription(back).fetchSemanticsNodes().isEmpty() }
    }

    private fun touch(control: SemanticsMatcher) {
        compose.onNode(control).performScrollTo().assertIsDisplayed().assertIsEnabled().performTouchInput { click(center) }
    }

    @Test fun independentFrozenSlotsSurviveCancelledAndWrongReplacementsAndOnlyApplyChangesSelection() = runBlocking<Unit> {
        val image = source("cat-clerk-r2.zip")
        val speech = source("playful-r2.json")
        suspend fun receive(ticket: CompanionPicker, uri: Uri?) = withContext(Dispatchers.Main) { model.receive(ticket, uri) }
        receive(pick(CompanionKind.APPEARANCE), image)
        val first = form { it.appearance.frozen != null }
        assertTrue(File(dir, requireNotNull(image.lastPathSegment)).delete())
        receive(pick(CompanionKind.APPEARANCE), null)
        assertSame(first.appearance.frozen, form { it.picker == null }.appearance.frozen)
        receive(pick(CompanionKind.APPEARANCE), speech)
        assertSame(first.appearance.frozen, form { it.notice == CompanionForm.Notice.FAILED }.appearance.frozen)
        receive(pick(CompanionKind.PERSONALITY), speech)
        val both = form { it.appearance.frozen != null && it.personality.frozen != null }
        assertTrue(File(dir, requireNotNull(speech.lastPathSegment)).delete())
        val liveSelection = library.selectionChanges.value
        withContext(Dispatchers.Main) { model.install(both, CompanionKind.APPEARANCE) }
        val half = form { it.appearance.entry != null }
        assertNull(half.appearance.frozen)
        assertSame(both.personality.frozen, half.personality.frozen)
        assertNull(library.catalog(half.access).selection)
        withContext(Dispatchers.Main) { model.apply(half) }
        assertSame(half, form { !it.busy })
        assertNull(library.catalog(half.access).selection)
        withContext(Dispatchers.Main) { model.install(half, CompanionKind.PERSONALITY) }
        val ready = form { it.appearance.entry != null && it.personality.entry != null && !it.busy }
        assertNull(library.catalog(ready.access).selection)
        assertEquals(liveSelection, library.selectionChanges.value)
        withContext(Dispatchers.Main) { model.apply(ready) }
        val applied = form { it.catalog.selection != null }
        assertEquals("小猫记录员", applied.catalog.selection!!.appearance!!.name)
        assertEquals("小小感叹号", applied.catalog.selection!!.personality!!.name)
        assertNull(applied.personality.frozen)
        assertEquals(3, openedDocuments.size)
    }

    @Test fun invalidatedPickerCannotPublishAcrossReentryOrAccountAba() = runBlocking<Unit> {
        val uri = source("playful-r2.json")
        val abandoned = pick(CompanionKind.PERSONALITY)
        withContext(Dispatchers.Main) { model.leave(); model.enter(permit) }
        val next = pick(CompanionKind.PERSONALITY)
        withContext(Dispatchers.Main) { model.receive(abandoned, uri) }
        assertTrue(openedDocuments.isEmpty())
        assertSame(next, form().picker)
        login(UUID.randomUUID().toString())
        login(account)
        withContext(Dispatchers.Main) { model.enter(permit); model.receive(next, uri) }
        val fresh = form()
        assertNull(fresh.picker)
        assertNull(fresh.personality.frozen)
        assertTrue(fresh.catalog.entries.isEmpty())
        assertTrue(openedDocuments.isEmpty())
    }

    @Test fun sampleStepsMakeNoChoiceAndAccountOffSurvivesReentryWithoutTouchingDevicePreference() = runBlocking<Unit> {
        val setup = form()
        val context = compose.activity
        showSettings()
        touch(hasTestTag("trial-scene-FOCUS"))
        compose.onNodeWithTag("trial-scene-FOCUS").assertIsSelected()
        compose.onNodeWithTag("companion-trial-fact").assertTextEquals(context.getString(R.string.trial_ready))
        touch(hasTestTag("companion-trial-next"))
        compose.onNodeWithTag("companion-trial-fact").assertTextEquals(context.getString(R.string.trial_timer_run))
        touch(hasTestTag("companion-trial-next"))
        compose.onNodeWithTag("companion-trial-fact").assertTextEquals(context.getString(R.string.trial_timer_pause))
        assertNull(library.catalog(setup.access).selection)
        touch(hasTestTag("companion-disable"))
        val disabled = form { it.catalog.selection?.mode == CompanionMode.OFF }
        val generation = disabled.generation
        assertEquals(1L, generation)
        leaveSettings()
        assertFalse(setup.access.isLive())
        enterSettings()
        val reopened = form()
        assertNotSame(setup.access, reopened.access)
        assertEquals(CompanionMode.OFF, reopened.catalog.selection?.mode)
        assertEquals(disabled.catalog.selection, library.catalog(reopened.access).selection)
        compose.onNodeWithTag("companion-disable").performScrollTo().assertIsDisplayed().assertIsNotEnabled()
        assertTrue(prefs.countCompanionEnabled.first())
        assertTrue(openedDocuments.isEmpty())
    }

    @Test fun touchBothImportSlotsApplyTheExactPairAndReopenItsDisabledSelection() = runBlocking<Unit> {
        val image = source("cat-clerk-r2.zip")
        val voice = source("playful-r2.json")
        lateinit var original: CompanionLibraryAccess
        val launched = CopyOnWriteArrayList<CompanionKind>()
        fun awaitControlResult(step: String, ready: (CompanionForm) -> Boolean): CompanionForm {
            // Tapping Import first requests a ticket. A following Compose frame registers
            // OpenDocument and launches it. A DataStore/StateFlow-only wait cannot run that frame.
            var confirmed: CompanionForm? = null
            try {
                compose.waitUntil(12_000) {
                    val current = (model.screen.value as? CompanionSettingsState.Editing)?.form
                    confirmed = current?.takeIf { !it.busy && ready(it) }
                    confirmed != null
                }
            } catch (timeout: ComposeTimeoutException) {
                val screen = model.screen.value
                val current = (screen as? CompanionSettingsState.Editing)?.form
                throw AssertionError("$step: screen=${screen.javaClass.simpleName}, live=${current?.access?.isLive()}, " +
                    "busy=${current?.busy}, ticket=${current?.picker?.kind}, notice=${current?.notice}, " +
                    "launched=$launched, opened=$openedDocuments", timeout)
            }
            return requireNotNull(confirmed)
        }
        val picker = object : ActivityResultRegistryOwner {
            override val activityResultRegistry = object : ActivityResultRegistry() {
                override fun <I, O> onLaunch(requestCode: Int, contract: ActivityResultContract<I, O>,
                    input: I, options: ActivityOptionsCompat?) {
                    check(contract is ActivityResultContracts.OpenDocument)
                    val types = (input as Array<*>).toList()
                    val (kind, file) = when {
                        "application/zip" in types -> CompanionKind.APPEARANCE to image
                        "application/json" in types -> CompanionKind.PERSONALITY to voice
                        else -> error("Unexpected document picker types: $types")
                    }
                    val current = (model.screen.value as CompanionSettingsState.Editing).form
                    assertSame(original, current.access)
                    assertTrue(current.access.isLive())
                    assertEquals(kind, current.picker?.kind)
                    assertTrue(requireNotNull(current.picker).launched)
                    launched.add(kind)
                    assertTrue(dispatchResult(requestCode, android.app.Activity.RESULT_OK, Intent().setData(file)))
                }
            }
        }
        showSettings(picker)
        original = (model.screen.value as CompanionSettingsState.Editing).form.access
        val context = compose.activity
        val install = hasText(context.getString(R.string.companion_install)) and hasClickAction()
        touch(hasTestTag("companion-pick-appearance"))
        awaitControlResult("Preview appearance") { it.appearance.frozen != null }
        assertEquals(listOf(CompanionKind.APPEARANCE), launched.toList())
        assertEquals(listOf(image.lastPathSegment), openedDocuments.toList())
        compose.onNodeWithTag("companion-apply").assertIsNotEnabled()
        touch(install)
        val installedImage = requireNotNull(awaitControlResult("Install appearance") { it.appearance.entry != null }.appearance.entry)
        touch(hasTestTag("companion-pick-personality"))
        awaitControlResult("Preview personality") { it.personality.frozen != null && it.appearance.entry == installedImage }
        assertEquals(listOf(CompanionKind.APPEARANCE, CompanionKind.PERSONALITY), launched.toList())
        compose.onNodeWithTag("companion-apply").assertIsNotEnabled()
        touch(install)
        val ready = awaitControlResult("Install personality") { it.appearance.entry == installedImage && it.personality.entry != null }
        assertNull(library.catalog(ready.access).selection)
        val installedVoice = requireNotNull(ready.personality.entry)
        touch(hasTestTag("companion-apply"))
        val applied = requireNotNull(awaitControlResult("Apply the pair") { it.catalog.selection?.mode == CompanionMode.FULL }.catalog.selection)
        assertEquals(installedImage, applied.appearance)
        assertEquals(installedVoice, applied.personality)
        assertEquals(1L, applied.generation)
        touch(hasTestTag("companion-disable"))
        val disabled = requireNotNull(awaitControlResult("Disable the pair") { it.catalog.selection?.mode == CompanionMode.OFF }.catalog.selection)
        assertEquals(applied.copy(generation = 2, mode = CompanionMode.OFF), disabled)

        leaveSettings()
        assertFalse(original.isLive())
        enterSettings()
        val reopened = awaitControlResult("Reopen disabled selection") { it.catalog.selection == disabled }
        assertNotSame(original, reopened.access)
        assertTrue(reopened.access.isLive())
        assertEquals(disabled, library.catalog(reopened.access).selection)
        val summary = context.getString(R.string.companion_selection,
            "${installedImage.name} · r${installedImage.revision}", "${installedVoice.name} · r${installedVoice.revision}",
            context.getString(R.string.companion_off))
        compose.onNodeWithText(summary).performScrollTo().assertIsDisplayed()
        compose.onNodeWithTag("companion-disable").performScrollTo().assertIsDisplayed().assertIsNotEnabled()
        assertTrue(prefs.countCompanionEnabled.first())
        assertEquals(listOf(image.lastPathSegment, voice.lastPathSegment), openedDocuments.toList())
    }
}
