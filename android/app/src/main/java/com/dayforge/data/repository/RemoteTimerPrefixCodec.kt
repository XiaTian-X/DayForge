package com.dayforge.data.repository

import com.dayforge.data.local.entity.TimeLogEntity
import com.dayforge.data.local.entity.TimerSegmentEntity
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/** Persists only A's observed rows. A null end remains null, including after B stops. */
internal object RemoteTimerPrefixCodec {
    val json = Json { encodeDefaults = true }

    @Serializable private data class Log(val id: Long, val habitId: Long, val startTime: Long, val endTime: Long?,
        val durationSeconds: Int, val isPaused: Boolean, val pausedAt: Long?, val accumulatedPauseMillis: Long,
        val timerNextCommandSequence: Int, val timerControlGeneration: Int, val timerLastCommandAt: Long?,
        val timerTimezone: String?, val timerActiveElapsedMillis: Long, val timerElapsedRealtimeAnchor: Long?,
        val timerBootCount: Int?, val date: Long, val uuid: String, val createdAt: Long, val updatedAt: Long) {
        fun entity() = TimeLogEntity(id, habitId, startTime, endTime, durationSeconds, isPaused, pausedAt,
            accumulatedPauseMillis, timerNextCommandSequence, timerControlGeneration, timerLastCommandAt,
            timerTimezone, timerActiveElapsedMillis, timerElapsedRealtimeAnchor, timerBootCount, date,
            uuid, createdAt, updatedAt)
    }

    @Serializable private data class Segment(val id: Long, val sessionUuid: String, val sequence: Int,
        val startedAt: Long, val endedAt: Long?)
    @Serializable private data class Observed(val log: Log, val segments: List<Segment>)

    fun encode(prefix: RemoteTimerPrefix): String = with(prefix.active) {
        val log = Log(id, habitId, startTime, endTime, durationSeconds, isPaused, pausedAt,
            accumulatedPauseMillis, timerNextCommandSequence, timerControlGeneration, timerLastCommandAt,
            timerTimezone, timerActiveElapsedMillis, timerElapsedRealtimeAnchor, timerBootCount,
            date, uuid, createdAt, updatedAt)
        json.encodeToString(Observed(log, prefix.segments.map {
            Segment(it.id, it.sessionUuid, it.sequence, it.startedAt, it.endedAt)
        }))
    }

    fun decode(text: String): Pair<TimeLogEntity, List<TimerSegmentEntity>> {
        val stored = json.decodeFromString<Observed>(text)
        require(json.encodeToString(stored) == text) { "TIMER_REMOTE_PREFIX_CHANGED" }
        return stored.log.entity() to stored.segments.map {
            TimerSegmentEntity(it.id, it.sessionUuid, it.sequence, it.startedAt, it.endedAt)
        }
    }

    fun sources(prefix: RemoteTimerPrefix): String = json.encodeToString(prefix.sources)
}
