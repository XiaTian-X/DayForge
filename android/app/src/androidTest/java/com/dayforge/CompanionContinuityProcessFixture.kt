package com.dayforge

import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewModelScope
import androidx.room.withTransaction
import androidx.test.platform.app.InstrumentationRegistry
import com.dayforge.data.companion.CompanionActor
import com.dayforge.data.companion.CompanionCast
import com.dayforge.data.companion.CompanionLibrary
import com.dayforge.data.companion.CompanionLibraryAccess
import com.dayforge.data.companion.CompanionMode
import com.dayforge.data.local.DataStoreProvider
import com.dayforge.data.local.DatabaseRuntimeHost
import com.dayforge.data.local.LocalReplicaIdentity
import com.dayforge.data.local.TokenManager
import com.dayforge.data.local.shutdownTestHost
import com.dayforge.data.model.FailMode
import com.dayforge.data.model.HabitSchedule
import com.dayforge.data.model.HabitType
import com.dayforge.data.repository.CompanionAlbum
import com.dayforge.data.repository.CompanionMemory
import com.dayforge.data.repository.EmptyFirstReleaseJourneyPeer
import com.dayforge.data.repository.FirstReleaseJointLogin
import com.dayforge.data.repository.nextRequestHash
import com.dayforge.domain.model.IconReference
import com.dayforge.domain.model.ObjectAppearance
import com.dayforge.domain.model.initialChallengeRoundHead
import com.dayforge.domain.model.isContractUuid
import com.dayforge.domain.service.ActiveTimerStateProvider
import com.dayforge.domain.service.TimerManager
import com.dayforge.sync.AutoSyncCoordinator
import com.dayforge.ui.companion.CompanionDisplayModel
import dagger.hilt.android.testing.BindValue
import dagger.hilt.android.testing.HiltAndroidRule
import dagger.hilt.android.testing.HiltAndroidTest
import io.mockk.mockk
import java.util.UUID
import javax.inject.Inject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject

/** Testbed only. No test rule, host or login is allowed to replace data between processes. */
@HiltAndroidTest
class CompanionContinuityProcessFixture {
    internal val hilt = HiltAndroidRule(this)
    @BindValue @JvmField val scheduler: AutoSyncCoordinator = mockk(relaxUnitFun = true)
    @Inject internal lateinit var host: DatabaseRuntimeHost
    @Inject internal lateinit var tokens: TokenManager
    @Inject internal lateinit var login: FirstReleaseJointLogin
    @Inject internal lateinit var library: CompanionLibrary
    @Inject internal lateinit var timers: TimerManager
    @Inject internal lateinit var activeTimers: ActiveTimerStateProvider
    private val app get() = InstrumentationRegistry.getInstrumentation().targetContext
    private lateinit var run: String
    private lateinit var access: CompanionLibraryAccess
    private val memories get() = requireNotNull(library.memories)
    private fun id(role: String) = UUID.nameUUIDFromBytes("$run/$role".encodeToByteArray()).toString()
    private val stretch get() = id("Stretch")
    private val reading get() = id("Read")
    private lateinit var proof: ContinuityProof
    private lateinit var service: ContinuityTimer

