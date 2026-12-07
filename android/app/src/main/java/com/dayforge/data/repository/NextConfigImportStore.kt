@file:kotlinx.serialization.UseSerializers(com.dayforge.domain.model.ContractStringSerializer::class,
    com.dayforge.domain.model.ContractLongSerializer::class)

package com.dayforge.data.repository

import android.database.Cursor
import com.dayforge.data.appearance.AccountIconContext
import com.dayforge.data.appearance.ValidatedConfigBundle
import com.dayforge.data.appearance.strictAppearanceJson
import com.dayforge.data.export.ConfigImportIdentities
import com.dayforge.data.export.ConfigImportTarget
import com.dayforge.data.export.NextConfigImportPlan
import com.dayforge.data.local.HabitDatabase
import com.dayforge.data.local.entity.NextRequestOriginEntity
import com.dayforge.data.local.LocalSyncAccess
import com.dayforge.domain.model.isContractUuid
import java.io.ByteArrayOutputStream
import java.time.Instant
import java.time.ZoneOffset
import java.util.Collections
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive

@Serializable
internal data class ConfigImportedSource(val queueId: Long, val sourceHash: String) {
    init { require(queueId > 0 && sourceHash.matches(Regex("[0-9a-f]{64}"))) }
}

/** Local journal evidence only. A prepared mapping still requires its original external bundle. */
internal class ReplicaConfigJournal(val importId: String, val state: String,
    requests: Map<NextRecoveryKey, NextRecoveryRequestState>, reserved: Set<String>, assets: Set<String>) {
    val requests: Map<NextRecoveryKey, NextRecoveryRequestState> = Collections.unmodifiableMap(requests.toMap())
    val reservedOperationIds: Set<String> = Collections.unmodifiableSet(reserved.toSet())
    val allocatedAssets: Set<String> = Collections.unmodifiableSet(assets.toSet())
    val hasUnsettledWork: Boolean get() = state == "prepared" || requests.values.any { it != NextRecoveryRequestState.ACCEPTED }
}

/** Caller owns account lock/Room transaction. Frozen source must be supplied again on cold recovery. */
internal class NextConfigImportStore(private val database: HabitDatabase) {
    internal data class Entry(val plan: NextConfigImportPlan, val committed: Boolean,
        val sources: Map<String, ConfigImportedSource>, val network: ConfigNetworkPlan? = null)
    internal data class NetworkEntry(val plan: ConfigNetworkPlan, val receipt: ConfigNetworkReceipt,
        val accepted: Map<String, String>?, val proof: String, val sourceProof: String, val fixedAssets: Set<String>) {
        fun requireTarget(access: LocalSyncAccess) {
            val target = plan.target
            check(target.accountId == access.session.authentication.userId && target.serverInstanceId == access.session.serverInstanceId &&
                target.syncEpoch == access.session.syncEpoch && target.deviceId == access.deviceId) { "CONFIG_IMPORT_TARGET_CHANGED" }
            if ("structure.write" !in access.capabilities) rejectNextRequest(NextRequestException.Reason.PERMISSION_DENIED)
        }
    }
    private val sql get() = database.openHelper.writableDatabase

