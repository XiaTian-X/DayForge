package com.dayforge.data.repository

import androidx.room.withTransaction
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.dayforge.data.api.NextSyncHttp
import com.dayforge.data.api.MaterialHttpRoute
import com.dayforge.data.api.pinTestServer
import com.dayforge.data.api.dto.*
import com.dayforge.data.appearance.*
import com.dayforge.data.local.entity.HabitEntity
import com.dayforge.data.model.HabitType
import com.dayforge.domain.model.*
import com.dayforge.data.repository.ConfigImportSqlFault.Point
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.first
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Actual original producer, physical Room, real files/HTTP and direct ACK consumers. */
@RunWith(AndroidJUnit4::class)
class NextConfigReplacementRepositoryTest : NextObjectEditorFixture() {
    private val canonical = mutableMapOf<String, JsonObject>()
    private val responses = mutableMapOf<String, MaterialSocketServer.Reply>()
    private val json = Json { encodeDefaults = true }
    private var roundMetadata = ChallengeMetadata(1, emptyList(), emptyList())
    private var materialHttp: AccountIconHttp? = null
    private var materialOrigin: okhttp3.HttpUrl? = null
    private val remoteAssets = mutableMapOf<String, IconAsset>()

    private val faults = ConfigImportSqlFault()
    init { storage.isolatedBuilder = { buildDiagnosticFaultDatabase(it, faults, storage.queryCallback) } }

    private suspend fun databaseImage() = db.withTransaction { NextReplicaStorageProof(db).readInTransaction() }
    private suspend fun databaseImageHash() = databaseImage().hash

    /** Diagnostics reuse the two original complete proof values; no extra SQL, changed proof
     * scope, ignored columns or replacement for the full hash assertion. No row values leak to
     * logs: report only native table/column names, row counts, hashes and bounded difference loci.
     */
    private fun imageDifference(before: ReplicaStorageProof, after: ReplicaStorageProof): String {
        if (before.hash == after.hash) return "Complete native storage image is unchanged"
        fun hash(value: JsonElement?) = value?.let { syncPayloadHash(it.toString()) } ?: "absent"
        fun firstDifference(left: JsonArray?, right: JsonArray?): String {
            val a = left ?: JsonArray(emptyList()); val b = right ?: JsonArray(emptyList())
            val index = (0 until maxOf(a.size, b.size)).firstOrNull { a.getOrNull(it) != b.getOrNull(it) }
                ?: return "none"
            val old = a.getOrNull(index) as? JsonObject; val fresh = b.getOrNull(index) as? JsonObject
            val columns = ((old?.keys ?: emptySet()) + (fresh?.keys ?: emptySet())).sorted()
                .filter { old?.get(it) != fresh?.get(it) }
            return "row_index=$index columns=${columns.take(32)} remaining_columns=${maxOf(0, columns.size - 32)}"
        }
        val oldTables = before.contents.getValue("tables").jsonObject
        val newTables = after.contents.getValue("tables").jsonObject
        val tables = (oldTables.keys + newTables.keys).sorted().filter { oldTables[it] != newTables[it] }
        val schemaBefore = before.contents.getValue("schema").jsonArray
        val schemaAfter = after.contents.getValue("schema").jsonArray
        return buildString {
            append("Complete image mismatch; user_version=")
            append(before.contents["user_version"]); append(" -> "); append(after.contents["user_version"])
            append("; schema_hash="); append(hash(schemaBefore)); append(" -> "); append(hash(schemaAfter))
            if (schemaBefore != schemaAfter) { append("; schema_"); append(firstDifference(schemaBefore, schemaAfter)) }
            append("; changed_tables="); append(tables)
            for (table in tables) {
                val old = oldTables[table] as? JsonArray; val fresh = newTables[table] as? JsonArray
                append("; "); append(table); append(" rows="); append(old?.size); append(" -> "); append(fresh?.size)
                append(" hash="); append(hash(old)); append(" -> "); append(hash(fresh))
                append(' '); append(firstDifference(old, fresh))
            }
        }
    }

    private suspend fun <T> timed(name: String, block: suspend () -> T): T {
        val started = android.os.SystemClock.elapsedRealtime()
        var completed = false
        android.util.Log.i("ConfigPhase", "Starting $name")
        return try { block().also { completed = true } }
        finally { android.util.Log.i("ConfigPhase", "${if (completed) "Completed" else "Failed"} $name in " +
            "${android.os.SystemClock.elapsedRealtime() - started}ms") }
    }

    /** Real isolated transfer processor and TCP receipts, not a permissive business gate.
     * Full catalog/worker integration and negative waiting remain in the actual-backend suite.
     */
    private suspend fun transferMaterials() {
        val context = icons.capture()
        val store = AccountIconStore(iconMetadata, AccountIconFiles(directory))
        val transfers = AccountIconTransfers(iconDatabase, iconMetadata, store)
        val work = transfers.work(context)
        if (!work.pending) { assertFalse(work.blocked); return }
        val http = materialHttp ?: run {
            val server = MaterialSocketServer(tls = true) { input, _ ->
                if (input.path == MaterialHttpRoute.IDENTITY_PATH) reply(input) else {
                    assertEquals("5", input.headers["x-dayforge-protocol"])
                    assertEquals("PUT", input.method)
                    val body = when {
                        input.path.contains("/content/") -> {
                            val assetId = input.path.substringAfter("/assets/").substringBefore('/')
                            val asset = remoteAssets.getValue(assetId)
                            val variant = input.path.substringAfterLast('/')
                            val blob = if (variant == "light") asset.light else requireNotNull(asset.dark)
                            assertEquals(blob.sha256, ConfigFileFixture.hash(input.body))
                            assertEquals(blob.byteLength, input.body.size)
                            val url = requireNotNull(materialOrigin).resolve(input.target)!!
                            val binding = AssetSyncContext(requireNotNull(url.queryParameter("server_instance_id")),
                                requireNotNull(url.queryParameter("sync_epoch")), requireNotNull(url.queryParameter("device_id")))
                            json.encodeToString(AssetTransferReceipt(binding, assetId, variant, blob))
                        }
                        input.path.contains("/assets/") -> {
                            val declaration = json.decodeFromString<AssetDeclaration>(input.body.toString(Charsets.UTF_8))
                            assertEquals(declaration.asset.assetId, input.path.substringAfterLast('/'))
                            remoteAssets[declaration.asset.assetId]?.let { assertEquals(it, declaration.asset) }
                            remoteAssets[declaration.asset.assetId] = declaration.asset
                            json.encodeToString(AssetRecord(declaration.context, declaration.asset, emptyList()))
                        }
                        else -> {
                            val declaration = json.decodeFromString<PackDeclaration>(input.body.toString(Charsets.UTF_8))
                            assertTrue(declaration.pack.assets.all { remoteAssets[it.assetId] == it })
                            json.encodeToString(declaration)
                        }
                    }
                    MaterialSocketServer.Reply(body.toByteArray())
                }
            }
            servers += server
            materialOrigin = server.origin
            AccountIconHttp(client, tokens, server.origin).also { materialHttp = it }
        }
        val processor = AccountIconTransferProcessor(iconMetadata, store, transfers)
        // Both real TCP peers are fixture-owned. Pin the selected material endpoint while its
        // calls run, then restore the business endpoint after all actual IO has joined.
        // Keep BaseUrlInterceptor/AuthInterceptor and their route/session guards intact.
        val original = requireNotNull(preferences.trustedServer.first())
        val active = preferences.trustedActiveOrigin(original.serverId)
        try {
            preferences.pinTestServer(requireNotNull(materialOrigin), original.serverId)
            repeat(3) { if (transfers.work(context).pending) processor.run(context, http) }
            val remaining = transfers.work(context)
            assertFalse(remaining.pending); assertFalse(remaining.blocked)
        } finally { withContext(NonCancellable) { preferences.bindTrustedServer(original, active) } }
    }