    internal suspend fun exercise(run: String, phase: String, previous: JSONObject?, result: JSONObject) {
        this.run = run
        check((phase == "check") == (previous == null))
        if (previous != null) {
            check(app.getDatabasePath("habit_database").isFile)
            installation()
        }
        hilt.inject()
        if (previous == null) enroll()
        val expectedIdentity = identity()
        check(previous == null || previous.getString("identity") == expectedIdentity)
        val frame = host.snapshot { requireNotNull(tokens.localFactAccess()).session }
        access = library.capture(frame.value) { frame.publication.isCurrentInMemory() }
        val device = requireNotNull(tokens.localSyncAccess()?.deviceId)
        proof = ContinuityProof(host, access.session, device, stretch, reading)
        service = ContinuityTimer(host, timers, activeTimers, reading)
        result.put("identity", expectedIdentity)
        val fact: String
        if (previous == null) {
            result.put("before", JSONObject.NULL)
            check(library.selection(access) == null && library.leafChoice(access) == null)
            library.apply(access, 0, null, null, CompanionMode.OFF)
            fact = confirmCheck()
        } else {
            fact = previous.getString("check_fact")
            val current = state(previous.getString("phase"), fact, open = true)
            val committed = previous.getJSONObject("after")
            check(committed.length() == current.length())
            for (key in current.keys()) {
                if (key != "album" || !committed.isNull(key)) {
                    check(committed.get(key).toString() == current.get(key).toString()) { "Cold state changed: $key" }
                }
            }
            result.put("before", current)
            val origins = proof.origins()
            when (phase) {
                "running" -> {
                    val page = withTimeout(15_000) {
                        requireNotNull(memories.pages(access, false).first { it?.live() == true })
                    }
                    check(page.album == album(false) && !page.wearing())
                    memories.choose(page, true)
                    choose(CompanionActor.CAT)
                    checkDisplay(CompanionActor.CAT)
                    service.start(create("Read", HabitType.TIMER))
                }
                "paused" -> service.recoverAndPause(current.getString("session"))
                "settled" -> service.recoverAndStop(current.getString("session"))
                "confirmed" -> {
                    choose(CompanionActor.PANDA)
                    // Do not observe the second award between the original confirmation and termination.
                    proof.confirmTimer(app, current.getString("session"))
                }
                "restored" -> checkDisplay(CompanionActor.PANDA)
                else -> error("Unknown continuity phase")
            }
            val retained = proof.origins()
            check(retained.entries.containsAll(origins.entries)) { "An earlier immutable origin changed" }
        }
        result.put("check_fact", fact)
        val after = state(phase, fact, open = phase != "check" && phase != "confirmed")
        result.put("after", after)
        check(access.isLive() && identity() == expectedIdentity)
        service.requireStopped()
        if (phase == "restored") {
            val before = result.getJSONObject("before")
            for (key in after.keys()) check(after.get(key).toString() == before.get(key).toString())
            val db = host.withGraph { it.database }
            shutdownTestHost(host)
            check(host.lifecycleEnded && !db.isOpen)
        }
    }

    /** Read existing encrypted preferences. Recovery must never mint an installation or log in again. */
    private suspend fun installation(): String {
        val prefs = DataStoreProvider.get(app).data.first()
        for (key in listOf("access_token", "refresh_token")) {
            val saved = requireNotNull(prefs[stringPreferencesKey(key)])
            check(saved.startsWith("enc:v1:") && saved.length > "enc:v1:".length)
        }
        return requireNotNull(prefs[stringPreferencesKey("sync_installation_id")]).also { check(isContractUuid(it)) }
    }

    private suspend fun loopbackOrigin(): String {
        val prefs = DataStoreProvider.get(app).data.first()
        fun value(key: String) = prefs[stringPreferencesKey(key)]
        val origin = requireNotNull(value("server_url"))
        val local = java.net.URI(origin)
        check(local.port in 1..65535 && origin == "https://127.0.0.1:${local.port}/")
        check(value("active_server_url") == origin && value("remote_server_url") == null)
        check(value("formal_expected_server_uuid") == id("server"))
        return origin
    }

    private suspend fun identity(): String {
        val installation = installation()
        check(tokens.registeredInstallationId() == installation)
        val auth = requireNotNull(tokens.authenticationSnapshot())
        check(auth.accessToken.isNotBlank() && !auth.refreshToken.isNullOrBlank())
        val sync = requireNotNull(tokens.localSyncAccess())
        val session = sync.session
        check(auth.session == session.authentication && auth.session.userId == id("account"))
        check(session.serverInstanceId == id("server") && session.syncEpoch == id("epoch"))
        check(tokens.currentOrdinaryDisplaySession() == session)
        val storage = host.withGraph { graph ->
            check(graph.businessSyncRepository.firstReleaseReplicaReady(auth.session))
            graph.database.withTransaction { requireNotNull(LocalReplicaIdentity.readInTransaction(graph.database)) }
        }
        check(tokens.isCurrentSyncAuthority(sync))
        return nextRequestHash(listOf(auth.session.userId, auth.session.generation, session.serverInstanceId,
            session.syncEpoch, requireNotNull(sync.deviceId), installation, storage, loopbackOrigin())
            .joinToString("/").encodeToByteArray())
    }

    private suspend fun enroll() {
        check(tokens.authenticationSnapshot() == null)
        val peer = EmptyFirstReleaseJourneyPeer(id("account"), id("server"), id("epoch"))
        peer.server.use { server ->
            check(login.loginAt(server.origin, peer.id(2), peer.id(3), "member") == peer.accountId)
            check(loopbackOrigin() == server.origin.toString())
            check(server.requests.none { it.path == "/api/v2/devices/register" || it.path.startsWith("/api/v2/sync/") })
            host.withGraph(DatabaseRuntimeHost.Work.CONTROL) { }
            host.withGraph(DatabaseRuntimeHost.Work.CONTROL) { login.confirm(it.businessSyncRepository) }
            for (path in listOf("/api/v2/auth/login", "/api/v2/auth/refresh",
                "/api/v2/devices/register", "/api/v2/sync/rounds/bootstrap")) {
                check(server.requests.count { it.path == path } == 1)
            }
        }
    }

