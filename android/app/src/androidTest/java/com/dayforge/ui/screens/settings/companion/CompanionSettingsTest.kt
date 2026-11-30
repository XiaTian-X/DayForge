package com.dayforge.ui.screens.settings.companion

import android.content.res.AssetFileDescriptor
import android.net.Uri
import android.os.ParcelFileDescriptor
import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.lifecycle.ViewModelStore
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.dayforge.R
import com.dayforge.data.companion.CompanionKind
import com.dayforge.data.companion.CompanionLibrary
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
import java.util.concurrent.atomic.AtomicInteger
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
    private val opens = AtomicInteger()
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
            opens.incrementAndGet()
            val file = File(dir, requireNotNull(uri.lastPathSegment))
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
        assertEquals(3, opens.get())
    }

    @Test fun invalidatedPickerCannotPublishAcrossReentryOrAccountAba() = runBlocking<Unit> {
        val uri = source("playful-r2.json")
        val abandoned = pick(CompanionKind.PERSONALITY)
        withContext(Dispatchers.Main) { model.leave(); model.enter(permit) }
        val next = pick(CompanionKind.PERSONALITY)
        withContext(Dispatchers.Main) { model.receive(abandoned, uri) }
        assertEquals(0, opens.get())
        assertSame(next, form().picker)
        login(UUID.randomUUID().toString())
        login(account)
        withContext(Dispatchers.Main) { model.enter(permit); model.receive(next, uri) }
        val fresh = form()
        assertNull(fresh.picker)
        assertNull(fresh.personality.frozen)
        assertTrue(fresh.catalog.entries.isEmpty())
        assertEquals(0, opens.get())
    }

    @Test fun sampleStepsMakeNoChoiceAndAccountOffSurvivesReentryWithoutTouchingDevicePreference() = runBlocking<Unit> {
        val setup = form()
        val context = compose.activity
        compose.setContent { MaterialTheme { CompanionSettingsPanel(model, permit) {} } }
        compose.onNodeWithTag("trial-scene-FOCUS").performScrollTo().performClick()
        compose.onNodeWithTag("companion-trial-next").performScrollTo().performClick()
        compose.onNodeWithTag("companion-trial-fact").assertTextEquals(context.getString(R.string.trial_timer_run))
        compose.onNodeWithTag("companion-trial-next").performClick()
        compose.onNodeWithTag("companion-trial-fact").assertTextEquals(context.getString(R.string.trial_timer_pause))
        assertNull(library.catalog(setup.access).selection)
        compose.onNodeWithTag("companion-disable").performScrollTo().performClick()
        val disabled = form { it.catalog.selection?.mode == CompanionMode.OFF }
        val generation = disabled.generation
        assertEquals(1L, generation)
        withContext(Dispatchers.Main) { model.leave(); model.enter(permit) }
        assertEquals(CompanionMode.OFF, form().catalog.selection?.mode)
        assertTrue(prefs.countCompanionEnabled.first())
        assertEquals(0, opens.get())
    }
}