    /** SELECT-only ALL retained journals, including completed groups ignored by scheduling.
     * Caller supplies a freshly validated complete request ledger in the same raw snapshot.
     * Never finishes a journal or treats a local commit/source hash as remote acceptance.
     */
    internal suspend fun recoveryInTransaction(access: LocalSyncAccess,
        states: Map<NextRecoveryKey, NextRecoveryRequestState>): List<ReplicaConfigJournal> {
        check(database.inTransaction())
        requireNoOtherPending(pendingIdForRecovery())
        val result = mutableListOf<ReplicaConfigJournal>()
        val claimed = mutableSetOf<String>()
        sql.query("SELECT importId FROM next_config_imports ORDER BY importId").use { cursor ->
            while (cursor.moveToNext()) {
                currentCoroutineContext().ensureActive()
                require(result.size < NEXT_RECOVERY_PROOF_NODE_LIMIT && cursor.getType(0) == Cursor.FIELD_TYPE_STRING)
                val id = cursor.getString(0); val head = header(id)
                val target = ConfigImportTarget(requireNotNull(head[1]), requireNotNull(head[2]),
                    requireNotNull(head[3]), requireNotNull(head[4]))
                require(target == ConfigImportTarget(access.session.authentication.userId,
                    requireNotNull(access.session.serverInstanceId), requireNotNull(access.session.syncEpoch), requireNotNull(access.deviceId))) {
                    "CONFIG_IMPORT_TARGET_CHANGED"
                }
                require(head[7] in setOf("empty_replica", "replacement") && head[8] in
                    if (head[7] == "replacement") setOf("prepared", "local_committed", "operations_accepted")
                    else setOf("prepared", "local_committed"))
                val identities = ConfigImportIdentities.decode(payload(id, "identities", requireNotNull(head[6])))
                val ids = identities.ids
                require(ids.keys.count { it.startsWith("node:") } <= 1000 && ids.keys.count { it.startsWith("metric:") } <= 1000 &&
                    ids.keys.count { it.startsWith("link:") } <= 5000 && ids.keys.count { it.startsWith("theme:") } <= 16 &&
                    ids.keys.count { it.startsWith("asset:") } <= 128)
                val time = Instant.parse(identities.creationTimestamp)
                require(identities.target == target && recoveryHash(identities.archiveHash) && identities.archiveHash == head[5] &&
                    time.toString() == identities.creationTimestamp && time.atOffset(ZoneOffset.UTC).year in 1..9999 &&
                    ids["import"] == id && ids.values.all(::isContractUuid) && ids.values.distinct().size == ids.size)
                val creations = buildMap {
                    for ((key, value) in ids) {
                        when {
                            key == "import" || key == "pack" -> Unit
                            key.startsWith("asset:") -> require(isContractUuid(key.removePrefix("asset:")))
                            key.startsWith("theme:") -> {
                                val parts = key.split(':')
                                require(parts.size == 3 && isContractUuid(parts[1]) && parts[2].toIntOrNull()?.let { it > 0 && it.toString() == parts[2] } == true)
                            }
                            else -> {
                                val objectKey = key.removePrefix("operation:")
                                require(objectKey.matches(Regex("(node|metric|link):[a-z][a-z0-9_-]{0,63}")))
                                require("operation:$objectKey" in ids && objectKey in ids)
                                if (key.startsWith("operation:")) put(value, ids.getValue(objectKey))
                            }
                        }
                    }
                }
                val creationTypes = ids.filterKeys { it.startsWith("operation:") }.entries.associate { (key, value) ->
                    value to when {
                        key.startsWith("operation:node:") -> "plan_node"
                        key.startsWith("operation:metric:") -> "metric"
                        else -> "activity_metric_link"
                    }
                }
                require(ids.keys.any { it.startsWith("asset:") } == ("pack" in ids))
                val requests: Set<String>
                if (head[8] == "prepared") {
                    require(kinds(id) == if (head[7] == "replacement") setOf("identities", "network") else setOf("identities"))
                    if (head[7] == "replacement") {
                        val plan = ConfigNetworkPlan.decode(payload(id, "network", requireNotNull(head[9])))
                        validateRecoveryAllocation(plan, target, id, creations, creationTypes, ids.values.toSet())
                        requests = plan.steps.map { it.operationId }.toSet()
                    } else { require(head[9] == null); requests = creations.keys }
                    require(requests.none { NextRecoveryKey(NEXT_OPERATION, it) in states }) { "CONFIG_IMPORT_STATE_CHANGED" }
                } else if (head[7] == "replacement") {
                    val entry = network(id)
                    validateRecoveryAllocation(entry.plan, target, id, creations, creationTypes, ids.values.toSet())
                    for (step in entry.plan.steps) {
                        val operation = decodeNextOperationIntent(requireNotNull(database.nextRequestDao().origin(NEXT_OPERATION, step.operationId)).intentJson)
                        val phase = when (step.entityType) {
                            "metric" -> if (step.action == "delete") 1 else 3
                            "activity_metric_link" -> if (step.action == "delete") 0 else 5
                            else -> if (step.action == "delete") {
                                if (operation.payload["child_policy"] == JsonPrimitive("cascade_children")) 2 else 1
                            } else when (operation.payload["node_kind"]) {
                                JsonPrimitive("goal") -> 3
                                JsonPrimitive("activity") -> 4
                                else -> error("CONFIG_IMPORT_OPERATION_CHANGED")
                            }
                        }
                        require(step.phase == phase) { "CONFIG_IMPORT_NETWORK_PLAN_CHANGED" }
                    }
                    requests = entry.receipt.sources.keys
                    require(requests.all { NextRecoveryKey(NEXT_OPERATION, it) in states }) { "CONFIG_IMPORT_SOURCE_MISSING" }
                    if (entry.accepted != null) require(requests.all {
                        states[NextRecoveryKey(NEXT_OPERATION, it)] == NextRecoveryRequestState.ACCEPTED
                    }) { "CONFIG_IMPORT_ACCEPTANCES_CHANGED" }
                    else require(requests.any { states[NextRecoveryKey(NEXT_OPERATION, it)] != NextRecoveryRequestState.ACCEPTED }) {
                        "CONFIG_IMPORT_ACCEPTANCES_CHANGED"
                    }
                } else {
                    require(kinds(id) == setOf("identities", "receipt"))
                    val sources = Json.decodeFromString<Map<String, ConfigImportedSource>>(strictAppearanceJson(
                        payload(id, "receipt", requireNotNull(head[9])), LIMIT, {}) { error("CONFIG_IMPORT_RECEIPT_$it") })
                    require(sources.keys == creations.keys && sources.values.map { it.queueId }.distinct().size == sources.size)
                    requests = sources.keys
                    for ((operationId, source) in sources) {
                        val key = NextRecoveryKey(NEXT_OPERATION, operationId)
                        require(key in states && NextRequestSql.rowHash(sql, "next_request_origins", "kind=? AND requestId=?",
                            arrayOf(key.kind, key.requestId)) != null) { "CONFIG_IMPORT_SOURCE_MISSING" }
                        val origin = requireNotNull(database.nextRequestDao().origin(key.kind, key.requestId))
                        val operation = decodeNextOperationIntent(origin.intentJson)
                        require(origin.queueId == source.queueId && origin.sourceHash == source.sourceHash &&
                            origin.accountId == target.accountId && origin.serverInstanceId == target.serverInstanceId && origin.syncEpoch == target.syncEpoch &&
                            operation.operationId == operationId && operation.entityUuid == creations.getValue(operationId) &&
                            operation.action == "upsert" && operation.baseRevision == null &&
                            operation.entityType == creationTypes.getValue(operationId)) { "CONFIG_IMPORT_OPERATION_CHANGED" }
                    }
                }
                require(requests.all { claimed.add(it) }) { "CONFIG_IMPORT_DUPLICATE_SOURCE" }
                result += ReplicaConfigJournal(id, requireNotNull(head[8]), if (head[8] == "prepared") emptyMap() else requests.associate {
                    NextRecoveryKey(NEXT_OPERATION, it) to states.getValue(NextRecoveryKey(NEXT_OPERATION, it))
                }, if (head[8] == "prepared") requests else emptySet(), ids.filterKeys { it.startsWith("asset:") }.values.toSet())
            }
        }
        activeNetwork() // Also checks forged/unsupported terminal markers and live-group uniqueness.
        return result.toList()
    }

