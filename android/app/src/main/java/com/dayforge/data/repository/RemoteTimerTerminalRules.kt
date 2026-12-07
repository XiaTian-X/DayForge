package com.dayforge.data.repository

import com.dayforge.data.api.dto.*
import com.dayforge.data.local.LocalSyncAccess
import com.dayforge.data.local.entity.TimeLogEntity
import com.dayforge.data.local.entity.TimerSegmentEntity
import com.dayforge.domain.model.ChallengeRoundHead
import com.dayforge.domain.model.isContractUuid
import com.dayforge.domain.service.DurationDayAllocator
import java.time.Instant
import java.time.ZoneId
import java.util.Collections
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*

@Serializable internal data class RemoteTimerSource(val sequence: Int, val requestId: String, val proof: String,
    val birthHistoryHash: String, val planProof: String? = null, val restartProof: String? = null)
internal data class RemoteTimerRecord(val command: TimerCommandRequest, val response: TimerSessionResponse,
    val head: ChallengeRoundHead, val source: RemoteTimerSource)
internal data class RemoteTimerPrefix(val accountId: String, val serverInstanceId: String, val syncEpoch: String,
    val deviceId: String, val habitUuid: String, val active: TimeLogEntity, val segments: List<TimerSegmentEntity>,
    val head: ChallengeRoundHead, val sources: List<RemoteTimerSource>, val lastReceipt: TimerSessionResponse,
    val confirmedDays: Map<String, Long>)

internal object RemoteTimerTerminalRules {
    fun prefix(access: LocalSyncAccess, log: TimeLogEntity, segments: List<TimerSegmentEntity>, activity: String,
        records: List<RemoteTimerRecord>): RemoteTimerPrefix {
        val device = requireNotNull(access.deviceId)
        val first = records.first()
        val last = records.last().response
        val timezone = requireNotNull(log.timerTimezone)
        require(log.endTime == null && log.durationSeconds == 0 && log.id > 0 && log.habitId > 0 &&
            log.timerControlGeneration == 1 && first.command.commandType == "start" &&
            first.head.activityUuid == activity && first.response.activityUuid == activity &&
            first.response.timezone == timezone && instant(first.response.startedAt).toEpochMilli() == log.startTime)
        require(records.size.toLong() + 1 == log.timerNextCommandSequence.toLong() &&
            records.map { it.command.commandId }.distinct().size == records.size)
        val starts = mutableListOf<Pair<Int, Long>>()
        val confirmedSegments = mutableListOf<TimerSegmentEntity>()
        var previous: TimerSessionResponse? = null
        var pausedMillis = 0L
        for ((index, record) in records.withIndex()) {
            val cmd = record.command
            val result = record.response
            require(cmd.sessionId == log.uuid && cmd.sequence == index + 1 && cmd.commandId == record.source.requestId &&
                record.source.sequence == cmd.sequence && record.source.birthHistoryHash == first.source.birthHistoryHash &&
                record.head == first.head && result.controllerDeviceId == device &&
                result.controlGeneration == 1 && result.activityUuid == activity && result.sessionId == log.uuid)
            previous?.let { earlier ->
                NextTimerResultMapper.validateAfter(earlier, cmd, result)
                require(instant(earlier.stateChangedAt) < instant(result.stateChangedAt))
            }
            val at = instant(cmd.occurredAt).toEpochMilli()
            when (cmd.commandType) {
                "start" -> {
                    require(index == 0 && cmd.startPolicy != null && result.state == "running")
                    starts.add(cmd.sequence to at)
                }
                "resume" -> {
                    val paused = requireNotNull(previous)
                    require(paused.state == "paused" && result.state == "running")
                    pausedMillis = Math.addExact(pausedMillis, Math.subtractExact(at, instant(paused.stateChangedAt).toEpochMilli()))
                    starts.add(cmd.sequence to at)
                }
                "pause" -> {
                    val earlier = requireNotNull(previous)
                    require(earlier.state == "running" && result.state == "paused")
                    val (seq, start) = starts.last()
                    // The server closes this known segment using the accepted monotonic delta.
                    // A's observed wall end, which can differ, is preserved separately below.
                    val duration = Math.subtractExact(result.activeElapsedMs, earlier.activeElapsedMs)
                    confirmedSegments.add(TimerSegmentEntity(sessionUuid = log.uuid, sequence = seq, startedAt = start,
                        endedAt = Math.addExact(start, duration)))
                }
                else -> error("TIMER_REMOTE_PREFIX_COMMAND")
            }
            previous = result
        }
        require(last.nextCommandSequence == log.timerNextCommandSequence && (last.state == "paused") == log.isPaused &&
            last.activeElapsedMs == log.timerActiveElapsedMillis && log.timerLastCommandAt == instant(last.stateChangedAt).toEpochMilli() &&
            log.pausedAt == if (log.isPaused) log.timerLastCommandAt else null)
        require(log.accumulatedPauseMillis == pausedMillis && (!log.isPaused || log.timerElapsedRealtimeAnchor == null) &&
            (log.timerElapsedRealtimeAnchor == null || log.timerElapsedRealtimeAnchor >= 0) &&
            segments.size == starts.size && segments.all { it.id > 0 } && segments.map { it.id }.distinct().size == segments.size)
        for ((row, start) in segments.zip(starts)) {
            val closing = records.getOrNull(start.first)?.command
            require(row.sessionUuid == log.uuid && row.sequence == start.first && row.startedAt == start.second &&
                row.endedAt == closing?.let { require(it.commandType == "pause"); instant(it.occurredAt).toEpochMilli() })
        }
        val days = DurationDayAllocator.allocate(log.uuid, log.habitId, timezone, confirmedSegments).associate { it.localDate to it.durationMillis }
        require(days.values.sum() == last.activeElapsedMs)
        return RemoteTimerPrefix(access.session.authentication.userId, requireNotNull(access.session.serverInstanceId),
            requireNotNull(access.session.syncEpoch), device, activity, log, Collections.unmodifiableList(segments.toList()),
            first.head, Collections.unmodifiableList(records.map { it.source }), last, Collections.unmodifiableMap(days))
    }

