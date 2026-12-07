package com.dayforge.data.repository

import com.dayforge.data.api.NextSyncHttp
import com.dayforge.data.api.dto.ChallengeCheckpoint
import com.dayforge.data.appearance.MaterialSocketServer
import com.dayforge.domain.model.ChallengeRoundRecord
import com.dayforge.domain.model.initialChallengeRoundHead
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.serialization.json.*
import org.junit.Assert.*

/** A deletion peer retains the submitted bytes, committed versions and round history across client reopens. */
abstract class NextDeletionRoundFixture internal constructor() : NextObjectEditorFixture() {
    private val canonical = mutableMapOf<String, JsonObject>()
    private val receipts = mutableMapOf<String, Pair<ByteArray, MaterialSocketServer.Reply>>()

    internal suspend fun deletionChannel(dropNextDelete: AtomicBoolean? = null): Pair<NextSyncHttp, MaterialSocketServer> {
        val peer = channel { input ->
            if (input.path == "/api/v2/system/identity") reply(input) else {
                check(input.path == "/api/v2/sync/rounds/push")
                val operation = wireOperation(input)
                val response = receive(input, operation)
                if (operation["action"] == JsonPrimitive("delete") && dropNextDelete?.compareAndSet(true, false) == true) null
                else response
            }
        }
        establishFixtureRounds(peer.first)
        fun baseline(id: String, payload: JsonObject) {
            canonical[id] = JsonObject(payload + mapOf("public_id" to JsonPrimitive(id), "revision" to JsonPrimitive(1),
                "created_at" to JsonPrimitive(time), "updated_at" to JsonPrimitive(time), "deleted_at" to JsonNull))
        }
        listOf(habit, timerHabit).forEach { baseline(it.uuid, NextStructureMapper.writePlan(it)) }
        baseline(metric.uuid, NextStructureMapper.writeMetric(metric))
        return peer
    }

    private fun receive(input: MaterialSocketServer.Input, op: JsonObject): MaterialSocketServer.Reply {
        val id = op.getValue("operation_id").jsonPrimitive.content
        receipts[id]?.let { (sent, result) -> assertArrayEquals(sent, input.body); return result }
        val uuid = op.getValue("entity_uuid").jsonPrimitive.content
        val type = op.getValue("entity_type").jsonPrimitive.content
        val old = canonical[uuid]
        val revision = Math.addExact(old?.getValue("revision")?.jsonPrimitive?.long ?: 0L, 1L)
        val response = if (op.getValue("action") == JsonPrimitive("delete")) {
            val original = requireNotNull(old) { "Delete requires an existing authoritative entity" }
            assertEquals(original.getValue("revision"), op.getValue("base_revision"))
            val deleted = JsonPrimitive("2026-10-07T00:00:00Z")
            val body = JsonObject(original + mapOf("revision" to JsonPrimitive(revision),
                "updated_at" to deleted, "deleted_at" to deleted))
            canonical[uuid] = body
            val result = buildJsonObject {
                put("operation_id", id); put("entity_type", type); put("entity_uuid", uuid)
                put("status", "applied"); put("revision", revision); put("entity", body)
            }
            withFixtureRoundMetadata(MaterialSocketServer.Reply(buildJsonObject {
                put("results", JsonArray(listOf(result)))
            }.toString().toByteArray()))
        } else fixtureRoundSuccessReply(input, revision) { changed ->
            val body = old?.let { JsonObject(changed + ("created_at" to it.getValue("created_at"))) } ?: changed
            val activity = body["activity"] as? JsonObject
            if (type == "plan_node" && old == null && activity?.get("completion_policy") == JsonPrimitive("recurring")) {
                val head = initialChallengeRoundHead(uuid)
                val current = requireNotNull(fixtureRoundMetadata)
                val checkpoint = ChallengeCheckpoint(head, listOf(ChallengeRoundRecord(head, null, null, null)))
                fixtureRoundMetadata = current.copy(checkpoints = current.checkpoints + checkpoint)
            }
            val once = body["one_time"] as? JsonObject
            val value = if (type == "activity_event" && once != null) JsonObject(body + ("one_time_state_after" to buildJsonObject {
                put("version", once.getValue("expected_version").jsonPrimitive.int + 1)
                put("head_event_uuid", once.getValue("event_uuid"))
                put("completion_event_uuid", if (once.getValue("action") == JsonPrimitive("complete")) once.getValue("event_uuid") else JsonNull)
            })) else body
            canonical[uuid] = value
            value
        }
        receipts[id] = input.body.copyOf() to response
        return response
    }
}
