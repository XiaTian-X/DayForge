package com.dayforge.data.repository

import com.dayforge.data.api.dto.SyncV2Change
import com.dayforge.data.local.HabitDatabase
import com.dayforge.data.local.entity.HabitEntity
import com.dayforge.domain.model.ChallengeRoundHead
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** A smaller projection alone cannot revoke a keepsake. Require original events and a
 * same-round revert for every absent fact, covering both accepted and still-local rows.
 */
internal class CompanionAlbumCoverage(private val db: HabitDatabase, private val rounds: NextRoundWriteScope) {
    private val pending = NextOriginalRequestProofStore(db)

    suspend fun explainsCorrection(current: HabitEntity, head: ChallengeRoundHead, effective: Set<String>,
        timer: Boolean): Boolean {
        val accepted = rounds.completionRounds.eventIds(head)
        val events = mutableSetOf<String>()
        val reverted = mutableSetOf<String>()
        for (id in accepted) {
            currentCoroutineContext().ensureActive()
            if (id in effective) {
                events += id // Already fully audited and mapped by the activity's history reader.
                continue
            }
            val state = db.syncOutboxDao().getState("activity_event", id) ?: return false
            val json = state.payloadJson ?: return false
            if (state.deleted || state.payloadHash != syncPayloadHash(json)) return false
            val body = Json.parseToJsonElement(json).jsonObject
            val change = SyncV2Change(0, "activity_event", id, "upsert", state.revision, body,
                body.getValue("updated_at").jsonPrimitive.content)
            when (body.getValue("event_type").jsonPrimitive.content) {
                "revert" -> reverted += NextCommonFactMapper.revert(change, current)
                "duration_session" -> if (timer) {
                    NextCommonFactMapper.duration(change, current)
                    events += id
                }
                else -> if (!timer) {
                    NextCommonFactMapper.completion(change, current)
                    events += id
                }
            }
        }
        // A local undo is an immutable activity_event even when its target is already gone.
        // The SQL probe selects candidates only; use the actual local queue/journal proof.
        db.openHelper.writableDatabase.query(
            """SELECT kind, requestId FROM next_request_origins
               WHERE kind IN (?, ?) AND instr(intentJson, ?) > 0
               AND (kind=? OR instr(intentJson, '"activity_event"')>0)""",
            arrayOf(NEXT_OPERATION, NEXT_TIMER, head.roundUuid, NEXT_TIMER)).use { cursor ->
            while (cursor.moveToNext()) {
                currentCoroutineContext().ensureActive()
                val kind = cursor.getString(0)
                val id = cursor.getString(1)
                val row = requireNotNull(db.nextRequestDao().origin(kind, id))
                if (kind == NEXT_TIMER) {
                    if (!timer) continue
                    val source = roundTimerIntent(row.intentJson) ?: continue
                    val stop = source.timer.command
                    if (source.context.head != head || stop.commandType != "stop" || stop.sessionId in accepted) continue
                    events += stop.sessionId
                } else {
                    val source = roundOperationIntent(row.intentJson) ?: continue
                    val operation = source.operation
                    if (source.context.head != head || operation.entityType != "activity_event" ||
                        operation.entityUuid in accepted) continue
                    check(operation.payload["activity_uuid"] == JsonPrimitive(current.uuid))
                    if (operation.payload["event_type"] == JsonPrimitive("revert")) {
                        reverted += operation.payload.getValue("reverts_event_uuid").jsonPrimitive.content
                    } else if (!timer) events += operation.entityUuid
                }
                if (pending.pending(rounds.access, kind, id).state == NextRecoveryRequestState.PERMANENT_REJECTION)
                    return false
            }
        }
        return reverted.any { it in events } && events - reverted == effective
    }
}