    private suspend fun materialSender(http: NextSyncHttp): NextCoreRequestStore {
        transferMaterials()
        return materialCore(http)
    }
    private fun materialCore(http: NextSyncHttp) = NextCoreRequestStore(db, tokens, sessions, http, AccountMaterialDependencyGate(icons))
    private fun service() = NextConfigImportRepository(db, tokens, sessions, icons,
        NextObjectCreator(db, tokens, sessions, icons), app)
    private suspend fun source() = ConfigBundleOutput.create(ConfigFileFixture.manifest(), ConfigFileFixture::content)
    private suspend fun entry(id: String, source: ValidatedConfigBundle): NextConfigImportStore.Entry {
        val context = icons.capture()
        return sessions.exclusive { db.withTransaction { NextConfigImportStore(db).read(context, id, source) } }
    }
    private fun same(expected: NextConfigImportStore.Entry, actual: NextConfigImportStore.Entry) {
        assertEquals(expected.plan.identities, actual.plan.identities); assertEquals(expected.plan.habits, actual.plan.habits)
        assertEquals(expected.plan.metrics, actual.plan.metrics); assertEquals(expected.sources, actual.sources)
        assertEquals(expected.network, actual.network); assertEquals(expected.committed, actual.committed)
    }
    private suspend fun network(id: String) = db.withTransaction { NextConfigImportStore(db).network(id) }
    private fun state(id: String) = db.openHelper.readableDatabase.query(
        "SELECT state FROM next_config_imports WHERE importId=?", arrayOf(id)).use { check(it.moveToFirst()); it.getString(0) }
    private fun response(input: MaterialSocketServer.Input): MaterialSocketServer.Reply {
        if (input.path.endsWith("/identity")) return reply(input)
        if (input.path == "/api/v2/sync/rounds/bootstrap") {
            require(canonical.isEmpty() && roundMetadata.checkpoints.isEmpty() && roundMetadata.births.isEmpty())
            return MaterialSocketServer.Reply(json.encodeToString(
                RoundSyncBootstrapResponse(emptyList(), 0, time, emptyList(), 1, emptyList(), emptyList())
            ).toByteArray())
        }
        if (input.path == "/api/v2/sync/rounds/changes") return pageReply(emptyList())
        assertEquals("/api/v2/sync/rounds/push", input.path)
        val op = wireOperation(input)
        val id = op.getValue("operation_id").jsonPrimitive.content
        responses[id]?.let { return it }
        val uuid = op.getValue("entity_uuid").jsonPrimitive.content
        val type = op.getValue("entity_type").jsonPrimitive.content
        val old = canonical[uuid]
        val revision = (old?.get("revision")?.jsonPrimitive?.long ?: 0L) + 1
        val result = if (op.getValue("action") == JsonPrimitive("delete")) {
            requireNotNull(old); assertEquals(old.getValue("revision"), op.getValue("base_revision"))
            val body = JsonObject(old + mapOf("revision" to JsonPrimitive(revision),
                "updated_at" to JsonPrimitive(time), "deleted_at" to JsonPrimitive(time)))
            canonical[uuid] = body
            MaterialSocketServer.Reply(buildJsonObject { put("results", JsonArray(listOf(buildJsonObject {
                put("operation_id", id); put("entity_type", type); put("entity_uuid", uuid)
                put("status", "applied"); put("revision", revision); put("entity", body)
            }))) }.toString().toByteArray())
        } else successReply(input, revision) { body ->
            // Model the reason phases matter: no same-name old live object may remain remotely.
            if (type in setOf("plan_node", "metric")) {
                val field = if (type == "plan_node") "title" else "name"
                val name = body.getValue(field)
                assertFalse("Old live $type has the same $field", canonical.any { (other, value) ->
                    other != uuid && value[field] != null && value["deleted_at"] == JsonNull && value[field] == name
                })
            }
            canonical[uuid] = body; body
        }
        val request = json.decodeFromString<RoundSyncPushRequest>(input.body.toString(Charsets.UTF_8))
        val head = request.contexts.single().head
        if (head != null && roundMetadata.checkpoints.none { it.head.activityUuid == head.activityUuid }) {
            val initial = ChallengeRoundRecord(head, null, null, null)
            roundMetadata = roundMetadata.copy(checkpoints = roundMetadata.checkpoints + ChallengeCheckpoint(head, listOf(initial)))
        }
        if (type == "activity_event" && op.getValue("payload").jsonObject["one_time"] !is JsonObject) {
            val birth = ChallengeBirth(type, uuid, requireNotNull(head))
            roundMetadata = roundMetadata.copy(births = roundMetadata.births + birth)
        }
        val ordinary = json.decodeFromString<NextSyncPushResponse>(result.bytes.toString(Charsets.UTF_8))
        val wrapped = MaterialSocketServer.Reply(json.encodeToString(
            RoundSyncPushResponse(ordinary.results, 1, roundMetadata.checkpoints, roundMetadata.births)
        ).toByteArray())
        responses[id] = wrapped
        return wrapped
    }

    private fun pageReply(changes: List<SyncV2Change>): MaterialSocketServer.Reply = MaterialSocketServer.Reply(
        json.encodeToString(RoundSyncPullResponse(changes, changes.lastOrNull()?.sequence ?: 0, false, time, 1,
            roundMetadata.checkpoints, roundMetadata.births)).toByteArray()
    )

    private suspend fun drain(http: NextSyncHttp) {
        var row = db.syncOutboxDao().getAll().firstOrNull() ?: return
        // This phase only consumes existing business requests. Import/resume owns material creation.
        // Each production send still checks fresh authority and its real material/receipt dependencies.
        transferMaterials()
        val core = materialCore(http)
        while (true) {
            assertEquals(NextOperationAcceptance.COMMITTED, core.sendAndAcceptOperation(access(), row.operationId))
            row = db.syncOutboxDao().getAll().firstOrNull() ?: return
        }
    }
    private suspend fun acceptGroup(http: NextSyncHttp, steps: List<ConfigNetworkStep>) {
        if (steps.isEmpty()) return
        val core = materialSender(http)
        timed("acknowledge ${steps.size} existing configuration operations") {
            for (step in steps) {
                assertEquals(NextOperationAcceptance.COMMITTED, core.sendAndAcceptOperation(access(), step.operationId))
            }
        }
    }

    private suspend fun graph(initialBundle: ValidatedConfigBundle? = null): Pair<ValidatedConfigBundle, NextSyncHttp> {
        register(); db.clearAllData() // Testbed only; no application reset or production data.
        val (http, _) = channel(::response)
        val runtime = NextSyncRuntime(db, tokens, sessions, http, preferences, AccountMaterialDependencyGate(icons))
        val checkpoint = runtime.refreshChallengeCache()
        assertEquals(1, checkpoint.challengeContract)
        assertEquals(0L, checkpoint.cursor)
        val source = source()
        val initial = initialBundle ?: source
        val id = service().confirm(service().preview(initial))
        timed("seed source graph through actual local commit") { service().resume(id, initial) }
        timed("seed source material and actual business acknowledgements") { drain(http) }
        return source to http
    }
    private suspend fun recordCompletion(row: HabitEntity) {
        val habits = creatingHabits()
        val selected = habits.getHabitForEditing(row.id)
        val authority = requireNotNull(selected.authority)
        assertNotNull(authority.rounds)
        assertEquals(row.uuid, selected.value?.uuid)
        assertTrue(habits.logCompletion(app, row.id, authority = authority, expectedHabitUuid = row.uuid) > 0)
    }

    private suspend fun confirm(source: ValidatedConfigBundle) = service().confirmReplacement(service().previewReplacement(source))
    private suspend fun blocked(http: NextSyncHttp, step: ConfigNetworkStep) {
        assertEquals(NextRequestException.Reason.CAUSAL_PREDECESSOR_PENDING,
            (rejected { materialCore(http).sendOperation(access(), step.operationId) } as NextRequestException).reason)
        assertNull(db.nextRequestDao().transmission(NEXT_OPERATION, step.operationId))
    }

