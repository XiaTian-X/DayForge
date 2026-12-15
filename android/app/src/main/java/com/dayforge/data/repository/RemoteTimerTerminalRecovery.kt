package com.dayforge.data.repository

import com.dayforge.data.api.dto.ChallengeMetadata
import com.dayforge.data.api.dto.SyncV2Change
import com.dayforge.data.local.HabitDatabase
import com.dayforge.data.local.LocalSyncAccess
import com.dayforge.data.local.RemoteTimerTerminalStorage
import com.dayforge.data.local.TokenManager
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.*

/** A deleted parent can remove the visible log while its original timer history remains auditable. */
internal class RemoteTimerTerminalRecovery(private val db: HabitDatabase, private val tokens: TokenManager) {
    suspend fun auditDetached(access: LocalSyncAccess, scope: ReplicaFactRecoveryReadScope, tables: JsonObject,
        shadows: Map<ReplicaRecordKey, SyncV2Change>, auditedHabits: Set<String>, reverts: Set<Pair<String, String>>) {
        check(db.inTransaction())
        fun JsonObject.text(column: String) = getValue(column).jsonObject.getValue("value").jsonPrimitive.content
        val archived = linkedSetOf<String>()
        for (chunk in tables.getValue("remote_timer_terminals").jsonArray) {
            if (chunk.jsonObject.text("habitUuid") !in auditedHabits) archived.add(chunk.jsonObject.text("sessionUuid"))
        }
        val facts = shadows.values.filter { it.entityType == "activity_event" && it.operation == "upsert" &&
            it.payload["event_type"] == JsonPrimitive("duration_session") &&
            it.payload.getValue("activity_uuid").jsonPrimitive.content !in auditedHabits
        }.associateBy { it.entityUuid }
        require(archived.all { it in facts }) { "TIMER_REMOTE_TERMINAL_FACT_MISSING" }
        if (facts.isEmpty()) return
        val required = linkedSetOf<String>()
        for (raw in tables.getValue("next_request_origins").jsonArray) {
            currentCoroutineContext().ensureActive()
            if (raw.jsonObject.text("kind") != NEXT_TIMER) continue
            val start = decodeNextTimerIntent(raw.jsonObject.text("intentJson"))
            val fact = facts[start.command.sessionId] ?: continue
            if (start.command.commandType == "start" && start.capturedDeviceId != null &&
                fact.payload["source_device_id"] != JsonPrimitive(start.capturedDeviceId)) required += fact.entityUuid
        }
        check(archived == required) { "TIMER_REMOTE_TERMINAL_MEMBERS_CHANGED" }
        if (archived.isEmpty()) return
        val rounds = requireNotNull(scope.borrow(db, tokens).second)
        check(rounds.access == access)
        val metadata = Json.decodeFromString<ChallengeMetadata>(rounds.metadataJson)
        val storage = RemoteTimerTerminalStorage(db)
        val store = RemoteTimerTerminalStore(db, tokens)
        for (id in archived) {
            currentCoroutineContext().ensureActive()
            val row = requireNotNull(storage.read(id))
            if (shadows[ReplicaRecordKey("plan_node", row.habitUuid)]?.operation != "delete") {
                check(row.habitUuid to id in reverts) { "TIMER_REMOTE_TERMINAL_PROJECTION_MISSING" }
                val revert = shadows.values.single { it.entityType == "activity_event" && it.operation == "upsert" &&
                    it.payload["event_type"] == JsonPrimitive("revert") && it.payload["activity_uuid"] == JsonPrimitive(row.habitUuid) &&
                    it.payload["reverts_event_uuid"] == JsonPrimitive(id) }
                NextCommonFactMapper.validateOrdinaryFactSnapshot(revert)
                check(metadata.requireBirth("activity_event", revert.entityUuid, row.habitUuid).head ==
                    metadata.requireBirth("activity_event", id, row.habitUuid).head) { "TIMER_REMOTE_TERMINAL_REVERT_ROUND" }
            }
            store.audit(access, row, null, facts.getValue(id), metadata)
        }
    }
}
