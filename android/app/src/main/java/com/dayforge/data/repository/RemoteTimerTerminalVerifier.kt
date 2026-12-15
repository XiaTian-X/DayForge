package com.dayforge.data.repository

import com.dayforge.data.api.dto.ChallengeMetadata
import com.dayforge.data.api.dto.RoundActiveTimerResponse
import com.dayforge.data.api.dto.SyncV2Change
import com.dayforge.data.local.HabitDatabase
import com.dayforge.data.local.LocalSyncAccess
import com.dayforge.data.local.entity.RemoteTimerTerminalEntity
import com.dayforge.data.local.entity.TimeLogEntity
import com.dayforge.data.local.entity.TimerSegmentEntity
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString

/** Caller owns account/installation checks and the Room transaction. No write or credential capability is issued. */
internal class RemoteTimerTerminalVerifier(private val database: HabitDatabase) {
    private val reader = RemoteTimerPrefixReader(database)

    suspend fun capture(access: LocalSyncAccess, change: SyncV2Change, metadata: ChallengeMetadata): RemoteTimerPrefix {
        check(database.inTransaction())
        NextCommonFactMapper.validateDurationSnapshot(change)
        val id = change.entityUuid
        reader.auditLocalRows(id)
        val dao = database.timeLogDao()
        val active = requireNotNull(dao.getTimeLogByUuid(id))
        require(active.endTime == null && dao.getDayAllocations(id).isEmpty())
        val habit = requireNotNull(database.habitDao().getHabitById(active.habitId))
        require(habit.habitType == com.dayforge.data.model.HabitType.TIMER && habit.completionPolicy == "recurring")
        val value = revalidate(access, active, dao.getTimerSegments(id))
        require(value.habitUuid == habit.uuid &&
            RemoteTimerTerminalRules.birthHistoryHash(metadata, value.head) == value.sources.first().birthHistoryHash)
        require(metadata.requireBirth("activity_event", id, value.habitUuid).head == value.head &&
            metadata.requireBirth("timer_session", id, value.habitUuid).head == value.head)
        return value
    }

    suspend fun revalidate(access: LocalSyncAccess, archivedActive: TimeLogEntity,
        archivedSegments: List<TimerSegmentEntity>): RemoteTimerPrefix =
        reader.read(access, archivedActive, archivedSegments)

    fun verify(access: LocalSyncAccess, change: SyncV2Change, metadata: ChallengeMetadata,
        prefix: RemoteTimerPrefix, status: RoundActiveTimerResponse) =
        RemoteTimerTerminalRules.verify(access, change, metadata, prefix, status)

    /** Re-read every original and receipt under current read authority; no archived body can authorize a new transition. */
    suspend fun auditStored(access: LocalSyncAccess, row: RemoteTimerTerminalEntity,
        currentPage: ChallengeMetadata? = null): RemoteTimerPrefix {
        check(database.inTransaction())
        require(row.accountId == access.session.authentication.userId && row.deviceId == access.deviceId &&
            row.serverInstanceId == access.session.serverInstanceId && row.syncEpoch == access.session.syncEpoch)
        val json = RemoteTimerPrefixCodec.json
        val (log, segments) = RemoteTimerPrefixCodec.decode(row.prefixJson)
        require(log.uuid == row.sessionUuid)
        val prefix = revalidate(access, log, segments)
        require(row.habitUuid == prefix.habitUuid && row.roundUuid == prefix.head.roundUuid &&
            RemoteTimerPrefixCodec.sources(prefix) == row.originalProofJson)
        val change = json.decodeFromString<SyncV2Change>(row.eventJson)
        val status = json.decodeFromString<RoundActiveTimerResponse>(row.statusJson)
        require(json.encodeToString(change) == row.eventJson && json.encodeToString(status) == row.statusJson)
        verify(access, change, currentPage ?: NextChallengeStore(database).activeInTransaction(access).second, prefix, status)
        return prefix
    }
}