    @Test fun originalDeletionIdsPersistBeforeFilesAndColdReplacementCommitsExactNewGraphWithNoStyleApply() = runBlocking<Unit> {
        val (source, http) = graph(); val old = db.habitDao().getAllHabitsOnce()
        val oldMetrics = db.metricDao().getAllMetricsOnce(); val selected = iconMetadata.selection(icons.capture())
        val id = confirm(source); val saved = entry(id, source)
        assertFalse(saved.committed); assertNotNull(saved.network); assertEquals(old, db.habitDao().getAllHabitsOnce())
        assertTrue(db.syncOutboxDao().getAll().isEmpty()); storage.reopen()
        assertEquals(id, service().pendingImportId()); same(saved, entry(id, source))
        val receipt = service().resume(id, ValidatedConfigBundle.parse(source.exportBytes()))
        assertEquals(saved.plan.habits.size, receipt.nodes); assertEquals("local_committed", state(id))
        val current = entry(id, source); val steps = saved.network!!.steps
        assertEquals(steps.map { it.operationId }.toSet(), current.sources.keys)
        assertEquals(steps.map { it.operationId }.toSet(), db.syncOutboxDao().getAll().map { it.operationId }.toSet())
        assertEquals(saved.plan.habits.map { it.uuid }.toSet(), db.habitDao().getVisibleHabitsOnce().map { it.uuid }.toSet())
        assertEquals(old.size + saved.plan.habits.size, db.habitDao().getAllHabitsOnce().size)
        assertTrue(oldMetrics.all { db.metricDao().getMetricByUuid(it.uuid) == null })
        val plans = saved.plan.habits.associateBy { it.uuid }; val metrics = saved.plan.metrics.associateBy { it.uuid }
        for (link in db.habitMetricLinkDao().getAllLinksOnce()) {
            assertEquals(plans.getValue(link.habitUuid).uuid, db.habitDao().getHabitById(link.habitId)!!.uuid)
            assertEquals(metrics.getValue(link.metricUuid).uuid, db.metricDao().getMetricById(link.metricId)!!.uuid)
        }
        assertEquals(0, count("completions")); assertEquals(0, count("timelogs")); assertEquals(0, count("metric_logs"))
        assertEquals(selected, iconMetadata.selection(icons.capture()))
        val once = db.habitDao().getVisibleHabitsOnce().single { it.completionPolicy == "one_and_done" }
        assertFalse(onceRepository().read(once.id).completed)
        storage.reopen(); assertEquals(receipt, service().resume(id, source))
        same(current, entry(id, source)); assertEquals("CONFIG_IMPORT_ALREADY_COMMITTED",
            rejected { service().cancelPrepared(id, source) }.message)
        assertEquals("CONFIG_IMPORT_SYNC_PENDING", rejected { confirm(source) }.message)
        drain(http); assertEquals("operations_accepted", state(id))
        assertEquals(saved.plan.habits.size, db.habitDao().getAllHabitsOnce().size)
        assertEquals(selected, iconMetadata.selection(icons.capture())); assertEquals(receipt, service().resume(id, source))
    }

    private suspend fun exercisePhase(http: NextSyncHttp, steps: List<ConfigNetworkStep>, phase: Int,
        activityStart: Int? = null) = timed(if (activityStart == null) "phase $phase" else "phase $phase activities from $activityStart") {
        timed("phase $phase future-phase refusal checks") {
            steps.filter { it.phase > phase }.forEach { blocked(http, it) }
        }
        val currentSteps = steps.filter { it.phase == phase }
        val indices = if (activityStart == null) currentSteps.indices else {
            check(phase == 4 && currentSteps.size == 6 && activityStart in setOf(0, 3))
            activityStart until activityStart + 3
        }
        if (!indices.isEmpty() && (activityStart == null || activityStart == 0)) transferMaterials()
        for (index in indices) {
            val step = currentSteps[index]
            val delivery = timed("phase $phase step $index actual send") {
                // Each cold reopen owns a new Room connection; obtain its actual business store.
                requireNotNull(materialCore(http).sendOperation(access(), step.operationId))
            }
            assertNull(db.nextRequestDao().acceptance(NEXT_OPERATION, step.operationId))
            timed("phase $phase step $index actual ACK") {
                assertEquals(NextOperationAcceptance.COMMITTED, materialCore(http).acceptOperation(delivery))
            }
            timed("phase $phase step $index close and construct lazy Room") {
                val previous = db
                storage.reopen()
                assertNotSame(previous, db)
                assertFalse(previous.isOpen)
            }
            timed("phase $phase step $index cold exact ACK replay") {
                assertEquals(NextOperationAcceptance.REPLAYED, materialCore(http).acceptOperation(delivery))
            }
            timed("phase $phase step $index sender replay") {
                assertEquals(NextOperationAcceptance.REPLAYED, materialCore(http).sendAndAcceptOperation(access(), step.operationId))
            }
        }
    }

    @Test fun directSenderCannotJumpDeletionPhasesAndTheirColdAcksAreIdempotent() = runBlocking<Unit> {
        val (source, http) = timed("original graph") { graph() }
        val id = timed("first local replacement") { confirm(source).also { service().resume(it, source) } }
        val steps = network(id).plan.steps
        assertEquals((0..5).toList(), steps.map { it.phase }.distinct())
        for (phase in 0..2) exercisePhase(http, steps, phase)
        assertEquals("local_committed", state(id)); assertNull(network(id).accepted)
        assertEquals(steps.filter { it.phase >= 3 }.map { it.operationId }.toSet(),
            db.syncOutboxDao().getAll().map { it.operationId }.toSet())
    }

    @Test fun directSenderCannotJumpCreationPhasesAndLateExactAckReplayIsIdempotent() = runBlocking<Unit> {
        // Exercise unequal deletion and creation frontiers. Keep the role, pinned
        // asset, metric and linked task in the old group, then create ALL six
        // activities. The continuous seven-stage case also replaces a full group.
        val full = ConfigFileFixture.manifest()
        val initial = full.copy(nodes = full.nodes.filter { it.key in setOf("goal", "check", "count", "task") })
        val run = DirectSenderSteps()
        run.createOriginalGroup(ConfigBundleOutput.create(initial, ConfigFileFixture::content))
        run.acceptDeletionPrerequisites()
        for (phase in 3..5) run.verifyCreationPhase(phase)
        run.replayAgainstLaterGroup()
    }

