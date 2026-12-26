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
import com.dayforge.data.repository.NEXT_OPERATION
import com.dayforge.data.repository.NextRequestSql
import com.dayforge.data.repository.RESTART_RECORD
import com.dayforge.data.repository.nextRequestHash
import com.dayforge.data.repository.nextRestartDatabaseProof
import com.dayforge.data.repository.restartProposal
import com.dayforge.data.repository.roundOperationIntent
import com.dayforge.domain.model.IconReference
import com.dayforge.domain.model.ObjectAppearance
import com.dayforge.domain.model.initialChallengeRoundHead
import com.dayforge.domain.model.isContractUuid
import com.dayforge.sync.AutoSyncCoordinator
import com.dayforge.ui.companion.CompanionDisplayModel
import dagger.hilt.android.testing.BindValue
import dagger.hilt.android.testing.HiltAndroidRule
import dagger.hilt.android.testing.HiltAndroidTest
import io.mockk.mockk
import java.time.LocalDate
import java.util.UUID
import javax.inject.Inject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject

/** Testbed only. No test rule, host or login is allowed to replace data between processes. */
@HiltAndroidTest
class CompanionJournalProcessFixture {
    internal val hilt = HiltAndroidRule(this)
    @BindValue @JvmField val scheduler: AutoSyncCoordinator = mockk(relaxUnitFun = true)
    @Inject internal lateinit var host: DatabaseRuntimeHost
    @Inject internal lateinit var tokens: TokenManager
    @Inject internal lateinit var login: FirstReleaseJointLogin
    @Inject internal lateinit var library: CompanionLibrary
    private val app get() = InstrumentationRegistry.getInstrumentation().targetContext
    private lateinit var run: String
    private lateinit var access: CompanionLibraryAccess
    private val memories get() = requireNotNull(library.memories)
    private fun id(role: String) = UUID.nameUUIDFromBytes("$run/$role".encodeToByteArray()).toString()
    private val water get() = id("Water")
    private val steps get() = id("Steps")

    private enum class Stage { FIRST, BOTH, CORRECTED, REQUALIFIED }