    private fun pendingIdForRecovery(): String? = sql.query("SELECT importId FROM next_config_imports WHERE state='prepared' LIMIT 2").use { c ->
        if (!c.moveToFirst()) null else c.getString(0).also { require(!c.moveToNext()) { "CONFIG_IMPORT_STATE_CHANGED" } }
    }

    private fun validateRecoveryAllocation(plan: ConfigNetworkPlan, target: ConfigImportTarget, id: String,
        creations: Map<String, String>, types: Map<String, String>, ids: Set<String>) {
        require(plan.target == target && plan.importId == id && plan.steps.filter { it.action == "upsert" }
            .associate { it.operationId to it.entityUuid } == creations && plan.steps.filter { it.action == "upsert" }.all {
                it.entityType == types.getValue(it.operationId)
            } && plan.steps.filter { it.action == "delete" }
            .none { it.entityUuid in ids || it.operationId in ids }) { "CONFIG_IMPORT_NETWORK_PLAN_CHANGED" }
    }

    fun pending(context: AccountIconContext): String? {
        check(database.inTransaction())
        sql.query("SELECT COUNT(*),MAX(length(CAST(importId AS BLOB))+length(CAST(accountId AS BLOB))+" +
            "length(CAST(serverInstanceId AS BLOB))+length(CAST(syncEpoch AS BLOB))+length(CAST(deviceId AS BLOB))+" +
            "length(CAST(mode AS BLOB))+length(CAST(state AS BLOB))) FROM next_config_imports WHERE state NOT IN ('local_committed','operations_accepted')").use { c ->
            check(c.moveToFirst()); require(c.getType(0) == Cursor.FIELD_TYPE_INTEGER && c.getLong(0) in 0L..1L)
            if (c.getLong(0) == 0L) return null
            require(c.getType(1) == Cursor.FIELD_TYPE_INTEGER && c.getLong(1) in 1L..1024L)
        }
        return sql.query("SELECT importId,accountId,serverInstanceId,syncEpoch,deviceId,mode,state FROM next_config_imports " +
            "WHERE state NOT IN ('local_committed','operations_accepted')").use { c ->
            check(c.moveToFirst()); for (i in 0..6) require(c.getType(i) == Cursor.FIELD_TYPE_STRING)
            val id = c.getString(0); require(isContractUuid(id) && c.getString(5) in setOf("empty_replica", "replacement") && c.getString(6) == "prepared")
            check(ConfigImportTarget(c.getString(1), c.getString(2), c.getString(3), c.getString(4)) ==
                ConfigImportTarget.from(context)) { "CONFIG_IMPORT_TARGET_CHANGED" }
            require(!c.moveToNext()); id
        }
    }

