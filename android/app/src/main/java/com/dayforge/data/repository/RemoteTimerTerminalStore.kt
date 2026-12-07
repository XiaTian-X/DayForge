package com.dayforge.data.repository

import com.dayforge.data.api.NextSyncHttp
import com.dayforge.data.api.dto.ChallengeMetadata
import com.dayforge.data.api.dto.RoundActiveTimerResponse
import com.dayforge.data.api.dto.ServerIdentityResponse
import com.dayforge.data.api.dto.SyncV2Change
import com.dayforge.data.api.dto.TimerSessionResponse
import com.dayforge.data.api.matchesFirstRelease
import com.dayforge.data.local.HabitDatabase
import com.dayforge.data.local.LocalSyncAccess
import com.dayforge.data.local.RemoteTimerTerminalStorage
import com.dayforge.data.local.TokenManager
import com.dayforge.data.local.entity.NextSyncStateEntity
import com.dayforge.data.local.entity.RemoteTimerTerminalEntity
import com.dayforge.data.local.entity.TimeLogEntity
import com.dayforge.domain.model.isContractUuid
import kotlinx.serialization.json.*
import kotlinx.serialization.encodeToString
import java.time.Instant

/** A status is usable only with the original authenticated page and the same local capture. */
internal class RemoteTimerStatusEvidence private constructor(
    val access: LocalSyncAccess,
    val expected: NextSyncStateEntity,
    val pageHash: String,
    val change: SyncV2Change,
    val installationId: String,
    val prefix: RemoteTimerPrefix,
    val status: RoundActiveTimerResponse
) {
    companion object {
        internal suspend fun query(session: NextSyncHttp.Session, identity: ServerIdentityResponse, access: LocalSyncAccess, expected: NextSyncStateEntity,
            hash: String, change: SyncV2Change, installation: String, prefix: RemoteTimerPrefix): RemoteTimerStatusEvidence {
            // This is the very same Session/Network/origin that returned the page, never a newly resolved fallback.
            check(session.origin.startsWith("https://") &&
                identity.matchesFirstRelease(requireNotNull(access.session.serverInstanceId), requireNotNull(access.session.syncEpoch)))
            val status = session.roundStatus(change.entityUuid)
            return RemoteTimerStatusEvidence(access, expected, hash, change, installation, prefix, status)
        }
    }
}

/** Issued only after sealing the locally revalidated prefix in this database transaction. */
internal class SealedRemoteTimer private constructor(
    private val database: HabitDatabase, private val evidence: RemoteTimerStatusEvidence
) {
    fun project(db: HabitDatabase, change: SyncV2Change, active: TimeLogEntity,
        mapped: NextDurationProjection): NextDurationProjection {
        check(db === database && db.inTransaction() && evidence.change == change && evidence.prefix.active == active)
        return withRemoteControl(mapped, requireNotNull(evidence.status.session))
    }

    companion object {
        suspend fun issue(db: HabitDatabase, tokens: TokenManager, access: LocalSyncAccess,
            change: SyncV2Change, metadata: ChallengeMetadata, evidence: RemoteTimerStatusEvidence): SealedRemoteTimer {
            RemoteTimerTerminalStore(db, tokens).seal(access, change, metadata, evidence)
            return SealedRemoteTimer(db, evidence)
        }
    }
}

/** Retain the full history of this activity, including rounds after the session's birth. */
private fun RemoteTimerTerminalVerifier.verifiedArchiveStatus(access: LocalSyncAccess, change: SyncV2Change,
    page: ChallengeMetadata, prefix: RemoteTimerPrefix, status: RoundActiveTimerResponse): RoundActiveTimerResponse {
    verify(access, change, page, prefix, status)
    val checkpoint = status.checkpoints.single { it.head.activityUuid == prefix.habitUuid }
    val births = status.births.filter {
        it.entityUuid == prefix.active.uuid && it.head == prefix.head &&
            (it.entityType == "timer_session" || it.entityType == "activity_event")
    }
    return status.copy(checkpoints = listOf(checkpoint), births = births)
}

private fun withRemoteControl(mapped: NextDurationProjection, terminal: TimerSessionResponse): NextDurationProjection {
    check(terminal.state == "completed" && terminal.completedEventId == mapped.session.uuid)
    val changed = Instant.parse(terminal.stateChangedAt).toEpochMilli()
    check(mapped.session.endTime == changed)
    return mapped.copy(session = mapped.session.copy(timerControlGeneration = terminal.controlGeneration,
        timerNextCommandSequence = terminal.nextCommandSequence, timerLastCommandAt = changed))
}

internal class RemoteTimerTerminalStore(private val database: HabitDatabase, private val tokens: TokenManager) {
    private val storage = RemoteTimerTerminalStorage(database)
    private val verifier = RemoteTimerTerminalVerifier(database)
    private val json = RemoteTimerPrefixCodec.json