    internal suspend fun exercise(run: String, phase: String, previous: JSONObject?, result: JSONObject) {
        this.run = run
        val initial = phase == "confirm"
        check(initial == (previous == null))
        if (!initial) {
            check(app.getDatabasePath("habit_database").isFile)
            installation()
        }
        hilt.inject()
        if (initial) enroll()
        val expectedIdentity = identity()
        check(initial || requireNotNull(previous).getString("identity") == expectedIdentity)
        val frame = host.snapshot { requireNotNull(tokens.localFactAccess()).session }
        access = library.capture(frame.value) { frame.publication.isCurrentInMemory() }
        val a: String
        var b: String? = null
        result.put("identity", expectedIdentity).put("leaf_retained", JSONObject.NULL)
            .put("extra_retained", JSONObject.NULL).put("manual_rewear", JSONObject.NULL)
        if (previous == null) {
            result.put("before", JSONObject.NULL)
            check(library.selection(access) == null && library.leafChoice(access) == null)
            library.apply(access, 0, null, null, CompanionMode.OFF)
            a = confirm("Water")
            // No display model or journal has observed this confirmation.
            result.put("after", state(Stage.FIRST, a, null, readAlbum = false))
        } else {
            a = previous.getString("a")
            if (!previous.isNull("b")) b = previous.getString("b")
            val stage = when (phase) {
                "wear" -> Stage.FIRST
                "correct" -> Stage.BOTH
                "restore" -> Stage.CORRECTED
                else -> error("Unexpected journal phase")
            }
            val before = state(stage, a, b, readAlbum = true)
            val prior = previous.getJSONObject("after")
            for (key in listOf("queue", "facts", "wear", "mode", "actor", "round", "days", "selection")) {
                check(before.get(key) == prior.get(key)) { "Cold state changed: $key" }
            }
            if (!prior.isNull("album")) check(prior.getJSONArray("album").toString() == before.getJSONArray("album").toString())
            result.put("before", before)
            val original = origins()
            val after = when (stage) {
                Stage.FIRST -> {
                    equipAndRestart()
                    b = confirm("Steps")
                    state(Stage.BOTH, a, b, readAlbum = false)
                }
                Stage.BOTH -> {
                    correct(a, requireNotNull(b), result)
                    state(Stage.CORRECTED, a, b, readAlbum = true)
                }
                Stage.CORRECTED -> {
                    restore(requireNotNull(b))
                    result.put("manual_rewear", true)
                    state(Stage.REQUALIFIED, a, b, readAlbum = true)
                }
                else -> error("Unexpected journal state")
            }
            for (key in listOf("queue", "facts")) check(after.getString(key) != before.getString(key))
            check(origins().take(original.size) == original) { "A previously queued origin changed" }
            result.put("after", after)
        }
        result.put("a", a).put("b", b ?: JSONObject.NULL)
        check(access.isLive() && identity() == expectedIdentity)
        if (phase == "restore") {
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
            session.syncEpoch, requireNotNull(sync.deviceId), installation, storage).joinToString("/").encodeToByteArray())
    }

    private suspend fun enroll() {
        check(tokens.authenticationSnapshot() == null)
        val peer = EmptyFirstReleaseJourneyPeer(id("account"), id("server"), id("epoch"))
        peer.server.use { server ->
            check(login.loginAt(server.origin, peer.id(2), peer.id(3), "member") == peer.accountId)
            check(server.requests.none { it.path == "/api/v2/devices/register" || it.path.startsWith("/api/v2/sync/") })
            host.withGraph(DatabaseRuntimeHost.Work.CONTROL) { }
            host.withGraph(DatabaseRuntimeHost.Work.CONTROL) { login.confirm(it.businessSyncRepository) }
            for (path in listOf("/api/v2/auth/login", "/api/v2/auth/refresh",
                "/api/v2/devices/register", "/api/v2/sync/rounds/bootstrap")) {
                check(server.requests.count { it.path == path } == 1)
            }
        }
    }

    private suspend fun confirm(name: String): String = host.withGraph { graph ->
        val repo = graph.habitRepository
        val rowId = repo.createHabit(name, "", HabitType.COUNTING, 0, "#123456", HabitSchedule.Daily,
            targetValue = 8, targetCycles = 1, failMode = FailMode.LOOSE, predefinedUuid = id(name),
            appearance = ObjectAppearance(IconReference.Role("habit.custom"), "#123456", "theme"),
            completionPolicy = "recurring", creationAuthority = graph.nextObjectCreator.capture())
        val factId = repo.logCompletion(app, rowId, 8)
        val fact = requireNotNull(graph.completionDao.getCompletionById(factId))
        if (name == "Water") check(repo.logCompletion(app, rowId) != factId)
        val row = requireNotNull(graph.habitDao.getVisibleHabitById(rowId))
        check(row.uuid == id(name) && fact.habitUuid == row.uuid && fact.value == 8)
        val view = graph.widgetFactReader.read(row)
        check(view.completed && !view.hasFailed && view.targetProgress == 1)
        check(view.claim.roundHead == initialChallengeRoundHead(row.uuid))
        repo.applyWidgetGoal(app, view.claim, complete = true)
        check(!requireNotNull(graph.habitDao.getVisibleHabitById(rowId)).isActive)
        fact.uuid
    }

    private suspend fun equipAndRestart() {
        val page = page()
        check(page.album == album(Stage.FIRST) && !page.wearing())
        memories.choose(page, true)
        val marker = requireNotNull(library.leafChoice(access))
        choose(CompanionActor.CAT)
        withDisplay { it.await(CompanionActor.CAT, true) }
        host.withGraph { graph ->
            val repo = graph.habitRepository
            val row = requireNotNull(graph.habitDao.getVisibleHabitByUuid(water))
            val request = repo.prepareReactivation(row)
            check(request.preservesHistory)
            repo.reactivate(request, app)
        }
        choose(CompanionActor.PANDA)
        check(library.leafChoice(access) == marker)
    }

    private suspend fun correct(a: String, b: String, result: JSONObject) {
        val marker = requireNotNull(library.leafChoice(access))
        withDisplay { display ->
            display.await(CompanionActor.PANDA, true)
            val extra = host.withGraph { graph ->
                graph.completionDao.getAllCompletionsOnce().single { it.habitUuid == water && it.value == 1 }.uuid
            }
            undo(extra)
            val stillBoth = page()
            check(stillBoth.album == album(Stage.BOTH) && stillBoth.wearing() && stillBoth.choice == marker)
            result.put("extra_retained", true)
            undo(a)
            val onlyB = page()
            check(onlyB.album == album(Stage.REQUALIFIED) && onlyB.wearing() && onlyB.choice == marker)
            display.await(CompanionActor.PANDA, true)
            result.put("leaf_retained", true)
            library.disable(access, requireNotNull(library.selection(access)).generation)
            display.await(null, false)
            check(library.leafChoice(access) == marker)
            // Only the live OFF display is observing the loss. Do not open the journal to trigger it.
            undo(b)
            withTimeout(15_000) {
                while (library.leafChoice(access) != null) delay(100)
            }
        }
    }

    private suspend fun undo(uuid: String) = host.withGraph { graph ->
        val fact = requireNotNull(graph.completionDao.getCompletionByUuid(uuid))
        graph.habitRepository.undoCompletion(app, fact.id)
        check(graph.completionDao.getCompletionByUuid(uuid) == null)
    }

    private suspend fun restore(b: String) {
        withDisplay { display ->
            display.await(null, false)
            host.withGraph { graph ->
                val row = requireNotNull(graph.habitDao.getVisibleHabitByUuid(steps))
                val fact = graph.habitRepository.logCompletion(app, row.id, 8)
                check(requireNotNull(graph.completionDao.getCompletionById(fact)).uuid != b)
            }
            val restored = page()
            check(restored.album == album(Stage.REQUALIFIED) && restored.available && !restored.wearing())
            choose(CompanionActor.PANDA)
            display.await(CompanionActor.PANDA, false)
            check(library.leafChoice(access) == null)
            val unchanged = nativeProof()
            val available = page()
            check(available.album == restored.album && available.choice == null && !available.wearing())
            memories.choose(available, true)
            display.await(CompanionActor.PANDA, true)
            val worn = page()
            check(worn.album == restored.album && worn.wearing() && worn.choice == library.leafChoice(access))
            check(nativeProof() == unchanged)
            memories.choose(worn, false)
            display.await(CompanionActor.PANDA, false)
            check(library.leafChoice(access) == null && nativeProof() == unchanged)
        }
    }

    private suspend fun choose(actor: CompanionActor) {
        val generation = requireNotNull(library.selection(access)).generation
        library.apply(access, generation, null, null, CompanionMode.FULL, cast = CompanionCast().withActor(actor))
    }

    private suspend fun page() = withTimeout(15_000) {
        requireNotNull(memories.pages(access, false).first { it?.live() == true })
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

    private suspend fun CompanionDisplayModel.await(actor: CompanionActor?, wearing: Boolean) {
        val mode = if (actor == null) CompanionMode.OFF else CompanionMode.FULL
        withTimeout(15_000) {
            display.first { value ->
                value != null && value.live() && value.mode == mode && value.wearsLeaf() == wearing &&
                    (actor == null || value.actor == actor)
            }
        }
    }

    private fun album(stage: Stage): CompanionAlbum {
        fun entry(title: String, qualified: Boolean) = CompanionMemory(initialChallengeRoundHead(id(title)), title,
            days = if (qualified) 1 else 0, target = 1, confirmedDays = 1, qualified = qualified)
        return CompanionAlbum(buildList {
            if (stage != Stage.FIRST) add(entry("Steps", stage != Stage.CORRECTED))
            add(entry("Water", stage == Stage.FIRST || stage == Stage.BOTH))
        }, incomplete = false)
    }

    private suspend fun state(stage: Stage, a: String, b: String?, readAlbum: Boolean): JSONObject {
        check(isContractUuid(a) && (stage == Stage.FIRST) == (b == null))
        if (b != null) check(isContractUuid(b) && a != b)
        val expectedFull = stage == Stage.BOTH || stage == Stage.REQUALIFIED
        val choice = requireNotNull(library.selection(access))
        val actor = choice.cast.actor?.takeIf { choice.mode == CompanionMode.FULL }
        check(choice.mode == (if (expectedFull) CompanionMode.FULL else CompanionMode.OFF))
        check(choice.appearance == null && choice.personality == null)
        if (expectedFull) check(actor == CompanionActor.PANDA)
        val marker = library.leafChoice(access)
        check((marker != null) == (stage == Stage.BOTH))
        val (queue, facts) = nativeProof()
        val head = host.withGraph { graph ->
            val row = requireNotNull(graph.habitDao.getVisibleHabitByUuid(water))
            val history = graph.countHistoryReader.read(row)
            val round = requireNotNull(history.roundHead)
            val first = stage == Stage.FIRST
            check(row.name == "Water" && row.targetValue == 8 && row.targetCycles == 1 && row.isActive == !first)
            check(round.activityUuid == water && round.generation == (if (first) 0 else 1))
            if (first) {
                check(history.completions.size == 2)
                val recorded = LocalDate.parse(history.completions.map { it.recordedLocalDate }.distinct().single())
                check(history.quantities[recorded] == 9L && history.qualifiedDates == setOf(recorded))
                check(history.todayQuantity == (if (history.today == recorded) 9L else 0L))
            } else {
                check(history.todayQuantity == 0L && history.qualifiedDates.isEmpty())
            }
            verifyFacts(stage, a, b, round.roundUuid)
            round.generation to history.qualifiedDates.size
        }
        val entries = if (readAlbum) {
            val actual = host.withGraph { it.companionAlbum.read(access.session) }
            check(actual == album(stage)) { "Original challenge evidence changed" }
            JSONArray(actual.entries.map { it.qualified })
        } else null
        check(nativeProof() == (queue to facts)) { "Cold inspection changed retained business data" }
        check(library.leafChoice(access) == marker && library.selection(access) == choice)
        val selection = listOf(choice.generation, choice.cast.actorId, choice.cast.temperamentId,
            choice.autonomousMotion, choice.mode.name).joinToString("/")
        return JSONObject().put("queue", queue).put("facts", facts)
            .put("selection", nextRequestHash(selection.encodeToByteArray()))
            .put("mode", choice.mode.name).put("actor", actor?.name ?: JSONObject.NULL)
            .put("wear", marker?.let { nextRequestHash(it.encodeToByteArray()) } ?: JSONObject.NULL)
            .put("round", head.first).put("days", head.second).put("album", entries ?: JSONObject.NULL)
    }

    private suspend fun origins() = host.withGraph { graph ->
        graph.database.withTransaction {
            graph.syncOutboxDao.getAll().map { row ->
                row to requireNotNull(NextRequestSql.rowHash(graph.database, "next_request_origins",
                    "kind=? AND requestId=?", arrayOf(NEXT_OPERATION, row.operationId)))
            }
        }
    }

    private suspend fun nativeProof() = host.withGraph { graph ->
        graph.database.withTransaction {
            nextRestartDatabaseProof(graph.database, only = setOf("sync_outbox", "next_request_origins")) to
                nextRestartDatabaseProof(graph.database, only = setOf("completions"))
        }
    }

    /** Verify the two original confirmations and all local mutations, even after the facts were removed. */
    private suspend fun verifyFacts(stage: Stage, a: String, b: String?, roundUuid: String) = host.withGraph { graph ->
        val device = requireNotNull(tokens.localSyncAccess()?.deviceId)
        graph.database.withTransaction {
            val queue = graph.syncOutboxDao.getAll()
            check(graph.syncOutboxDao.countDeadLetters() == 0 && queue.isNotEmpty())
            val restart = queue.filter { it.recordType == RESTART_RECORD }
            if (stage == Stage.FIRST) check(restart.isEmpty()) else {
                check(restart.single().entityUuid == water && restart.single().wireEntityUuid == roundUuid)
            }
            val confirmations = mutableListOf<String>()
            for (item in queue) {
                val original = requireNotNull(graph.database.nextRequestDao().origin(NEXT_OPERATION, item.operationId))
                check(original.accountId == access.session.authentication.userId &&
                    original.serverInstanceId == access.session.serverInstanceId && original.syncEpoch == access.session.syncEpoch)
                check(original.queueId == item.id && original.sourceHash == NextRequestSql.sourceHash(item))
                check(original.sourceHash == NextRequestSql.rowHash(graph.database, "sync_outbox", "id=?", arrayOf(item.id)))
                if (item.recordType == RESTART_RECORD) {
                    val proposal = requireNotNull(restartProposal(original.intentJson))
                    check(proposal.operationId == item.operationId && proposal.deviceId == device)
                    check(proposal.expectedHead == initialChallengeRoundHead(water) &&
                        proposal.head.roundUuid == roundUuid && proposal.head.activityUuid == water)
                    continue
                }
                val source = requireNotNull(roundOperationIntent(original.intentJson))
                val op = source.operation
                check(op.operationId == item.operationId && source.capturedDeviceId == device)
                if (item.recordType == "completion") {
                    val subject = requireNotNull(item.referenceUuid)
                    check(source.context.head == initialChallengeRoundHead(subject))
                    check(op.payload["activity_uuid"] == JsonPrimitive(subject))
                    if (item.action == "delete") {
                        check(op.payload["reverts_event_uuid"] == JsonPrimitive(item.entityUuid))
                    } else check(op.entityUuid == item.entityUuid)
                } else check(op.entityUuid == item.entityUuid)
                source.confirmation?.let {
                    check(item.recordType == "habit" && it.days == 1 &&
                        source.context.head == initialChallengeRoundHead(item.entityUuid))
                    confirmations += item.entityUuid
                }
            }
            check(confirmations == if (b == null) listOf(water) else listOf(water, steps))
            val events = queue.filter { it.recordType == "completion" }
            val adds = events.filter { it.action == "upsert" }
            val extra = adds.single { it.referenceUuid == water && it.entityUuid != a }.entityUuid
            val corrected = stage == Stage.CORRECTED || stage == Stage.REQUALIFIED
            val removed = events.filter { it.action == "delete" }.map { it.entityUuid }
            check(removed == if (corrected) listOf(extra, a, requireNotNull(b)) else emptyList<String>())
            val rows = graph.completionDao.getAllCompletionsOnce().sortedBy { it.id }
            val originalIds = listOfNotNull(a, extra, b)
            val expected = when (stage) {
                Stage.FIRST, Stage.BOTH -> originalIds
                Stage.CORRECTED -> emptyList()
                Stage.REQUALIFIED -> listOf(rows.single().uuid.also { check(it !in originalIds) })
            }
            check(rows.map { it.uuid } == expected)
            check(adds.map { it.entityUuid } == if (stage == Stage.REQUALIFIED) originalIds + expected else originalIds)
            check(events.size == adds.size + removed.size)
            for (row in rows) {
                val activity = if (row.uuid == a || row.uuid == extra) water else steps
                check(row.habitUuid == activity && row.value == (if (row.uuid == extra) 1 else 8))
                check(adds.single { it.entityUuid == row.uuid }.referenceUuid == activity)
            }
        }
    }
}