    suspend fun read(context: AccountIconContext, importId: String, source: ValidatedConfigBundle): Entry {
        check(database.inTransaction()); require(isContractUuid(importId))
        val header = header(importId)
        val target = ConfigImportTarget(requireNotNull(header[1]), requireNotNull(header[2]),
            requireNotNull(header[3]), requireNotNull(header[4]))
        check(target == ConfigImportTarget.from(context)) { "CONFIG_IMPORT_TARGET_CHANGED" }
        require(header[0] == importId && header[7] in setOf("empty_replica", "replacement"))
        val identities = ConfigImportIdentities.decode(payload(importId, "identities", requireNotNull(header[6])))
        val plan = NextConfigImportPlan(source, identities)
        require(plan.importId == importId && identities.target == target && identities.archiveHash == header[5])
        plan.requireTarget(context)
        if (header[7] == "replacement") {
            if (header[8] == "prepared") {
                require(kinds(importId) == setOf("identities", "network"))
                val network = ConfigNetworkPlan.decode(payload(importId, "network", requireNotNull(header[9])))
                network.requirePlan(plan)
                return Entry(plan, false, emptyMap(), network)
            }
            val network = network(importId)
            network.plan.requirePlan(plan)
            return Entry(plan, true, network.receipt.sources, network.plan)
        }
        require(header[8] in setOf("prepared", "local_committed"))
        val committed = header[8] == "local_committed"
        require(kinds(importId) == if (committed) setOf("identities", "receipt") else setOf("identities"))
        val sources: Map<String, ConfigImportedSource> = if (!committed) {
            require(header[9] == null); emptyMap()
        } else {
            val bytes = payload(importId, "receipt", requireNotNull(header[9]))
            Json.decodeFromString(strictAppearanceJson(bytes, LIMIT, {}) { error("CONFIG_IMPORT_RECEIPT_$it") })
        }
        if (committed) {
            require(sources.keys == plan.creationOperationIds.values.toSet() && sources.values.map { it.queueId }.distinct().size == sources.size)
            val expected = buildMap {
                plan.habits.forEach { put(it.uuid, "plan_node" to NextStructureMapper.writePlan(it)) }
                plan.metrics.forEach { put(it.uuid, "metric" to NextStructureMapper.writeMetric(it)) }
                plan.links(plan.habits.mapIndexed { i, row -> row.uuid to i.toLong() + 1 }.toMap(),
                    plan.metrics.mapIndexed { i, row -> row.uuid to i.toLong() + 1 }.toMap())
                    .forEach { put(it.uuid, "activity_metric_link" to SyncV2Mapper.link(it)) }
            }
            for ((id, proof) in sources) {
                currentCoroutineContext().ensureActive()
                requireNotNull(NextRequestSql.rowHash(sql, "next_request_origins", "kind=? AND requestId=?", arrayOf(NEXT_OPERATION, id)))
                val origin = requireNotNull(database.nextRequestDao().origin(NEXT_OPERATION, id))
                val original = decodeNextOperationIntent(origin.intentJson)
                require(origin.protocol == 5 && origin.queueId == proof.queueId && origin.sourceHash == proof.sourceHash &&
                    origin.accountId == target.accountId && origin.serverInstanceId == target.serverInstanceId &&
                    origin.syncEpoch == target.syncEpoch && original.operationId == id && original.action == "upsert" &&
                    plan.creationOperationIds[original.entityUuid] == id && original.baseRevision == null &&
                    expected[original.entityUuid] == (original.entityType to original.payload))
            }
        }
        return Entry(plan, committed, sources.toMap())
    }