    internal inner class DirectSenderSteps {
        private lateinit var source: ValidatedConfigBundle
        private lateinit var http: NextSyncHttp
        private lateinit var id: String
        private lateinit var steps: List<ConfigNetworkStep>
        private var laterId: String? = null

        internal suspend fun createOriginalGroup(initialBundle: ValidatedConfigBundle? = null) {
            val initial = timed("original graph") { graph(initialBundle) }
            source = initial.first
            http = initial.second
            id = timed("first local replacement") { confirm(source).also { service().resume(it, source) } }
            steps = network(id).plan.steps
            assertEquals((0..5).toList(), steps.map { it.phase }.distinct())
            val expectedDeletes = if (initialBundle == null) 7 else 4
            assertEquals(listOf(1, expectedDeletes, 1, 2, 6, 1),
                (0..5).map { phase -> steps.count { it.phase == phase } })
        }

        internal suspend fun acceptDeletionPrerequisites() {
            // Real predecessor HTTP/ACK preparation is included in this method's 150s budget.
            // The complementary test exercises every deletion phase's premature/cold replay boundary.
            timed("accepted deletion prerequisites") {
                acceptGroup(http, steps.filter { it.phase < 3 })
            }
        }

        internal suspend fun verifyCreationPhase(phase: Int) = exercisePhase(http, steps, phase)
        internal suspend fun verifyActivityBatch(start: Int) = exercisePhase(http, steps, phase = 4, activityStart = start)


        internal suspend fun replayAgainstLaterGroup() {
            val accepted = network(id); assertEquals("operations_accepted", state(id))
            assertEquals(steps.map { it.operationId }.toSet(), accepted.accepted!!.keys)
            val another = confirm(source); assertNotEquals(id, another)
            laterId = another
            timed("later local import") { service().resume(another, source) }
            val newer = db.syncOutboxDao().getAll()
            timed("old receipt replay without new material transfer") {
                assertEquals(NextOperationAcceptance.REPLAYED, materialCore(http).sendAndAcceptOperation(access(), steps.last().operationId))
            }
            assertEquals(newer, db.syncOutboxDao().getAll()); assertEquals("local_committed", state(another))
        }

        internal suspend fun evidence(boundary: Int): DirectSenderEvidence = sessions.exclusive {
            val access = requireNotNull(tokens.localSyncAccess())
            val installation = requireNotNull(tokens.registeredInstallationId())
            val observed = db.withTransaction {
                val sql = db.openHelper.writableDatabase
                val actualFile = sql.query("PRAGMA database_list").use { cursor ->
                    val name = cursor.getColumnIndexOrThrow("name")
                    val file = cursor.getColumnIndexOrThrow("file")
                    val main = buildList {
                        while (cursor.moveToNext()) if (cursor.getString(name) == "main") {
                            check(cursor.getType(file) == android.database.Cursor.FIELD_TYPE_STRING)
                            add(java.io.File(cursor.getString(file)).canonicalFile)
                        }
                    }.single()
                    assertEquals(app.getDatabasePath("habit_database").canonicalFile, main)
                    main.canonicalPath
                }
                val archiveHash = ConfigFileFixture.hash(source.exportBytes())
                fun requireArchive(group: String) {
                    sql.query("SELECT archiveHash FROM next_config_imports WHERE importId=?", arrayOf<Any>(group)).use { cursor ->
                        check(cursor.moveToFirst() && cursor.getType(0) == android.database.Cursor.FIELD_TYPE_STRING)
                        assertEquals(archiveHash, cursor.getString(0))
                        assertFalse(cursor.moveToNext())
                    }
                }
                val first = NextConfigImportStore(db).network(id)
                first.requireTarget(access)
                requireArchive(id)
                assertEquals(steps, first.plan.steps)
                val activityIds = first.plan.steps.filter { it.phase == 4 }.map { it.operationId }
                check(activityIds.size == 6 && activityIds.toSet().size == 6)
                val groups = listOf(emptyList(), steps.filter { it.phase < 3 }.map { it.operationId },
                    steps.filter { it.phase == 3 }.map { it.operationId }, activityIds.take(3), activityIds.drop(3),
                    steps.filter { it.phase == 5 }.map { it.operationId }, emptyList())
                check(boundary in 1..groups.size && groups.flatten() == steps.map { it.operationId })
                val expected = groups.take(boundary).flatten().toSet()
                for (table in listOf("completions", "timelogs", "metric_logs", "count_days")) {
                    assertEquals("Configuration stages added a business fact in $table", 0, count(table))
                }
                val accepted = steps.filter { db.nextRequestDao().acceptance(NEXT_OPERATION, it.operationId) != null }
                    .map { it.operationId }.toSet()
                assertEquals(expected, accepted)
                if (boundary >= 6) {
                    assertEquals("operations_accepted", state(id))
                    assertEquals(expected, requireNotNull(first.accepted).keys)
                } else assertEquals("local_committed", state(id))
                val stageOperations = groups[boundary - 1].toSet()
                val newGroupOperations = if (boundary == 7) {
                    val next = requireNotNull(laterId)
                    assertNotEquals(id, next)
                    val later = NextConfigImportStore(db).network(next)
                    later.requireTarget(access)
                    requireArchive(next)
                    assertEquals("local_committed", state(next))
                    later.plan.steps.map { it.operationId }.toSet().also { ids ->
                        assertTrue(ids.isNotEmpty()); assertTrue(ids.intersect(expected).isEmpty())
                    }
                } else emptySet()
                val queued = db.syncOutboxDao().getAll().map { it.operationId }
                val pending = (steps.map { it.operationId }.toSet() - expected) + newGroupOperations
                assertEquals(pending.size, queued.size)
                assertEquals(pending, queued.toSet())
                assertTrue(db.syncOutboxDao().getDeadLetters().isEmpty())
                assertTrue(db.nextSyncStateDao().rejections().isEmpty())
                val rows = listOf("next_request_origins", "next_transmissions", "next_acceptances").associateWith { table ->
                    sql.query("SELECT kind,requestId FROM $table ORDER BY kind,requestId").use { cursor ->
                        buildMap {
                            while (cursor.moveToNext()) {
                                val kind = cursor.getString(0)
                                val request = cursor.getString(1)
                                require(kind == NEXT_OPERATION && isContractUuid(request))
                                put(request, requireNotNull(NextRequestSql.rowHash(sql, table,
                                    "kind=? AND requestId=?", arrayOf(kind, request))))
                            }
                        }
                    }
                }
                val origins = rows.getValue("next_request_origins").keys
                val transmissions = rows.getValue("next_transmissions").keys
                require(origins.containsAll(steps.map { it.operationId }) && origins.containsAll(transmissions))
                require(transmissions.containsAll(rows.getValue("next_acceptances").keys))
                val captured = servers.flatMap { it.requests }.filter { it.path == "/api/v2/sync/rounds/push" }
                    .groupBy { requireNotNull(wireOrIdentity(it)) }
                val groupIds = steps.map { it.operationId }.toSet()
                assertEquals(accepted, captured.keys.intersect(groupIds))
                assertTrue(newGroupOperations.intersect(captured.keys).isEmpty())
                for (request in accepted) {
                    val frozen = requireNotNull(db.nextRequestDao().transmission(NEXT_OPERATION, request))
                    for (call in captured.getValue(request)) assertArrayEquals(frozen.wireBytes, call.body)
                }
                DirectSenderEvidence(db, actualFile, access, installation, id, archiveHash, first.sourceProof,
                    stageOperations, newGroupOperations, rows)
            }
            check(tokens.isCurrentSyncAuthority(access) && tokens.registeredInstallationId() == installation)
            observed
        }
    }

    @Test fun lostDeleteResponseRetainsExactWireAndOldDataUntilRealAckThenColdRetryContinuesSameGroup() = runBlocking<Unit> {
        val (source, _) = graph()
        val id = timed("lost-delete replacement confirmation and local commit") {
            confirm(source).also { service().resume(it, source) }
        }
        val steps = network(id).plan.steps; val link = steps.first()
        val lose = AtomicBoolean(true)
        val (http, server) = channel { input ->
            val result = response(input)
            if (wireOrIdentity(input) == link.operationId && lose.compareAndSet(true, false)) null else result
        }
        val wire = timed("lost-delete acknowledged materials and dropped delete response") {
            assertTrue(rejected { materialSender(http).sendOperation(access(), link.operationId) } is java.io.IOException)
            assertFalse("The peer must actually receive the selected deletion before dropping its response", lose.get())
            transmission(NEXT_OPERATION, link.operationId).wireBytes.copyOf()
        }
        assertNull(db.nextRequestDao().acceptance(NEXT_OPERATION, link.operationId))
        timed("lost-delete blocked successor and cold local replay") {
            blocked(http, steps.first { it.phase == 3 }); assertEquals("local_committed", state(id))
            storage.reopen(); service().resume(id, source)
        }
        timed("lost-delete original bytes and remaining business acknowledgements") {
            drain(http); assertEquals("operations_accepted", state(id))
            assertArrayEquals(wire, transmission(NEXT_OPERATION, link.operationId).wireBytes)
            val attempts = server.requests.filter { wireOrIdentity(it) == link.operationId }
            assertEquals(2, attempts.size)
            attempts.forEach { assertArrayEquals(wire, it.body) }
        }
    }