    /** No segment is shortened or synthesized. Its exact original bytes/identities remain in the sealed prefix. */
    suspend fun seal(access: LocalSyncAccess, change: SyncV2Change, metadata: ChallengeMetadata,
        evidence: RemoteTimerStatusEvidence) {
        check(database.inTransaction() && evidence.access == access && change == evidence.change)
        requireCurrent(access, evidence.installationId)
        val prefix = verifier.capture(access, change, metadata)
        check(prefix == evidence.prefix && storage.read(change.entityUuid) == null) { "TIMER_TERMINAL_PREFIX_CHANGED" }
        val archivedStatus = verifier.verifiedArchiveStatus(access, change, metadata, prefix, evidence.status)
        val row = RemoteTimerTerminalEntity(sessionUuid = change.entityUuid, accountId = prefix.accountId,
            serverInstanceId = prefix.serverInstanceId, syncEpoch = prefix.syncEpoch, deviceId = prefix.deviceId,
            installationId = evidence.installationId, habitUuid = prefix.habitUuid, roundUuid = prefix.head.roundUuid,
            originalProofJson = RemoteTimerPrefixCodec.sources(prefix), statusJson = json.encodeToString(archivedStatus),
            eventJson = json.encodeToString(change), prefixJson = RemoteTimerPrefixCodec.encode(prefix))
        val writeSet = RemoteTimerTerminalWriteSet.capture(database, row, prefix.segments)
        requireCurrent(access, evidence.installationId)
        writeSet.apply()
    }

    private fun revertTarget(change: SyncV2Change): String? =
        if (change.entityType == "activity_event" && change.operation == "upsert" && change.payload["event_type"] == JsonPrimitive("revert") &&
            change.payload["one_time"].let { it == null || it == JsonNull }) change.payload.getValue("reverts_event_uuid").jsonPrimitive.content else null

    /** Reuse the ordinary typed shadow audit. A lost archive cannot remove a timer from its affected membership. */
    suspend fun removalFacts(access: LocalSyncAccess, changes: List<SyncV2Change>, auditAll: Boolean): Map<String, String> {
        val parents = changes.filter { it.entityType == "plan_node" && it.operation == "delete" }.mapTo(hashSetOf()) { it.entityUuid }
        val targets = changes.mapNotNullTo(hashSetOf(), ::revertTarget)
        if (!auditAll && parents.isEmpty() && targets.isEmpty()) return emptyMap()
        val prior = mutableMapOf<String, String>()
        NextAuthorityShadowReader(database).readInTransaction { change ->
            if (change.entityType == "activity_event" && change.payload["event_type"] == JsonPrimitive("duration_session") &&
                change.payload["source_device_id"] != JsonPrimitive(access.deviceId)) {
                val habit = change.payload.getValue("activity_uuid").jsonPrimitive.content
                if (habit in parents || change.entityUuid in targets) prior[change.entityUuid] = habit
            }
        }
        return prior
    }

    private suspend fun affected(change: SyncV2Change, prior: Map<String, String>): Set<String> {
        if (change.entityType == "plan_node" && change.operation == "delete")
            return storage.idsForHabit(change.entityUuid) + prior.filterValues { it == change.entityUuid }.keys
        val id = revertTarget(change) ?: return emptySet()
        return if (id in prior || storage.read(id) != null) setOf(id) else emptySet()
    }

    private suspend fun requirePeerOnly(id: String, habit: String) {
        requireTimerOrigins(database, habit, id, setOf(id))
        val log = database.timeLogDao().getTimeLogByUuid(id)
        check(!RemoteTimerPrefixReader(database).hasOriginalStart(id) && (log == null || log.endTime != null &&
            log.timerControlGeneration == 0 && log.timerNextCommandSequence == 1 && log.timerLastCommandAt == null)) {
            "TIMER_REMOTE_TERMINAL_REQUIRED"
        }
    }

