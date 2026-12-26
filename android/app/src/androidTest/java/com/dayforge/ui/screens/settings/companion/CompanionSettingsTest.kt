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
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import androidx.core.app.ActivityOptionsCompat
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.lifecycle.ViewModelStore
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.dayforge.R
import com.dayforge.data.companion.CompanionActor
import com.dayforge.data.companion.CompanionCandidate
import com.dayforge.data.companion.CompanionCast
import com.dayforge.data.companion.CompanionTemperament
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
import com.dayforge.ui.companion.companionLine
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
        assertEquals("小小感叹号", applied.catalog.selection.personality!!.name)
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

    @Test fun motionIsAnExplicitAccountChoiceAndSurvivesCompactAndOffWithoutEnablingLegacyCounts() = runBlocking<Unit> {
        prefs.setCountCompanionEnabled(false)
        withContext(Dispatchers.Main) { model.enter(permit, force = true) }
        showSettings()
        val setup = form()
        assertFalse(setup.legacyCount)
        val revision = library.selectionChanges.value
        val motion = hasTestTag("companion-autonomous-motion")
        val apply = hasTestTag("companion-apply")
        fun mode(label: Int) = hasText(compose.activity.getString(label)) and hasClickAction()
        compose.onNode(motion).performScrollTo().assertIsDisplayed().assertHeightIsAtLeast(48.dp)
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Switch))
            .assert(hasText(compose.activity.getString(R.string.companion_autonomous_motion))).assertIsOff()
        touch(motion)
        compose.onNode(motion).assertIsOn()
        assertNull(library.selection(setup.access))
        assertEquals(revision, library.selectionChanges.value)
        leaveSettings()
        enterSettings()
        assertFalse(setup.access.isLive())
        compose.onNode(motion).assertIsOff()

        touch(motion)
        touch(apply)
        val full = form { it.catalog.selection?.autonomousMotion == true }
        val saved = requireNotNull(library.selection(full.access))
        assertEquals(CompanionMode.FULL, saved.mode)
        assertTrue(saved.autonomousMotion)
        leaveSettings()
        enterSettings()
        compose.onNode(motion).assertIsOn()
        touch(mode(R.string.companion_compact))
        compose.onNode(motion).assertDoesNotExist()
        touch(apply)
        val compact = form { it.catalog.selection?.mode == CompanionMode.COMPACT }
        assertEquals(saved.copy(generation = 2, mode = CompanionMode.COMPACT), library.selection(compact.access))
        touch(hasTestTag("companion-disable"))
        val disabled = form { it.catalog.selection?.mode == CompanionMode.OFF }
        assertEquals(saved.copy(generation = 3, mode = CompanionMode.OFF), library.selection(disabled.access))
        leaveSettings()
        enterSettings()
        compose.onNode(motion).assertDoesNotExist()
        touch(mode(R.string.companion_full))
        compose.onNode(motion).assertIsOn()
        touch(motion)
        compose.onNode(motion).assertIsOff()
        touch(apply)
        val quiet = form { it.catalog.selection?.mode == CompanionMode.FULL }
        assertEquals(saved.copy(generation = 4, autonomousMotion = false), library.selection(quiet.access))
        assertFalse(prefs.countCompanionEnabled.first())
        assertTrue(openedDocuments.isEmpty())
    }

    @Test fun catKeepsEachOfItsSixTemperamentsAfterApplyingAndReopening() = checkCast(CompanionActor.CAT)
    @Test fun pandaKeepsEachOfItsSixTemperamentsAfterApplyingAndReopening() = checkCast(CompanionActor.PANDA)

    private fun checkCast(actor: CompanionActor) = runBlocking<Unit> {
        showSettings()
        val resources = compose.activity.resources
        val shape = "companion-actor-${actor.name}"
        touch(hasTestTag(shape))
        var generation = 0L
        for (style in CompanionTemperament.entries.filterNot { it == CompanionTemperament.QUIET }) {
            val voice = "companion-temperament-${style.name}"
            touch(hasTestTag("trial-scene-WATER"))
            touch(hasTestTag("companion-trial-next"))
            touch(hasTestTag(voice))
            val draft = form { it.cast.actor == actor && it.cast.temperament == style }
            assertEquals(generation, library.catalog(draft.access).generation)
            compose.onNodeWithTag("companion-trial-fact").performScrollTo().assertIsDisplayed()
                .assertTextEquals(resources.getString(R.string.trial_count_start))
            compose.onNodeWithTag("companion-trial-actor").performScrollTo().assertIsDisplayed()
            touch(hasTestTag("companion-trial-next"))
            compose.onNodeWithTag("companion-trial-fact").assertTextEquals(resources.getString(R.string.trial_count_one))
            val expected = companionLine(resources, actor, style, "count_mark")
            if (expected == null) compose.onNodeWithTag("companion-trial-line").assertDoesNotExist()
            else compose.onNodeWithTag("companion-trial-line").assertTextEquals(expected)
            touch(hasTestTag("companion-apply"))
            generation++
            val applied = form { it.generation == generation }
            assertEquals(draft.cast, library.selection(applied.access)?.cast)
            assertTrue(applied.catalog.entries.isEmpty())
            leaveSettings()
            enterSettings()
            val fresh = form { it.generation == generation }
            assertFalse(draft.access.isLive())
            assertEquals(draft.cast, fresh.cast)
            assertNull(fresh.appearance.entry)
            assertNull(fresh.personality.entry)
            compose.onNodeWithTag(shape).assertIsSelected()
            compose.onNodeWithTag(voice).assertIsSelected()
        }
        assertEquals(6L, generation)
        assertTrue(prefs.countCompanionEnabled.first())
    }

    @Test fun disablingDiscardsDraftButExplicitlyApplyingOffCommitsBothSlots() = runBlocking<Unit> {
        showSettings()
        touch(hasTestTag("companion-actor-CAT"))
        touch(hasTestTag("companion-apply"))
        val saved = form { it.generation == 1L }
        assertEquals(CompanionActor.CAT, saved.cast.actor)
        assertEquals(CompanionTemperament.QUIET, saved.cast.temperament)
        touch(hasTestTag("companion-temperament-HURRIED"))
        touch(hasTestTag("companion-disable"))
        val disabled = form { it.generation == 2L }
        assertEquals(CompanionMode.OFF, disabled.mode)
        assertEquals(saved.cast, disabled.cast)
        leaveSettings()
        enterSettings()
        fun mode(label: Int) = hasText(compose.activity.getString(label)) and hasClickAction()
        touch(mode(R.string.companion_full))
        compose.onNodeWithTag("companion-temperament-QUIET").assertIsSelected()
        touch(hasTestTag("companion-temperament-HURRIED"))
        touch(mode(R.string.companion_off))
        touch(hasTestTag("companion-apply"))
        val applied = form { it.generation == 3L }
        assertEquals(CompanionMode.OFF, applied.mode)
        assertEquals(saved.cast.withTemperament(CompanionTemperament.HURRIED), applied.cast)
        leaveSettings()
        enterSettings()
        touch(mode(R.string.companion_full))
        compose.onNodeWithTag("companion-temperament-HURRIED").assertIsSelected()
        touch(hasTestTag("companion-actor-PANDA"))
        assertEquals(CompanionTemperament.HURRIED, form().cast.temperament)
        leaveSettings()
        enterSettings()
        assertEquals(applied.cast, form().cast)
        assertEquals(CompanionMode.OFF, form().mode)
        assertTrue(prefs.countCompanionEnabled.first())
    }

    @Test fun albumTryOnAndRestartNeverCommitAChoiceOrSurviveLeavingSettings() = runBlocking<Unit> {
        showSettings()
        val draft = form()
        val counts = prefs.countCompanionEnabled.first()
        touch(hasTestTag("trial-scene-ALBUM"))
        touch(hasTestTag("album-confirm"))
        touch(hasTestTag("album-equip"))
        touch(hasTestTag("album-restart"))
        compose.onNodeWithTag("album-wearing").assertExists()
        assertNull(library.selection(draft.access))
        assertEquals(draft.generation, library.catalog(draft.access).generation)
        leaveSettings()
        enterSettings()
        val reopened = form()
        touch(hasTestTag("trial-scene-ALBUM"))
        compose.onNodeWithTag("album-empty").assertExists()
        compose.onNodeWithTag("album-wearing").assertDoesNotExist()
        assertNull(library.selection(reopened.access))
        assertEquals(draft.generation, library.catalog(reopened.access).generation)
        assertEquals(counts, prefs.countCompanionEnabled.first())
        assertTrue(openedDocuments.isEmpty())
    }

    @Test fun overlapTrialCanPauseAskAndResolveOutOfOrderWithoutWritingOrChangingTheOwners() = runBlocking<Unit> {
        showSettings()
        val draft = form()
        touch(hasTestTag("companion-temperament-HURRIED"))
        touch(hasTestTag("trial-scene-TOGETHER"))
        touch(hasTestTag("trial-admit-STRETCH"))
        touch(hasTestTag("trial-admit-DRINK"))
        touch(hasTestTag("trial-timer-toggle"))
        touch(hasTestTag("trial-ask-STRETCH"))
        val context = compose.activity
        val target = context.getString(R.string.trial_stretch)
        val answer = context.getString(R.string.trial_answering, target)
        compose.onNodeWithTag("trial-answering").assertTextEquals(answer)
        touch(hasTestTag("trial-result-DRINK"))
        compose.onNodeWithTag("trial-deliver-SAVED").performClick()
        compose.onNodeWithTag("trial-answering").assertTextEquals(answer)
        compose.onNodeWithTag("companion-trial-fact").assertTextContains(context.getString(R.string.trial_timer_pause), true)
            .assertTextContains(context.getString(R.string.trial_stored), true)
            .assertTextContains(context.getString(R.string.trial_in_flight), true)
        touch(hasTestTag("trial-admit-WALK"))
        compose.onNodeWithTag("trial-answering").assertDoesNotExist()
        touch(hasTestTag("trial-result-STRETCH"))
        compose.onNodeWithTag("trial-deliver-UNKNOWN").performClick()
        compose.onNodeWithTag("companion-trial-fact").assertTextContains(context.getString(R.string.trial_uncertain), true)
        assertEquals(draft.generation, library.catalog(draft.access).generation)
        assertNull(library.selection(draft.access))
        assertTrue(openedDocuments.isEmpty())
    }

    @Test fun groupFinishRequiresAllVerifiedAddsAndIsCancelledByQuestionsOrAReplacementInput() {
        val a = TrialTask.STRETCH
        val b = TrialTask.DRINK
        val c = TrialTask.WALK
        val start = OverlapTrial(paused = true).admit(a).admit(b)
        assertTrue(start.busy)
        val previous = OverlapTrial().admit(a).choose(a, TrialResult.UNKNOWN).settle().admit(b)
        assertFalse(previous.busy)
        val independent = previous.admit(c)
        assertTrue(independent.busy)
        assertTrue(independent.choose(c, TrialResult.SAVED).choose(b, TrialResult.SAVED).canCloseGroup)
        val older = start.choose(a, TrialResult.SAVED)
        assertEquals(TrialBeat.REST, older.beat)
        assertEquals(b, older.waiting)
        assertEquals(a, start.choose(b, TrialResult.SAVED).settle().waiting)
        for ((early, late) in listOf(a to b, b to a)) {
            val first = start.choose(early, TrialResult.READING)
            assertFalse(first.canCloseGroup)
            val half = first.choose(early, TrialResult.SAVED)
            assertTrue(half.busy)
            val end = half.choose(late, TrialResult.SAVED)
            val relief = end.settle()
            assertEquals(TrialBeat.RELIEF, relief.beat)
            assertEquals(TrialBeat.REST, relief.settle().beat)
            assertEquals("timer_pause", relief.settle().timerPose)
            assertFalse(end.admit(c).busy)
            assertFalse(end.admit(c).choose(c, TrialResult.SAVED).canCloseGroup)
            val three = half.admit(c).choose(late, TrialResult.SAVED)
            assertFalse(three.canCloseGroup)
            assertTrue(three.choose(c, TrialResult.SAVED).canCloseGroup)
            assertFalse(half.ask(late).rest().choose(late, TrialResult.SAVED).canCloseGroup)
            assertFalse(half.choose(early, TrialResult.REVERSED).choose(late, TrialResult.SAVED).canCloseGroup)
            for (failure in listOf(TrialResult.UNCHANGED, TrialResult.UNKNOWN, TrialResult.REVERSED, TrialResult.REJECTED)) {
                assertFalse(half.choose(late, failure).canCloseGroup)
            }
            assertFalse(first.choose(early, TrialResult.REFRESH).choose(late, TrialResult.SAVED).canCloseGroup)
        }
    }

    @Test fun installedSlotsKeepTheSameFactWhenImageAndVoiceArriveOutOfOrderOrExpire() = runBlocking<Unit> {
        val owner = form()
        val access = owner.access
        fun material(kind: CompanionKind, path: String) = CompanionCandidate.parse(
            access, kind, instrumentation.context.assets.open(path).use { it.readBytes() }, access::checkLive)
        val cat = material(CompanionKind.APPEARANCE, "check-in-companion-v1/cat-clerk-v1.zip")
        val voice = material(CompanionKind.PERSONALITY, "check-in-companion-v2/playful-r2.json")
        val imageSlot = CompanionSlot(library.install(access, cat))
        val voiceSlot = CompanionSlot(library.install(access, voice))
        val imported = owner.copy(appearance = imageSlot, personality = voiceSlot)
        val current = mutableStateOf(owner)
        var imageRead = CompletableDeferred<CompanionCandidate>()
        var voiceRead = CompletableDeferred<CompanionCandidate>()
        compose.setContent {
            val style = current.value
            val image = trialMaterial(style, CompanionKind.APPEARANCE) { _, _ -> imageRead.await() }
            val speech = trialMaterial(style, CompanionKind.PERSONALITY) { _, _ -> voiceRead.await() }
            MaterialTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    CompanionTrial(image, speech, style.cast, style.mode)
                }
            }
        }
        val fact = compose.onNodeWithTag("companion-trial-fact")
        val line = compose.onNodeWithTag("companion-trial-line")
        val image = compose.onNodeWithTag("companion-trial-actor", useUnmergedTree = true)
        val en = "Tap! Even my pen is keeping time."
        val zh = "嗒，笔尖也跟着打拍子！"
        val chinese = compose.activity.resources.configuration.locales[0].language == "zh"
        val saved = compose.activity.getString(R.string.trial_count_one)
        fun shown(tag: String, visible: Boolean) = compose.waitUntil(10_000) {
            compose.onAllNodesWithTag(tag).fetchSemanticsNodes().size == if (visible) 1 else 0
        }

        touch(hasTestTag("trial-scene-WATER"))
        touch(hasTestTag("companion-trial-next"))
        touch(hasTestTag("companion-trial-next"))
        fact.assertTextEquals(saved)
        compose.runOnIdle { current.value = imported }
        shown("trial-image-status", true)
        shown("trial-voice-status", true)
        image.assertDoesNotExist()
        line.assertDoesNotExist()
        fact.assertTextEquals(saved)
        voiceRead.complete(voice)
        shown("trial-voice-status", false)
        image.assertDoesNotExist()
        line.assertDoesNotExist()
        imageRead.complete(cat)
        shown("trial-image-status", false)
        fact.assertTextEquals(saved)
        line.assertTextEquals(if (chinese) zh else en)
        touch(hasTestTag("trial-language"))
        line.assertTextEquals(if (chinese) en else zh)
        touch(hasTestTag("trial-language"))
        compose.runOnIdle { current.value = owner }
        fact.assertTextEquals(saved)
        imageRead = CompletableDeferred()
        voiceRead = CompletableDeferred()
        compose.runOnIdle { current.value = imported }
        shown("trial-image-status", true)
        imageRead.complete(cat)
        shown("trial-image-status", false)
        shown("trial-voice-status", true)
        line.assertDoesNotExist()
        compose.runOnIdle { current.value = imported.copy(
            personality = CompanionSlot(), cast = CompanionCast().withTemperament(CompanionTemperament.TACITURN)) }
        shown("trial-voice-status", false)
        voiceRead.complete(voice)
        line.assertDoesNotExist()
        fact.assertTextEquals(saved)
        assertNull(library.selection(access))
        assertTrue(openedDocuments.isEmpty())
    }

    @Test fun corruptAndTemporarilyUnavailableSlotsNeverBorrowTheBuiltinOrItsSpeech() = runBlocking<Unit> {
        val owner = form()
        val access = owner.access
        val bytes = instrumentation.context.assets.open("check-in-companion-v2/cat-clerk-r2.zip").use { it.readBytes() }
        val candidate = CompanionCandidate.parse(access, CompanionKind.APPEARANCE, bytes, access::checkLive)
        val entry = library.install(access, candidate)
        val imported = owner.copy(appearance = CompanionSlot(entry))
        val current = mutableStateOf(imported)
        var offline = true
        compose.setContent {
            val style = current.value
            val image = trialMaterial(style, CompanionKind.APPEARANCE) { request, slot ->
                if (offline) throw java.io.IOException("Interrupted read")
                model.material(request, slot)
            }
            MaterialTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    CompanionTrial(image, TrialMaterial.Builtin, style.cast, style.mode)
                }
            }
        }
        fun notice(label: Int) {
            val text = compose.activity.getString(label)
            compose.waitUntil(12_000) {
                compose.onAllNodes(hasTestTag("trial-image-status") and hasText(text, substring = true))
                    .fetchSemanticsNodes().size == 1
            }
            compose.onNodeWithTag("companion-trial-actor", useUnmergedTree = true).assertDoesNotExist()
            compose.onNodeWithTag("companion-trial-line").assertDoesNotExist()
        }
        touch(hasTestTag("trial-scene-WATER"))
        touch(hasTestTag("companion-trial-next"))
        touch(hasTestTag("companion-trial-next"))
        notice(R.string.companion_load_unavailable)
        compose.runOnIdle { current.value = owner }
        compose.onNodeWithTag("trial-image-status").assertDoesNotExist()
        File(dir, "companion-library-v1/${access.owner}/${entry.instance}.pack").writeText("invalid")
        compose.runOnIdle { offline = false; current.value = imported }
        notice(R.string.companion_load_damaged)
        compose.runOnIdle { current.value = owner.copy(cast = CompanionCast(actorId = "future_actor")) }
        notice(R.string.companion_unknown_builtin)
        compose.onNodeWithTag("companion-trial-fact").assertTextEquals(compose.activity.getString(R.string.trial_count_one))
        assertFalse(current.value.canApply)
        assertNull(library.selection(access))
    }

    @Test fun staleMotionDraftCannotOverrideANewerSelection() = runBlocking<Unit> {
        val setup = form()
        withContext(Dispatchers.Main) { model.motion(setup, true) }
        val draft = form { it.autonomousMotion }
        val newer = library.apply(setup.access, setup.generation, null, null, CompanionMode.COMPACT)
        withContext(Dispatchers.Main) { model.apply(draft) }
        val refreshed = form { it.notice == CompanionForm.Notice.RECHECK }
        assertFalse(refreshed.autonomousMotion)
        assertEquals(newer, refreshed.catalog.selection)
        assertEquals(newer, library.selection(refreshed.access))
        assertTrue(prefs.countCompanionEnabled.first())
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
        compose.onNodeWithTag("companion-autonomous-motion").assertDoesNotExist()
        assertEquals(listOf(CompanionKind.APPEARANCE), launched.toList())
        assertEquals(listOf(image.lastPathSegment), openedDocuments.toList())
        compose.onNodeWithTag("companion-apply").assertIsNotEnabled()
        touch(install)
        val installedImage = requireNotNull(awaitControlResult("Install appearance") { it.appearance.entry != null }.appearance.entry)
        compose.onNodeWithTag("companion-autonomous-motion").assertDoesNotExist()
        touch(hasTestTag("companion-pick-personality"))
        awaitControlResult("Preview personality") { it.personality.frozen != null && it.appearance.entry == installedImage }
        assertEquals(listOf(CompanionKind.APPEARANCE, CompanionKind.PERSONALITY), launched.toList())
        compose.onNodeWithTag("companion-apply").assertIsNotEnabled()
        touch(install)
        val ready = awaitControlResult("Install personality") { it.appearance.entry == installedImage && it.personality.entry != null }
        assertNull(library.catalog(ready.access).selection)
        val installedVoice = requireNotNull(ready.personality.entry)
        compose.waitUntil(12_000) {
            compose.onAllNodes(hasTestTag("companion-apply") and isEnabled()).fetchSemanticsNodes().size == 1
        }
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
