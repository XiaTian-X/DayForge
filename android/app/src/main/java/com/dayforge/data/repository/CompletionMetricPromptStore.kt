package com.dayforge.data.repository

import androidx.room.withTransaction
import com.dayforge.data.local.HabitDatabase
import com.dayforge.data.local.LocalDataSession
import com.dayforge.data.local.TokenManager
import com.dayforge.data.local.entity.CompletionMetricPromptEntity
import com.dayforge.data.local.entity.HabitEntity
import com.dayforge.data.local.entity.LocalFactSubmissionEntity
import com.dayforge.data.local.entity.MetricEntity
import com.dayforge.data.local.entity.MetricLogEntity
import com.dayforge.data.local.entity.SyncOutboxEntity
import com.dayforge.data.local.entity.NextRequestOriginEntity
import com.dayforge.data.api.dto.SyncV2Operation
import com.dayforge.data.api.dto.NextSyncPushRequest
import com.dayforge.data.api.dto.ChallengeSourceContext
import com.dayforge.data.api.dto.RoundSyncPushRequest
import com.dayforge.data.api.dto.ChallengeMetadata
import com.dayforge.data.local.entity.NextSyncStateEntity
import com.dayforge.data.api.dto.validateNextSyncOperation
import com.dayforge.data.api.encodeSyncRequest
import com.dayforge.data.api.decodeFrozenSyncRequest
import com.dayforge.domain.model.MetricWriteRules
import com.dayforge.domain.model.isContractUuid
import com.dayforge.domain.model.isContractName
import com.dayforge.domain.service.AccountSessionCoordinator
import com.dayforge.util.NumericInputUtils
import java.time.Instant
import java.time.ZoneId
import java.util.UUID
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.intOrNull

@Serializable
internal data class CompletionMetricDraft(
    val linkUuid: String,
    val metricUuid: String,
    val metricName: String,
    val unit: String,
    val decimalPlaces: Int,
    val observationUuid: String,
    val operationId: String,
    val input: String = "",
    val note: String = ""
)

internal data class CompletionMetricPrompt(
    val row: CompletionMetricPromptEntity,
    val entries: List<CompletionMetricDraft>,
    val session: LocalDataSession,
    val rounds: NextRoundWriteScope? = null
)

internal data class CompletionMetricInput(val value: String, val note: String = "")

/** Local receipt only; a missing/removed outbox never causes another observation to be inserted. */
internal data class CompletionMetricSaved(val observationUuids: List<String>, val alreadyStored: Boolean)

internal class CompletionMetricPromptException(val reason: Reason) : IllegalStateException(reason.name) {
    enum class Reason { MISSING, STALE_DRAFT, CLOSED, INVALID_INPUT, TARGET_MISSING, METRIC_CHANGED, CORRUPT }
}

