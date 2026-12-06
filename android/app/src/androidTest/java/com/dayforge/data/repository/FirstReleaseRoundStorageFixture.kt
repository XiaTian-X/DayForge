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

/** Formal empty-history baseline for the actual fixture objects. Setup uses the real Room merger. */
internal suspend fun NextCoreRequestFixture.establishFixtureRounds(
    http: NextSyncHttp, cursor: Long = 20, revision: Long = 1, links: List<HabitMetricLinkEntity> = emptyList()
): ChallengeMetadata {
    val plans = db.habitDao().getVisibleHabitsOnce()
    val checkpoints = plans.filter { it.completionPolicy == "recurring" }.map {
        val head = initialChallengeRoundHead(it.uuid)
        ChallengeCheckpoint(head, listOf(ChallengeRoundRecord(head, null, null, null)))
    }
    fun change(kind: String, id: String, payload: JsonObject) = SyncV2Change(0, kind, id, "upsert", revision,
        JsonObject(payload + mapOf("public_id" to JsonPrimitive(id), "revision" to JsonPrimitive(revision),
            "created_at" to JsonPrimitive(time), "updated_at" to JsonPrimitive(time), "deleted_at" to JsonNull)), time)
    val once = OneTimeLocalIntentStore(db, tokens, sessions, preferences)
    val timers = NextTimerRequestStore(db, tokens, sessions, sender(http))
    val merge = NextSyncMergeStore(db, tokens, sessions, OneTimeAcceptedEventStore(db, tokens, sessions, once), timers)
    merge.bootstrap(access(), null, RoundSyncBootstrapResponse(plans.map {
        change("plan_node", it.uuid, NextStructureMapper.writePlan(it))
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
