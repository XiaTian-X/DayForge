package com.dayforge.data.repository

import com.dayforge.data.api.NextSyncHttp
import com.dayforge.data.api.dto.*
import com.dayforge.data.appearance.MaterialSocketServer
import com.dayforge.domain.model.ChallengeRoundRecord
import com.dayforge.domain.model.initialChallengeRoundHead
import java.time.Instant
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*
import org.junit.Assert.*

/** Runs the production first-release bootstrap and first pull against an empty TLS peer.
 * Thereafter the peer accepts versioned structure upserts for the configuration fixtures. */
internal suspend fun NextCoreRequestFixture.openConfigStructurePeer(): Pair<NextSyncHttp, MaterialSocketServer> {
    val authority = access()
    val account = authority.session.authentication.userId
    val device = requireNotNull(authority.deviceId)
    val authorization = "Bearer " + requireNotNull(tokens.syncAuthenticationSnapshot(authority)).accessToken
    val snapshots = mutableMapOf<Triple<String, String, String>, NextSyncOperationResult>()
    val receipts = mutableMapOf<String, Pair<ByteArray, NextSyncOperationResult>>()
    val checkpoints = mutableMapOf<String, ChallengeCheckpoint>()

    fun authorize(input: MaterialSocketServer.Input) {
        // Do not put either credential in assertion messages or equality diagnostics.
        check(input.headers["authorization"] == authorization) { "Configuration peer rejected credentials" }
        assertEquals("5", input.headers["x-dayforge-protocol"])
        assertEquals(authority.session.serverInstanceId, input.headers["x-dayforge-server-instance"])
        assertEquals(authority.session.syncEpoch, input.headers["x-dayforge-sync-epoch"])
    }

    fun requireEmptyRead(input: MaterialSocketServer.Input, vararg pagination: String) {
        assertEquals("GET", input.method)
        assertTrue(input.body.isEmpty())
        val query = input.target.substringAfter('?', "").split('&')
        assertEquals((listOf("device_id=$device", "challenge_contract=1") + pagination).sorted(), query.sorted())
        check(snapshots.isEmpty())
    }

    fun acceptedEntity(type: String, uuid: String): JsonObject =
        requireNotNull(snapshots[Triple(account, type, uuid)]?.entity) { "Configuration dependency was never accepted" }

    fun requireDependencies(op: SyncV2Operation, old: JsonObject?) {
        val body = op.payload
        when (op.entityType) {
            "plan_node" -> {
                val kind = body.getValue("node_kind")
                assertTrue(kind == JsonPrimitive("goal") || kind == JsonPrimitive("activity"))
                old?.let { assertEquals(it.getValue("node_kind"), kind) }
                val parent = body.getValue("parent_uuid")
                if (parent != JsonNull) {
                    assertEquals(JsonPrimitive("activity"), kind)
                    assertNotEquals(op.entityUuid, parent.jsonPrimitive.content)
                    val goal = acceptedEntity("plan_node", parent.jsonPrimitive.content)
                    assertEquals(JsonPrimitive("goal"), goal.getValue("node_kind"))
                    assertEquals(JsonNull, goal.getValue("parent_uuid"))
                }
            }
            "activity_metric_link" -> {
                val activity = acceptedEntity("plan_node", body.getValue("activity_uuid").jsonPrimitive.content)
                assertEquals(JsonPrimitive("activity"), activity.getValue("node_kind"))
                acceptedEntity("metric", body.getValue("metric_uuid").jsonPrimitive.content)
            }
        }
    }

    fun push(input: MaterialSocketServer.Input): MaterialSocketServer.Reply {
        assertEquals("POST", input.method)
        assertEquals(input.path, input.target)
        val request = Json.decodeFromString<RoundSyncPushRequest>(input.body.toString(Charsets.UTF_8))
        val op = request.operations.single()
        assertEquals(device, request.deviceId)
        assertTrue(op.entityType in setOf("plan_node", "metric", "activity_metric_link"))
        assertEquals("upsert", op.action)
        validateNextSyncOperation(op)
        val activity = op.payload["activity"] as? JsonObject
        val head = if (op.entityType == "plan_node" && activity?.get("completion_policy") == JsonPrimitive("recurring"))
            initialChallengeRoundHead(op.entityUuid) else null
        assertEquals(ChallengeSourceContext(op.operationId, head), request.contexts.single())
        val prior = receipts[op.operationId]
        val result = if (prior != null) {
            assertArrayEquals(prior.first, input.body)
            prior.second.copy(status = "already_applied")
        } else {
            val key = Triple(account, op.entityType, op.entityUuid)
            val old = snapshots[key]
            assertEquals(old?.revision, op.baseRevision)
            requireDependencies(op, old?.entity)
            val revision = Math.addExact(old?.revision ?: 0L, 1L)
            val reply = successReply(input, revision) { entity ->
                val created = old?.entity?.getValue("created_at") ?: entity.getValue("created_at")
                if (op.entityType == "plan_node") {
                    val updated = if (old == null) created else {
                        val previous = requireNotNull(old.entity).getValue("updated_at")
                        listOf(created, previous, entity.getValue("updated_at")).maxBy { Instant.parse(it.jsonPrimitive.content) }
                    }
                    JsonObject(entity + mapOf("created_at" to created, "updated_at" to updated))
                } else JsonObject(entity + ("created_at" to created))
            }
            val accepted = Json.decodeFromString<NextSyncPushResponse>(reply.bytes.toString(Charsets.UTF_8)).results.single()
            val snapshot = requireNotNull(accepted.entity)
            assertEquals("applied", accepted.status)
            assertEquals(op.operationId, accepted.operationId)
            assertEquals(op.entityType, accepted.entityType)
            assertEquals(op.entityUuid, accepted.entityUuid)
            assertEquals(revision, requireNotNull(accepted.revision))
            assertEquals(JsonPrimitive(op.entityUuid), snapshot.getValue("public_id"))
            assertEquals(JsonPrimitive(revision), snapshot.getValue("revision"))
            assertEquals(JsonNull, snapshot.getValue("deleted_at"))
            if (head != null && old == null) {
                val record = ChallengeRoundRecord(head, null, null, null)
                checkpoints[op.entityUuid] = ChallengeCheckpoint(head, listOf(record))
            }
            snapshots[key] = accepted
            receipts[op.operationId] = input.body.copyOf() to accepted
            accepted
        }
        val response = RoundSyncPushResponse(listOf(result), 1, checkpoints.values.toList(), emptyList())
        return MaterialSocketServer.Reply(Json.encodeToString(response).toByteArray())
    }

    val peer = channel { input ->
        if (input.path != "/api/v2/system/identity") authorize(input)
        when (input.path) {
            "/api/v2/system/identity" -> {
                assertEquals("GET", input.method)
                assertEquals(input.path, input.target)
                check("authorization" !in input.headers) { "Public discovery disclosed credentials" }
                reply(input)
            }
            "/api/v2/sync/rounds/bootstrap" -> {
                requireEmptyRead(input)
                MaterialSocketServer.Reply(Json.encodeToString(
                    RoundSyncBootstrapResponse(emptyList(), 0, time, emptyList(), 1, emptyList(), emptyList())
                ).toByteArray())
            }
            "/api/v2/sync/rounds/changes" -> {
                requireEmptyRead(input, "cursor=0", "limit=500")
                MaterialSocketServer.Reply(Json.encodeToString(
                    RoundSyncPullResponse(emptyList(), 0, false, time, 1, emptyList(), emptyList())
                ).toByteArray())
            }
            "/api/v2/sync/rounds/push" -> push(input)
            else -> error("Unexpected configuration fixture request")
        }
    }
    val checkpoint = NextSyncRuntime(db, tokens, sessions, peer.first, preferences).refreshChallengeCache()
    assertEquals(1, checkpoint.challengeContract)
    assertEquals(0L, checkpoint.cursor)
    assertEquals(listOf("/api/v2/sync/rounds/bootstrap", "/api/v2/sync/rounds/changes"),
        peer.second.requests.filter { it.path != "/api/v2/system/identity" }.map { it.path })
    return peer
}