    @Test fun absenceShadowAndDeadLetterDoNotStandInForTheSavedOriginalDeletionAck() = runBlocking<Unit> {
        val (source, http) = graph(); val id = confirm(source); service().resume(id, source)
        val steps = network(id).plan.steps; val first = steps.first(); val row = db.syncOutboxDao().getByOperationId(first.operationId)!!
        db.openHelper.writableDatabase.execSQL("UPDATE sync_outbox SET deadLetteredAt=123,errorCode='TEST' WHERE id=?", arrayOf<Any>(row.id))
        blocked(http, steps.first { it.phase == 3 })
        db.openHelper.writableDatabase.execSQL("DELETE FROM sync_outbox WHERE id=?", arrayOf<Any>(row.id))
        assertNotNull(db.syncOutboxDao().getState(first.entityType, first.entityUuid))
        blocked(http, steps.first { it.phase == 3 }); assertEquals("local_committed", state(id))
        assertNull(network(id).accepted)
        transferMaterials()
        val attempted = canonical.toMap()
        // A scheduling hint may pick a later queued phase after corruption removes the earlier
        // row. It cannot authorize that phase: the actual sender still requires the missing ACK.
        val (runtimeHttp, peer) = channel(::response)
        val error = rejected { NextSyncRuntime(db, tokens, sessions, runtimeHttp, preferences, AccountMaterialDependencyGate(icons)).syncRounds() }
        assertTrue(error is NextSyncRetryRequired)
        assertTrue(peer.requests.any { it.path == "/api/v2/sync/rounds/changes" })
        assertTrue(peer.requests.none { it.path.endsWith("/push") })
        assertEquals(attempted, canonical); assertNull(network(id).accepted)
    }

    @Test fun changedPreviewOrNewFactAfterConfirmationNeverDeletesLaterWorkOrReallocatesIds() = runBlocking<Unit> {
        val (source, _) = graph(); val preview = service().previewReplacement(source)
        val id = service().confirmReplacement(preview); val saved = entry(id, source)
        val row = db.habitDao().getAllHabitsOnce().first { it.habitType == HabitType.CHECK_IN && it.completionPolicy == "recurring" }
        recordCompletion(row)
        val work = db.syncOutboxDao().getAll(); val before = db.habitDao().getAllHabitsOnce()
        assertEquals("CONFIG_REPLACEMENT_PREVIEW_CHANGED", rejected { service().resume(id, source) }.message)
        assertEquals(work, db.syncOutboxDao().getAll()); assertEquals(before, db.habitDao().getAllHabitsOnce())
        same(saved, entry(id, source)); assertEquals(1, count("completions"))
    }

    @Test fun businessAndLateOriginFaultsRollBackAllReplacementChangesAndUseTheSavedIdsOnColdRetry() = runBlocking<Unit> {
        val (source, http) = graph(); val before = db.habitDao().getAllHabitsOnce(); val oldMetrics = db.metricDao().getAllMetricsOnce()
        val id = confirm(source); val saved = entry(id, source); val image = databaseImage()
        for (point in listOf(Point.LINK, Point.ORIGIN)) {
            faults.expect(point, id) { service().resume(id, source) }
            storage.reopen()
            val recovered = databaseImage()
            assertEquals("fault=$point; ${imageDifference(image, recovered)}", image.hash, recovered.hash)
            assertEquals(before, db.habitDao().getAllHabitsOnce()); assertEquals(oldMetrics, db.metricDao().getAllMetricsOnce())
            same(saved, entry(id, source)); assertEquals(0, count("sync_outbox")); assertEquals("prepared", state(id))
        }
        storage.reopen(); service().resume(id, source); drain(http)
        assertEquals(saved.network, entry(id, source).network); assertEquals("operations_accepted", state(id))
    }

    @Test fun materialFailureAndExplicitCancelKeepOldBusinessAndAlreadyOwnedAssetsWithoutRemoteUndo() = runBlocking<Unit> {
        val (oldSource, _) = graph(); val before = db.habitDao().getAllHabitsOnce()
        val bytes = String(ConfigFileFixture.svg).replace("#ff0000", "#0000ff").toByteArray()
        val pack = oldSource.manifest.iconPack!!
        val changed = pack.copy(assets = pack.assets.mapIndexed { i, asset -> if (i == 0) asset.copy(
            light = asset.light.copy(sha256 = ConfigFileFixture.hash(bytes), byteLength = bytes.size)) else asset })
        val source = ConfigBundleOutput.create(oldSource.manifest.copy(iconPack = changed)) {
            if (it.sha256 == ConfigFileFixture.hash(bytes)) bytes else ConfigFileFixture.content(it)
        }
        val id = confirm(source); val plan = entry(id, source).plan
        iconDatabase.openHelper.writableDatabase.execSQL("CREATE TRIGGER replacement_file_fault BEFORE INSERT ON icon_blob_ready " +
            "BEGIN SELECT RAISE(ABORT,'replacement file fault'); END")
        rejected { service().resume(id, source) }
        assertEquals(before, db.habitDao().getAllHabitsOnce()); assertEquals(0, count("sync_outbox"))
        iconDatabase.openHelper.writableDatabase.execSQL("DROP TRIGGER replacement_file_fault")
        service().cancelPrepared(id, source)
        assertEquals(plan.iconPack, iconMetadata.pack(icons.capture(), plan.iconPack!!.packId, 1))
        assertEquals(before, db.habitDao().getAllHabitsOnce()); assertNull(service().pendingImportId())
    }

    @Test fun schedulingReusesTheAuditedStructuralRowOnlyInItsOwnReadTransaction() = runBlocking<Unit> {
        val (source, _) = graph()
        val id = confirm(source)
        service().resume(id, source)
        val plan = network(id).plan
        val chosen = plan.steps.first { it.entityType == "metric" && it.action == "upsert" }.operationId
        val expected = plan.steps.associate { it.operationId to it.phase }
        val hashes = java.util.concurrent.atomic.AtomicInteger()
        val reads = java.util.concurrent.atomic.AtomicInteger()
        storage.queryCallback = object : androidx.room.RoomDatabase.QueryCallback {
            override fun onQuery(sqlQuery: String, bindArgs: List<Any?>) {
                if (bindArgs != listOf(NEXT_OPERATION, chosen)) return
                if (sqlQuery.startsWith("SELECT (") && sqlQuery.contains(" FROM next_request_origins WHERE kind=? AND requestId=?"))
                    hashes.incrementAndGet()
                if (sqlQuery == "SELECT * FROM next_request_origins WHERE kind=? AND requestId=?") reads.incrementAndGet()
            }
        }
        storage.reopen()
        val called = access()
        val shared = NextConfigImportStore(db)
        suspend fun phases() = sessions.exclusive { db.withTransaction {
            shared.schedulingPhases(db.syncOutboxDao().getAll().map { NEXT_OPERATION to it.operationId }, called)
        } }
        val original = requireNotNull(db.nextRequestDao().origin(NEXT_OPERATION, chosen))
        hashes.set(0); reads.set(0)
        assertEquals(expected, db.withTransaction { shared.network(id).plan.steps.associate { it.operationId to it.phase } })
        val nativeReads = hashes.get() to reads.get()
        assertEquals(1 to 2, nativeReads) // raw storage bounds + exact row hash and typed DAO projection
        hashes.set(0); reads.set(0)
        assertEquals(expected, phases())
        assertEquals(nativeReads, hashes.get() to reads.get())
        // A matching request ID after a commit cannot reuse the previously verified bytes.
        val changed = (if (original.sourceHash.first() == '0') "1" else "0") + original.sourceHash.drop(1)
        fun setHash(hash: String) = db.openHelper.writableDatabase.execSQL(
            "UPDATE next_request_origins SET sourceHash=? WHERE kind=? AND requestId=?", arrayOf<Any>(hash, NEXT_OPERATION, chosen))
        setHash(changed)
        assertEquals(changed, db.nextRequestDao().origin(NEXT_OPERATION, chosen)!!.sourceHash)
        val originalFailure = rejected { db.withTransaction { shared.network(id) } }
        val scheduleFailure = rejected { phases() }
        assertTrue(originalFailure is IllegalArgumentException)
        assertEquals(originalFailure.javaClass, scheduleFailure.javaClass)
        assertEquals(originalFailure.message, scheduleFailure.message)
        assertNull(db.nextRequestDao().acceptance(NEXT_OPERATION, chosen))
        setHash(original.sourceHash)
        assertEquals(expected, phases())
    }

