package com.dayforge.data.repository

import com.dayforge.data.api.decodeFrozenSyncRequest
import com.dayforge.data.api.encodeSyncRequest
import com.dayforge.data.api.decodeSyncReply
import com.dayforge.data.api.InvalidFrozenSyncRequest
import com.dayforge.data.api.NextSyncReplyInvalid
import com.dayforge.data.api.SYNC_REQUEST_LIMIT
import com.dayforge.data.api.dto.*
import com.dayforge.data.local.HabitDatabase
import com.dayforge.data.local.LocalCoreWriteAccess
import com.dayforge.data.local.LocalSyncAccess
import com.dayforge.data.local.entity.*
import com.dayforge.data.model.HabitType
import com.dayforge.domain.model.isContractUuid
import java.util.UUID
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long

/** Transaction-only D-015 coordinator. The caller owns the account lock and outer COMMIT. */
internal class NextStructuralCausalStore(private val database: HabitDatabase,
    private val memo: PureMemo = PureMemo()) {
    private val sql get() = database.openHelper.writableDatabase
    private val requests get() = database.nextRequestDao()
    private val causal get() = database.nextStructuralCausalDao()
    private val outbox get() = database.syncOutboxDao()
    // Database state belongs to one short Room transaction, never a process/network cache.
    private val capturedHeads = mutableMapOf<Pair<String, String>, NextStructuralDependencyEntity?>()
    internal data class ParsedEnvelope(val bytes: ByteArray, val value: NextSyncPushRequest)
    internal data class EnvelopeKey(val intent: String, val device: String, val hash: String)
    internal data class ValidatedEnvelope(val bytes: ByteArray, val operation: SyncV2Operation)
    internal data class MergeKey(val before: String, val after: String, val submitted: String,
        val result: String, val replacementId: String)

    /** Pure values only, optionally shared by the sequential phases of ONE send/accept call.
     * Never stores live SQL rows/hashes, dependency/receipt proofs, credentials or authorization.
     * Concurrent requests own separate memos; exact current raw inputs are required for every hit.
     */
    internal class PureMemo {
        val parsedIntents = mutableMapOf<String, SyncV2Operation>()
        val parsedResults = mutableMapOf<String, NextSyncOperationResult>()
        val parsedSources = mutableMapOf<String, SyncOutboxEntity>()
        val parsedEnvelopes = mutableMapOf<String, ParsedEnvelope>()
        val mergedIntents = mutableMapOf<MergeKey, SyncV2Operation>()
        val validatedEnvelopes = mutableMapOf<EnvelopeKey, ValidatedEnvelope>()
        private var parsedBytes = 0
        private var parsedCount = 0
        fun retain(bytes: Int, save: () -> Unit) {
            if (parsedCount < 256 && bytes <= 2_097_152 - parsedBytes) {
                save(); parsedCount++; parsedBytes += bytes
            }
        }
    }
    private val parsedIntents get() = memo.parsedIntents
    private val parsedResults get() = memo.parsedResults
    private val parsedSources get() = memo.parsedSources
    private val parsedEnvelopes get() = memo.parsedEnvelopes
    private val mergedIntents get() = memo.mergedIntents
    private fun retainParsing(bytes: Int, save: () -> Unit) = memo.retain(bytes, save)

    /** Small bounded values stay on the existing Room transaction thread; the strict codec is unchanged. */
    private suspend fun <T> decode(bytes: ByteArray, serializer: KSerializer<T>): T {
        check(database.inTransaction())
        val caller = currentCoroutineContext()
        caller.ensureActive()
        if (bytes.size > 8192) return decodeFrozenSyncRequest(bytes, serializer)
        return try { decodeSyncReply(bytes, SYNC_REQUEST_LIMIT, serializer, { caller.ensureActive() }) }
        catch (_: NextSyncReplyInvalid) { throw InvalidFrozenSyncRequest() }
    }

    /** Validates a complete normalized structural entity, including root-operation receipt replays. */
    suspend fun validateStructuralResult(json: String): NextSyncOperationResult {
        currentCoroutineContext().ensureActive()
        return parsedResults[json] ?: json.toByteArray(Charsets.UTF_8).let { bytes ->
            decode(bytes, NextSyncOperationResult.serializer()).also { value ->
                // Pure validation of these exact bytes, never proof of an ACK or current authority.
                require(value.status == "applied" && value.revision != null && value.revision > 0 &&
                    value.entity != null && value.errorCode == null && value.message == null &&
                    value.baseEntity == null && value.localEntity == null && value.conflictingFields.isEmpty() &&
                    value.conflictKind == null && value.oneTimeConflict == null)
                when (value.entityType) {
                    "plan_node" -> NextStructureMapper.readPlan(value.entity, value.entityUuid, value.revision)
                    "metric" -> NextStructureMapper.readMetric(value.entity, value.entityUuid, value.revision)
                    "activity_metric_link" -> NextCommonFactMapper.validateLinkSnapshot(SyncV2Change(0,
                        value.entityType, value.entityUuid, "upsert", value.revision, value.entity,
                        requireNotNull(value.entity["updated_at"] as? JsonPrimitive).content))
                    else -> error("Unsupported structural receipt")
                }
                retainParsing(bytes.size) { parsedResults[json] = value }
            }
        }
    }

    private suspend fun sourceSnapshot(json: String): SyncOutboxEntity {
        currentCoroutineContext().ensureActive()
        return parsedSources[json] ?: json.toByteArray(Charsets.UTF_8).let { bytes ->
            decode(bytes, SyncOutboxEntity.serializer()).also { value ->
                require(encodeSyncRequest(SyncOutboxEntity.serializer(), value).contentEquals(bytes))
                retainParsing(bytes.size) { parsedSources[json] = value }
            }
        }
    }

    private suspend fun envelope(bytes: ByteArray, hash: String): NextSyncPushRequest {
        currentCoroutineContext().ensureActive()
        parsedEnvelopes[hash]?.let { if (it.bytes.contentEquals(bytes)) return it.value }
        return decodeNextOperationEnvelope(bytes).also { value ->
            // Digest alone is never sufficient to reuse a parse. Own and compare the complete bytes.
            if (hash !in parsedEnvelopes) retainParsing(bytes.size) {
                parsedEnvelopes[hash] = ParsedEnvelope(bytes.copyOf(), value)
            }
        }
    }

    /** Pure binding only. Every live origin/journal/receipt/context audit still runs on each pass. */
    private suspend fun validateEnvelope(origin: NextRequestOriginEntity, transmission: NextTransmissionEntity) {
        currentCoroutineContext().ensureActive()
        val key = EnvelopeKey(origin.intentJson, transmission.deviceId, transmission.wireHash)
        memo.validatedEnvelopes[key]?.let { cached ->
            if (cached.bytes.contentEquals(transmission.wireBytes)) {
                require(cached.operation.operationId == origin.requestId)
                return
            }
        }
        val operation = validateNextOperationEnvelope(origin.intentJson, transmission.wireBytes, transmission.deviceId)
        require(operation.operationId == origin.requestId)
        val size = origin.intentJson.toByteArray(Charsets.UTF_8).size + transmission.wireBytes.size +
            transmission.deviceId.toByteArray(Charsets.UTF_8).size + transmission.wireHash.length
        memo.retain(size) {
            memo.validatedEnvelopes[key] = ValidatedEnvelope(transmission.wireBytes.copyOf(), operation)
        }
    }

    private data class ProofKey(val table: String, val where: String, val args: List<Any>)
    private class ReadOnlyProof(val requirePermission: Boolean) {
        val hashes = mutableMapOf<ProofKey, String?>()
        val origins = mutableMapOf<String, NextRequestOriginEntity>()
        val dependencies = mutableMapOf<String, NextStructuralDependencyEntity>()
        val validatedDependencies = mutableSetOf<String>()
        val supersessions = mutableMapOf<String, NextStructuralSupersessionEntity>()
        val transmissions = mutableMapOf<String, NextTransmissionEntity>()
        val acceptances = mutableMapOf<String, NextAcceptanceEntity>()
        val sourcePresence = mutableMapOf<String, Boolean>()
        var rowBytes = 0
        var rowCount = 0
        fun retainRow(bytes: Int, save: () -> Unit) {
            if (rowCount < 256 && bytes <= 2_097_152 - rowBytes) {
                save(); rowCount++; rowBytes += bytes
            }
        }
    }
    private var proof: ReadOnlyProof? = null

    /** SELECT-only pass in one SQLite snapshot. Never retain proofs across any write/trigger. */
    private suspend fun <T> readOnlyProof(requirePermission: Boolean = true, block: suspend () -> T): T {
        check(database.inTransaction() && proof == null)
        proof = ReadOnlyProof(requirePermission)
        return try { block() } finally { proof = null }
    }

    private suspend fun rowHash(table: String, where: String, args: Array<Any>): String? {
        currentCoroutineContext().ensureActive()
        val cache = proof?.hashes
        val key = ProofKey(table, where, args.toList())
        if (cache != null && cache.containsKey(key)) return cache[key]
        val value = NextRequestSql.rowHash(database, table, where, args)
        if (cache != null && cache.size < 512) cache[key] = value
        return value
    }

    private suspend fun hash(table: String, column: String, id: String): String? =
        rowHash(table, "$column=?", arrayOf(id))
    private suspend fun requestHash(table: String, id: String): String? =
        rowHash(table, "kind=? AND requestId=?", arrayOf(NEXT_OPERATION, id))

    /** Performance hint only; the full existing ancestry/receipt/domain audit still follows. */
    private suspend fun warmAncestry(root: String) {
        val p = requireNotNull(proof)
        val ids = mutableListOf<String>()
        var current: String? = root
        // A small prefix bounds allocation. It never caps the subsequent 10,000-link audit.
        while (current != null && ids.size < 64) {
            currentCoroutineContext().ensureActive()
            require(isContractUuid(current) && current !in ids)
            if (hash("next_structural_dependencies", "operationId", current) == null) break
            val row = dependencyRow(current)
            require(row.operationId == current && row.kind == NEXT_OPERATION && row.logicalOrder > 0)
            ids.add(current)
            current = row.predecessorId
        }
        if (ids.size < 2) return

        suspend fun warm(table: String, column: String, keys: List<Any>, kind: String? = null): Boolean {
            fun proofKey(id: Any) = if (kind == null) ProofKey(table, "$column=?", listOf(id))
                else ProofKey(table, "kind=? AND requestId=?", listOf(kind, id))
            // The initial walk and earlier batches already audited some of these exact keys.
            // Reuse presence AND absence only inside this SELECT-only snapshot; readOnlyProof
            // discards the map before any later write, HTTP boundary or new resolve call.
            val missing = keys.filter { !p.hashes.containsKey(proofKey(it)) }
            if (missing.isEmpty()) return true
            val hashes = NextRequestSql.boundedRowHashes(sql, table, column, missing, kind) ?: return false
            hashes.forEach { (id, value) ->
                val key = proofKey(id)
                if (p.hashes.size < 512 || key in p.hashes) p.hashes[key] = value
            }
            return true
        }

        if (!warm("next_structural_supersessions", "originalId", ids)) return
        val supersessions = causal.supersessions(ids)
        require(supersessions.map { it.originalId }.distinct().size == supersessions.size)
        for (row in supersessions) {
            require(row.originalId in ids && row.kind == NEXT_OPERATION && isContractUuid(row.replacementId))
            p.retainRow(row.toString().toByteArray(Charsets.UTF_8).size) { p.supersessions[row.originalId] = row }
        }
        val requestIds = (ids + supersessions.map { it.replacementId }).distinct()
        if (!warm("next_request_origins", "requestId", requestIds, NEXT_OPERATION)) return
        val origins = requests.origins(NEXT_OPERATION, requestIds)
        require(origins.map { it.requestId }.distinct().size == origins.size)
        for (row in origins) {
            require(row.requestId in requestIds && row.kind == NEXT_OPERATION && row.queueId > 0)
            p.retainRow(row.toString().toByteArray(Charsets.UTF_8).size) { p.origins[row.requestId] = row }
        }
        // Absence proofs are as important as rows: originals must have no journal/ACK/source.
        if (warm("next_transmissions", "requestId", requestIds, NEXT_OPERATION)) {
            val rows = requests.transmissions(NEXT_OPERATION, requestIds)
            require(rows.map { it.requestId }.distinct().size == rows.size)
            for (row in rows) {
                require(row.requestId in requestIds && row.kind == NEXT_OPERATION)
                val bytes = row.wireBytes.size + 256 + listOf(row.kind, row.requestId, row.accountId,
                    row.serverInstanceId, row.syncEpoch, row.deviceId, row.wireHash).sumOf { it.toByteArray(Charsets.UTF_8).size }
                p.retainRow(bytes) { p.transmissions[row.requestId] = row }
            }
        }
        if (warm("next_acceptances", "requestId", requestIds, NEXT_OPERATION)) {
            val rows = requests.acceptances(NEXT_OPERATION, requestIds)
            require(rows.map { it.requestId }.distinct().size == rows.size)
            for (row in rows) {
                require(row.requestId in requestIds && row.kind == NEXT_OPERATION)
                p.retainRow(row.toString().toByteArray(Charsets.UTF_8).size) { p.acceptances[row.requestId] = row }
            }
        }
        warm("next_structural_dependencies", "operationId", requestIds)
        warm("next_structural_supersessions", "originalId", requestIds)
        val queueIds = origins.map { it.queueId }.distinct()
        if (queueIds.isNotEmpty()) warm("sync_outbox", "id", queueIds)
        // Existence by operation ID is separate from absence at the original queue ID.
        // Preserve that proof even when an unexpected row has a different physical identity.
        val present = mutableSetOf<String>()
        sql.query("SELECT operationId FROM sync_outbox WHERE operationId IN (${requestIds.joinToString(",") { "?" }})",
            requestIds.toTypedArray()).use { c ->
            while (c.moveToNext()) {
                currentCoroutineContext().ensureActive()
                require(c.getType(0) == android.database.Cursor.FIELD_TYPE_STRING)
                val id = c.getString(0)
                require(id in requestIds && present.add(id))
            }
        }
        for (id in requestIds) p.retainRow(id.toByteArray(Charsets.UTF_8).size + 16) {
            p.sourcePresence[id] = id in present
        }
    }

    private suspend fun byOriginal(id: String): NextStructuralSupersessionEntity? {
        if (hash("next_structural_supersessions", "originalId", id) == null) return null
        proof?.supersessions?.get(id)?.let { return it }
        return requireNotNull(causal.supersession(id)).also { row ->
            require(row.originalId == id)
            proof?.let { p -> p.retainRow(row.toString().toByteArray(Charsets.UTF_8).size) { p.supersessions[id] = row } }
        }
    }

    private suspend fun byReplacement(id: String): NextStructuralSupersessionEntity? {
        if (hash("next_structural_supersessions", "replacementId", id) == null) return null
        return requireNotNull(causal.supersessionByReplacement(id)).also { require(it.replacementId == id) }
    }

    private fun hasSource(id: String): Boolean {
        proof?.sourcePresence?.get(id)?.let { return it }
        return sql.query("SELECT 1 FROM sync_outbox WHERE operationId=? LIMIT 1", arrayOf(id)).use { it.moveToFirst() }
    }

    /** Bound IDs and audit lengths/types before Room can materialize or coerce source fields. */
    private suspend fun entityIntents(type: String, uuid: String): List<SyncOutboxEntity> {
        val ids = sql.query("SELECT id FROM sync_outbox WHERE recordType=? AND entityUuid=? ORDER BY id LIMIT 10001", arrayOf(type, uuid)).use { c ->
            buildList { while (c.moveToNext()) {
                require(c.getType(0) == android.database.Cursor.FIELD_TYPE_INTEGER && c.getLong(0) > 0)
                add(c.getLong(0))
            } }
        }
        val watermark = NextRequestSql.watermark(sql, "sync_outbox")
        require(ids.size <= 10000 && ids.all { it <= watermark })
        val proofs = ids.associateWith { requireNotNull(rowHash("sync_outbox", "id=?", arrayOf(it))) }
        return outbox.getEntityIntents(type, uuid).also { rows ->
            require(rows.associate { it.id to NextRequestSql.sourceHash(it) } == proofs)
        }
    }

    private fun ordinary(operation: SyncV2Operation): Boolean =
        operation.action == "upsert" && operation.entityType in setOf("plan_node", "metric", "activity_metric_link") ||
            operation.action == "delete" && operation.entityType in setOf("plan_node", "metric", "activity_metric_link")

    private suspend fun original(id: String): NextRequestOriginEntity {
        require(isContractUuid(id))
        if (requestHash("next_request_origins", id) == null)
            rejectNextRequest(NextRequestException.Reason.OLD_INTENT)
        val row = proof?.origins?.get(id) ?: requireNotNull(requests.origin(NEXT_OPERATION, id)).also { value ->
            proof?.let { p -> p.retainRow(value.toString().toByteArray(Charsets.UTF_8).size) { p.origins[id] = value } }
        }
        return row.also {
            require(it.kind == NEXT_OPERATION && it.requestId == id && it.protocol == 5 && it.queueId > 0 &&
                isContractUuid(it.accountId) && (it.serverInstanceId == null) == (it.syncEpoch == null))
            it.serverInstanceId?.let { value -> require(isContractUuid(value) && isContractUuid(requireNotNull(it.syncEpoch))) }
        }
    }
    private suspend fun intent(origin: NextRequestOriginEntity): SyncV2Operation {
        currentCoroutineContext().ensureActive()
        val value = parsedIntents[origin.intentJson] ?: run {
            val bytes = origin.intentJson.toByteArray(Charsets.UTF_8)
            decodeNextOperationIntent(origin.intentJson).also {
                require(it.operationId == origin.requestId && ordinary(it))
                retainParsing(bytes.size) { parsedIntents[origin.intentJson] = it }
            }
        }
        require(value.operationId == origin.requestId && ordinary(value))
        return value
    }

    /** Audit only one immutable link; strict increasing order also prevents cycles. */
    private suspend fun dependency(id: String): NextStructuralDependencyEntity {
        requireNotNull(hash("next_structural_dependencies", "operationId", id))
        val row = dependencyRow(id)
        // A SELECT-only snapshot cannot change this link or its audited immediate predecessor.
        // Discard this set at the end of the pass, including failure/cancellation and before writes.
        if (proof?.validatedDependencies?.contains(id) == true) return row
        val origin = original(id)
        intent(origin)
        require(row.operationId == id && row.kind == NEXT_OPERATION && row.logicalOrder == origin.queueId &&
            row.originHash == requestHash("next_request_origins", id))
        row.capturedDeviceId?.let { require(isContractUuid(it)) }
        if (row.predecessorId == null) require(row.predecessorOriginHash == null && row.predecessorDependencyHash == null)
        else {
            val parentId = row.predecessorId
            require(isContractUuid(parentId) && parentId != id)
            require(row.predecessorOriginHash == requestHash("next_request_origins", parentId) &&
                row.predecessorDependencyHash == hash("next_structural_dependencies", "operationId", parentId))
            val parent = dependencyRow(parentId)
            val parentOrigin = original(parentId)
            require(parent.operationId == parentId && parent.kind == NEXT_OPERATION && parent.logicalOrder == parentOrigin.queueId &&
                parent.originHash == row.predecessorOriginHash && parent.logicalOrder < row.logicalOrder)
            val before = intent(parentOrigin); val after = intent(origin)
            require(before.entityType == after.entityType && before.entityUuid == after.entityUuid &&
                parentOrigin.accountId == origin.accountId)
            if (parent.capturedDeviceId != null && row.capturedDeviceId != null)
                require(parent.capturedDeviceId == row.capturedDeviceId)
            if (parentOrigin.serverInstanceId != null && origin.serverInstanceId != null)
                require(parentOrigin.serverInstanceId == origin.serverInstanceId && parentOrigin.syncEpoch == origin.syncEpoch)
        }
        proof?.validatedDependencies?.let { if (it.size < 256) it.add(id) }
        return row
    }

    /** Raw audit precedes the first DAO read; reuse is confined to the SELECT-only proof snapshot. */
    private suspend fun dependencyRow(id: String): NextStructuralDependencyEntity {
        requireNotNull(hash("next_structural_dependencies", "operationId", id))
        proof?.dependencies?.get(id)?.let { return it }
        return requireNotNull(causal.dependency(id)).also { row ->
            proof?.let { p -> p.retainRow(row.toString().toByteArray(Charsets.UTF_8).size) { p.dependencies[id] = row } }
        }
    }

    private fun fresh(row: SyncOutboxEntity) {
        require(row.id > 0 && isContractUuid(row.operationId) && isContractUuid(row.entityUuid) &&
            row.entityUuid == row.wireEntityUuid && (row.action == "upsert" ||
                row.action == "delete" && (row.recordType == "link" ||
                    row.recordType == "metric" && NextMetricDeletionStore.payload(row) != null ||
                    row.recordType == "habit" && NextPlanDeletionStore.payload(row) != null)) &&
            row.recordType in setOf("habit", "metric", "link") &&
            row.payloadJson == null && row.baseRevision == null && row.basePayloadJson == null && row.attemptedAt == null &&
            row.attemptCount == 0 && row.lastError == null && row.errorCode == null && row.deadLetteredAt == null)
        row.referenceUuid?.let {
            // Existing habit triggers store the type here, not a parent/record UUID.
            require(if (row.recordType == "habit") row.action == "delete" && NextPlanDeletionStore.payload(row) != null ||
                it in HabitType.entries.map { type -> type.name } else
                isContractUuid(it) || NextMetricDeletionStore.payload(row) != null)
        }
    }

    suspend fun auditCaptured(id: String, access: LocalCoreWriteAccess) {
        check(database.inTransaction())
        val dep = dependency(id)
        val origin = original(id)
        require(origin.accountId == access.session.authentication.userId && origin.serverInstanceId == access.session.serverInstanceId &&
            origin.syncEpoch == access.session.syncEpoch && dep.capturedDeviceId == access.capturedDeviceId)
    }

    private suspend fun logical(row: SyncOutboxEntity): NextStructuralDependencyEntity {
        val supersession = byReplacement(row.operationId)
        if (supersession == null) return dependency(row.operationId)
        requireNotNull(hash("next_structural_supersessions", "originalId", supersession.originalId))
        val dep = dependency(supersession.originalId)
        require(supersession.kind == NEXT_OPERATION && supersession.replacementId == row.operationId &&
            supersession.originalQueueId == dep.logicalOrder && supersession.replacementQueueId == row.id &&
            supersession.originalDependencyHash == hash("next_structural_dependencies", "operationId", dep.operationId) &&
            supersession.originalOriginHash == dep.originHash &&
            supersession.replacementOriginHash == requestHash("next_request_origins", row.operationId))
        return dep
    }

    /** Only explicit NEW writes get ancestry. A migrated/unknown predecessor is never adopted. */
    suspend fun capture(origin: NextRequestOriginEntity, operation: SyncV2Operation, access: LocalCoreWriteAccess) {
        check(database.inTransaction())
        if (!ordinary(operation) || operation.entityType == "plan_node" && operation.action == "delete" && NextPlanDeletionStore.payload(
                requireNotNull(outbox.getById(origin.queueId))) == null) return
        // Existing import/physical metric deletes remain exact-original-only. Only NEW retained
        // user deletes capture their actual pending edit/create ancestry; never adopt old work.
        if (operation.entityType == "metric" && operation.action == "delete" &&
            NextMetricDeletionStore.payload(requireNotNull(outbox.getById(origin.queueId))) == null) return
        require(rowHash("sync_outbox", "id=?", arrayOf(origin.queueId)) == origin.sourceHash)
        val source = requireNotNull(outbox.getById(origin.queueId))
        fresh(source)
        require(NextRequestSql.sourceHash(source) == origin.sourceHash &&
            rowHash("sync_outbox", "id=?", arrayOf(source.id)) == origin.sourceHash)
        val key = source.recordType to source.entityUuid
        if (!capturedHeads.containsKey(key)) capturedHeads[key] = entityIntents(source.recordType, source.entityUuid)
            .filter { it.id < source.id }.map { logical(it) }.maxByOrNull { it.logicalOrder }
        val round = roundOperationIntent(origin.intentJson)
        val parent = capturedHeads[key]?.takeUnless { previous ->
            round?.restartFrontier != null &&
                roundOperationIntent(original(previous.operationId).intentJson)?.context?.head != round.context.head
        }
        parent?.let {
            val before = original(it.operationId)
            require(before.accountId == origin.accountId &&
                (before.serverInstanceId == null || origin.serverInstanceId == null ||
                    before.serverInstanceId == origin.serverInstanceId && before.syncEpoch == origin.syncEpoch) &&
                (it.capturedDeviceId == null || access.capturedDeviceId == null || it.capturedDeviceId == access.capturedDeviceId))
        }
        val row = NextStructuralDependencyEntity(origin.requestId, origin.queueId,
            requireNotNull(requestHash("next_request_origins", origin.requestId)), parent?.operationId,
            parent?.originHash, parent?.let { requireNotNull(hash("next_structural_dependencies", "operationId", it.operationId)) },
            access.capturedDeviceId)
        causal.insertDependency(row)
        check(dependency(origin.requestId) == row)
        capturedHeads[key] = row
    }

    private fun validateContext(origin: NextRequestOriginEntity, dep: NextStructuralDependencyEntity?, access: LocalSyncAccess) {
        if (origin.accountId != access.session.authentication.userId ||
            origin.serverInstanceId != null && (origin.serverInstanceId != access.session.serverInstanceId || origin.syncEpoch != access.session.syncEpoch) ||
            dep?.capturedDeviceId != null && dep.capturedDeviceId != access.deviceId)
            rejectNextRequest(NextRequestException.Reason.TRANSMISSION_CONTEXT_CHANGED)
        if (proof?.requirePermission != false && "structure.write" !in access.capabilities)
            rejectNextRequest(NextRequestException.Reason.PERMISSION_DENIED)
    }

    private data class Accepted(val operation: SyncV2Operation, val result: NextSyncOperationResult,
        val hash: String, val intentJson: String, val resultJson: String)

    /** Exact immutable inputs only; all live SQL/context/receipt checks remain outside this memo. */
    private suspend fun merged(before: NextRequestOriginEntity, after: NextRequestOriginEntity,
        parent: Accepted, replacementId: String): SyncV2Operation {
        currentCoroutineContext().ensureActive()
        val oldRound = roundOperationIntent(before.intentJson)
        val newRound = roundOperationIntent(after.intentJson)
        val acceptedRound = roundOperationIntent(parent.intentJson)
        if (listOf(oldRound, newRound, acceptedRound).any { it != null }) {
            require(oldRound != null && newRound != null && acceptedRound != null &&
                oldRound.capturedDeviceId == newRound.capturedDeviceId &&
                acceptedRound.capturedDeviceId == newRound.capturedDeviceId &&
                oldRound.context.head == newRound.context.head && acceptedRound.context.head == newRound.context.head &&
                oldRound.context.affectedHeads == newRound.context.affectedHeads &&
                acceptedRound.context.affectedHeads == newRound.context.affectedHeads) { "SYNC_CHALLENGE_STRUCTURAL_CONFLICT" }
        }
        val key = MergeKey(before.intentJson, after.intentJson, parent.intentJson, parent.resultJson, replacementId)
        mergedIntents[key]?.let { return it }
        return NextStructuralRebase.merge(intent(before), intent(after), parent.result,
            replacementId, parent.operation).also { value ->
            val bytes = listOf(key.before, key.after, key.submitted, key.result, key.replacementId)
                .sumOf { it.toByteArray(Charsets.UTF_8).size }
            retainParsing(bytes) { mergedIntents[key] = value }
        }
    }

    /** Start uses the exact accepted structural predecessor, including controlled replacements. */
    internal suspend fun acceptedPlan(id: String, access: LocalSyncAccess): JsonObject {
        check(database.inTransaction())
        val actual = resolve(id, access)
        val proof = accepted(actual, access)
        require(proof.operation.entityType == "plan_node" && proof.operation.action == "upsert")
        return requireNotNull(proof.result.entity)
    }

    /** Historical timer inspection requires the actual accepted plan, without issuing structure-write authority. */
    internal suspend fun recoveryAcceptedPlan(id: String, access: LocalSyncAccess): Pair<JsonObject, String> =
        readOnlyProof(requirePermission = false) {
            val chain = java.security.MessageDigest.getInstance("SHA-256")
            val actual = resolveInSnapshot(id, access) { dependency, origin, replacement ->
                // Fixed-width source and link hashes, including explicit absence of a replacement.
                val fields = listOf(requireNotNull(requestHash("next_request_origins", origin.requestId)),
                    requireNotNull(hash("next_structural_dependencies", "operationId", dependency.operationId)),
                    replacement?.let { requireNotNull(hash("next_structural_supersessions", "originalId", it.originalId)) } ?: "-")
                fields.forEach { chain.update(it.toByteArray(Charsets.US_ASCII)) }
            }
            require(requestHash("next_rejections", actual) == null)
            val receipt = accepted(actual, access)
            require(receipt.operation.entityType == "plan_node" && receipt.operation.action == "upsert")
            chain.update(receipt.hash.toByteArray(Charsets.US_ASCII))
            requireNotNull(receipt.result.entity) to nextRequestHash(chain.digest())
        }

    /** A goal's frozen child transition uses the original audited replacement chain and full ACK. */
    internal suspend fun acceptedPlanTransition(id: String, access: LocalSyncAccess): Pair<SyncV2Operation, JsonObject> {
        check(database.inTransaction())
        val proof = accepted(resolve(id, access), access)
        require(proof.operation.entityType == "plan_node")
        return proof.operation to requireNotNull(proof.result.entity)
    }

    /** Replacement groups bind ORIGINAL IDs, never a inferred shadow or a rebased successor. */
    internal suspend fun acceptedOperationProof(id: String, access: LocalSyncAccess): Pair<SyncV2Operation, String> {
        check(database.inTransaction())
        require(resolve(id, access) == id) { "CONFIG_IMPORT_OPERATION_CHANGED" }
        val proof = accepted(id, access, metricDeleteReceipt = true)
        return proof.operation to proof.hash
    }

    /** Cold local audit is inspection only; it never grants the sender's write permission. */
    internal suspend fun recoveryAcceptedOperationProof(id: String, access: LocalSyncAccess): Pair<SyncV2Operation, String> =
        readOnlyProof(requirePermission = false) {
            require(resolveInSnapshot(id, access) == id)
            val receipt = accepted(id, access, metricDeleteReceipt = true)
            receipt.operation to receipt.hash
        }

    /** Separate inspection path; only a caller's fully audited group supplies its retired source. */
    internal suspend fun recoveryRetiredReplacementProof(originalId: String, access: LocalSyncAccess,
        source: SyncOutboxEntity) = readOnlyProof(requirePermission = false) {
        val row = requireNotNull(byOriginal(originalId))
        require(source.operationId == row.replacementId && source.id == row.replacementQueueId)
        requireNotNull(rowHash("next_abandoned_requests", "kind=? AND requestId=?", arrayOf(NEXT_OPERATION, row.replacementId)))
        auditReplacement(row, access, null, source)
        Unit
    }

    /** Full receipt proof, not a mutable shadow or inferred absence. */
    private suspend fun accepted(id: String, access: LocalSyncAccess, metricDeleteReceipt: Boolean = false): Accepted {
        val origin = original(id)
        validateContext(origin, null, access)
        NextRestartBindingStore(database).requireReady(access, origin)
        val originHash = requireNotNull(requestHash("next_request_origins", id))
        val receiptHash = requestHash("next_acceptances", id)
            ?: rejectNextRequest(NextRequestException.Reason.CAUSAL_PREDECESSOR_PENDING)
        val transmissionHash = requireNotNull(requestHash("next_transmissions", id))
        val transmission = proof?.transmissions?.get(id) ?: requireNotNull(requests.transmission(NEXT_OPERATION, id))
        require(transmission.kind == NEXT_OPERATION && transmission.requestId == id && transmission.protocol == 5 &&
            transmission.queueId == origin.queueId && transmission.accountId == origin.accountId &&
            transmission.serverInstanceId == access.session.serverInstanceId && transmission.syncEpoch == access.session.syncEpoch &&
            transmission.deviceId == access.deviceId && transmission.wireHash == nextRequestHash(transmission.wireBytes))
        val envelope = envelope(transmission.wireBytes, transmission.wireHash)
        // Legacy import/physical metric deletes have no ancestry. Their exact original receipt
        // and NEW retained deletes still pass the SAME frozen envelope and typed result proof.
        val operation = if (metricDeleteReceipt) decodeNextOperationIntent(origin.intentJson).also {
            require(it.operationId == origin.requestId && (ordinary(it) ||
                it.entityType == "metric" && it.action == "delete"))
        } else intent(origin)
        require(envelope.deviceId == transmission.deviceId && envelope.operations == listOf(operation))
        validateEnvelope(origin, transmission)
        if (roundOperationIntent(origin.intentJson) != null) NextChallengeStore(database).activeInTransaction(access)
        val receipt = proof?.acceptances?.get(id) ?: requireNotNull(requests.acceptance(NEXT_OPERATION, id))
        require(receipt.kind == NEXT_OPERATION && receipt.requestId == id && receipt.originHash == originHash &&
            receipt.transmissionHash == transmissionHash && receipt.resultHash == nextRequestHash(receipt.resultJson.toByteArray(Charsets.UTF_8)))
        val result = if (operation.action == "delete") {
            decode(receipt.resultJson.toByteArray(Charsets.UTF_8), NextSyncOperationResult.serializer()).also {
                NextOrdinaryResultMapper.validate(operation, it, requireNotNull(access.deviceId))
            }
        } else validateStructuralResult(receipt.resultJson)
        validateTaskResultBinding(operation, result)
        require(result.status == "applied" && result.revision != null && result.revision > 0 &&
            result.revision >= (operation.baseRevision ?: 0) && result.entity != null && result.errorCode == null && result.message == null &&
            result.baseEntity == null && result.localEntity == null && result.conflictingFields.isEmpty() &&
            result.conflictKind == null && result.oneTimeConflict == null)
        require(rowHash("sync_outbox", "id=?", arrayOf(origin.queueId)) == null && !hasSource(id))
        return Accepted(operation, result, receiptHash, origin.intentJson, receipt.resultJson)
    }

    private suspend fun actualParent(dep: NextStructuralDependencyEntity): String {
        val parent = requireNotNull(dep.predecessorId)
        val supersession = byOriginal(parent) ?: return parent
        requireNotNull(hash("next_structural_supersessions", "originalId", parent))
        require(supersession.originalId == parent && supersession.kind == NEXT_OPERATION && isContractUuid(supersession.replacementId))
        return supersession.replacementId
    }

    private suspend fun auditReplacement(row: NextStructuralSupersessionEntity, access: LocalSyncAccess,
        acceptedByChild: Accepted?, retiredSource: SyncOutboxEntity? = null): Accepted? {
        require(row.kind == NEXT_OPERATION && row.originalId != row.replacementId && isContractUuid(row.replacementId) &&
            row.accountId == access.session.authentication.userId && row.serverInstanceId == access.session.serverInstanceId &&
            row.syncEpoch == access.session.syncEpoch && row.deviceId == access.deviceId)
        val dep = dependency(row.originalId)
        val origin = original(row.originalId)
        validateContext(origin, dep, access)
        require(row.originalOriginHash == dep.originHash && row.originalDependencyHash == hash("next_structural_dependencies", "operationId", row.originalId) &&
            row.originalQueueId == origin.queueId && row.originalSourceHash == origin.sourceHash)
        require(row.sourceSnapshotHash == nextRequestHash(row.sourceSnapshotJson.toByteArray(Charsets.UTF_8)))
        val source = sourceSnapshot(row.sourceSnapshotJson)
        fresh(source)
        require(source.id == origin.queueId && source.operationId == origin.requestId && NextRequestSql.sourceHash(source) == origin.sourceHash)
        require(rowHash("sync_outbox", "id=?", arrayOf(source.id)) == null && !hasSource(row.originalId) &&
            requestHash("next_transmissions", row.originalId) == null && requestHash("next_acceptances", row.originalId) == null)
        val restartRoot = dep.predecessorId == null && roundOperationIntent(origin.intentJson)?.restartFrontier != null
        val bridge = if (restartRoot) restartReplacement(origin, access, row.replacementId) else null
        val parent = if (bridge == null) {
            require(row.predecessorAcceptedRequestId == actualParent(dep))
            accepted(row.predecessorAcceptedRequestId, access).also { require(row.predecessorAcceptanceHash == it.hash) }
        } else {
            require(row.predecessorAcceptedRequestId == bridge.parentId && row.predecessorAcceptanceHash == bridge.receiptHash)
            null
        }
        val replacement = original(row.replacementId)
        validateContext(replacement, null, access)
        require(row.replacementOriginHash == requestHash("next_request_origins", row.replacementId) &&
            row.replacementQueueId == replacement.queueId && replacement.queueId > source.id &&
            replacement.serverInstanceId == row.serverInstanceId && replacement.syncEpoch == row.syncEpoch &&
            hash("next_structural_dependencies", "operationId", row.replacementId) == null && byOriginal(row.replacementId) == null)
        val desired = bridge?.operation ?: merged(original(requireNotNull(dep.predecessorId)), origin, requireNotNull(parent), row.replacementId)
        require(intent(replacement) == desired)
        require(replacement.intentJson == (bridge?.bytes ?: encodeNextOperationIntent(desired, origin.intentJson)).toString(Charsets.UTF_8))
        val newSource = source.copy(id = replacement.queueId, operationId = replacement.requestId)
        require(replacement.sourceHash == NextRequestSql.sourceHash(newSource))
        val receiptHash = requestHash("next_acceptances", replacement.requestId)
        if (receiptHash != null) {
            require(retiredSource == null)
            // The immediately visited child already needed this exact complete receipt. It is
            // still the same SELECT-only snapshot and access; do not audit it a second time.
            if (acceptedByChild == null) accepted(replacement.requestId, access)
            else require(acceptedByChild.operation.operationId == replacement.requestId && acceptedByChild.hash == receiptHash)
        } else if (retiredSource != null) {
            require(acceptedByChild == null && retiredSource == newSource &&
                NextRequestSql.sourceHash(retiredSource) == replacement.sourceHash &&
                rowHash("sync_outbox", "id=?", arrayOf(replacement.queueId)) == null && !hasSource(replacement.requestId))
        } else require(acceptedByChild == null &&
            rowHash("sync_outbox", "id=?", arrayOf(replacement.queueId)) == replacement.sourceHash &&
            outbox.getById(replacement.queueId) == newSource)
        return parent
    }

    private data class RestartReplacement(val operation: SyncV2Operation, val bytes: ByteArray,
        val parentId: String, val receiptHash: String)

    private suspend fun restartReplacement(origin: NextRequestOriginEntity, access: LocalSyncAccess,
        replacementId: String): RestartReplacement {
        val source = requireNotNull(roundOperationIntent(origin.intentJson))
        val reference = requireNotNull(source.restartFrontier)
        require(source.restartPlanProofHash == null && source.context.head == reference.head)
        NextRestartBindingStore(database).captured(access, reference, origin.queueId - 1)
        val restart = NextRestartStore(database)
        val originalRestart = restart.original(access, reference.operationId)
        val (plan, proofHash) = NextRestartBindingStore(database).ready(access, reference)
        val (_, receiptHash) = restart.accepted(access, reference)
        // The actual local projection activates the habit. It is a merge baseline, never an ACK.
        val baseline = JsonObject(originalRestart.value.displayedPlan + ("status" to JsonPrimitive("active")))
        val operation = NextStructuralRebase.mergeRestartPlan(baseline, source.operation, plan,
            plan.getValue("revision").jsonPrimitive.long, replacementId)
        val bytes = encodeSyncRequest(NextRoundOperationIntent.serializer(), source.copy(operation = operation,
            context = source.context.copy(sourceUuid = replacementId), restartPlanProofHash = proofHash,
            confirmation = null))
        return RestartReplacement(operation, bytes, reference.operationId, receiptHash)
    }

    /** Iterative, bounded ancestry audit; never recursively parse a growing chain on the stack. */
    suspend fun resolve(id: String, access: LocalSyncAccess): String = readOnlyProof {
        resolveInSnapshot(id, access)
    }

    private suspend fun resolveInSnapshot(id: String, access: LocalSyncAccess,
        observe: (suspend (NextStructuralDependencyEntity, NextRequestOriginEntity,
            NextStructuralSupersessionEntity?) -> Unit)? = null): String {
        require(isContractUuid(id))
        val fromOriginal = byOriginal(id)
        val fromReplacement = byReplacement(id)
        require(fromOriginal == null || fromReplacement == null)
        val actual = fromOriginal?.replacementId ?: id
        if (NextRecoveryAuditStore(database).source(access, NextRecoveryKey(NEXT_OPERATION, actual)) != null)
            rejectNextRequest(NextRequestException.Reason.LOCALLY_ABANDONED)
        var current: String? = fromOriginal?.originalId ?: fromReplacement?.originalId ?: id
        warmAncestry(requireNotNull(current))
        val seen = mutableSetOf<String>()
        var acceptedByChild: Accepted? = null
        while (current != null) {
            require(seen.add(current) && seen.size <= 10000)
            val depHash = hash("next_structural_dependencies", "operationId", current)
            if (depHash == null) {
                require(current == id && fromOriginal == null && fromReplacement == null)
                break // Existing origin without NEW ancestry remains exact-original-only.
            }
            val dep = dependency(current)
            validateContext(original(current), dep, access)
            val supersession = byOriginal(current)
            if (supersession != null) {
                requireNotNull(hash("next_structural_supersessions", "originalId", current))
                acceptedByChild = auditReplacement(supersession, access, acceptedByChild)
            } else acceptedByChild = null
            observe?.invoke(dep, original(current), supersession)
            current = dep.predecessorId
        }
        return actual
    }

    /**
     * Same complete logical/replacement audit as resolve, with original live or real ACK evidence.
     * Caller owns account + Room snapshot. No prepare, temporary UUID, HTTP or business mutation.
     * Facts/timers/import/CAS dependencies must still be joined by the full recovery reader.
     */
    internal suspend fun recoveryLineage(id: String, access: LocalSyncAccess): NextRecoveryStructuralLineage = readOnlyProof(requirePermission = false) {
        val rounds = NextChallengeStore(database).activeInTransaction(access)
        val knownHeads = rounds.second.checkpoints.flatMap { it.records }.map { it.head }.toSet()
        val checkpointHash = nextRequestHash(listOf(
            requireNotNull(rowHash("next_sync_state", "1=1", emptyArray())),
            requireNotNull(rowHash("next_challenge_state", "1=1", emptyArray()))).joinToString(";").toByteArray(Charsets.UTF_8))
        val links = mutableListOf<NextRecoveryStructuralLink>()
        suspend fun capture(origin: NextRequestOriginEntity, dep: NextStructuralDependencyEntity?,
            supersession: NextStructuralSupersessionEntity?) {
            val logicalId = origin.requestId
            val actualId = supersession?.replacementId ?: logicalId
            val actualOrigin = if (actualId == logicalId) origin else original(actualId)
            for (source in listOf(origin, actualOrigin).distinct()) {
                val round = requireNotNull(roundOperationIntent(source.intentJson)) { "SYNC_RECOVERY_ROUND_SOURCE_REQUIRED" }
                require(round.capturedDeviceId == access.deviceId && source.accountId == access.session.authentication.userId &&
                    source.serverInstanceId == access.session.serverInstanceId && source.syncEpoch == access.session.syncEpoch)
                require(!sql.query("SELECT 1 FROM next_abandoned_requests WHERE kind=? AND requestId=? LIMIT 1",
                    arrayOf(NEXT_OPERATION, source.requestId)).use { it.moveToFirst() }) { "SYNC_RECOVERY_RETIRED_SOURCE" }
                require(round.operation.entityType in setOf("plan_node", "metric", "activity_metric_link"))
            }
            val operation = decodeNextOperationIntent(actualOrigin.intentJson)
            if (dep == null) require(supersession == null && operation.entityType == "metric" && operation.action == "delete") {
                "SYNC_RECOVERY_STRUCTURAL_ANCESTRY_REQUIRED"
            }
            if (supersession != null) require(requestHash("next_rejections", logicalId) == null)
            val acceptanceHash = requestHash("next_acceptances", actualId)
            val resultHash: String?
            val state: NextRecoveryRequestState
            val actualProof: String
            if (acceptanceHash != null) {
                require(requestHash("next_rejections", actualId) == null) { "SYNC_RECOVERY_CONTRADICTORY_RESULT" }
                val receipt = accepted(actualId, access, metricDeleteReceipt = true)
                require(receipt.hash == acceptanceHash)
                // A normalized structure receipt alone does not prove its original round survived.
                // Include historical heads, not just current heads; pending initial births are different.
                val acceptedRound = requireNotNull(roundOperationIntent(actualOrigin.intentJson))
                require((listOfNotNull(acceptedRound.context.head) + acceptedRound.context.affectedHeads)
                    .all { it in knownHeads }) { "SYNC_RECOVERY_ACCEPTED_ROUND_MISSING" }
                resultHash = nextRequestHash(receipt.resultJson.toByteArray(Charsets.UTF_8))
                state = NextRecoveryRequestState.ACCEPTED
                actualProof = listOf(requireNotNull(requestHash("next_request_origins", actualId)),
                    requireNotNull(requestHash("next_transmissions", actualId)), acceptanceHash).joinToString(";")
            } else {
                val pending = NextOriginalRequestProofStore(database).pending(access, NEXT_OPERATION, actualId)
                require(pending.origin == actualOrigin)
                resultHash = null; state = pending.state; actualProof = pending.evidenceHash
            }
            val dependencyHash = dep?.let { requireNotNull(hash("next_structural_dependencies", "operationId", logicalId)) }
            val supersessionHash = supersession?.let { requireNotNull(hash("next_structural_supersessions", "originalId", logicalId)) }
            val evidenceHash = nextRequestHash(listOf(logicalId, actualId,
                requireNotNull(requestHash("next_request_origins", logicalId)), dependencyHash ?: "none",
                supersessionHash ?: "none", dep?.predecessorId ?: "none", state.name, actualProof).joinToString(";").toByteArray(Charsets.UTF_8))
            links += NextRecoveryStructuralLink(NextRecoveryKey(NEXT_OPERATION, logicalId),
                NextRecoveryKey(NEXT_OPERATION, actualId), origin.queueId, actualOrigin.queueId,
                operation.entityType, operation.entityUuid, dep?.predecessorId, dependencyHash,
                supersessionHash, state, evidenceHash, acceptanceHash, resultHash)
        }
        val actual = resolveInSnapshot(id, access) { dep, origin, supersession -> capture(origin, dep, supersession) }
        if (links.isEmpty()) capture(original(id), null, null) // Legacy metric delete has no ancestry.
        check(NextChallengeStore(database).activeInTransaction(access) == rounds)
        NextRecoveryStructuralLineage(actual, links, checkpointHash)
    }

    /** Capture only a fully audited, presently live controlled replacement, in this snapshot. */
    internal suspend fun countPlanFrontier(actualId: String, countId: String, policy: com.dayforge.domain.model.CountDayPolicy,
        access: LocalSyncAccess): NextCountPlanFrontier? = readOnlyProof(requirePermission = false) {
        val replacement = byReplacement(actualId) ?: return@readOnlyProof null
        require(resolveInSnapshot(actualId, access) == actualId)
        val originals = NextOriginalRequestProofStore(database)
        val actual = originals.liveOrigin(access, NEXT_OPERATION, actualId,
            requirePermission = false)
        require(actual.queueId == replacement.replacementQueueId)
        if (requestHash("next_transmissions", actualId) != null)
            originals.journal(actual, requireNotNull(requests.transmission(NEXT_OPERATION, actualId)), access)
        val actualPlan = intent(actual)
        val logicalPlan = intent(original(replacement.originalId))
        require(actualPlan.entityType == "plan_node" && logicalPlan.entityType == "plan_node" &&
            actualPlan.entityUuid == logicalPlan.entityUuid && actualPlan.action == "upsert" && logicalPlan.action == "upsert")
        // Pending normalized intent is not necessarily the configuration still displayed locally.
        // Freeze that exact rule; readiness must later compare the ACTUAL accepted configuration.
        val policyId = if (NextCountDayStore.policyFromPlan(actualPlan.payload) == policy) actualId
            else { require(NextCountDayStore.policyFromPlan(logicalPlan.payload) == policy); replacement.originalId }
        NextCountPlanFrontier(countId, replacement.originalId, actualId, policyId,
            requireNotNull(requestHash("next_request_origins", replacement.originalId)),
            requireNotNull(hash("next_structural_dependencies", "operationId", replacement.originalId)),
            requireNotNull(requestHash("next_request_origins", actualId)),
            requireNotNull(hash("next_structural_supersessions", "originalId", replacement.originalId)))
    }

    internal suspend fun logicalOrder(queue: SyncOutboxEntity): Long = readOnlyProof {
        if (hash("next_structural_dependencies", "operationId", queue.operationId) != null || byReplacement(queue.operationId) != null)
            logical(queue).logicalOrder else queue.id
    }

    suspend fun requireHead(queue: SyncOutboxEntity) = readOnlyProof {
        val own = if (hash("next_structural_dependencies", "operationId", queue.operationId) != null || byReplacement(queue.operationId) != null)
            logical(queue).logicalOrder else queue.id
        val pending = entityIntents(queue.recordType, queue.entityUuid)
        for (other in pending.filter { it.id != queue.id }) {
            val order = if (hash("next_structural_dependencies", "operationId", other.operationId) != null || byReplacement(other.operationId) != null)
                logical(other).logicalOrder else other.id
            if (order < own) rejectNextRequest(NextRequestException.Reason.CAUSAL_PREDECESSOR_PENDING)
        }
    }

    /** Called only after exact-v5 discovery. Unknown/sent originals are NEVER superseded. */
    suspend fun prepare(id: String, access: LocalSyncAccess): String = prepare(id, access, inspectOnly = false)

    /** Same planning proof as send, but never installs a replacement or retires its source. */
    suspend fun inspect(id: String, access: LocalSyncAccess) { prepare(id, access, inspectOnly = true) }

    private suspend fun prepare(id: String, access: LocalSyncAccess, inspectOnly: Boolean): String {
        check(database.inTransaction())
        val actual = resolve(id, access)
        if (actual != id || byReplacement(id) != null) return actual
        if (requestHash("next_transmissions", id) != null || requestHash("next_acceptances", id) != null) return id
        val origin = original(id)
        val operation = decodeNextOperationIntent(origin.intentJson)
        if (!ordinary(operation) || operation.action == "delete" &&
            hash("next_structural_dependencies", "operationId", id) == null) return id
        require(rowHash("sync_outbox", "id=?", arrayOf(origin.queueId)) == origin.sourceHash)
        val source = requireNotNull(outbox.getById(origin.queueId))
        requireHead(source)
        if (hash("next_structural_dependencies", "operationId", id) == null) rejectNextRequest(NextRequestException.Reason.OLD_INTENT)
        val dep = dependency(id)
        validateContext(origin, dep, access)
        val restartRoot = dep.predecessorId == null && roundOperationIntent(origin.intentJson)?.restartFrontier != null
        if (dep.predecessorId == null && !restartRoot) return id
        fresh(source)
        require(rowHash("sync_outbox", "id=?", arrayOf(source.id)) == origin.sourceHash &&
            NextRequestSql.sourceHash(source) == origin.sourceHash)
        val parentId = if (restartRoot) requireNotNull(roundOperationIntent(origin.intentJson)?.restartFrontier).operationId else actualParent(dep)
        val parent = if (restartRoot) null else accepted(parentId, access)
        val replacementId = UUID.randomUUID().toString()
        if (requests.origin(NEXT_OPERATION, replacementId) != null || requests.transmission(NEXT_OPERATION, replacementId) != null ||
            requests.acceptance(NEXT_OPERATION, replacementId) != null) rejectNextRequest(NextRequestException.Reason.REQUEST_ID_REUSED)
        val bridge = if (restartRoot) restartReplacement(origin, access, replacementId) else null
        val replacementOperation = bridge?.operation ?: merged(original(requireNotNull(dep.predecessorId)), origin, requireNotNull(parent), replacementId)
        val intentBytes = bridge?.bytes ?: encodeNextOperationIntent(replacementOperation, origin.intentJson)
        decodeNextOperationIntent(intentBytes.toString(Charsets.UTF_8))
        val envelope = encodeSyncRequest(NextSyncPushRequest.serializer(), NextSyncPushRequest(requireNotNull(access.deviceId), listOf(replacementOperation)))
        decodeFrozenSyncRequest(envelope, NextSyncPushRequest.serializer())
        // The ephemeral UUID above only validates a possible merge, never a durable identity.
        if (inspectOnly) return id
        val before = NextRequestSql.sources(sql, "sync_outbox")
        val timers = NextRequestSql.sources(sql, "timer_command_outbox")
        val watermark = NextRequestSql.watermark(sql, "sync_outbox")
        val newSource = source.copy(id = 0, operationId = replacementId)
        val newQueueId = outbox.insert(newSource)
        require(newQueueId > watermark && newQueueId > source.id)
        val sourceHash = requireNotNull(rowHash("sync_outbox", "id=?", arrayOf(newQueueId)))
        require(outbox.getById(newQueueId) == newSource.copy(id = newQueueId) && sourceHash == NextRequestSql.sourceHash(newSource.copy(id = newQueueId)))
        val replacement = NextRequestOriginEntity(NEXT_OPERATION, replacementId, newQueueId, 5, origin.accountId,
            requireNotNull(access.session.serverInstanceId), requireNotNull(access.session.syncEpoch), sourceHash, intentBytes.toString(Charsets.UTF_8))
        requests.insertOrigin(replacement)
        val snapshot = encodeSyncRequest(SyncOutboxEntity.serializer(), source)
        val supersession = NextStructuralSupersessionEntity(id, replacementId, source.id, newQueueId, dep.originHash,
            requireNotNull(hash("next_structural_dependencies", "operationId", id)), origin.sourceHash, snapshot.toString(Charsets.UTF_8),
            nextRequestHash(snapshot), parentId, bridge?.receiptHash ?: requireNotNull(parent).hash, requireNotNull(requestHash("next_request_origins", replacementId)),
            origin.accountId, requireNotNull(access.session.serverInstanceId), requireNotNull(access.session.syncEpoch), requireNotNull(access.deviceId))
        causal.insertSupersession(supersession)
        outbox.deleteById(source.id)
        check(NextRequestSql.sources(sql, "sync_outbox") == before.minus(source.id).plus(newQueueId to sourceHash) &&
            NextRequestSql.sources(sql, "timer_command_outbox") == timers &&
            requestHash("next_request_origins", replacementId) == supersession.replacementOriginHash &&
            requests.origin(NEXT_OPERATION, replacementId) == replacement && byOriginal(id) == supersession)
        check(resolve(id, access) == replacementId)
        NextRequestSql.requireOutboxEnabled(sql)
        return replacementId
    }
}