    fun verify(access: LocalSyncAccess, change: SyncV2Change, page: ChallengeMetadata, prefix: RemoteTimerPrefix,
        status: RoundActiveTimerResponse) {
        val id = prefix.active.uuid
        val last = prefix.lastReceipt
        val remote = requireNotNull(status.session)
        val body = change.payload
        require("sync.read" in access.capabilities && prefix.deviceId == access.deviceId &&
            prefix.accountId == access.session.authentication.userId && prefix.serverInstanceId == access.session.serverInstanceId &&
            prefix.syncEpoch == access.session.syncEpoch && change.entityUuid == id && change.revision == 1L && change.sequence > 0)
        NextCommonFactMapper.validateDurationSnapshot(change)
        for (metadata in listOf(page, status.metadata())) {
            require(birthHistoryHash(metadata, prefix.head) == prefix.sources.first().birthHistoryHash)
            require(metadata.requireBirth("timer_session", id, prefix.habitUuid).head == prefix.head &&
                metadata.requireBirth("activity_event", id, prefix.habitUuid).head == prefix.head)
        }
        val ended = instant(requireNotNull(remote.endedAt))
        require(remote.sessionId == id && remote.completedEventId == id && remote.state == "completed" &&
            remote.activityUuid == prefix.habitUuid && remote.controllerDeviceId != prefix.deviceId && isContractUuid(remote.controllerDeviceId) &&
            remote.controlGeneration == Math.addExact(last.controlGeneration, 1) &&
            remote.revision == Math.addExact(last.revision, 2) && remote.nextCommandSequence == Math.addExact(last.nextCommandSequence, 2) &&
            instant(remote.startedAt) == instant(last.startedAt) && remote.timezone == last.timezone &&
            remote.isCountdown == last.isCountdown && remote.maxDurationSeconds == last.maxDurationSeconds && remote.targetSeconds == last.targetSeconds &&
            ended == instant(remote.stateChangedAt) && ended >= instant(last.stateChangedAt) &&
            remote.activeElapsedMs in maxOf(last.activeElapsedMs, remote.targetSeconds * 1000L)..(remote.maxDurationSeconds * 1000L))
        remote.lastHeartbeatAt?.let(::instant)
        instant(status.serverTime)
        require(change.originDeviceId == remote.controllerDeviceId && body["source_type"] == JsonPrimitive("app") &&
            body["source_device_id"] == JsonPrimitive(remote.controllerDeviceId) && body["external_event_id"] == JsonPrimitive(id) &&
            body["activity_uuid"] == JsonPrimitive(prefix.habitUuid) && body["timezone"] == JsonPrimitive(remote.timezone) &&
            body["metadata"] == buildJsonObject { put("timer_session_id", id) } &&
            instant(body.getValue("started_at").jsonPrimitive.content) == instant(remote.startedAt) &&
            instant(body.getValue("ended_at").jsonPrimitive.content) == ended &&
            body.getValue("duration_milliseconds").jsonPrimitive.long == remote.activeElapsedMs)
        val days = body.getValue("day_allocations").jsonArray.associate { row ->
            row.jsonObject.getValue("local_date").jsonPrimitive.content to row.jsonObject.getValue("duration_milliseconds").jsonPrimitive.long
        }
        require(prefix.confirmedDays.all { (day, amount) -> (days[day] ?: 0) >= amount })
        if (last.state == "paused") {
            // Exactly takeover + stop leaves a paused clock paused throughout.
            require(remote.activeElapsedMs == last.activeElapsedMs && days == prefix.confirmedDays)
        } else {
            val openDay = instant(last.stateChangedAt).atZone(ZoneId.of(last.timezone)).toLocalDate()
            require(days.all { (day, amount) -> java.time.LocalDate.parse(day) >= openDay || amount == prefix.confirmedDays[day] })
        }
    }

    /** Later restarts may extend the activity; the contents through the observed birth must remain exact. */
    fun birthHistoryHash(metadata: ChallengeMetadata, head: ChallengeRoundHead): String {
        val chain = metadata.checkpoints.single { it.head.activityUuid == head.activityUuid }.records
            .filter { it.head.generation <= head.generation }.sortedBy { it.head.generation }
        require(chain.last().head == head)
        return syncPayloadHash(RemoteTimerPrefixCodec.json.encodeToString(chain))
    }

    private fun instant(value: String): Instant = Instant.parse(value).also { require(it.atZone(ZoneId.of("UTC")).year in 1..9999) }
}