    private fun header(importId: String): List<String?> {
        require(isContractUuid(importId))
        val columns = listOf("importId", "accountId", "serverInstanceId", "syncEpoch", "deviceId", "archiveHash",
            "identitiesHash", "mode", "state", "receiptHash")
        // Bound every header field before asking Android's cursor to materialize it.
        sql.query("SELECT ${columns.joinToString(",") { "length(CAST($it AS BLOB))" }} FROM next_config_imports WHERE importId=?",
            arrayOf<Any>(importId)).use { c ->
            check(c.moveToFirst()) { "CONFIG_IMPORT_NOT_FOUND" }
            for (i in columns.indices) require(c.getType(i) == Cursor.FIELD_TYPE_NULL && i == 9 ||
                c.getType(i) == Cursor.FIELD_TYPE_INTEGER && c.getLong(i) in 1L..128L)
            require(!c.moveToNext())
        }
        return sql.query("SELECT ${columns.joinToString(",")} FROM next_config_imports WHERE importId=?",
            arrayOf<Any>(importId)).use { c ->
            check(c.moveToFirst())
            columns.indices.map { i ->
                require(c.getType(i) == Cursor.FIELD_TYPE_STRING || i == 9 && c.getType(i) == Cursor.FIELD_TYPE_NULL)
                if (c.isNull(i)) null else c.getString(i)
            }.also { require(!c.moveToNext()) }
        }
    }

    private fun kinds(importId: String): Set<String> =
        sql.query("SELECT DISTINCT payloadKind FROM next_config_import_payloads WHERE importId=?",
            arrayOf<Any>(importId)).use { c -> buildSet { while (c.moveToNext()) {
                require(c.getType(0) == Cursor.FIELD_TYPE_STRING); add(c.getString(0))
            } } }

    suspend fun prepare(plan: NextConfigImportPlan) {
        check(database.inTransaction())
        requireNoOtherPending()
        val ids = plan.identities; val target = ids.target; val bytes = ids.encode().toByteArray(Charsets.UTF_8)
        sql.execSQL("INSERT INTO next_config_imports(importId,accountId,serverInstanceId,syncEpoch,deviceId,archiveHash," +
            "identitiesHash,mode,state,receiptHash) VALUES(?,?,?,?,?,?,?,'empty_replica','prepared',NULL)",
            arrayOf<Any>(plan.importId, target.accountId, target.serverInstanceId, target.syncEpoch, target.deviceId,
                ids.archiveHash, nextRequestHash(bytes)))
        writePayload(plan.importId, "identities", bytes)
    }

    suspend fun prepareReplacement(plan: NextConfigImportPlan, network: ConfigNetworkPlan) {
        check(database.inTransaction()); requireNoOtherPending(); requireNoActiveReplacement()
        network.requirePlan(plan)
        val bytes = plan.identities.encode().toByteArray(Charsets.UTF_8)
        val frozen = network.encode(); val target = plan.identities.target
        sql.execSQL("INSERT INTO next_config_imports(importId,accountId,serverInstanceId,syncEpoch,deviceId,archiveHash," +
            "identitiesHash,mode,state,receiptHash) VALUES(?,?,?,?,?,?,?,'replacement','prepared',?)",
            arrayOf<Any>(plan.importId, target.accountId, target.serverInstanceId, target.syncEpoch, target.deviceId,
                plan.identities.archiveHash, nextRequestHash(bytes), nextRequestHash(frozen)))
        writePayload(plan.importId, "identities", bytes); writePayload(plan.importId, "network", frozen)
    }

    suspend fun committedReplacement(network: ConfigNetworkPlan, sources: Map<String, ConfigImportedSource>) {
        check(database.inTransaction())
        require(sources.keys == network.steps.map { it.operationId }.toSet() &&
            sources.values.map { it.queueId }.distinct().size == sources.size)
        val bytes = Json.encodeToString(ConfigNetworkReceipt(nextRequestHash(network.encode()), sources)).toByteArray(Charsets.UTF_8)
        writePayload(network.importId, "receipt", bytes)
        sql.compileStatement("UPDATE next_config_imports SET state='local_committed',receiptHash=? " +
            "WHERE importId=? AND mode='replacement' AND state='prepared'").use {
            it.bindString(1, nextRequestHash(bytes)); it.bindString(2, network.importId)
            check(it.executeUpdateDelete() == 1) { "CONFIG_IMPORT_STATE_CHANGED" }
        }
    }

    private data class AuditedOrigin(val rawHash: String, val row: NextRequestOriginEntity) {
        // All variable text retained by this entry, in UTF-16 code units. Row count also bounds map overhead.
        fun textLength(): Long = rawHash.length.toLong() + row.kind.length + row.requestId.length +
            row.accountId.length + (row.serverInstanceId?.length ?: 0) + (row.syncEpoch?.length ?: 0) +
            row.sourceHash.length + row.intentJson.length
    }

    private suspend fun readOrigin(kind: String, id: String): AuditedOrigin {
        val hash = requireNotNull(NextRequestSql.rowHash(sql, "next_request_origins", "kind=? AND requestId=?", arrayOf(kind, id)))
        val row = requireNotNull(database.nextRequestDao().origin(kind, id))
        require(row.kind == kind && row.requestId == id) { "SYNC_REQUEST_ORIGIN_KEY_CHANGED" }
        return AuditedOrigin(hash, row)
    }