    @Test fun tamperedNetworkChunksOrChangedSourceCannotBeAdoptedDuringPreparedColdRecovery() = runBlocking<Unit> {
        val (source, _) = graph(); val id = confirm(source); val before = db.habitDao().getAllHabitsOnce()
        val changed = ConfigBundleOutput.create(source.manifest.copy(nodes = source.manifest.nodes.mapIndexed { i, row ->
            if (i == 0) row.copy(name = "Different frozen input") else row }), ConfigFileFixture::content)
        assertEquals("CONFIG_IMPORT_SOURCE_CHANGED", rejected { service().resume(id, changed) }.message)
        db.openHelper.writableDatabase.execSQL("UPDATE next_config_import_payloads SET bytes=X'7B7D' " +
            "WHERE importId=? AND payloadKind='network'", arrayOf(id))
        storage.reopen(); assertEquals("CONFIG_IMPORT_JOURNAL_CHANGED", rejected { service().resume(id, source) }.message)
        assertEquals(before, db.habitDao().getAllHabitsOnce()); assertEquals(0, count("sync_outbox"))
    }

    @Test fun staleAuthorizationAndDifferentDeviceCannotConfirmRecoverOrTransmitAReplacement() = runBlocking<Unit> {
        val (source, http) = graph(); val preview = service().previewReplacement(source); val id = confirm(source)
        val saved = entry(id, source)
        tokens.saveLoginSession("synthetic-again", "synthetic-refresh", "member", id(1), false); register()
        assertEquals("CONFIG_IMPORT_SESSION_CHANGED", rejected { service().confirmReplacement(preview) }.message)
        register(permissions = setOf("sync.read"))
        assertEquals("CONFIG_IMPORT_ACCESS_DENIED", rejected { service().resume(id, source) }.message)
        register(device = id(900)); assertEquals("CONFIG_IMPORT_REPLICA_CHANGED", rejected { service().resume(id, source) }.message)
        register(); service().resume(id, source)
        register(device = id(900)); rejected { materialSender(http).sendOperation(access(), saved.network!!.steps.first().operationId) }
        register(); drain(http); assertEquals("operations_accepted", state(id))
    }

    @Test fun previousAckDamageAfterHttpOrInsideNewAckTransactionCannotAdvancePhases() = runBlocking<Unit> {
        val (source, http) = graph(); val id = confirm(source); service().resume(id, source)
        val steps = network(id).plan.steps; val link = steps.first()
        materialSender(http).sendAndAcceptOperation(access(), link.operationId)
        val next = steps.first { it.phase == 1 }; val delivery = requireNotNull(materialSender(http).sendOperation(access(), next.operationId))
        val sql = db.openHelper.writableDatabase
        val receipt = requireNotNull(db.nextRequestDao().acceptance(NEXT_OPERATION, link.operationId))
        sql.execSQL("UPDATE next_acceptances SET resultHash=? WHERE requestId=?", arrayOf("f".repeat(64), link.operationId))
        rejected { materialCore(http).acceptOperation(delivery) }
        assertNull(db.nextRequestDao().acceptance(NEXT_OPERATION, next.operationId)); assertEquals("local_committed", state(id))
        sql.execSQL("UPDATE next_acceptances SET resultHash=? WHERE requestId=?", arrayOf(receipt.resultHash, link.operationId))
        faults.expect(Point.PREVIOUS_ACK, id, previous = link.operationId, next = next.operationId) {
            materialCore(http).acceptOperation(delivery)
        }
        storage.reopen()
        assertEquals(receipt, db.nextRequestDao().acceptance(NEXT_OPERATION, link.operationId))
        assertNull(db.nextRequestDao().acceptance(NEXT_OPERATION, next.operationId))
        materialCore(http).acceptOperation(delivery); drain(http); assertEquals("operations_accepted", state(id))
    }

    @Test fun metricDeleteReceiptWithMatchingHashButInvalidTombstoneCannotReleaseTheNextPhase() = runBlocking<Unit> {
        val (source, http) = graph(); val id = confirm(source); service().resume(id, source)
        val steps = network(id).plan.steps
        acceptGroup(http, steps.filter { it.phase <= 1 })
        val metric = steps.single { it.entityType == "metric" && it.action == "delete" }
        val original = requireNotNull(db.nextRequestDao().acceptance(NEXT_OPERATION, metric.operationId))
        val result = json.parseToJsonElement(original.resultJson).jsonObject
        val damaged = JsonObject(result + ("entity" to JsonObject(result.getValue("entity").jsonObject +
            ("deleted_at" to JsonNull)))).toString()
        db.openHelper.writableDatabase.execSQL("UPDATE next_acceptances SET resultJson=?,resultHash=? WHERE requestId=?",
            arrayOf(damaged, nextRequestHash(damaged.toByteArray(Charsets.UTF_8)), metric.operationId))
        val next = steps.first { it.phase == 2 }
        rejected { materialSender(http).sendOperation(access(), next.operationId) }
        assertNull(db.nextRequestDao().transmission(NEXT_OPERATION, next.operationId))
        assertNull(db.nextRequestDao().acceptance(NEXT_OPERATION, next.operationId))
        assertEquals("local_committed", state(id))
        db.openHelper.writableDatabase.execSQL("UPDATE next_acceptances SET resultJson=?,resultHash=? WHERE requestId=?",
            arrayOf(original.resultJson, original.resultHash, metric.operationId))
        storage.reopen(); drain(http); assertEquals("operations_accepted", state(id))
    }

    @Test fun finalAckAndCompletionReceiptRollBackTogetherOnTerminalJournalFailureThenColdReplayFinishes() = runBlocking<Unit> {
        val (source, http) = graph(); val id = confirm(source); service().resume(id, source)
        val steps = network(id).plan.steps
        acceptGroup(http, steps.dropLast(1))
        val last = steps.last(); val delivery = requireNotNull(materialCore(http).sendOperation(access(), last.operationId))
        faults.expect(Point.TERMINAL, id) { materialCore(http).acceptOperation(delivery) }
        storage.reopen()
        assertEquals("local_committed", state(id)); assertNull(network(id).accepted)
        assertNotNull(db.syncOutboxDao().getByOperationId(last.operationId)); assertNull(db.nextRequestDao().acceptance(NEXT_OPERATION, last.operationId))
        assertEquals(NextOperationAcceptance.COMMITTED, materialCore(http).acceptOperation(delivery))
        assertEquals("operations_accepted", state(id)); assertEquals(NextOperationAcceptance.REPLAYED, materialCore(http).acceptOperation(delivery))
    }

    @Test fun realDeferredFinalCommitFailurePreservesOldGraphAndPreparedMappingForExactColdRetry() = runBlocking<Unit> {
        val (source, http) = graph(); val before = db.habitDao().getAllHabitsOnce(); val metrics = db.metricDao().getAllMetricsOnce()
        val id = confirm(source); val saved = entry(id, source); val image = databaseImage()
        val operations = requireNotNull(saved.network).steps.map { it.operationId }.toSet()
        faults.expect(Point.RECEIPT, id, operations) { service().resume(id, source) }
        // Close the actual fault writer BEFORE any persistence assertion, as required by Room's
        // real deferred-COMMIT fault contract. No WAL/old-writer read pretends to prove rollback.
        storage.reopen(); assertEquals(before, db.habitDao().getAllHabitsOnce()); assertEquals(metrics, db.metricDao().getAllMetricsOnce())
        val recovered = databaseImage()
        assertEquals(imageDifference(image, recovered), image.hash, recovered.hash)
        same(saved, entry(id, source)); assertEquals(0, count("sync_outbox"))
        storage.reopen(); service().resume(id, source); drain(http); assertEquals("operations_accepted", state(id))
        assertEquals(saved.network, entry(id, source).network)
    }

