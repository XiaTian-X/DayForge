package com.dayforge.data.repository

import com.dayforge.data.local.entity.HabitMetricLinkEntity
import com.dayforge.data.api.NextSyncHttp
import com.dayforge.data.appearance.MaterialSocketServer
import com.dayforge.data.api.dto.ChallengeBirth
import com.dayforge.data.api.dto.RoundSyncPushRequest
import com.dayforge.data.api.dto.RoundTimerCommandBatchRequest
import com.dayforge.data.api.dto.TimerCommandResult
import com.dayforge.data.api.dto.TimerSessionResponse
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*
import com.dayforge.data.api.dto.ChallengeCheckpoint
import com.dayforge.data.api.dto.ChallengeMetadata
import com.dayforge.domain.model.ChallengeRoundRecord
import com.dayforge.domain.model.OneTimeProjection
import com.dayforge.data.api.dto.RoundSyncBootstrapResponse
import com.dayforge.data.api.dto.SyncV2Change
import com.dayforge.domain.model.OneTimeState
import com.dayforge.domain.model.initialChallengeRoundHead
import com.dayforge.domain.model.isContractUuid
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue

/** ACK tests freeze their first source only after the registered replica has an active round. */
internal suspend fun NextCoreRequestFixture.startFixtureRounds() {
    register()
    establishFixtureRounds(channel().first, cursor = 0)
}

/** Formal empty-history baseline for the actual fixture objects. Setup uses the real Room merger. */
internal suspend fun NextCoreRequestFixture.establishFixtureRounds(
    http: NextSyncHttp, cursor: Long = 20, revision: Long = 1, links: List<HabitMetricLinkEntity> = emptyList(),
    planTime: String = time
): ChallengeMetadata {
    val plans = db.habitDao().getVisibleHabitsOnce()
    val checkpoints = plans.filter { it.completionPolicy == "recurring" }.map {
        val head = initialChallengeRoundHead(it.uuid)
        ChallengeCheckpoint(head, listOf(ChallengeRoundRecord(head, null, null, null)))
    }
    fun change(kind: String, id: String, payload: JsonObject, at: String = time) = SyncV2Change(0, kind, id, "upsert", revision,
        JsonObject(payload + mapOf("public_id" to JsonPrimitive(id), "revision" to JsonPrimitive(revision),
            "created_at" to JsonPrimitive(at), "updated_at" to JsonPrimitive(at), "deleted_at" to JsonNull)), at)
    val once = OneTimeLocalIntentStore(db, tokens, sessions, preferences)
    val timers = NextTimerRequestStore(db, tokens, sessions, sender(http))
    val merge = NextSyncMergeStore(db, tokens, sessions, OneTimeAcceptedEventStore(db, tokens, sessions, once), timers)
    merge.bootstrap(access(), null, RoundSyncBootstrapResponse(plans.map {
        change("plan_node", it.uuid, NextStructureMapper.writePlan(it), planTime)
    } + change("metric", metric.uuid, NextStructureMapper.writeMetric(metric)) +
        links.map { change("activity_metric_link", it.uuid, SyncV2Mapper.link(it)) }, cursor, time,
        plans.filter { it.completionPolicy == "one_and_done" }.map { OneTimeProjection(it.uuid, OneTimeState(0, null, null)) },
        1, checkpoints, emptyList()))
    return ChallengeMetadata(1, checkpoints, emptyList()).also { fixtureRoundMetadata = it }
}

/** Independent socket peer binds accepted event births to this frozen source's round. */
internal fun NextCoreRequestFixture.fixtureRoundSuccessReply(input: MaterialSocketServer.Input, revision: Long? = null,
    edit: (JsonObject) -> JsonObject = { it }): MaterialSocketServer.Reply {
    if (input.path.endsWith("/identity")) return reply(input)
    require(input.path == "/api/v2/sync/rounds/push")
    val request = Json.decodeFromString<RoundSyncPushRequest>(input.body.toString(Charsets.UTF_8))
    val op = request.operations.single()
    val accepted = successReply(input, revision ?: Math.addExact(op.baseRevision ?: 0L, 1L)) { entity ->
        // Existing definitions belong to the authoritative bootstrap, including its creation time.
        val original = if (op.entityType in setOf("metric", "plan_node") && op.entityUuid in
            setOf(metric.uuid, habit.uuid, timerHabit.uuid)) JsonObject(entity + ("created_at" to JsonPrimitive(time))) else entity
        edit(original)
    }
    val head = request.contexts.single().head
    val once = op.payload["one_time"]?.let { it != JsonNull } == true
    val births = if (op.entityType == "activity_event" && !once)
        listOf(ChallengeBirth("activity_event", op.entityUuid, requireNotNull(head))) else emptyList()
    return withFixtureRoundMetadata(accepted, births)
}

