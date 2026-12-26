package com.dayforge.data.companion

import android.content.res.AssetFileDescriptor
import android.net.Uri
import android.os.ParcelFileDescriptor
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.dayforge.data.local.TokenManager
import com.dayforge.domain.service.AccountSessionCoordinator
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewModelScope
import com.dayforge.ui.companion.CompanionDisplayModel
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CompanionLibraryTest {
    private val app = InstrumentationRegistry.getInstrumentation()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val sessions = AccountSessionCoordinator()
    private lateinit var parent: File
    private lateinit var tokens: TokenManager
    private lateinit var library: CompanionLibrary
    private lateinit var access: CompanionLibraryAccess
    private val documents = mutableMapOf<Uri, File>()
    private val opens = mutableMapOf<Uri, Int>()
    private var onOpen = {}
    private fun id(n: Int) = "dd000000-0000-4000-8000-${n.toString().padStart(12, '0')}"
    private fun reopen() = CompanionLibrary(parent, tokens, sessions) { uri, _ ->
        opens[uri] = opens.getOrDefault(uri, 0) + 1
        onOpen()
        val file = documents.getValue(uri)
        AssetFileDescriptor(ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY), 0, file.length())
    }
    private suspend fun login(user: Int = 1, server: Int = 2, epoch: Int = 3): CompanionLibraryAccess {
        sessions.exclusive {
            tokens.saveLoginSession("synthetic-access", "synthetic-refresh", "member", id(user), false)
            tokens.saveServerIdentity(id(server), id(epoch))
        }
        return library.capture(requireNotNull(tokens.localFactAccess()).session) { true }
    }

    @Before fun setup() = runBlocking<Unit> {
        check(app.targetContext.packageName == "com.dayforge.testbed")
        parent = Files.createTempDirectory(app.targetContext.noBackupFilesDir.toPath(), "companion-test-").toFile()
        tokens = TokenManager(PreferenceDataStoreFactory.create(scope = scope, produceFile = { File(parent, "auth.preferences_pb") }))
        library = reopen()
        access = login()
    }
    @After fun cleanup() = runBlocking<Unit> {
        scope.coroutineContext[Job]!!.cancelAndJoin()
        if (::parent.isInitialized) assertTrue(parent.deleteRecursively())
    }

    private val appearance = CompanionKind.APPEARANCE
    private val personality = CompanionKind.PERSONALITY
    private fun sample(kind: CompanionKind, v: Int): ByteArray {
        val filename = when (kind) {
            CompanionKind.APPEARANCE -> if (v == 1) "cat-clerk-v1.zip" else "cat-clerk-r2.zip"
            CompanionKind.PERSONALITY -> if (v == 1) "playful-v1.json" else "playful-r2.json"
        }
        return app.context.assets.open("check-in-companion-v$v/$filename").use { it.readBytes() }
    }
    private fun candidate(kind: CompanionKind, v: Int, bytes: ByteArray = sample(kind, v)) =
        CompanionCandidate.parse(access, kind, bytes, access::checkLive)
    private fun document(kind: CompanionKind, v: Int): Uri {
        val uri = Uri.parse("content://companion.test/${kind.name}-$v")
        documents[uri] = File(parent, "${kind.name}-$v").also { it.writeBytes(sample(kind, v)) }
        return uri
    }
    private suspend fun rejected(action: suspend () -> Unit) {
        try { action(); fail("Expected rejection") }
        catch (e: kotlinx.coroutines.CancellationException) { throw e }
        catch (_: Exception) { }
    }

    @Test fun bothSourcesOpenOnceAndMixedPairSurvivesReopenWithOriginalPixelsAndSpeech() = runBlocking<Unit> {
        val imageSource = document(appearance, 1)
        val speechSource = document(personality, 2)
        val image = library.preview(access, appearance, imageSource) { true }
        assertTrue(documents.remove(imageSource)!!.delete())
        val speech = library.preview(access, personality, speechSource) { true }
        assertTrue(documents.remove(speechSource)!!.delete())
        assertEquals("小猫记录员", image.name)
        assertEquals(setOf("idle", "writing", "celebrate", "concerned"), image.features)
        assertEquals(setOf("zh", "en"), speech.features)
        val imageEntry = library.install(access, image)
        assertNull(library.catalog(access).selection)
        assertEquals("Tap! Even my pen is keeping time.", speech.line("count_saved", "en"))
        val speechEntry = library.install(access, speech)
        val chosen = library.apply(access, 0, imageEntry, speechEntry, CompanionMode.FULL)
        assertEquals(1L, chosen.generation)
        library = reopen()
        assertEquals(chosen, library.catalog(access).selection)
        val loaded = library.read(access, imageEntry)
        val light = requireNotNull(loaded.raster("idle", false, 96))
        val darkFallback = requireNotNull(loaded.raster("timer_focus", true, 96))
        assertTrue(light.sameAs(darkFallback))
        assertTrue((0 until 96).any { light.getPixel(it, 48) != 0 })
        val persisted = library.read(access, speechEntry)
        assertEquals("嗒，笔尖也跟着打拍子！", persisted.line("count_saved", "zh"))
        assertEquals("neutral", persisted.voice("unknown"))
        assertNull(persisted.line("unknown", "en"))
        assertNull(persisted.line("count_saved", "fr"))
        assertEquals(mapOf(imageSource to 1, speechSource to 1), opens)
    }

    @Test fun authenticatedModeIsReadyBeforeEitherPackAndOldReadExpiresOnDisable() = runBlocking<Unit> {
        assertNull(library.selection(access))
        val cat = library.install(access, candidate(appearance, 1))
        val voice = library.install(access, candidate(personality, 1))
        val pick = library.apply(access, 0, cat, voice, CompanionMode.FULL)
        val store = ViewModelStore()
        lateinit var model: CompanionDisplayModel
        var job: Job? = null
        try {
            val before = companionDecoder.withLock {
                withContext(Dispatchers.Main.immediate) {
                    model = CompanionDisplayModel(tokens, library).also { store.put("cold-mode", it) }
                    job = requireNotNull(model.viewModelScope.coroutineContext[Job])
                }
                withTimeout(5_000) { model.display.first { it?.mode == CompanionMode.FULL }!! }.also {
                    assertTrue(it.loadingAppearance && it.loadingPersonality)
                    assertNull(it.appearance)
                    assertNull(it.personality)
                }
            }
            val read = requireNotNull(before.modeRead)
            assertTrue(before.live())
            assertEquals(access.session, read.session)
            assertEquals(true, read.invitations())
            val loaded = withTimeout(10_000) { model.display.first { it?.appearance != null && it.personality != null }!! }
            assertSame(read, loaded.modeRead)
            assertEquals(cat.digest, loaded.appearance!!.digest)
            assertEquals(voice.digest, loaded.personality!!.digest)
            assertEquals(pick, library.selection(access))
            library.disable(access, pick.generation)
            assertFalse(loaded.live())
            assertNull(read.invitations())
            val off = withTimeout(5_000) { model.display.first { it?.mode == CompanionMode.OFF }!! }
            assertFalse(off.legacyAllowed)
            assertEquals(false, off.modeRead!!.invitations())
        } finally {
            withContext(Dispatchers.Main.immediate) { store.clear() }
            withTimeout(5_000) { job?.join() }
        }
    }

    @Test fun deletingOldAppearanceKeepsAllSharedPosesAndOldDraftCannotBindReinstalledVersion() = runBlocking<Unit> {
        val base = candidate(appearance, 1)
        val extra = candidate(appearance, 2)
        val first = library.install(access, base)
        val second = library.install(access, extra)
        val oldVoice = library.install(access, candidate(personality, 1))
        val saved = library.apply(access, 0, second, oldVoice, CompanionMode.FULL)
        rejected { library.delete(access, second) }
        library.delete(access, first)
        val loaded = library.read(access, second)
        for (pose in base.features) {
            assertTrue(requireNotNull(base.raster(pose, false, 80)).sameAs(loaded.raster(pose, false, 80)))
        }
        assertTrue(loaded.features.containsAll(setOf("count_mark", "timer_focus", "timer_pause")))
        assertFalse(requireNotNull(loaded.raster("idle", false, 80)).sameAs(loaded.raster("timer_focus", false, 80)))
        val replacement = library.install(access, base)
        assertEquals(first.digest, replacement.digest)
        assertNotEquals(first.instance, replacement.instance)
        rejected { library.apply(access, saved.generation, first, oldVoice, CompanionMode.COMPACT) }
        rejected { library.apply(access, 0, replacement, oldVoice, CompanionMode.COMPACT) }
        assertEquals(saved, library.catalog(access).selection)
    }

    @Test fun normalizedContentIsIdempotentAndDeletedIdentitiesRetainOnlyDigest() = runBlocking<Unit> {
        val original = candidate(personality, 2)
        val text = sample(personality, 2).toString(Charsets.UTF_8)
        val reordered = text.replace("\"format_version\": 2,", "").replace("\"revision\": 2,", "\"revision\": 2, \"format_version\": 2,")
        val same = candidate(personality, 2, reordered.toByteArray())
        val other = candidate(personality, 2, text.replace("小小感叹号", "同版改名").toByteArray())
        assertEquals(original.digest, same.digest)
        val entry = library.install(access, original)
        assertEquals(entry, library.install(access, same))
        rejected { library.install(access, other) }
        library.delete(access, entry)
        assertTrue(library.catalog(access).entries.isEmpty())
        val dir = File(parent, "companion-library-v1/${access.owner}")
        assertEquals(listOf("catalog.json"), dir.list()!!.toList())
        val ledger = File(dir, "catalog.json").readText()
        assertTrue(ledger.contains(entry.digest))
        assertFalse(ledger.contains(entry.instance))
        assertFalse(ledger.contains(entry.name))
        rejected { library.install(access, other) }
        assertNotEquals(entry.instance, library.install(access, same).instance)
    }

    @Test fun explicitOffPersistsFirstChoiceAndCanDisableDamagedSelectedSlot() = runBlocking<Unit> {
        val first = library.disable(access, 0)
        assertEquals(CompanionMode.OFF, first.mode)
        assertEquals(first, reopen().catalog(access).selection)
        val voice = library.install(access, candidate(personality, 1))
        val active = library.apply(access, first.generation, null, voice, CompanionMode.FULL)
        val dir = File(parent, "companion-library-v1/${access.owner}")
        File(dir, "${voice.instance}.pack").writeBytes(byteArrayOf(0))
        assertEquals(setOf(voice), library.catalog(access).damaged)
        rejected { library.install(access, candidate(personality, 1)) }
        rejected { library.apply(access, active.generation, null, voice, CompanionMode.COMPACT) }
        val off = library.disable(access, active.generation)
        assertEquals(voice, off.personality)
        assertEquals(CompanionMode.OFF, off.mode)
        assertEquals(off, reopen().catalog(access).selection)
        rejected { library.delete(access, voice) }
    }

    @Test fun authGenerationOwnerReplicaAndPickerLifetimeNeverCrossOrReopenAStaleUri() = runBlocking<Unit> {
        val original = access
        val uri = document(personality, 1)
        val draft = library.preview(original, personality, uri) { true }
        val entry = library.install(original, draft)
        val location = CompanionPosition(.21f, .74f)
        library.savePosition(original, "dashboard", location)
        val index = File(parent, "companion-library-v1/${original.owner}/catalog.json")
        val oldPosition = org.json.JSONObject(index.readText()).getJSONObject("positions").getJSONObject("dashboard")
        assertEquals(setOf("x", "y"), oldPosition.keys().asSequence().toSet())
        assertEquals(location, reopen().position(original, "dashboard"))
        val header = CompanionPosition(.33f, .12f, header = true)
        library.savePosition(original, "habits", header)
        assertEquals(header, reopen().position(original, "habits"))
        val generic = org.json.JSONObject(index.readText()).getJSONObject("positions").getJSONObject("habits")
        assertEquals(setOf("x", "y", "header"), generic.keys().asSequence().toSet())
        assertTrue(generic.getBoolean("header"))
        assertEquals(0L, library.catalog(original).generation)
        var live = true
        onOpen = { live = false }
        rejected { library.preview(original, personality, uri) { live } }
        onOpen = {}
        rejected { library.preview(original, personality, uri) { false } }
        val opened = opens[uri]
        for (foreign in listOf(Triple(5, 2, 3), Triple(1, 4, 3), Triple(1, 2, 4))) {
            val current = login(foreign.first, foreign.second, foreign.third)
            assertFalse(original.isLive())
            assertNull(draft.line("check_saved", "zh"))
            assertTrue(library.catalog(current).entries.isEmpty())
            assertNull(library.position(current, "dashboard"))
            assertNull(library.position(current, "habits"))
            rejected { library.read(current, entry) }
            rejected { library.install(current, draft) }
        }
        val again = login()
        rejected { library.preview(original, personality, uri) { true } }
        assertEquals(opened, opens[uri])
        assertEquals(location, library.position(again, "dashboard"))
        assertEquals(header, library.position(again, "habits"))
        assertNull(library.position(again, "goals"))
        assertEquals(listOf(entry), library.catalog(again).entries)
        rejected { library.preview(again, appearance, uri) { true } }
        assertEquals(listOf(entry), library.catalog(again).entries)
    }

    @Test fun weeklyCelebrationIsClaimedOnceForTheOriginalBusinessDayAndNamespace() = runBlocking<Unit> {
        fun claim(origin: CompanionLibraryAccess, day: String, fact: String = id(30), round: String? = null) =
            com.dayforge.data.repository.WidgetFactClaim(origin.session.authentication.userId,
                origin.session.authentication.generation, origin.session.serverInstanceId, origin.session.syncEpoch,
                null, 1, id(10), kotlinx.serialization.json.JsonObject(emptyMap()), day, "Asia/Shanghai", fact, null, null,
                challengeContract = if (round == null) 0 else 1,
                roundHead = round?.let { com.dayforge.domain.model.ChallengeRoundHead(id(10), it, 1) })
        val source = claim(access, "2026-11-30")
        assertTrue(library.claimFirstWeek(access, source))
        assertFalse(library.claimFirstWeek(access, source))
        assertFalse(reopen().claimFirstWeek(access, claim(access, "2026-11-30", fact = id(31))))
        assertFalse(library.claimFirstWeek(access, claim(access, "2026-11-29")))
        assertTrue(library.claimFirstWeek(access, claim(access, "2026-11-30", round = id(41))))
        val other = login(user = 2)
        assertFalse(library.claimFirstWeek(other, source))
        assertTrue(library.claimFirstWeek(other, claim(other, "2026-11-30")))
        val back = login()
        assertFalse(library.claimFirstWeek(back, claim(back, "2026-11-30")))
        assertTrue(library.claimFirstWeek(back, claim(back, "2026-12-08")))
        assertTrue(library.catalog(back).entries.isEmpty())
        assertEquals(0L, library.catalog(back).generation)
    }

    @Test fun unavailableCatalogReadDoesNotLabelAnIntactInstalledSlotDamaged() = runBlocking<Unit> {
        val cat = library.install(access, candidate(appearance, 1))
        val pick = library.apply(access, 0, cat, null, CompanionMode.FULL)
        var unavailable = false
        val files = CompanionFiles(parent, access.owner, {
            access.checkLive()
            if (unavailable) throw IOException("temporary")
        })
        unavailable = true
        assertTrue(files.catalog().damaged.isEmpty())
        assertThrows(IOException::class.java) { files.apply(1, cat, null, CompanionMode.FULL) }
        unavailable = false
        assertEquals(pick, files.selection())
        assertEquals(cat.digest, library.read(access, cat).digest)
        val data = File(parent, "companion-library-v1/${access.owner}/${cat.instance}.pack")
        val bytes = data.readBytes()
        bytes[0] = (bytes[0].toInt() xor 1).toByte()
        data.writeBytes(bytes)
        assertEquals(setOf(cat), files.catalog().damaged)
    }

    @Test fun allTwelveCastsRoundTripWithLegacyAndInstalledSlotsRemainingIndependent() = runBlocking<Unit> {
        val styles = CompanionTemperament.entries.filterNot { it == CompanionTemperament.QUIET }
        val image = library.install(access, candidate(appearance, 1))
        val voice = library.install(access, candidate(personality, 2))
        val seen = mutableSetOf<CompanionCast>()
        var latest = library.apply(access, 0, null, null, CompanionMode.FULL, true)
        assertEquals(CompanionCast(), latest.cast)
        for (actor in CompanionActor.entries) for (style in styles) {
            val cast = CompanionCast().withActor(actor).withTemperament(style)
            assertTrue(seen.add(cast))
            latest = library.apply(access, latest.generation, null, null, CompanionMode.FULL, cast = cast)
            val restored = requireNotNull(reopen().selection(access))
            assertEquals(latest, restored)
            assertEquals(actor, restored.cast.actor)
            assertEquals(style, restored.cast.temperament)
            assertTrue(restored.autonomousMotion)
        }
        assertEquals(12, seen.size)
        val last = latest.cast
        val customArt = library.apply(access, latest.generation, image, null, CompanionMode.FULL, cast = last)
        assertEquals(image, customArt.appearance)
        assertEquals(last.temperament, customArt.cast.temperament)
        val customVoice = library.apply(access, customArt.generation, null, voice, CompanionMode.FULL, cast = last)
        assertEquals(voice, customVoice.personality)
        assertEquals(last.actor, customVoice.cast.actor)
        assertEquals(customVoice, reopen().selection(access))
        val both = library.apply(access, customVoice.generation, image, voice, CompanionMode.FULL, cast = last)
        assertEquals(CompanionCast(), both.cast)
        assertEquals(both, reopen().selection(access))
        val other = login(user = 5)
        assertNull(library.selection(other))
        assertEquals(both, reopen().selection(login()))
    }

    @Test fun oldCatalogStaysStrictAndFutureBuiltinsCanBeDisabledOrExplicitlyReplaced() = runBlocking<Unit> {
        val root = File(parent, "companion-library-v1")
        val original = library.apply(access, 0, null, null, CompanionMode.FULL)
        val index = File(root, "${access.owner}/catalog.json")
        val old = index.readText()
        val cat = CompanionCast().withActor(CompanionActor.CAT).withTemperament(CompanionTemperament.CALM)
        val next = library.apply(access, original.generation, null, null, CompanionMode.FULL, cast = cat)
        assertEquals(old.replace("\"generation\":1", "\"generation\":2"), index.readText())
        assertEquals(listOf("catalog.json"), requireNotNull(index.parentFile?.list()).toList())
        val marker = File(root, "${access.owner}.cast")
        marker.writeText("${next.generation}\nfuture_actor\nfuture_voice")
        val future = requireNotNull(reopen().selection(access))
        assertNull(future.cast.actor)
        assertNull(future.cast.temperament)
        val off = library.disable(access, next.generation)
        assertEquals(CompanionMode.OFF, off.mode)
        assertEquals(future.cast, off.cast)
        assertEquals(off, reopen().selection(access))
        rejected { library.apply(access, off.generation, null, null, CompanionMode.FULL, cast = off.cast) }
        assertEquals(off, reopen().selection(access))
        val explicit = library.apply(access, off.generation, null, null, CompanionMode.FULL, cast = cat)
        assertEquals(cat, explicit.cast)
        // Simulate an older release publishing a new choice with no cast extension.
        index.writeText(old)
        assertEquals(original, reopen().selection(access))
        assertFalse(marker.exists())
    }

    @Test fun bothSlotsAndMotionUseTheSameConfirmationEvenWhenTheWriterIsInterrupted() = runBlocking<Unit> {
        val choice = CompanionCast().withActor(CompanionActor.CAT).withTemperament(CompanionTemperament.HURRIED)
        val root = File(parent, "companion-library-v1")
        val pending = File(root, "${access.owner}.cast-next")
        val before = CompanionFiles(parent, access.owner, {
            if (pending.exists()) throw IOException("before confirmation")
            access.checkLive()
        })
        assertThrows(IOException::class.java) { before.apply(0, null, null, CompanionMode.FULL, true, choice) }
        assertTrue(pending.exists())
        assertNull(reopen().selection(access))
        assertFalse(pending.exists())
        val after = CompanionFiles(parent, access.owner, access::checkLive) { throw IOException("after confirmation") }
        assertThrows(IOException::class.java) { after.apply(0, null, null, CompanionMode.FULL, true, choice) }
        val restored = requireNotNull(reopen().selection(access))
        assertEquals(choice, restored.cast)
        assertTrue(restored.autonomousMotion)
        assertEquals(1L, restored.generation)
        assertFalse(pending.exists())
        rejected { library.apply(access, 0, null, null, CompanionMode.FULL, false, CompanionCast()) }
        assertEquals(restored, reopen().selection(access))
        val disabled = library.disable(access, restored.generation)
        assertEquals(choice, disabled.cast)
        assertEquals(disabled, reopen().selection(access))
    }

    @Test fun motionIsScopedToTheOriginalSelectionAndNeverChangesTheV1CatalogShape() = runBlocking<Unit> {
        val root = File(parent, "companion-library-v1")
        val dir = File(root, access.owner)
        val old = library.apply(access, 0, null, null, CompanionMode.FULL)
        assertFalse(old.autonomousMotion)
        val before = File(dir, "catalog.json").readText()
        val optedIn = library.apply(access, old.generation, null, null, CompanionMode.FULL, true)
        assertTrue(optedIn.autonomousMotion)
        assertEquals(before.replace("\"generation\":1", "\"generation\":2"), File(dir, "catalog.json").readText())
        assertEquals(listOf("catalog.json"), requireNotNull(dir.list()).toList())
        rejected { library.apply(access, old.generation, null, null, CompanionMode.FULL, false) }
        assertEquals(optedIn, reopen().selection(access))
        val off = library.disable(access, optedIn.generation)
        assertTrue(off.autonomousMotion)
        val other = login(user = 4)
        assertFalse(library.apply(other, 0, null, null, CompanionMode.FULL).autonomousMotion)
        val back = login()
        assertEquals(off, reopen().selection(back))
        val enabled = library.apply(back, off.generation, null, null, CompanionMode.FULL)
        assertTrue(enabled.autonomousMotion)
        val optedOut = library.apply(back, enabled.generation, null, null, CompanionMode.FULL, false)
        assertFalse(optedOut.autonomousMotion)
        assertEquals(optedOut, reopen().selection(back))
    }

    @Test fun leavingSettingsAfterConfirmationNotifiesTheAlreadyVisibleDisplayExactlyOnce() = runBlocking<Unit> {
        val first = library.apply(access, 0, null, null, CompanionMode.FULL, true)
        val store = ViewModelStore()
        val model = withContext(Dispatchers.Main.immediate) {
            CompanionDisplayModel(tokens, library).also { store.put("visible", it) }
        }
        try {
            val old = withTimeout(5_000) { model.display.first { it?.autonomousMotion == true }!! }
            val before = library.selectionChanges.value
            val intent = File(parent, "companion-library-v1/${access.owner}/catalog.intent")
            var left = false
            val settings = library.capture(access.session) {
                if (intent.exists()) left = true
                !left
            }
            rejected { library.apply(settings, first.generation, null, null, CompanionMode.FULL, false) }
            assertTrue(left)
            assertEquals(before + 1, library.selectionChanges.value)
            val active = withTimeout(5_000) {
                model.display.first { it?.mode == CompanionMode.FULL && !it.autonomousMotion }!!
            }
            assertFalse(old.live())
            assertTrue(active.live())
            val saved = requireNotNull(library.selection(access))
            assertFalse(saved.autonomousMotion)
            assertEquals(first.generation + 1, saved.generation)
            rejected { library.apply(access, first.generation, null, null, CompanionMode.FULL, true) }
            assertEquals(before + 1, library.selectionChanges.value)
        } finally {
            withContext(Dispatchers.Main.immediate) { store.clear() }
        }
    }

    @Test fun motionRecoversWithExactlyTheConfirmedPickAndNeverARecreatedCatalog() = runBlocking<Unit> {
        val root = File(parent, "companion-library-v1")
        val dir = File(root, access.owner)
        fun interrupted() = CompanionFiles(parent, access.owner, access::checkLive) { throw IOException("interrupted") }
        assertThrows(IOException::class.java) { interrupted().apply(0, null, null, CompanionMode.FULL, true) }
        val confirmed = requireNotNull(reopen().selection(access))
        assertEquals(1L, confirmed.generation)
        assertTrue(confirmed.autonomousMotion)
        assertThrows(IOException::class.java) { interrupted().apply(1, null, null, CompanionMode.FULL, false) }
        assertFalse(requireNotNull(reopen().selection(access)).autonomousMotion)
        // Interrupt between staging the optional marker and writing catalog.intent.
        val pending = File(root, "${access.owner}.motion-next")
        val files = CompanionFiles(parent, access.owner, {
            access.checkLive()
            if (pending.exists()) throw IOException("before intent")
        })
        assertThrows(IOException::class.java) { files.apply(2, null, null, CompanionMode.FULL, true) }
        assertTrue(pending.exists())
        val recovered = requireNotNull(reopen().selection(access))
        assertEquals(2L, recovered.generation)
        assertFalse(recovered.autonomousMotion)
        assertFalse(pending.exists())
        assertFalse(library.apply(access, 2, null, null, CompanionMode.FULL).autonomousMotion)
        assertTrue(library.apply(access, 3, null, null, CompanionMode.FULL, true).autonomousMotion)
        assertTrue(dir.deleteRecursively())
        repeat(4) { assertFalse(library.apply(access, it.toLong(), null, null, CompanionMode.FULL).autonomousMotion) }
    }

    @Test fun importedAndDamagedImagesCannotAcquireBuiltinMotionAfterLoading() = runBlocking<Unit> {
        val cat = library.install(access, candidate(appearance, 1))
        val pick = library.apply(access, 0, cat, null, CompanionMode.FULL, true)
        assertTrue(pick.autonomousMotion)
        val dir = File(parent, "companion-library-v1/${access.owner}")
        File(dir, "${cat.instance}.pack").writeText("broken")
        val store = ViewModelStore()
        val model = withContext(Dispatchers.Main.immediate) {
            CompanionDisplayModel(tokens, library).also { store.put("motion", it) }
        }
        try {
            val damaged = withTimeout(5_000) {
                model.display.first { it?.mode == CompanionMode.FULL && !it.loadingAppearance }!!
            }
            assertNull(damaged.appearance)
            assertFalse(damaged.builtinAppearance)
            assertTrue(damaged.autonomousMotion)
            val off = library.disable(access, pick.generation)
            assertEquals(CompanionMode.OFF, off.mode)
            assertTrue(off.autonomousMotion)
            val builtin = library.apply(access, off.generation, null, null, CompanionMode.FULL)
            val active = withTimeout(5_000) {
                model.display.first { it?.mode == CompanionMode.FULL && it.builtinAppearance }!!
            }
            assertTrue(active.autonomousMotion)
            assertEquals(builtin, reopen().selection(access))
        } finally {
            withContext(Dispatchers.Main.immediate) { store.clear() }
        }
    }

    @Test fun confirmedJournalRecoversOnlyTargetInstanceAndUnconfirmedDraftStaysOut() = runBlocking<Unit> {
        val original = library.install(access, candidate(personality, 1))
        val incoming = candidate(personality, 2)
        val before = library.catalog(access)
        assertEquals(listOf(original), before.entries)
        fun interrupted() = CompanionFiles(parent, access.owner, access::checkLive) { throw IOException("interrupted") }
        assertThrows(IOException::class.java) { interrupted().install(incoming) }
        library = reopen()
        val both = library.catalog(access).entries
        assertEquals(2, both.size)
        val recovered = both.single { it.digest == incoming.digest }
        assertEquals(recovered, library.install(access, incoming))
        assertNull(library.catalog(access).selection)
        assertThrows(IOException::class.java) { interrupted().delete(original) }
        assertEquals(listOf(recovered), reopen().catalog(access).entries)
        assertEquals(incoming.digest, library.read(access, recovered).digest)
        val dir = File(parent, "companion-library-v1/${access.owner}")
        assertEquals(setOf("catalog.json", "${recovered.instance}.pack"), dir.list()!!.toSet())
    }

    @Test fun strictProfilesRejectUnexpectedStructureAndUnsafeTextAndImages() = runBlocking<Unit> {
        val text = sample(personality, 2).toString(Charsets.UTF_8)
        val invalid = listOf(text.replace("\"format_version\": 2", "\"format_version\": 7"),
            text.replace("\"revision\": 2", "\"revision\": \"2\""), text.replace("\"revision\": 2", "\"revision\": 2e0"), text.replace("\"name\":", "\"name\":\"x\", \"name\":"),
            text.replace("\"name\":", "\"owner\":\"x\", \"name\":"), text.replace("\"focused\"", "\"brisk\""),
            text.replace("\"format_version\": 2", "\"format_version\": 1"), text.replace("嗒，笔尖也跟着打拍子！", "x".repeat(41)),
            text.replace("嗒，笔尖也跟着打拍子！", "abc\u202Edef"), text.replace("\"zh\":", "\"unsupported\":"))
        for (bad in invalid) rejected { candidate(personality, 2, bad.toByteArray()) }
        rejected { candidate(personality, 2, byteArrayOf(-1)) }
        val limit = personality.byteLimit
        val boundary = text.toByteArray() + ByteArray(limit - text.toByteArray().size) { 32 }
        assertEquals(candidate(personality, 2).digest, candidate(personality, 2, boundary).digest)
        rejected { freezeCompanion(personality, (boundary + byteArrayOf(32)).inputStream()) {} }
        rejected { candidate(appearance, 1, sample(personality, 1)) }
        val rewritten = rewriteArchive(sample(appearance, 1)) { name, data ->
            if (name == "manifest.json") (" \n" + data.toString(Charsets.UTF_8)).toByteArray() else data
        }
        assertEquals(candidate(appearance, 1).digest, candidate(appearance, 1, rewritten).digest)
        val damaged = rewriteArchive(sample(appearance, 1)) { name, data ->
            if (name.startsWith("blobs/")) data.copyOf().also { it[0] = 0 } else data
        }
        rejected { candidate(appearance, 1, damaged) }
        assertTrue(library.catalog(access).entries.isEmpty())
    }

    @Test fun installedAndTombstoneBudgetsIncludeBoundariesAndActualPositionInputsAreBounded() = runBlocking<Unit> {
        val text = sample(personality, 1).toString(Charsets.UTF_8)
        fun version(number: Int) = candidate(personality, 1,
            text.replace("\"revision\": 1", "\"revision\": $number").toByteArray())
        val files = CompanionFiles(parent, access.owner, access::checkLive)
        val installed = (1..COMPANION_READY_LIMIT).map { files.install(version(it)) }
        rejected { files.install(version(COMPANION_READY_LIMIT + 1)) }
        assertEquals(installed, files.catalog().entries)
        files.delete(installed.first())
        assertEquals(COMPANION_READY_LIMIT + 1, files.install(version(COMPANION_READY_LIMIT + 1)).revision)
        val dir = File(parent, "companion-library-v1/${access.owner}")
        val index = File(dir, "catalog.json")
        val digest = version(1).digest
        fun tombstones(count: Int) = (1..count).joinToString(prefix = "{\"versions\":[", postfix = "]}") {
            """{"kind":"PERSONALITY","id":"${id(10)}","revision":$it,"digest":"$digest"}"""
        }
        // Model a long-lived account after ordinary deletions, without hundreds of synchronous flash commits.
        index.writeText(tombstones(COMPANION_VERSION_LIMIT))
        val ledger = CompanionFiles(parent, access.owner, access::checkLive)
        assertTrue(ledger.catalog().entries.isEmpty())
        rejected { ledger.install(version(1)) }
        index.writeText(tombstones(COMPANION_VERSION_LIMIT + 1))
        rejected { CompanionFiles(parent, access.owner, access::checkLive) }
        rejected { CompanionPosition(Float.NaN, 0f) }
        rejected { CompanionPosition(0f, 1.1f) }
        assertEquals(0f, CompanionPosition(0f, 1f).x, 0f)
    }

    @Test fun physicalByteBudgetCountsDamagedFilesAndStillPermitsExplicitOffAndRemoval() = runBlocking<Unit> {
        val v1 = candidate(personality, 1)
        val first = library.install(access, v1)
        val selected = library.apply(access, 0, null, first, CompanionMode.FULL)
        val dir = File(parent, "companion-library-v1/${access.owner}")
        val v2 = candidate(personality, 2)
        val file = File(dir, "${first.instance}.pack")
        // Sparse test file exercises the whole-library boundary without allocating the library in memory.
        java.io.RandomAccessFile(file, "rw").use { it.setLength(COMPANION_LIBRARY_BYTES - v2.byteCount + 1) }
        rejected { library.install(access, v2) }
        assertEquals(setOf(first), library.catalog(access).damaged)
        java.io.RandomAccessFile(file, "rw").use { it.setLength(COMPANION_LIBRARY_BYTES - v2.byteCount) }
        assertEquals(2, library.install(access, v2).revision)
        val off = library.disable(access, selected.generation)
        assertEquals(first, off.personality)
        library.apply(access, off.generation, null, null, CompanionMode.OFF)
        library.delete(access, first)
        assertFalse(file.exists())
    }

    @Test fun partialLegacyAndUnauthenticatedBindingsCannotOpenLibraryOrSource() = runBlocking<Unit> {
        val uri = document(personality, 1)
        val original = access
        sessions.exclusive { tokens.clearTokens() }
        rejected { library.capture(original.session) { true } }
        sessions.exclusive { tokens.saveLoginSession("synthetic", "refresh", "legacy", id(8), false) }
        val legacy = requireNotNull(tokens.localFactAccess()).session
        assertNull(legacy.serverInstanceId)
        assertNull(legacy.syncEpoch)
        rejected { library.capture(legacy) { true } }
        rejected { library.capture(legacy.copy(serverInstanceId = id(2))) { true } }
        rejected { library.preview(original, personality, uri) { true } }
        assertTrue(opens.isEmpty())
    }

    private fun rewriteArchive(bytes: ByteArray, update: (String, ByteArray) -> ByteArray): ByteArray {
        val target = ByteArrayOutputStream()
        ZipOutputStream(target).use { output ->
            ZipInputStream(bytes.inputStream()).use { input ->
                while (true) {
                    val entry = input.nextEntry ?: break
                    output.putNextEntry(ZipEntry(entry.name))
                    output.write(update(entry.name, input.readBytes()))
                    output.closeEntry()
                }
            }
        }
        return target.toByteArray()
    }
}