    /** A phase is only an ordering hint; exact send and ACK checks still prove their own prerequisites.
     * Only this SELECT-only scheduling call can supply previously audited rows. Missing rows are
     * never remembered, and each call reads its original evidence again. */
    suspend fun schedulingPhases(originals: List<Pair<String, String>>, access: LocalSyncAccess): Map<String, Int> {
        check(database.inTransaction())
        val entry = auditQueueAndReadActiveNetwork(originals, access) ?: return emptyMap()
        entry.requireTarget(access)
        return entry.plan.steps.associate { it.operationId to it.phase }
    }

    private suspend fun auditQueueAndReadActiveNetwork(originals: List<Pair<String, String>>, access: LocalSyncAccess): NetworkEntry? {
        var structural: MutableMap<String, AuditedOrigin>? = null
        var textLeft = 128L * 1024
        for ((kind, id) in originals.distinct()) {
            val audited = readOrigin(kind, id)
            val origin = audited.row
            require(origin.protocol == 5 && origin.accountId == access.session.authentication.userId &&
                origin.serverInstanceId == access.session.serverInstanceId && origin.syncEpoch == access.session.syncEpoch)
            var structuralOperation = false
            val device = if (kind == NEXT_OPERATION) restartProposal(origin.intentJson)?.let {
                NextRestartStore(database).original(access, id); it.deviceId
            } ?: roundOperationIntent(origin.intentJson)?.let { intent ->
                structuralOperation = when (intent.operation.entityType) {
                    "plan_node", "metric", "activity_metric_link" -> true
                    else -> false
                }
                intent.capturedDeviceId
            } else roundTimerIntent(origin.intentJson)?.capturedDeviceId
            require(device == access.deviceId) { "SYNC_CHALLENGE_SOURCE_REQUIRED" }
            if (structuralOperation && (structural?.size ?: 0) < 64) {
                val size = audited.textLength()
                if (size <= textLeft) {
                    val retained = structural ?: mutableMapOf<String, AuditedOrigin>().also { structural = it }
                    retained[origin.requestId] = audited
                    textLeft -= size
                }
            }
        }
        return activeNetwork(structural ?: emptyMap())
    }

    /** Source-only audit also works after ACK; never infers acceptance from absent outbox rows. */
    suspend fun network(importId: String): NetworkEntry = network(importId, emptyMap())

    private suspend fun network(importId: String, queueOrigins: Map<String, AuditedOrigin>): NetworkEntry {
        check(database.inTransaction())
        val head = header(importId)
        require(head[7] == "replacement" && head[8] in setOf("local_committed", "operations_accepted"))
        val complete = head[8] == "operations_accepted"
        require(kinds(importId) == if (complete) setOf("identities", "network", "receipt", "acceptances")
            else setOf("identities", "network", "receipt"))
        val receipt = Json.decodeFromString<ConfigNetworkReceipt>(strictAppearanceJson(
            payload(importId, "receipt", requireNotNull(head[9])), LIMIT, {}) { error("CONFIG_IMPORT_RECEIPT_$it") })
        val network = ConfigNetworkPlan.decode(payload(importId, "network", receipt.networkHash))
        val identities = ConfigImportIdentities.decode(payload(importId, "identities", requireNotNull(head[6])))
        require(network.importId == importId && identities.ids["import"] == importId && identities.target == network.target &&
            identities.target == ConfigImportTarget(requireNotNull(head[1]), requireNotNull(head[2]),
                requireNotNull(head[3]), requireNotNull(head[4])) && identities.archiveHash == head[5])
        require(identities.ids.values.all(::isContractUuid) && identities.ids.values.distinct().size == identities.ids.size &&
            identities.ids.filterKeys { it.startsWith("operation:") }.values.toSet() ==
            network.steps.filter { it.action == "upsert" }.map { it.operationId }.toSet())
        require(receipt.sources.keys == network.steps.map { it.operationId }.toSet() &&
            receipt.sources.values.map { it.queueId }.distinct().size == receipt.sources.size)
        val origins = mutableListOf<String>()
        val fixedAssets = linkedSetOf<String>()
        for (step in network.steps) {
            currentCoroutineContext().ensureActive()
            val audited = queueOrigins[step.operationId] ?: readOrigin(NEXT_OPERATION, step.operationId)
            origins += audited.rawHash
            val origin = audited.row
            val saved = receipt.sources.getValue(step.operationId)
            require(origin.protocol == 5 && origin.queueId == saved.queueId && origin.sourceHash == saved.sourceHash &&
                origin.accountId == network.target.accountId && origin.serverInstanceId == network.target.serverInstanceId &&
                origin.syncEpoch == network.target.syncEpoch)
            val operation = decodeNextOperationIntent(origin.intentJson)
            step.requireOperation(operation)
            fixedMaterialAsset(operation)?.let { fixedAssets.add(it) }
        }
        val accepted: Map<String, String>? = if (!complete) {
            require(receipt.acceptanceHash == null); null
        } else {
            Json.decodeFromString<Map<String, String>>(strictAppearanceJson(
                payload(importId, "acceptances", requireNotNull(receipt.acceptanceHash)), LIMIT, {}) {
                error("CONFIG_IMPORT_ACCEPTANCES_$it")
            }).also { values ->
                require(values.keys == receipt.sources.keys)
                for ((id, hash) in values) require(hash.matches(Regex("[0-9a-f]{64}")) &&
                    NextRequestSql.rowHash(sql, "next_acceptances", "kind=? AND requestId=?", arrayOf(NEXT_OPERATION, id)) == hash)
            }
        }
        // header() has already bounded and checked EVERY SQLite field type before coercion.
        // This is its own journal proof, not an extension of the request SQL table allow-list.
        return NetworkEntry(network, receipt, accepted, nextRequestHash(Json.encodeToString(head).toByteArray(Charsets.UTF_8)),
            nextRequestHash((Json.encodeToString(head.take(8)) + origins.joinToString(";")).toByteArray(Charsets.UTF_8)), fixedAssets.toSet())
    }