    @Test fun priorReceiptChangedInsideActualHttpResponseCannotReturnAUsableDelivery() = runBlocking<Unit> {
        val (source, originalHttp) = graph()
        val id = timed("changed-receipt replacement confirmation and local commit") {
            confirm(source).also { service().resume(it, source) }
        }
        val steps = network(id).plan.steps; val first = steps.first()
        timed("changed-receipt original deletion acknowledgement") {
            assertEquals(NextOperationAcceptance.COMMITTED, materialSender(originalHttp).sendAndAcceptOperation(access(), first.operationId))
        }
        val old = db.nextRequestDao().acceptance(NEXT_OPERATION, first.operationId)!!
        val next = steps.first { it.phase == 1 }; val change = AtomicBoolean(true)
        val (http, _) = channel { input ->
            val result = response(input)
            if (wireOrIdentity(input) == next.operationId && change.compareAndSet(true, false))
                db.openHelper.writableDatabase.execSQL("UPDATE next_acceptances SET resultHash=? WHERE requestId=?",
                    arrayOf("f".repeat(64), first.operationId))
            result
        }
        timed("changed-receipt reject changed predecessor during the actual response") {
            rejected { materialCore(http).sendOperation(access(), next.operationId) }
            assertFalse("The original receipt must actually change on this response", change.get())
        }
        assertNotNull(db.syncOutboxDao().getByOperationId(next.operationId))
        assertNull(db.nextRequestDao().acceptance(NEXT_OPERATION, next.operationId)); assertEquals("local_committed", state(id))
        db.openHelper.writableDatabase.execSQL("UPDATE next_acceptances SET resultHash=? WHERE requestId=?", arrayOf(old.resultHash, first.operationId))
        timed("changed-receipt cold recovery and remaining acknowledgements") {
            storage.reopen(); drain(http); assertEquals("operations_accepted", state(id))
        }
    }

    @Test fun realRuntimeDefersNewCreatesDrainsDeletesThenPullsWithoutClaimingMaterialTransferSuccess() = runBlocking<Unit> {
        val (source, _) = graph(); val id = confirm(source); service().resume(id, source)
        val steps = network(id).plan.steps
        val (http, server) = channel(::response)
        transferMaterials()
        NextSyncRuntime(db, tokens, sessions, http, preferences, AccountMaterialDependencyGate(icons)).syncRounds()
        assertEquals("operations_accepted", state(id)); assertEquals(0, count("sync_outbox"))
        val sent = server.requests.filter { it.path.endsWith("/push") }.mapNotNull(::wireOrIdentity)
        assertEquals(steps.map { it.operationId }.toSet(), sent.toSet())
        val phases = sent.map { id -> steps.single { it.operationId == id }.phase }
        assertEquals(phases.sorted(), phases)
        assertTrue(server.requests.any { it.path == "/api/v2/sync/rounds/changes" })
        // This is business operation acceptance only; material still has its separate real queue.
        assertTrue(iconMetadata.library(icons.capture()).packs.isNotEmpty())
        storage.reopen(); assertEquals(steps.map { it.operationId }.toSet(), network(id).accepted!!.keys)
    }

    @Test fun nonemptyOldHistoryPullRequiresActualParentTombstonesAndNeverResurrectsBusinessOnColdReopen() = runBlocking<Unit> {
        val (source, originalHttp) = timed("history original graph") { graph() }
        val old = db.habitDao().getAllHabitsOnce()
        val check = old.single { it.habitType == HabitType.CHECK_IN && it.completionPolicy == "recurring" }
        val counts = old.filter { it.habitType == HabitType.COUNTING }
        assertEquals(setOf(false, true), counts.map { it.isCountdown }.toSet())
        recordCompletion(check)
        for (row in counts) recordCompletion(row)
        val metric = db.metricDao().getAllMetricsOnce().single()
        val metrics = creatingMetrics()
        val metricAuthority = requireNotNull(metrics.getMetricForEditing(metric.id).authority)
        assertNotNull(metricAuthority.rounds)
        metrics.recordValue(metric.id, 21.125, "Original metric history", authority = metricAuthority,
            expectedMetricUuid = metric.uuid)
        val work = db.syncOutboxDao().getAll()
        assertEquals(4, work.size); timed("history initial fact ACKs") { drain(originalHttp) }
        val origins = work.associate { it.operationId to db.nextRequestDao().origin(NEXT_OPERATION, it.operationId)!! }
        val receipts = work.associate { it.operationId to db.nextRequestDao().acceptance(NEXT_OPERATION, it.operationId)!! }
        val wires = work.associate { it.operationId to transmission(NEXT_OPERATION, it.operationId).wireBytes.copyOf() }
        val history = work.map { row -> row.wireEntityUuid to canonical.getValue(row.wireEntityUuid) }
        val oldLink = db.habitMetricLinkDao().getAllLinksOnce().single()
        val linkBody = canonical.getValue(oldLink.uuid)
        val preview = timed("history replacement preview") { service().previewReplacement(source) }
        assertTrue(preview.eligible); assertEquals(3L, preview.counts.checkAndCountRecords)
        assertEquals(1L, preview.counts.metricRecords)
        val id = timed("history replacement confirmation") { service().confirmReplacement(preview) }; val saved = entry(id, source)
        timed("history local replacement") { service().resume(id, source) }
        assertEquals(3, count("completions")); assertEquals(0, count("metric_logs"))
        // Old completions survive local staging until the original deletion is truly ACKed.
        timed("history cold deletion ACKs") { storage.reopen(); drain(originalHttp) }
        timed("history cold accepted-state read") {
            storage.reopen(); assertEquals("operations_accepted", state(id))
        }
        assertEquals(0, count("completions"))
        assertEquals(0, count("count_days")); assertEquals(0, count("metric_logs"))
        val current = db.habitDao().getAllHabitsOnce()
        assertEquals(saved.plan.habits.map { it.uuid }.toSet(), current.map { it.uuid }.toSet())
        assertTrue(current.none { row -> old.any { it.uuid == row.uuid } })
        // Historical snapshots are genuine original HTTP ACK bodies. This extra observation
        // is an explicitly remote historical fixture, not a newly fabricated local write/ACK.
        val observed = history.single { it.second["metric_uuid"] != null }
        val unseenId = id(951)
        val unseen = JsonObject(observed.second + ("public_id" to JsonPrimitive(unseenId)))
        val snapshots = history + (oldLink.uuid to linkBody) + (unseenId to unseen)
        val changes = snapshots.mapIndexed { i, (uuid, body) ->
            val type = when { body["activity_uuid"] != null && body["metric_uuid"] != null -> "activity_metric_link"
                body["metric_uuid"] != null -> "metric_observation"
                else -> "activity_event" }
            SyncV2Change(i + 1L, type, uuid, "upsert", body.getValue("revision").jsonPrimitive.long, body,
                body.getValue("updated_at").jsonPrimitive.content)
        }
        val (http, server) = channel { input -> if (input.path == "/api/v2/sync/rounds/changes")
            pageReply(changes)
            else response(input) }
        val parent = requireNotNull(db.syncOutboxDao().getState("metric", metric.uuid))
        assertTrue(parent.deleted)
        db.syncOutboxDao().deleteState("metric", metric.uuid)
        val before = db.nextSyncStateDao().rows().single()
        timed("history missing-parent pull rejection") {
            rejected { NextSyncRuntime(db, tokens, sessions, http, preferences, AccountMaterialDependencyGate(icons)).syncRounds() }
        }
        storage.reopen(); assertEquals(before, db.nextSyncStateDao().rows().single())
        assertNull(db.syncOutboxDao().getState("metric_observation", unseenId))
        assertEquals(0, count("completions")); assertEquals(0, count("metric_logs"))
        db.syncOutboxDao().upsertState(parent)
        transferMaterials()
        timed("history exact-parent pull") {
            NextSyncRuntime(db, tokens, sessions, http, preferences, AccountMaterialDependencyGate(icons)).syncRounds()
        }
        storage.reopen(); assertEquals(changes.size.toLong(), db.nextSyncStateDao().rows().single().cursor)
        assertEquals(unseen.toString(), db.syncOutboxDao().getState("metric_observation", unseenId)!!.payloadJson)
        assertEquals(0, count("completions")); assertEquals(0, count("metric_logs")); assertEquals(0, count("count_days"))
        assertEquals(current, db.habitDao().getAllHabitsOnce())
        assertTrue(db.syncOutboxDao().getState("activity_metric_link", oldLink.uuid)!!.deleted)
        assertFalse(onceRepository().read(current.single { it.completionPolicy == "one_and_done" }.id).completed)
        for (row in work) {
            assertEquals(origins[row.operationId], db.nextRequestDao().origin(NEXT_OPERATION, row.operationId))
            assertEquals(receipts[row.operationId], db.nextRequestDao().acceptance(NEXT_OPERATION, row.operationId))
            assertArrayEquals(wires[row.operationId], transmission(NEXT_OPERATION, row.operationId).wireBytes)
        }
        assertEquals(2, server.requests.count { it.path == "/api/v2/sync/rounds/changes" })
        assertTrue(server.requests.none { it.path.endsWith("/push") })
    }