internal fun NextCoreRequestFixture.withFixtureRoundMetadata(reply: MaterialSocketServer.Reply,
    births: List<ChallengeBirth> = emptyList()): MaterialSocketServer.Reply = synchronized(this) {
    val previous = requireNotNull(fixtureRoundMetadata)
    val current = previous.copy(births = (previous.births + births).distinct())
    fixtureRoundMetadata = current
    val body = Json.parseToJsonElement(reply.bytes.toString(Charsets.UTF_8)).jsonObject
    val bytes = JsonObject(body + Json.encodeToJsonElement(ChallengeMetadata.serializer(), current).jsonObject)
        .toString().toByteArray()
    reply.copy(bytes = bytes, length = bytes.size)
}

internal fun NextCoreRequestFixture.fixtureRoundTimerReply(input: MaterialSocketServer.Input): MaterialSocketServer.Reply {
    val request = Json.decodeFromString<RoundTimerCommandBatchRequest>(input.body.toString(Charsets.UTF_8))
    val command = request.commands.single()
    val head = requireNotNull(request.contexts.single().head)
    val state = when (command.commandType) {
        "start", "resume" -> "running"
        "pause" -> "paused"
        "stop" -> "completed"
        "cancel" -> "cancelled"
        else -> error("Unexpected fixture timer command")
    }
    val terminal = state == "completed" || state == "cancelled"
    val session = TimerSessionResponse(command.sessionId, head.activityUuid, state, request.deviceId,
        maxOf(1, command.expectedControlGeneration), command.sequence, command.sequence + 1, time,
        command.occurredAt, endedAt = command.occurredAt.takeIf { terminal }, timezone = command.timezone ?: "Asia/Shanghai",
        isCountdown = command.startPolicy?.isCountdown ?: false, targetSeconds = command.startPolicy?.targetSeconds ?: 60,
        maxDurationSeconds = command.startPolicy?.maxDurationSeconds ?: 180, activeElapsedMs = command.activeElapsedMs ?: 0,
        completedEventId = command.sessionId.takeIf { state == "completed" })
    val births = buildList {
        add(ChallengeBirth("timer_session", command.sessionId, head))
        if (state == "completed") add(ChallengeBirth("activity_event", command.sessionId, head))
    }
    val result = com.dayforge.data.api.dto.TimerCommandBatchResponse(
        listOf(TimerCommandResult(command.commandId, command.sessionId, "already_applied", session = session)), command.occurredAt)
    return withFixtureRoundMetadata(MaterialSocketServer.Reply(Json.encodeToString(result).toByteArray()), births)
}

internal fun assertReplayMarkerOnly(before: JsonObject, after: JsonObject, header: CountTrustSeal.Header?) {
    val tables = before.getValue("tables").jsonObject
    val row = tables.getValue("count_trust_control").jsonArray.single().jsonObject
    fun integer(name: String): Long {
        val value = row.getValue(name).jsonObject
        assertEquals(android.database.Cursor.FIELD_TYPE_INTEGER, value.getValue("sqlite_type").jsonPrimitive.int)
        return value.getValue("value").jsonPrimitive.long
    }
    assertEquals(1L, integer("id")); assertTrue(integer("dirty") in 0L..1L)
    val storage = row.getValue("storageId").jsonObject
    assertEquals(android.database.Cursor.FIELD_TYPE_STRING, storage.getValue("sqlite_type").jsonPrimitive.int)
    assertTrue(isContractUuid(storage.getValue("value").jsonPrimitive.content))
    fun updated(name: String, value: Long) = JsonObject(row.getValue(name).jsonObject + ("value" to JsonPrimitive(value)))
    val expectedRow = JsonObject(row + mapOf("generation" to updated("generation", Math.addExact(integer("generation"), 1L)),
        "dirty" to updated("dirty", if (header == null) 1L else 0L)))
    // Actual formal replay still executes one same-value challenge marker UPDATE.
    // Preserve every other typed control member, all schema/rows and all four other local tables.
    val expectedTables = tables.toMutableMap()
    expectedTables["count_trust_control"] = JsonArray(listOf(expectedRow))
    if (header != null) {
        // The same semantic directory is retained; only the exact committed generation,
        // revision and corresponding MAC may advance. No arbitrary root/node changes.
        val expectedHeader = CountTrustSeal().prepareWithExistingKey(header.binding, header.schemaHash, header.root,
            Math.addExact(header.revision, 1L), Math.addExact(header.generation, 1L), header.validator)
        val oldRoot = tables.getValue("count_trust_root").jsonArray.single().jsonObject
        fun changed(name: String, value: JsonPrimitive) = JsonObject(oldRoot.getValue(name).jsonObject + ("value" to value))
        val root = JsonObject(oldRoot + mapOf(
            "generation" to changed("generation", JsonPrimitive(expectedHeader.generation)),
            "revision" to changed("revision", JsonPrimitive(expectedHeader.revision)),
            "mac" to changed("mac", JsonPrimitive(expectedHeader.mac().joinToString("") { "%02x".format(it.toInt() and 255) }))))
        expectedTables["count_trust_root"] = JsonArray(listOf(root))
    }
    val expected = JsonObject(before + ("tables" to JsonObject(expectedTables)))
    assertEquals(expected, after)
}