    fun requireNoActiveReplacement() {
        check(database.inTransaction())
        sql.query("SELECT 1 FROM next_config_imports WHERE mode='replacement' AND state='local_committed' LIMIT 1").use {
            check(!it.moveToFirst()) { "CONFIG_IMPORT_SYNC_PENDING" }
        }
    }

    /** Only one live group; finished journals remain recoverable without loading all old graphs. */
    suspend fun activeNetwork(): NetworkEntry? = activeNetwork(emptyMap())

    private suspend fun activeNetwork(queueOrigins: Map<String, AuditedOrigin>): NetworkEntry? {
        check(database.inTransaction())
        // A forged terminal marker without its atomic receipt is not permission to bypass phases.
        sql.query("SELECT 1 FROM next_config_imports j WHERE mode NOT IN ('empty_replica','replacement') OR " +
            "state NOT IN ('prepared','local_committed','operations_accepted') OR " +
            "(state='operations_accepted' AND (mode!='replacement' OR " +
            "NOT EXISTS(SELECT 1 FROM next_config_import_payloads p WHERE p.importId=j.importId AND p.payloadKind='acceptances'))) LIMIT 1").use {
            require(!it.moveToFirst()) { "CONFIG_IMPORT_STATE_CHANGED" }
        }
        val ids = sql.query("SELECT importId,length(CAST(importId AS BLOB)) FROM next_config_imports " +
            "WHERE mode='replacement' AND state='local_committed' LIMIT 2").use { c -> buildList {
            while (c.moveToNext()) {
                require(c.getType(1) == Cursor.FIELD_TYPE_INTEGER && c.getLong(1) == 36L && c.getType(0) == Cursor.FIELD_TYPE_STRING)
                add(c.getString(0))
            }
        } }
        require(ids.size <= 1) { "CONFIG_IMPORT_STATE_CHANGED" }
        return ids.singleOrNull()?.let { network(it, queueOrigins) }
    }

    suspend fun accepted(entry: NetworkEntry, hashes: Map<String, String>): NetworkEntry {
        check(database.inTransaction()); require(entry.accepted == null && hashes.keys == entry.receipt.sources.keys)
        require(network(entry.plan.importId) == entry) { "CONFIG_IMPORT_JOURNAL_CHANGED" }
        for ((id, hash) in hashes) require(NextRequestSql.rowHash(sql, "next_acceptances", "kind=? AND requestId=?",
            arrayOf(NEXT_OPERATION, id)) == hash)
        val accepted = Json.encodeToString(hashes).toByteArray(Charsets.UTF_8)
        writePayload(entry.plan.importId, "acceptances", accepted)
        val receipt = Json.encodeToString(entry.receipt.copy(acceptanceHash = nextRequestHash(accepted))).toByteArray(Charsets.UTF_8)
        sql.execSQL("DELETE FROM next_config_import_payloads WHERE importId=? AND payloadKind='receipt'", arrayOf(entry.plan.importId))
        writePayload(entry.plan.importId, "receipt", receipt)
        sql.compileStatement("UPDATE next_config_imports SET state='operations_accepted',receiptHash=? " +
            "WHERE importId=? AND mode='replacement' AND state='local_committed'").use {
            it.bindString(1, nextRequestHash(receipt)); it.bindString(2, entry.plan.importId)
            check(it.executeUpdateDelete() == 1)
        }
        val saved = network(entry.plan.importId)
        require(saved.plan == entry.plan && saved.receipt == entry.receipt.copy(acceptanceHash = nextRequestHash(accepted)) &&
            saved.accepted == hashes && saved.sourceProof == entry.sourceProof)
        return saved
    }