    @Test fun emptyIncomingConfigurationStillDeletesOldGraphButEmptyToEmptyCannotLeaveAnUnfinishableGroup() = runBlocking<Unit> {
        val (_, http) = graph(); val source = ConfigBundleOutput.create(ConfigFileFixture.empty()) { error("No blobs") }
        val id = confirm(source); service().resume(id, source)
        assertEquals("local_committed", state(id)); assertTrue(db.habitDao().getVisibleHabitsOnce().isEmpty())
        drain(http); assertEquals("operations_accepted", state(id)); assertEquals(0, count("habits"))
        val next = confirm(source); service().resume(next, source)
        assertEquals("operations_accepted", state(next)); assertTrue(network(next).accepted!!.isEmpty())
        assertNull(service().pendingImportId()); assertEquals(0, count("sync_outbox"))
    }

    @Test fun actualAcceptedRoundProfileCarriesChildDeleteFrontiersAndNewInitialCreationThroughEveryPhase() = runBlocking<Unit> {
        register()
        val goal = habit.copy(id = 0, uuid = id(750), name = "Old challenge goal", habitType = HabitType.GOAL,
            parentHabitId = null, completionPolicy = null, targetValue = 1,
            planMetadata = habit.planMetadata!!.copy(timezone = null))
        db.withTransaction {
            val sql = db.openHelper.writableDatabase; sql.execSQL("UPDATE sync_control SET suppressOutbox=1 WHERE id=1")
            db.habitDao().insert(goal)
            db.habitDao().update(habit.copy(parentHabitId = goal.uuid)); db.habitDao().update(timerHabit.copy(parentHabitId = goal.uuid))
            sql.execSQL("UPDATE sync_control SET suppressOutbox=0 WHERE id=1")
        }
        roundMetadata = ChallengeMetadata(1, listOf(habit, timerHabit).map {
            val round = ChallengeRoundRecord(initialChallengeRoundHead(it.uuid), null, null, null)
            ChallengeCheckpoint(round.head, listOf(round))
        }, emptyList())
        val (http, _) = channel(::response)
        val changes = db.habitDao().getAllHabitsOnce().map { row ->
            SyncV2Change(0, "plan_node", row.uuid, "upsert", 1, JsonObject(NextStructureMapper.writePlan(row) + mapOf(
                "public_id" to JsonPrimitive(row.uuid), "revision" to JsonPrimitive(1), "created_at" to JsonPrimitive(time),
                "updated_at" to JsonPrimitive(time), "deleted_at" to JsonNull)), time)
        } + SyncV2Change(0, "metric", metric.uuid, "upsert", 1, JsonObject(NextStructureMapper.writeMetric(metric) + mapOf(
            "public_id" to JsonPrimitive(metric.uuid), "revision" to JsonPrimitive(1), "created_at" to JsonPrimitive(time),
            "updated_at" to JsonPrimitive(time), "deleted_at" to JsonNull)), time)
        changes.forEach { canonical[it.entityUuid] = it.payload }
        val timers = NextTimerRequestStore(db, tokens, sessions, materialSender(http))
        val merge = NextSyncMergeStore(db, tokens, sessions, OneTimeAcceptedEventStore(db, tokens, sessions,
            OneTimeLocalIntentStore(db, tokens, sessions, preferences), timerRequests = timers), timers)
        merge.bootstrap(access(), null, RoundSyncBootstrapResponse(changes, 20, time, emptyList(), 1,
            roundMetadata.checkpoints, roundMetadata.births))
        val source = source(); val id = confirm(source); service().resume(id, source)
        val steps = network(id).plan.steps
        val goalDelete = steps.single { it.entityUuid == goal.uuid }
        val original = db.nextRequestDao().origin(NEXT_OPERATION, goalDelete.operationId)!!
        assertEquals(setOf(habit.uuid, timerHabit.uuid), roundOperationIntent(original.intentJson)!!.goalChildFrontier!!.map { it.childUuid }.toSet())
        val first = db.syncOutboxDao().getAll().first()
        val runtime = NextSyncRuntime(db, tokens, sessions, http, preferences, AccountMaterialDependencyGate(icons))
        val preview = runtime.readRecoveryPreview(NextRecoveryKey(NEXT_OPERATION, first.operationId))
        assertFalse(preview.canConfirm)
        assertTrue(preview.affected.all { it.category == NextRecoveryCategory.CONFIG_IMPORT &&
            NextRecoveryProtection.IMPORT_GROUP in it.protections })
        val phase = steps.single { it.operationId == first.operationId }.phase
        assertTrue(preview.affected.map { it.key.requestId }.containsAll(steps.filter { it.phase > phase }.map { it.operationId }))
        assertEquals(0, count("next_transmissions")); assertEquals("local_committed", state(id))
        assertEquals(NextOperationAcceptance.COMMITTED, materialSender(http).sendAndAcceptOperation(access(), first.operationId))
        val remaining = db.syncOutboxDao().getAll().first()
        val partial = runtime.readRecoveryPreview(NextRecoveryKey(NEXT_OPERATION, remaining.operationId))
        assertFalse(partial.canConfirm); assertTrue(partial.affected.none { it.key.requestId == first.operationId })
        assertEquals("local_committed", state(id)); assertNull(network(id).accepted)
        assertEquals(0, count("next_recovery_audits")); assertEquals(0, count("next_abandoned_requests"))
        register(permissions = setOf("sync.read"), revision = 2)
        val readOnly = runtime.readRecoveryPreview(NextRecoveryKey(NEXT_OPERATION, remaining.operationId))
        assertEquals(partial.affected.map { it.key }, readOnly.affected.map { it.key })
        assertFalse(readOnly.canConfirm); assertNotEquals(partial.graphHash, readOnly.graphHash)
        register(revision = 3)
        blocked(http, goalDelete); drain(http)
        assertEquals("operations_accepted", state(id)); assertEquals(20L, merge.state(access(), true)!!.cursor)
        val plan = entry(id, source).plan
        for (row in plan.habits.filter { it.completionPolicy == "recurring" }) {
            val origin = db.nextRequestDao().origin(NEXT_OPERATION, plan.creationOperationIds.getValue(row.uuid))!!
            assertTrue(roundOperationIntent(origin.intentJson)!!.initialCreation)
        }
    }
}