/** Durable one-time completion prompts. UI/v5 activation is a separate coordinated step. */
internal class CompletionMetricPromptStore(
    private val database: HabitDatabase,
    private val tokens: TokenManager,
    private val sessions: AccountSessionCoordinator,
    private val now: () -> Long = System::currentTimeMillis,
    private val zone: () -> String = { ZoneId.systemDefault().id }
) {
    private val dao = database.completionFollowUpDao()
    private val outbox = database.syncOutboxDao()
    private val producer = NextCoreLocalIntentStore(database, tokens, sessions)

    suspend fun pending(): List<CompletionMetricPrompt> = sessions.exclusive {
        val session = access(null, false)
        database.withTransaction { pendingInTransaction(session) }
    }

    internal suspend fun pendingInTransaction(session: LocalDataSession): List<CompletionMetricPrompt> {
        check(database.inTransaction())
        return dao.pendingPrompts().map { decode(it, session) }
    }

    /** Recovery observes every retained draft, including saved/dismissed history. It does not
     * refresh metadata or demand that the original activity/link/metric still exists. Reuse the
     * actual submit payload/receipt builders; local storage is never interpreted as server ACK.
     */
    internal suspend fun recoveryInTransaction(session: LocalDataSession,
        operations: Map<String, SyncV2Operation>, submissions: Map<String, LocalFactSubmissionEntity>,
        states: Map<NextRecoveryKey, NextRecoveryRequestState>): List<ReplicaMetricPromptEvidence> {
        check(database.inTransaction())
        val sql = database.openHelper.writableDatabase
        val ids = sql.query("SELECT eventUuid FROM completion_metric_prompts ORDER BY eventUuid").use { c ->
            buildList { while (c.moveToNext()) {
                kotlinx.coroutines.currentCoroutineContext().ensureActive()
                require(c.getType(0) == android.database.Cursor.FIELD_TYPE_STRING && size < NEXT_RECOVERY_PROOF_NODE_LIMIT)
                add(c.getString(0))
            } }
        }
        val reservedOperations = mutableSetOf<String>()
        val reservedObservations = mutableSetOf<String>()
        val observationsInOrigins = operations.values.filter { it.entityType == "metric_observation" }.map { it.entityUuid }.toSet()
        val completionSources = operations.values.filter { it.entityType == "activity_event" && it.payload["one_time"] is JsonObject }
            .groupBy { it.entityUuid }
        return ids.map { id ->
            requireNotNull(NextRequestSql.rowHash(sql, "completion_metric_prompts", "eventUuid=?", arrayOf(id)))
            val row = requireNotNull(dao.prompt(id))
            // Kotlin's Int decoder must not turn an out-of-range JSON integer into metadata.
            val caller = kotlinx.coroutines.currentCoroutineContext()
            val text = com.dayforge.data.appearance.strictAppearanceJson(row.entriesJson.toByteArray(),
                com.dayforge.data.api.SYNC_REQUEST_LIMIT, { caller.ensureActive() }) { error("SYNC_RECOVERY_DRAFT_$it") }
            val raw = Json.parseToJsonElement(text).jsonArray
            require(raw.isNotEmpty() && raw.size <= 5000)
            raw.forEach { entry ->
                val fields = entry.jsonObject
                for (key in listOf("linkUuid", "metricUuid", "metricName", "unit", "observationUuid", "operationId"))
                    require(fields.getValue(key).jsonPrimitive.isString) { "SYNC_RECOVERY_DRAFT_INVALID" }
                for (key in listOf("input", "note")) fields[key]?.let {
                    require(it.jsonPrimitive.isString) { "SYNC_RECOVERY_DRAFT_INVALID" }
                }
                val value = fields.getValue("decimalPlaces").jsonPrimitive
                require(!value.isString && requireNotNull(value.intOrNull) in 0..6) { "SYNC_RECOVERY_DRAFT_INVALID" }
            }
            val prompt = decodeContents(row, session)
            require(prompt.entries.map { it.linkUuid }.distinct().size == prompt.entries.size) { "SYNC_RECOVERY_DRAFT_INVALID" }
            val completion = completionSources[row.eventUuid]?.singleOrNull()
            require(completion != null && completion.action == "upsert" &&
                completion.payload["activity_uuid"]?.jsonPrimitive?.content == row.activityUuid &&
                completion.payload["one_time"]?.jsonObject?.get("action")?.jsonPrimitive?.content == "complete" &&
                completion.operationId in submissions) { "SYNC_RECOVERY_DRAFT_SOURCE_INVALID" }
            val selected = if (row.state == "saved") selected(prompt).associateBy { it.operationId } else emptyMap()
            val observations = linkedMapOf<String, NextRecoveryRequestState>()
            prompt.entries.forEach { entry ->
                require(isContractName(entry.metricName, 100) && isContractName(entry.unit, 50)) { "SYNC_RECOVERY_DRAFT_INVALID" }
                require(reservedOperations.add(entry.operationId) && reservedObservations.add(entry.observationUuid)) {
                    "SYNC_RECOVERY_DRAFT_ID_REUSED"
                }
                if (entry.operationId in selected) {
                    val payload = SyncV2Mapper.metricObservation(log(prompt, entry, 0), entry.metricUuid).toString()
                    require(submissions[entry.operationId] == receipt(entry, payload)) { "SYNC_RECOVERY_DRAFT_RECEIPT_INVALID" }
                    observations[entry.operationId] = requireNotNull(states[NextRecoveryKey(NEXT_OPERATION, entry.operationId)])
                } else {
                    // All observations in a saved prompt commit together. Pending/dismissed
                    // prompts, and omitted blank entries, never acquired facts or original IDs.
                    require(entry.operationId !in operations && entry.operationId !in submissions &&
                        entry.observationUuid !in observationsInOrigins &&
                        dao.submissionForEntity("metric_observation", entry.observationUuid) == null &&
                        database.metricLogDao().getLogByUuid(entry.observationUuid) == null) { "SYNC_RECOVERY_DRAFT_RECEIPT_INVALID" }
                }
            }
            ReplicaMetricPromptEvidence(row, prompt.entries, completion.operationId, observations)
        }
    }

    suspend fun read(eventUuid: String): CompletionMetricPrompt = sessions.exclusive {
        val session = access(null, false)
        database.withTransaction { load(eventUuid, session) }
    }

    /** Persist even incomplete numeric text. Validation belongs to submit, not keystroke storage. */
    suspend fun updateDraft(
        snapshot: CompletionMetricPrompt,
        inputs: Map<String, CompletionMetricInput>
    ): CompletionMetricPrompt = sessions.exclusive {
        access(snapshot.session, true)
        database.withTransaction { withTrust(snapshot) { trust ->
            val checkpoint = requireProfile(snapshot)
            val current = editable(snapshot)
            if (!current.entries.map { it.metricUuid }.containsAll(inputs.keys)) fail(CompletionMetricPromptException.Reason.INVALID_INPUT)
            val entries = current.entries.map { entry -> inputs[entry.metricUuid]?.let {
                entry.copy(input = it.value, note = it.note)
            } ?: entry }
            val result = if (entries == current.entries) current else replaceDraft(current, entries, trust)
            check(requireProfile(snapshot) == checkpoint)
            result
        } }
    }

    /** Explicitly acknowledge changed units/precision before a later submission; retain input. */
    suspend fun refreshMetadata(snapshot: CompletionMetricPrompt): CompletionMetricPrompt = sessions.exclusive {
        access(snapshot.session, true)
        database.withTransaction { withTrust(snapshot) { trust ->
            val checkpoint = requireProfile(snapshot)
            val current = editable(snapshot)
            val result = replaceDraft(current, current.entries.map { entry ->
                val metric = target(current, entry, checkUnit = false)
                entry.copy(metricName = metric.name, unit = metric.unit, decimalPlaces = metric.decimalPlaces)
            }, trust)
            check(requireProfile(snapshot) == checkpoint)
            result
        } }
    }

    suspend fun dismiss(snapshot: CompletionMetricPrompt) = sessions.exclusive {
        access(snapshot.session, true)
        database.withTransaction { withTrust(snapshot) { trust ->
            val checkpoint = requireProfile(snapshot)
            val current = load(snapshot.row.eventUuid, snapshot.session)
            if (current.row.state == "dismissed" && current.row.revision == snapshot.row.revision) return@withTrust
            if (current.row.revision != snapshot.row.revision) fail(CompletionMetricPromptException.Reason.STALE_DRAFT)
            if (current.row.state != "pending") fail(CompletionMetricPromptException.Reason.CLOSED)
            val dismissed = current.row.copy(state = "dismissed")
            trust?.prompt(current.row, dismissed)
            check(dao.updatePrompt(dismissed) == 1)
            check(requireProfile(snapshot) == checkpoint)
        } }
    }

    suspend fun submit(snapshot: CompletionMetricPrompt): CompletionMetricSaved = sessions.exclusive {
        access(snapshot.session, true)
        // Freeze the observation instant separately, so a later fact/outbox failure keeps it
        // together with the user's already-persisted input and original identities.
        val prepared = database.withTransaction { withTrust(snapshot) { trust ->
            val checkpoint = requireProfile(snapshot)
            val current = load(snapshot.row.eventUuid, snapshot.session)
            if (current.row.revision != snapshot.row.revision) fail(CompletionMetricPromptException.Reason.STALE_DRAFT)
            if (current.row.state == "dismissed") fail(CompletionMetricPromptException.Reason.CLOSED)
            selected(current)
            if (current.row.state == "saved") return@withTrust current
            current.entries.filter { it.input.isNotBlank() }.forEach { target(current, it) }
            val result = if (current.row.recordedAtMillis != null) current else {
                val instant = now()
                val timezone = zone()
                requireValidTime(instant, timezone)
                val frozen = current.row.copy(recordedAtMillis = instant, timezone = timezone)
                trust?.prompt(current.row, frozen)
                check(dao.updatePrompt(frozen) == 1)
                decode(frozen, current.session)
            }
            check(requireProfile(snapshot) == checkpoint)
            result
        } }
        database.withTransaction { withTrust(snapshot) { trust ->
            val checkpoint = requireProfile(snapshot)
            val current = load(prepared.row.eventUuid, prepared.session)
            if (current.row.copy(state = prepared.row.state) != prepared.row) fail(CompletionMetricPromptException.Reason.STALE_DRAFT)
            if (current.row.state == "dismissed") fail(CompletionMetricPromptException.Reason.CLOSED)
            val entries = selected(current)
            if (current.row.state == "saved") {
                entries.forEach { entry ->
                    val payload = SyncV2Mapper.metricObservation(log(current, entry, 0), entry.metricUuid).toString()
                    if (dao.submission(entry.operationId) != receipt(entry, payload)) fail(CompletionMetricPromptException.Reason.CORRUPT)
                    verifyProfileOrigin(snapshot, entry, payload)
                }
                check(requireProfile(snapshot) == checkpoint)
                return@withTrust CompletionMetricSaved(entries.map { it.observationUuid }, true)
            }
            val rows = entries.map { entry ->
                val metric = target(current, entry)
                if (database.metricLogDao().getLogByUuid(entry.observationUuid) != null ||
                    outbox.getState("metric_observation", entry.observationUuid) != null ||
                    outbox.getByOperationId(entry.operationId) != null || dao.submission(entry.operationId) != null ||
                    database.nextRequestDao().origin(NEXT_OPERATION, entry.operationId) != null ||
                    database.nextRequestDao().transmission(NEXT_OPERATION, entry.operationId) != null ||
                    database.nextRequestDao().acceptance(NEXT_OPERATION, entry.operationId) != null ||
                    dao.submissionForEntity("metric_observation", entry.observationUuid) != null
                ) fail(CompletionMetricPromptException.Reason.CORRUPT)
                val log = log(current, entry, metric.id)
                val payload = SyncV2Mapper.metricObservation(log, metric.uuid)
                Triple(entry, log, payload.toString())
            }
            val sql = database.openHelper.writableDatabase
            val enabled = sql.query("SELECT suppressOutbox FROM sync_control WHERE id=1").use {
                it.moveToFirst() && it.getInt(0) == 0
            }
            if (!enabled) fail(CompletionMetricPromptException.Reason.CORRUPT)
            trust?.prepareMetrics(rows.size)
            trust?.suppression()
            sql.execSQL("UPDATE sync_control SET suppressOutbox=1 WHERE id=1")
            rows.forEachIndexed { index, (_, log, _) ->
                trust?.metric(index, log)
                val id = database.metricLogDao().insertForSync(log)
                trust?.allocatedMetric(index, id)
            }
            sql.execSQL("UPDATE sync_control SET suppressOutbox=0 WHERE id=1")
            val captured = mutableListOf<Pair<NextRequestOriginEntity, String>>()
            rows.forEachIndexed { index, (entry, _, payload) ->
                val queued = SyncOutboxEntity(operationId = entry.operationId, recordType = "metric_log",
                    entityUuid = entry.observationUuid, wireEntityUuid = entry.observationUuid,
                    action = "upsert", referenceUuid = entry.metricUuid, payloadJson = payload,
                    createdAt = requireNotNull(current.row.recordedAtMillis))
                trust?.outbox(index, queued)
                val queuedId = outbox.insert(queued)
                trust?.allocatedOutbox(index, queuedId)
                val submission = receipt(entry, payload)
                dao.insertSubmission(submission)
                trust?.submission(submission)
                val operation = SyncV2Operation(entry.operationId, "metric_observation", entry.observationUuid,
                    "upsert", payload = Json.parseToJsonElement(payload) as JsonObject)
                validateNextSyncOperation(operation)
                val source = snapshot.rounds?.let { NextRoundOperationIntent(1, operation,
                    ChallengeSourceContext(operation.operationId, null), requireNotNull(it.access.deviceId)) }
                val bytes = if (source == null) encodeSyncRequest(SyncV2Operation.serializer(), operation)
                    else encodeSyncRequest(NextRoundOperationIntent.serializer(), source)
                decodeNextOperationIntent(bytes.toString(Charsets.UTF_8))
                if (source == null) {
                    val envelope = encodeSyncRequest(NextSyncPushRequest.serializer(), NextSyncPushRequest(
                        "00000000-0000-4000-8000-000000000000", listOf(operation)))
                    decodeFrozenSyncRequest(envelope, NextSyncPushRequest.serializer())
                } else {
                    val envelope = encodeSyncRequest(RoundSyncPushRequest.serializer(), RoundSyncPushRequest(1,
                        source.capturedDeviceId, listOf(operation), listOf(source.context)))
                    decodeFrozenSyncRequest(envelope, RoundSyncPushRequest.serializer())
                }
                val queue = requireNotNull(outbox.getByOperationId(entry.operationId))
                val hash = requireNotNull(NextRequestSql.rowHash(sql, "sync_outbox", "id=?", arrayOf(queue.id)))
                val origin = NextRequestOriginEntity(NEXT_OPERATION, entry.operationId, queue.id, 5,
                    current.session.authentication.userId, current.session.serverInstanceId, current.session.syncEpoch,
                    hash, bytes.toString(Charsets.UTF_8))
                database.nextRequestDao().insertOrigin(origin)
                trust?.origin(origin)
                captured += origin to requireNotNull(NextRequestSql.rowHash(sql, "next_request_origins",
                    "kind=? AND requestId=?", arrayOf(NEXT_OPERATION, entry.operationId)))
                check(database.nextRequestDao().origin(NEXT_OPERATION, entry.operationId) == origin &&
                    NextRequestSql.rowHash(sql, "sync_outbox", "id=?", arrayOf(queue.id)) == hash &&
                    dao.submission(entry.operationId) == receipt(entry, payload))
            }
            val saved = current.row.copy(state = "saved")
            trust?.prompt(current.row, saved)
            check(dao.updatePrompt(saved) == 1)
            for ((entry, log, payload) in rows) {
                val actual = requireNotNull(database.metricLogDao().getLogByUuid(entry.observationUuid))
                check(actual.id > 0 && actual.copy(id = 0) == log &&
                    dao.submission(entry.operationId) == receipt(entry, payload)) { "METRIC_PROMPT_FACT_CHANGED" }
            }
            check(dao.prompt(current.row.eventUuid) == saved) { "METRIC_PROMPT_DRAFT_CHANGED" }
            for ((origin, hash) in captured) check(database.nextRequestDao().origin(NEXT_OPERATION, origin.requestId) == origin &&
                NextRequestSql.rowHash(sql, "next_request_origins", "kind=? AND requestId=?", arrayOf(NEXT_OPERATION, origin.requestId)) == hash &&
                NextRequestSql.rowHash(sql, "sync_outbox", "id=?", arrayOf(origin.queueId)) == origin.sourceHash)
            check(requireProfile(snapshot) == checkpoint)
            NextRequestSql.requireOutboxEnabled(sql)
            access(current.session, true)
            CompletionMetricSaved(entries.map { it.observationUuid }, false)
        } }
    }

    /** Each original prompt transaction owns a separate capture. In particular the frozen
     * instant's committed first transaction is never merged with metric persistence/retry.
     * No optional cold qualification or authority is created by a draft or readonly replay.
     */
    private suspend fun <T> withTrust(snapshot: CompletionMetricPrompt,
        block: suspend (OncePromptTrust?) -> T): T {
        check(database.inTransaction())
        val kernel = CountTrustKernel(database, tokens, sessions)
        val access = tokens.localCoreWriteAccess()?.takeIf { it.session == snapshot.session }
        return kernel.withOnceCapture(access) { capture ->
            val update = OncePromptTrust.create(database, capture)
            val result = block(update)
            kernel.finishOnce(capture, update?.freeze())
            result
        }
    }

    /** Prompt authority comes from its displayed profile, not a later submit or an icon. */
    private suspend fun requireProfile(snapshot: CompletionMetricPrompt): Pair<NextSyncStateEntity, ChallengeMetadata>? {
        check(database.inTransaction())
        val actual = producer.captureDisplayedRoundsInTransaction()
        check((snapshot.rounds == null) == (actual == null) && snapshot.rounds?.access == actual?.access) {
            "METRIC_PROMPT_PROFILE_CHANGED"
        }
        return snapshot.rounds?.let { NextChallengeStore(database).activeInTransaction(it.access) }
    }

    private suspend fun verifyProfileOrigin(snapshot: CompletionMetricPrompt, entry: CompletionMetricDraft, payload: String) {
        val scope = snapshot.rounds ?: return
        val sql = database.openHelper.writableDatabase
        requireNotNull(NextRequestSql.rowHash(sql, "next_request_origins", "kind=? AND requestId=?", arrayOf(NEXT_OPERATION, entry.operationId)))
        val original = requireNotNull(database.nextRequestDao().origin(NEXT_OPERATION, entry.operationId))
        val operation = SyncV2Operation(entry.operationId, "metric_observation", entry.observationUuid,
            "upsert", payload = Json.parseToJsonElement(payload) as JsonObject)
        check(original.protocol == 5 && original.accountId == snapshot.session.authentication.userId &&
            original.serverInstanceId == snapshot.session.serverInstanceId && original.syncEpoch == snapshot.session.syncEpoch &&
            roundOperationIntent(original.intentJson) == NextRoundOperationIntent(1, operation,
                ChallengeSourceContext(entry.operationId, null), requireNotNull(scope.access.deviceId))) { "METRIC_PROMPT_SOURCE_CHANGED" }
    }

    private suspend fun access(expected: LocalDataSession?, write: Boolean): LocalDataSession {
        val access = tokens.localFactAccess()
        if (access == null || (expected != null && expected != access.session)) {
            throw OneTimeLocalException(OneTimeLocalException.Reason.STALE_SESSION)
        }
        if (write && !access.canAppend) throw OneTimeLocalException(OneTimeLocalException.Reason.FACTS_DENIED)
        return access.session
    }

    private suspend fun load(eventUuid: String, session: LocalDataSession): CompletionMetricPrompt {
        require(isContractUuid(eventUuid))
        return decode(dao.prompt(eventUuid) ?: fail(CompletionMetricPromptException.Reason.MISSING), session)
    }

    private suspend fun editable(snapshot: CompletionMetricPrompt): CompletionMetricPrompt {
        val current = load(snapshot.row.eventUuid, snapshot.session)
        if (current.row.revision != snapshot.row.revision) fail(CompletionMetricPromptException.Reason.STALE_DRAFT)
        if (current.row.state != "pending") fail(CompletionMetricPromptException.Reason.CLOSED)
        if (current.row.revision == Long.MAX_VALUE) fail(CompletionMetricPromptException.Reason.CORRUPT)
        return current
    }

    private suspend fun replaceDraft(current: CompletionMetricPrompt, entries: List<CompletionMetricDraft>,
        trust: OncePromptTrust?): CompletionMetricPrompt {
        val updated = current.row.copy(revision = current.row.revision + 1, entriesJson = json.encodeToString(entries),
            recordedAtMillis = null, timezone = null)
        trust?.prompt(current.row, updated)
        check(dao.updatePrompt(updated) == 1)
        return decode(updated, current.session)
    }

    private suspend fun decode(row: CompletionMetricPromptEntity, session: LocalDataSession): CompletionMetricPrompt {
        val decoded = decodeContents(row, session)
        // Do not wrap cancellation/authentication/profile failures as draft decoding errors.
        return decoded.copy(rounds = producer.captureDisplayedRoundsInTransaction())
    }

    private fun decodeContents(row: CompletionMetricPromptEntity, session: LocalDataSession): CompletionMetricPrompt =
        try {
            require(isContractUuid(row.eventUuid) && isContractUuid(row.activityUuid))
            require(row.state in setOf("pending", "saved", "dismissed") && row.revision >= 0)
            require((row.recordedAtMillis == null) == (row.timezone == null))
            if (row.recordedAtMillis != null) requireValidTime(row.recordedAtMillis, requireNotNull(row.timezone))
            if (row.state == "saved") require(row.recordedAtMillis != null)
            val entries = json.decodeFromString<List<CompletionMetricDraft>>(row.entriesJson)
            require(entries.isNotEmpty())
            require(entries.map { it.metricUuid }.distinct().size == entries.size)
            require(entries.map { it.operationId }.distinct().size == entries.size)
            require(entries.map { it.observationUuid }.distinct().size == entries.size)
            entries.forEach { require(listOf(it.linkUuid, it.metricUuid, it.operationId, it.observationUuid).all(::isContractUuid)) }
            CompletionMetricPrompt(row, entries, session)
        } catch (_: IllegalArgumentException) { fail(CompletionMetricPromptException.Reason.CORRUPT) }

    private fun selected(prompt: CompletionMetricPrompt): List<CompletionMetricDraft> {
        val entries = prompt.entries.filter { it.input.isNotBlank() }
        // Saved entries rebuild original receipts during retry and replica recovery.
        val saved = prompt.row.state == "saved"
        if (entries.isEmpty() || entries.any {
                val value = if (saved) NumericInputUtils.parseFiniteDouble(it.input) else MetricWriteRules.parse(it.input)
                val validUnit = if (saved) it.unit.codePointCount(0, it.unit.length) in 1..50 else isContractName(it.unit, 50)
                value == null || it.note.codePointCount(0, it.note.length) > 1000 || !validUnit
            }) {
            fail(CompletionMetricPromptException.Reason.INVALID_INPUT)
        }
        return entries
    }

    private suspend fun target(prompt: CompletionMetricPrompt, entry: CompletionMetricDraft, checkUnit: Boolean = true): MetricEntity {
        val habit = database.habitDao().getHabitByUuid(prompt.row.activityUuid)
        val completion = database.completionDao().getCompletionByUuid(prompt.row.eventUuid)
        val metric = database.metricDao().getMetricByUuid(entry.metricUuid)
        val link = database.habitMetricLinkDao().getLinkByUuid(entry.linkUuid)
        if (habit == null || completion?.habitId != habit.id || completion.habitUuid != habit.uuid ||
            completion.oneTimeAction != "complete" || metric == null || link == null || !link.isActive ||
            link.habitId != habit.id || link.metricId != metric.id || link.habitUuid != habit.uuid || link.metricUuid != metric.uuid ||
            database.metricDao().hasPendingNextDeletion(metric.uuid) ||
            NextMetricDeletionStore(database).hasExplicitLinkDeletion(link.uuid) ||
            outbox.getState("plan_node", habit.uuid)?.deleted == true ||
            outbox.getState("metric", metric.uuid)?.deleted == true || outbox.getState("activity_metric_link", link.uuid)?.deleted == true
        ) fail(CompletionMetricPromptException.Reason.TARGET_MISSING)
        if (checkUnit && (metric.unit != entry.unit || metric.decimalPlaces != entry.decimalPlaces)) {
            fail(CompletionMetricPromptException.Reason.METRIC_CHANGED)
        }
        return metric
    }

    private fun log(prompt: CompletionMetricPrompt, entry: CompletionMetricDraft, metricId: Long): MetricLogEntity =
        MetricLogEntity(metricId = metricId, uuid = entry.observationUuid,
            date = requireNotNull(prompt.row.recordedAtMillis), value = requireNotNull(NumericInputUtils.parseFiniteDouble(entry.input)),
            unit = entry.unit, note = entry.note, recordedTimezone = requireNotNull(prompt.row.timezone),
            createdAt = requireNotNull(prompt.row.recordedAtMillis), updatedAt = requireNotNull(prompt.row.recordedAtMillis))

    private fun receipt(entry: CompletionMetricDraft, payload: String) = LocalFactSubmissionEntity(
        entry.operationId, "metric_observation", entry.observationUuid, entry.metricUuid, payload)

    private fun fail(reason: CompletionMetricPromptException.Reason): Nothing = throw CompletionMetricPromptException(reason)

    companion object {
        private val json = Json { encodeDefaults = true }

        private fun requireValidTime(millis: Long, timezone: String) {
            require(timezone in ZoneId.getAvailableZoneIds())
            require(Instant.ofEpochMilli(millis).atZone(ZoneId.of("UTC")).year in 1..9999)
            require(Instant.ofEpochMilli(millis).atZone(ZoneId.of(timezone)).year in 1..9999)
        }

        /** Called only inside the completion transaction, after its fact/outbox were inserted. */
        suspend fun createInTransaction(database: HabitDatabase, habit: HabitEntity,
            eventUuid: String): CompletionMetricPromptEntity? {
            check(database.inTransaction())
            val entries = database.habitMetricLinkDao().getVisibleLinksForHabit(habit.id)
                .filter { it.isActive && it.promptOnComplete }.map { link ->
                    val metric = checkNotNull(database.metricDao().getVisibleMetricById(link.metricId))
                    check(link.habitUuid == habit.uuid && link.metricUuid == metric.uuid)
                    check(listOf(link.uuid, metric.uuid).all(::isContractUuid))
                    CompletionMetricDraft(link.uuid, metric.uuid, metric.name, metric.unit, metric.decimalPlaces,
                        UUID.randomUUID().toString(), UUID.randomUUID().toString())
                }
            if (entries.isEmpty()) return null
            val created = CompletionMetricPromptEntity(eventUuid = eventUuid, activityUuid = habit.uuid,
                entriesJson = json.encodeToString(entries))
            database.completionFollowUpDao().insertPrompt(created)
            return created
        }
    }
}