    /** Must run inside the original producer callback, before it seals all newly created origins. */
    suspend fun committed(plan: NextConfigImportPlan, sources: Map<String, ConfigImportedSource>) {
        check(database.inTransaction())
        require(sources.keys == plan.creationOperationIds.values.toSet())
        val bytes = Json.encodeToString(sources).toByteArray(Charsets.UTF_8)
        require(bytes.size <= LIMIT)
        writePayload(plan.importId, "receipt", bytes)
        sql.compileStatement("UPDATE next_config_imports SET state='local_committed',receiptHash=? WHERE importId=? AND state='prepared'").use {
            it.bindString(1, nextRequestHash(bytes)); it.bindString(2, plan.importId)
            check(it.executeUpdateDelete() == 1) { "CONFIG_IMPORT_STATE_CHANGED" }
        }
    }

    fun requireNoOtherPending(ownId: String? = null) {
        check(database.inTransaction())
        sql.query("SELECT importId,state FROM next_config_imports WHERE state NOT IN ('local_committed','operations_accepted') ORDER BY importId").use { c ->
            while (c.moveToNext()) {
                require(c.getType(0) == Cursor.FIELD_TYPE_STRING && c.getType(1) == Cursor.FIELD_TYPE_STRING)
                check(ownId != null && c.getString(0) == ownId && c.getString(1) == "prepared") { "CONFIG_IMPORT_PENDING" }
            }
        }
        sql.query("SELECT 1 FROM next_config_import_payloads p LEFT JOIN next_config_imports j ON j.importId=p.importId " +
            "WHERE j.importId IS NULL LIMIT 1").use { require(!it.moveToFirst()) }
    }

    private suspend fun writePayload(importId: String, kind: String, bytes: ByteArray) {
        require(bytes.size in 1..LIMIT)
        var start = 0; var part = 0
        while (start < bytes.size) {
            currentCoroutineContext().ensureActive()
            val end = minOf(start + CHUNK, bytes.size)
            sql.execSQL("INSERT INTO next_config_import_payloads(importId,payloadKind,part,bytes) VALUES(?,?,?,?)",
                arrayOf<Any>(importId, kind, part++, bytes.copyOfRange(start, end)))
            start = end
        }
    }

    private suspend fun payload(importId: String, kind: String, hash: String): ByteArray {
        require(hash.matches(Regex("[0-9a-f]{64}")))
        val args = arrayOf<Any>(importId, kind)
        val lengths = sql.query("SELECT part,length(bytes),typeof(bytes) FROM next_config_import_payloads " +
            "WHERE importId=? AND payloadKind=? ORDER BY part", args).use { c -> buildList {
                while (c.moveToNext()) {
                    currentCoroutineContext().ensureActive()
                    require(size < LIMIT / CHUNK && c.getType(0) == Cursor.FIELD_TYPE_INTEGER && c.getLong(0) == size.toLong() &&
                        c.getType(1) == Cursor.FIELD_TYPE_INTEGER && c.getLong(1) in 1L..CHUNK.toLong() && c.getString(2) == "blob")
                    add(c.getInt(1))
                }
            } }
        require(lengths.isNotEmpty() && lengths.dropLast(1).all { it == CHUNK })
        val bytes = ByteArrayOutputStream(lengths.sum()).use { output ->
            sql.query("SELECT bytes FROM next_config_import_payloads WHERE importId=? AND payloadKind=? ORDER BY part", args).use { c ->
                var part = 0
                while (c.moveToNext()) {
                    currentCoroutineContext().ensureActive()
                    require(c.getType(0) == Cursor.FIELD_TYPE_BLOB)
                    val value = c.getBlob(0); require(value.size == lengths[part++]); output.write(value)
                }
                require(part == lengths.size)
            }
            output.toByteArray()
        }
        require(nextRequestHash(bytes) == hash) { "CONFIG_IMPORT_JOURNAL_CHANGED" }
        return bytes
    }

    private companion object { const val LIMIT = 2_097_152; const val CHUNK = 65_536 }
}