    /** Recorded before applying the exact page change; an already absent projection cannot authorize a removal. */
    suspend fun projectedRemovalTargets(access: LocalSyncAccess, change: SyncV2Change, previous: ChallengeMetadata?,
        removedEarlierInPage: Set<String>, page: ChallengeMetadata?, freshlySealed: Map<String, RemoteTimerStatusEvidence>,
        prior: Map<String, String>): List<String> {
        check(database.inTransaction())
        val candidates = affected(change, prior).filter { id ->
            val row = storage.read(id)
            if (row == null) { requirePeerOnly(id, prior.getValue(id)); false }
            else {
                if (change.entityType == "activity_event") check(change.payload["activity_uuid"] == JsonPrimitive(row.habitUuid) &&
                    change.originDeviceId != null && change.payload["source_device_id"] == JsonPrimitive(change.originDeviceId)) {
                    "TIMER_REMOTE_TERMINAL_REVERT_SOURCE"
                }
                true
            }
        }
        if (candidates.isNotEmpty() && change.entityType == "plan_node") {
            check(change.originDeviceId?.let(::isContractUuid) == true) { "TIMER_REMOTE_TERMINAL_PARENT_SOURCE" }
        }
        return candidates.filter { id ->
            val row = requireNotNull(storage.read(id))
            val log = database.timeLogDao().getTimeLogByUuid(id)
            if (log != null) {
                val sealed = freshlySealed[id]
                val fact = sealed?.change ?: json.decodeFromString<SyncV2Change>(row.eventJson)
                audit(access, row, log, fact, if (sealed != null) requireNotNull(page) else requireNotNull(previous), sealed)
                true
            } else {
                // A new legitimate event cannot retrospectively authorize pre-existing loss.
                if (id !in removedEarlierInPage) requirePreviousRemoval(access, row, requireNotNull(previous))
                false
            }
        }
    }

    private suspend fun requirePreviousRemoval(access: LocalSyncAccess, row: RemoteTimerTerminalEntity, metadata: ChallengeMetadata) {
        val reverts = mutableListOf<SyncV2Change>()
        var deletedParent = false
        NextAuthorityShadowReader(database).readInTransaction { shadow ->
            when {
                shadow.entityType == "plan_node" && shadow.entityUuid == row.habitUuid && shadow.operation == "delete" -> deletedParent = true
                shadow.entityType == "activity_event" && shadow.operation == "upsert" &&
                    shadow.payload["event_type"] == JsonPrimitive("revert") && shadow.payload["one_time"].let { it == null || it == JsonNull } &&
                    shadow.payload["activity_uuid"] == JsonPrimitive(row.habitUuid) &&
                    shadow.payload["reverts_event_uuid"] == JsonPrimitive(row.sessionUuid) -> reverts += shadow
                else -> Unit
            }
        }
        if (deletedParent) check(database.habitDao().getHabitByUuid(row.habitUuid) == null)
        else {
            val undo = checkNotNull(reverts.singleOrNull()) { "TIMER_REMOTE_TERMINAL_PROJECTION_MISSING" }
            check(metadata.requireBirth("activity_event", undo.entityUuid, row.habitUuid).head ==
                metadata.requireBirth("activity_event", row.sessionUuid, row.habitUuid).head) { "TIMER_REMOTE_TERMINAL_REVERT_BIRTH" }
        }
        audit(access, row, null, json.decodeFromString<SyncV2Change>(row.eventJson), metadata)
    }

    /** The exact previously committed page may return its marker only after proving applicable retained evidence locally. */
    suspend fun auditExactReplay(access: LocalSyncAccess, changes: List<SyncV2Change>, remote: List<SyncV2Change>,
        metadata: ChallengeMetadata) {
        check(database.inTransaction())
        val prior = removalFacts(access, changes, auditAll = false)
        val durations = remote.associateBy { it.entityUuid }
        val removals = mutableMapOf<String, MutableList<SyncV2Change>>()
        for (change in changes) for (id in affected(change, prior)) removals.getOrPut(id) { mutableListOf() }.add(change)
        for (id in durations.keys + removals.keys) {
            val fact = durations[id]
            val row = storage.read(id)
            if (row == null) {
                requirePeerOnly(id, fact?.payload?.getValue("activity_uuid")?.jsonPrimitive?.content ?: prior.getValue(id))
                continue
            }
            val original = json.decodeFromString<SyncV2Change>(row.eventJson)
            if (fact != null) check(fact == original) { "TIMER_REMOTE_TERMINAL_REPLAY_CHANGED" }
            val log = database.timeLogDao().getTimeLogByUuid(id)
            val removed = removals[id].orEmpty()
            if (removed.isNotEmpty()) {
                check(log == null) { "TIMER_REMOTE_TERMINAL_REMOVAL_CHANGED" }
                removed.forEach { requirePageRemoval(row, original, it, metadata) }
                audit(access, row, null, original, metadata)
            } else if (log == null) requirePreviousRemoval(access, row, metadata)
            else audit(access, row, log, original, metadata)
        }
    }