    private suspend fun create(name: String, kind: HabitType): Long = host.withGraph { graph ->
        graph.habitRepository.createHabit(name, "", kind, 0, "#123456", HabitSchedule.Daily,
            targetValue = 1, targetCycles = 1, isCountdown = false, failMode = FailMode.LOOSE, predefinedUuid = id(name),
            appearance = ObjectAppearance(IconReference.Role("habit.custom"), "#123456", "theme"),
            completionPolicy = "recurring", creationAuthority = graph.nextObjectCreator.capture())
    }

    private suspend fun confirmCheck(): String {
        val habit = create("Stretch", HabitType.CHECK_IN)
        return host.withGraph { graph ->
            val repo = graph.habitRepository
            val captured = repo.prepareCompletion(habit)
            val id = repo.logCompletion(app, habit, authority = captured.edit.authority, expectedHabitUuid = stretch)
            val fact = requireNotNull(graph.completionDao.getCompletionById(id))
            val view = repo.readCompletionAfter(captured, true, id).followUp
            check(view.claim.completionUuid == fact.uuid && view.completed && !view.hasFailed && view.targetProgress == 1)
            check(view.claim.roundHead == initialChallengeRoundHead(stretch))
            repo.applyCompletionGoal(app, view, true)
            check(!requireNotNull(graph.habitDao.getVisibleHabitById(habit)).isActive)
            fact.uuid
        }
    }

    private suspend fun choose(actor: CompanionActor) {
        val generation = requireNotNull(library.selection(access)).generation
        library.apply(access, generation, null, null, CompanionMode.FULL, cast = CompanionCast().withActor(actor))
    }

    private suspend fun checkDisplay(actor: CompanionActor) {
        withDisplay { model ->
            withTimeout(15_000) {
                model.display.first { value ->
                    value != null && value.live() && value.mode == CompanionMode.FULL &&
                        value.actor == actor && value.wearsLeaf()
                }
            }
        }
    }

    private suspend fun withDisplay(block: suspend (CompanionDisplayModel) -> Unit) {
        val store = ViewModelStore()
        val model = withContext(Dispatchers.Main.immediate) {
            CompanionDisplayModel(tokens, library).also { store.put("companion", it) }
        }
        val job = requireNotNull(model.viewModelScope.coroutineContext[Job])
        try {
            block(model)
        } finally {
            withContext(NonCancellable) {
                withContext(Dispatchers.Main.immediate) { store.clear() }
                withTimeout(10_000) { job.join() }
                check(job.isCompleted)
            }
        }
    }

    private fun album(both: Boolean) = CompanionAlbum(buildList {
        if (both) add(CompanionMemory(initialChallengeRoundHead(reading), "Read", 1, 1, 1, true))
        add(CompanionMemory(initialChallengeRoundHead(stretch), "Stretch", 1, 1, 1, true))
    }, incomplete = false)

    private suspend fun state(phase: String, fact: String, open: Boolean): JSONObject {
        val actor = when (phase) {
            "check" -> null
            "confirmed", "restored" -> CompanionActor.PANDA
            else -> CompanionActor.CAT
        }
        val choice = requireNotNull(library.selection(access))
        check(choice.mode == (if (actor == null) CompanionMode.OFF else CompanionMode.FULL))
        check(choice.appearance == null && choice.personality == null)
        if (actor != null) check(choice.cast.actor == actor)
        val leaf = library.leafChoice(access)
        check((leaf == null) == (actor == null))
        val data = proof.state(phase, fact)
        val both = phase == "confirmed" || phase == "restored"
        val entries = if (open) {
            val actual = host.withGraph { it.companionAlbum.read(access.session) }
            check(actual == album(both))
            if (actor != null) checkDisplay(actor)
            JSONArray(actual.entries.map {
                when (it.head.activityUuid) {
                    stretch -> "CHECK"
                    reading -> "TIMER"
                    else -> error("Foreign memory")
                }
            })
        } else null
        proof.verifyUnchanged(data)
        check(library.selection(access) == choice && library.leafChoice(access) == leaf)
        val cast = listOf(choice.generation, choice.cast.actorId, choice.cast.temperamentId,
            choice.autonomousMotion, choice.mode.name).joinToString("/")
        return data.put("album", entries ?: JSONObject.NULL)
            .put("wear", leaf?.let { nextRequestHash(it.encodeToByteArray()) } ?: JSONObject.NULL)
            .put("selection", nextRequestHash(cast.encodeToByteArray()))
            .put("mode", choice.mode.name).put("actor", actor?.name ?: JSONObject.NULL)
    }
}