    suspend fun requirePageRemoval(row: RemoteTimerTerminalEntity, fact: SyncV2Change, removal: SyncV2Change,
        metadata: ChallengeMetadata) {
        check(database.inTransaction() && removal.sequence > fact.sequence && row.sessionUuid == fact.entityUuid)
        val shadow = checkNotNull(database.syncOutboxDao().getState(removal.entityType, removal.entityUuid)) { "TIMER_REMOTE_TERMINAL_REMOVAL_SHADOW_MISSING" }
        val body = requireNotNull(shadow.payloadJson)
        check(shadow.revision == removal.revision && shadow.payloadHash == syncPayloadHash(body) &&
            json.parseToJsonElement(body) == removal.payload) { "TIMER_REMOTE_TERMINAL_REMOVAL_CHANGED" }
        when (removal.entityType) {
            "plan_node" -> {
                check(removal.originDeviceId?.let(::isContractUuid) == true) { "TIMER_REMOTE_TERMINAL_PARENT_SOURCE" }
                check(shadow.deleted && removal.operation == "delete" && removal.entityUuid == row.habitUuid &&
                    database.habitDao().getHabitByUuid(row.habitUuid) == null)
                NextStructureMapper.validateTombstone(removal.payload, "plan_node", row.habitUuid, removal.revision)
            }
            "activity_event" -> {
                check(!shadow.deleted && removal.operation == "upsert" && removal.payload["event_type"] == JsonPrimitive("revert") &&
                    removal.payload["activity_uuid"] == JsonPrimitive(row.habitUuid) &&
                    removal.payload["reverts_event_uuid"] == JsonPrimitive(row.sessionUuid) &&
                    removal.originDeviceId != null && removal.payload["source_device_id"] == JsonPrimitive(removal.originDeviceId)) { "TIMER_REMOTE_TERMINAL_REVERT_SOURCE" }
                NextCommonFactMapper.validateOrdinaryFactSnapshot(removal)
                check(metadata.requireBirth("activity_event", removal.entityUuid, row.habitUuid).head ==
                    metadata.requireBirth("activity_event", row.sessionUuid, row.habitUuid).head) { "TIMER_REMOTE_TERMINAL_REVERT_BIRTH" }
            }
            else -> error("TIMER_REMOTE_TERMINAL_PROJECTION_MISSING")
        }
    }

    /** Current history readers additionally establish the effective revert before asking for a missing projection. */
    suspend fun audit(access: LocalSyncAccess, row: RemoteTimerTerminalEntity, log: TimeLogEntity?,
        change: SyncV2Change, metadata: ChallengeMetadata, samePage: RemoteTimerStatusEvidence? = null) {
        check(database.inTransaction())
        requireCurrent(access, row.installationId)
        check(storage.read(change.entityUuid) == row)
        RemoteTimerPrefixReader(database).auditLocalRows(row.sessionUuid)
        if (samePage != null) check(samePage.access == access && samePage.change == change &&
            row.installationId == samePage.installationId)
        val prefix = verifier.auditStored(access, row, metadata.takeIf { samePage != null })
        if (samePage != null) check(prefix == samePage.prefix)
        val original = json.decodeFromString<SyncV2Change>(row.eventJson)
        // A retained authoritative shadow omits transport sequence, origin and delivery instant.
        check(original.entityType == change.entityType && original.entityUuid == change.entityUuid &&
            original.operation == change.operation && original.revision == change.revision && original.payload == change.payload)
        val id = row.sessionUuid
        check(metadata.requireBirth("activity_event", id, row.habitUuid).head == prefix.head &&
            metadata.requireBirth("timer_session", id, row.habitUuid).head == prefix.head)
        val shadow = requireNotNull(database.syncOutboxDao().getState(original.entityType, id))
        val body = requireNotNull(shadow.payloadJson)
        check(!shadow.deleted && shadow.revision == original.revision && shadow.payloadHash == syncPayloadHash(body) &&
            json.parseToJsonElement(body) == original.payload)
        val timers = database.timeLogDao()
        check(timers.getTimeLogByUuid(id) == log) { "TIMER_REMOTE_TERMINAL_PROJECTION_CHANGED" }
        check(timers.getTimerSegments(id).isEmpty()) { "TIMER_REMOTE_TERMINAL_LIVE_SEGMENTS" }
        if (log == null) {
            check(timers.getDayAllocations(id).isEmpty())
        } else {
            val habit = requireNotNull(database.habitDao().getHabitByUuid(row.habitUuid))
            val terminal = requireNotNull(json.decodeFromString<RoundActiveTimerResponse>(row.statusJson).session)
            val mapped = withRemoteControl(NextCommonFactMapper.duration(original, habit, prefix.active), terminal)
            check(log == mapped.session) { "TIMER_REMOTE_TERMINAL_PROJECTION_CHANGED" }
            check(timers.getDayAllocations(id).sortedBy { it.localDate } == mapped.allocations) { "TIMER_REMOTE_TERMINAL_DAYS_CHANGED" }
        }
        requireCurrent(access, row.installationId)
    }

    private suspend fun requireCurrent(access: LocalSyncAccess, installation: String) {
        check("sync.read" in access.capabilities && tokens.isCurrentSyncAuthority(access) &&
            tokens.registeredInstallationId() == installation) { "SYNC_ACCOUNT_CHANGED" }
    }
}
