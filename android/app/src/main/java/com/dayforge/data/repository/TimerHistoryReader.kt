package com.dayforge.data.repository

import android.database.Cursor
import androidx.room.withTransaction
import com.dayforge.data.api.dto.*
import com.dayforge.data.api.decodeFrozenSyncRequest
import com.dayforge.data.local.HabitDatabase
import com.dayforge.data.local.RemoteTimerTerminalStorage
import com.dayforge.data.local.TokenManager
import com.dayforge.data.local.entity.*
import com.dayforge.data.model.HabitType
import com.dayforge.domain.model.*
import com.dayforge.domain.service.AccountSessionCoordinator
import com.dayforge.domain.service.DurationDayAllocator
import com.dayforge.util.DateTimeUtils
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.Collections
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*

/** Retained evidence has no completion/qualification getters based on today's editable target. */
internal class TimerRecoveryEvidence(history: TimerHistory) {
    val logs: List<TimeLogEntity> = Collections.unmodifiableList(history.logs.toList())
    val completedMillis: Map<LocalDate, Long> = Collections.unmodifiableMap(history.completedMillis.toMap())
    val hasUnfinishedTimer: Boolean = history.activeLog != null
}

internal enum class CompanionTimerProof { PENDING, ENDED_ELSEWHERE, RETIRED }

/** One account/Room snapshot; audit ALL retained timers before projecting the displayed round. */
@Singleton
class TimerHistoryReader @Inject constructor(private val database: HabitDatabase, private val tokens: TokenManager,
    private val sessions: AccountSessionCoordinator) {
    val changes = combine(database.timeLogDao().observeReadEvidenceChanges(), tokens.factAccessChanges) { _, _ -> Unit }
    private val sql get() = database.openHelper.writableDatabase

    suspend fun read(expected: HabitEntity, today: LocalDate = DateTimeUtils.today()): TimerHistory = withContext(Dispatchers.IO) {
        sessions.exclusive { database.withTransaction { readInTransaction(expected, today) } }
    }

    internal suspend fun readInTransaction(expected: HabitEntity, today: LocalDate): TimerHistory =
        readEvidenceInTransaction(expected, today, false)

    internal suspend fun readInTransaction(expected: HabitEntity, today: LocalDate,
        scope: RecurringDisplayReadScope): TimerHistory =
        readEvidenceInTransaction(expected, today, false, displayScope = scope)

    /** Only this explicit finite entry requests TIMER qualification; old complete reads do not. */
    suspend fun readProjection(expected: HabitEntity,
        time: java.time.ZonedDateTime = java.time.ZonedDateTime.now()): com.dayforge.domain.model.TimerDisplayProjection =
        RecurringDisplayReadScope.withSnapshot(database, tokens, sessions,
            prepareCountProof = false, prepareTimerProofFor = expected) { scope ->
            readProjectionInTransaction(expected, time.toLocalDate(), time.zone, time.toInstant().toEpochMilli(), scope)
        }

    internal suspend fun readProjectionInTransaction(expected: HabitEntity, today: LocalDate, zone: ZoneId,
        now: Long, scope: RecurringDisplayReadScope): com.dayforge.domain.model.TimerDisplayProjection {
        check(expected.habitType == HabitType.TIMER) { "TIMER_ACTIVITY_CHANGED" }
        check(zone == ZoneId.systemDefault()) { "TIMER_DISPLAY_ZONE_CHANGED" }
        val compact = scope.timerProjection(CountTrustKernel(database, tokens, sessions), expected, today, zone, now)
        scope.borrow(database, tokens)
        val result = compact ?: projectTimerDisplay(expected, readInTransaction(expected, today, scope), zone, now)
        check(zone == ZoneId.systemDefault()) { "TIMER_DISPLAY_ZONE_CHANGED" }
        return result
    }

    /** One history audit also supplies goal progress. A local endTime alone is not a stop proof. */
    internal suspend fun completedInTransaction(habit: HabitEntity, source: TimerActionAuthority): TimerHistory {
        val history = readInTransaction(habit, DateTimeUtils.today())
        require(source.challengeContract == if (history.roundHead == null) 0 else 1)
        check(history.roundHead == source.challengeHead) { "TIMER_COMPLETION_ROUND_CHANGED" }
        val session = requireNotNull(source.sessionUuid)
        val sequence = requireNotNull(source.nextSequence)
        val log = requireNotNull(history.logs.singleOrNull { it.uuid == session }) { "TIMER_COMPLETION_REQUIRED" }
        check(log.endTime != null && !log.isPaused && log.timerNextCommandSequence == sequence + 1) {
            "TIMER_COMPLETION_REQUIRED"
        }
        val access = requireNotNull(tokens.localCoreWriteAccess())
        val policy = NextTimerPolicyStore(database).policy(access, session)
        check(log.timerActiveElapsedMillis in policy.targetSeconds.toLong() * 1000..policy.maxDurationSeconds.toLong() * 1000)
        // A pulled duration shadow validates immutable fact data, but the local callback must
        // additionally prove its exact original stop, including retained ACKs after queue drain.
        val commands = commandOrigins(session).sortedBy { it.second.sequence }
        require(commands.size == sequence && commands.map { it.second.sequence } == (1..sequence).toList())
        val start = decodeNextTimerIntent(commands.first().first.intentJson)
        check(start.command.commandType == "start" && start.command.sequence == 1 &&
            start.capturedDeviceId == source.deviceId) { "TIMER_COMPLETION_DEVICE_CHANGED" }
        val (origin, stop) = commands.last()
        check(stop.commandType == "stop" && stop.sequence == sequence &&
            Instant.parse(stop.occurredAt).toEpochMilli() == log.endTime && stop.activeElapsedMs == log.timerActiveElapsedMillis) {
            "TIMER_STOP_PROOF_REQUIRED"
        }
        val pulled = accepted(log.uuid) != null
        var previousReceipt: TimerSessionResponse? = null
        commands.forEach { (row, command) ->
            check(row.accountId == source.accountId && (row.serverInstanceId == null ||
                row.serverInstanceId == source.serverInstanceId && row.syncEpoch == source.syncEpoch))
            // Plain successors are bare commands: their device is anchored by the original
            // start and audited control chain. Round successors retain it in the OUTER source.
            val round = roundTimerIntent(row.intentJson)
            check(round?.context?.head == source.challengeHead)
            if (round != null) check(round.capturedDeviceId == source.deviceId) { "TIMER_COMPLETION_DEVICE_CHANGED" }
            database.nextRequestDao().transmission(NEXT_TIMER, row.requestId)?.let { sent ->
                check(sent.deviceId == source.deviceId && sent.serverInstanceId == source.serverInstanceId &&
                    sent.syncEpoch == source.syncEpoch) { "TIMER_COMPLETION_TRANSMISSION_CHANGED" }
            }
            // Offline logs were already audited in readInTransaction; ACK fact projections
            // do not traverse their local transition chain, so audit it here exactly once.
            if (pulled) {
                auditCommand(row, command, source.accountId)
                val receipt = requireNotNull(database.nextRequestDao().acceptance(NEXT_TIMER, row.requestId)) {
                    "TIMER_STOP_RECEIPT_REQUIRED"
                }
                val acknowledged = requireNotNull(decodeFrozenSyncRequest(receipt.resultJson.toByteArray(Charsets.UTF_8),
                    TimerCommandResult.serializer()).session)
                previousReceipt?.let { NextTimerResultMapper.validateAfter(it, command, acknowledged) }
                previousReceipt = acknowledged
            }
        }
        database.nextRequestDao().acceptance(NEXT_TIMER, origin.requestId)?.let { receipt ->
            val result = decodeFrozenSyncRequest(receipt.resultJson.toByteArray(Charsets.UTF_8), TimerCommandResult.serializer())
            val terminal = requireNotNull(result.session)
            check(terminal.state == "completed" && terminal.sessionId == session && terminal.completedEventId == session &&
                terminal.nextCommandSequence == sequence + 1 && terminal.controllerDeviceId == source.deviceId &&
                terminal.activeElapsedMs == log.timerActiveElapsedMillis && terminal.targetSeconds == policy.targetSeconds &&
                terminal.maxDurationSeconds == policy.maxDurationSeconds && terminal.isCountdown == policy.isCountdown)
        }
        return history
    }

    /** Recovery audits all retained rounds, even after an allowed tracking-mode edit. No UI projection. */
    internal suspend fun recoveryInTransaction(expected: HabitEntity, today: LocalDate): TimerRecoveryEvidence =
        TimerRecoveryEvidence(readEvidenceInTransaction(expected, today, true))

    internal suspend fun recoveryInTransaction(expected: HabitEntity, today: LocalDate,
        scope: ReplicaFactRecoveryReadScope): TimerRecoveryEvidence =
        TimerRecoveryEvidence(readEvidenceInTransaction(expected, today, true, scope))

    /** The ordinary strict reader still audits every retained session and its own source.
     * The collector is private to this completed call, never supplied by a consumer/callback.
     */
    private class TrustCapture {
        var habit: HabitEntity? = null
        var hasRemoteTerminal = false
        val sessions = ArrayList<TimerTrustEvidence.Session>()
    }
    internal suspend fun trustInTransaction(expected: HabitEntity, today: LocalDate): TimerTrustEvidence {
        val audited = TrustCapture()
        val history = readEvidenceInTransaction(expected, today, false, auditedSessions = audited)
        return TimerTrustEvidence(requireNotNull(audited.habit), history.roundHead, audited.sessions, audited.hasRemoteTerminal)
    }

    /** A confirmed timer round can outlive an edit of the current tracking mode.
     * Require ordinary display authorization and audit all retained sessions as before.
     */
    internal suspend fun retainedInTransaction(expected: HabitEntity, today: LocalDate,
        scope: RecurringDisplayReadScope): TimerTrustEvidence {
        val audited = TrustCapture()
        val history = readEvidenceInTransaction(expected, today, false, displayScope = scope,
            auditedSessions = audited, retained = true)
        return TimerTrustEvidence(requireNotNull(audited.habit), checkNotNull(history.roundHead),
            audited.sessions, audited.hasRemoteTerminal)
    }

    /** Answer only for the exact observed local prefix. A lost control, an absent active
     * row or a retained archive whose effective completion was reverted is not enough.
     * Invalidation comes from the ordinary history inputs, never from the display ticker.
     */
    internal fun observeCompanionRemoteEnd(habitId: Long, source: TimerActionAuthority) = changes.map {
        try {
            val session = source.sessionUuid ?: return@map CompanionTimerProof.PENDING
            val head = source.challengeHead ?: return@map CompanionTimerProof.PENDING
            if (source.challengeContract != 1 || source.habitUuid != head.activityUuid) return@map CompanionTimerProof.PENDING
            RecurringDisplayReadScope.withSnapshot(database, tokens, sessions,
                work = AccountSessionCoordinator.Work.TIMER_DISPLAY_READ, prepareCountProof = false) { scope ->
                val (access, rounds) = scope.borrow(database, tokens)
                if (rounds == null || source.session() != access.session || source.deviceId != access.capturedDeviceId ||
                    source.storageId != com.dayforge.data.local.LocalReplicaIdentity.readInTransaction(database))
                    return@withSnapshot CompanionTimerProof.PENDING
                // Visibility here comes from the verified replica, independent of UI filters.
                // A removed or repurposed habit can no longer own the displayed name.
                val habit = database.habitDao().getVisibleHabitById(habitId) ?: return@withSnapshot CompanionTimerProof.RETIRED
                if (habit.uuid != source.habitUuid || habit.habitType != HabitType.TIMER)
                    return@withSnapshot CompanionTimerProof.RETIRED
                val audit = trustSessionInTransaction(habit, session)
                val retained = audit.sessions.singleOrNull()
                val archive = RemoteTimerTerminalStorage(database).read(session)
                val original = archive?.let { RemoteTimerPrefixCodec.decode(it.prefixJson).first } ?: retained?.log
                val birth = retained?.head ?: rounds.completionRounds.timerBirth(session)
                if (birth != head || original == null || original.habitId != habitId || original.uuid != session)
                    return@withSnapshot CompanionTimerProof.PENDING
                val current = audit.displayedHead
                when {
                    current == null || current.activityUuid != habit.uuid -> CompanionTimerProof.PENDING
                    // A later round retires the question even if a Stop advanced the
                    // sequence while its local acknowledgement was still uncertain.
                    current.generation > head.generation -> CompanionTimerProof.RETIRED
                    current != head || original.timerNextCommandSequence != source.nextSequence -> CompanionTimerProof.PENDING
                    archive != null && audit.hasRemoteTerminal && retained?.log?.endTime != null &&
                        retained.log.uuid == session -> CompanionTimerProof.ENDED_ELSEWHERE
                    else -> CompanionTimerProof.PENDING
                }
            }
        } catch (failure: Exception) {
            if (failure is kotlinx.coroutines.CancellationException) throw failure
            // Missing proof stays unconfirmed. A later ordinary publication can repair it.
            android.util.Log.w("CompanionTimer", "Remote completion unavailable: " + failure.javaClass.simpleName)
            CompanionTimerProof.PENDING
        }
    }.distinctUntilChanged()

    /** Mutation validation selects exactly the affected session. Full read/trust/recovery
     * retain the original unfiltered scan and remain the independent retained-history oracle.
     */
    internal suspend fun trustSessionInTransaction(expected: HabitEntity, session: String): TimerTrustEvidence {
        require(isContractUuid(session))
        val audited = TrustCapture()
        val history = readEvidenceInTransaction(expected, com.dayforge.util.DateTimeUtils.today(), false,
            auditedSessions = audited, selectedSession = session)
        return TimerTrustEvidence(requireNotNull(audited.habit), history.roundHead, audited.sessions, audited.hasRemoteTerminal)
    }

    private suspend fun readEvidenceInTransaction(expected: HabitEntity, today: LocalDate, recovery: Boolean,
        recoveryScope: ReplicaFactRecoveryReadScope? = null,
        displayScope: RecurringDisplayReadScope? = null,
        auditedSessions: TrustCapture? = null, selectedSession: String? = null, retained: Boolean = false): TimerHistory {
        check(database.inTransaction()) { "TIMER_READ_TRANSACTION_REQUIRED" }
        check(recoveryScope == null || recovery)
        check(displayScope == null || !recovery && recoveryScope == null)
        val borrowed = recoveryScope?.borrow(database, tokens) ?: displayScope?.borrow(database, tokens)
        suspend fun observedAccess() = if (recovery) tokens.replicaObservationCoreAccess() else tokens.localCoreWriteAccess()
        val access = borrowed?.first ?: requireNotNull(observedAccess()) { "TIMER_SESSION_CHANGED" }
        val habit = requireNotNull(database.habitDao().getHabitById(expected.id))
        if (!recovery && habit.uuid == expected.uuid && habit != expected)
            throw HabitReadSnapshotChanged("TIMER_ACTIVITY_CHANGED")
        check(habit == expected && habit.appearance != null &&
            (if (recovery || retained) habit.habitType != HabitType.GOAL else habit.habitType == HabitType.TIMER) &&
            habit.completionPolicy == "recurring") { "TIMER_ACTIVITY_CHANGED" }
        require((recovery || retained || habit.targetValue > 0) && isContractUuid(habit.uuid)) { "TIMER_ACTIVITY_INVALID" }
        auditedSessions?.habit = habit
        val scope = if (borrowed != null) borrowed.second
            else NextCoreLocalIntentStore(database, tokens, sessions).captureDisplayedRoundsInTransaction()
        val metadata = scope?.completionRounds
        val head = scope?.let { it.pendingRestarts[habit.uuid]?.head ?: metadata?.head(habit.uuid) ?:
            requireNotNull(it.pendingInitials[habit.uuid]) { "TIMER_ROUND_REQUIRED" }.head }
        val known = metadata?.knownHeads(habit.uuid).orEmpty() + listOfNotNull(scope?.pendingInitials?.get(habit.uuid)?.head)
        val originals = if (selectedSession == null) originalStarts(habit.uuid) else {
            val starts = linkedMapOf<String, Pair<NextRequestOriginEntity, NextTimerIntent>>()
            commandOrigins(selectedSession).forEach { (origin, _) ->
                val hash = NextRequestSql.rowHash(database, "timer_command_outbox", "id=?", arrayOf(origin.queueId))
                collectStart(origin, decodeNextTimerIntent(origin.intentJson),
                    hash?.let { database.timeLogDao().getTimerCommand(origin.queueId) }, hash, habit.uuid, starts)
            }
            starts
        }
        auditStorage(habit.id, selectedSession)
        val logs = if (selectedSession == null) database.timeLogDao().getAllTimeLogsForHabit(habit.id)
            else listOfNotNull(database.timeLogDao().getTimeLogByUuid(selectedSession)).onEach {
                check(it.habitId == habit.id) { "TIMER_ACTIVITY_CHANGED" }
            }
        val revertSources = acceptedReverts(habit, selectedSession)
        val reverted = revertSources.keys
        val terminals = RemoteTimerTerminalStorage(database)
        val archived = if (selectedSession == null) terminals.idsForHabit(habit.uuid)
            else setOfNotNull(terminals.read(selectedSession)?.also { check(it.habitUuid == habit.uuid) }?.sessionUuid)
        val unseen = (originals.keys + archived).toMutableSet()
        if (scope != null && (selectedSession == null || selectedSession in archived || selectedSession !in originals))
            requireTimerOrigins(database, habit.uuid, selectedSession, unseen + logs.map { it.uuid })
        auditedSessions?.hasRemoteTerminal = archived.isNotEmpty()
        val terminalMetadata by lazy { Json.decodeFromString<ChallengeMetadata>(requireNotNull(scope).metadataJson) }
        suspend fun auditTerminal(id: String, fact: SyncV2Change?, log: TimeLogEntity?) {
            val original = originals[id]?.second
            val source = fact?.payload?.get("source_device_id")
            val fromPeer = original?.capturedDeviceId != null && source != null && source != JsonPrimitive(original.capturedDeviceId)
            if (!fromPeer && id !in archived) {
                // Pure peer facts have no locally controlled sequence. A foreign completion
                // carrying retained control state still needs its original local history.
                if (source != null && scope != null && source != JsonPrimitive(scope.access.deviceId) && log != null) {
                    check(log.timerControlGeneration == 0 && log.timerNextCommandSequence == 1 &&
                        log.timerLastCommandAt == null) { "TIMER_REMOTE_TERMINAL_REQUIRED" }
                }
                return
            }
            check(fromPeer && id in archived && scope != null) { "TIMER_REMOTE_TERMINAL_REQUIRED" }
            if (log == null) {
                val revert = checkNotNull(revertSources[id]?.singleOrNull()) { "TIMER_REMOTE_TERMINAL_PROJECTION_MISSING" }
                check(terminalMetadata.requireBirth("activity_event", revert, habit.uuid).head ==
                    terminalMetadata.requireBirth("activity_event", id, habit.uuid).head) { "TIMER_REMOTE_TERMINAL_REVERT_ROUND" }
            }
            check(requireNotNull(originals[id]).first.let { roundTimerIntent(it.intentJson) } != null)
            val row = requireNotNull(terminals.read(id)) { "TIMER_REMOTE_TERMINAL_REQUIRED" }
            RemoteTimerTerminalStore(database, tokens).audit(scope.access, row, log, fact, terminalMetadata)
        }
        check(logs.count { it.endTime == null } <= 1) { "TIMER_FAILURE_MULTIPLE_ACTIVE_SESSIONS" }
        val visible = ArrayList<TimeLogEntity>()
        val totals = linkedMapOf<LocalDate, Long>()
        var active: TimeLogEntity? = null
        var activeSegments = emptyList<TimerSegmentEntity>()
        for (chunk in logs.chunked(128)) {
          val acceptedRows = acceptedFactRows(database, chunk.map { it.uuid })
          val children = TimerHistoryRows.read(database, chunk.map { it.uuid })
          for (log in chunk) {
            currentCoroutineContext().ensureActive()
            unseen.remove(log.uuid)
            check(log.uuid !in reverted) { "TIMER_REVERTED_FACT_PRESENT" }
            val shadow = if (acceptedRows == null) accepted(log.uuid)
                else acceptedRows[log.uuid]?.let { decodeAccepted(log.uuid, it, true) }
            val sessionId = shadow?.payload?.getValue("metadata")?.jsonObject?.getValue("timer_session_id")?.let {
                require(it is JsonPrimitive && it.isString && isContractUuid(it.content)); it.content
            } ?: log.uuid
            val original = originals[sessionId]
            val segments = children.segments(database, log.uuid)
            val allocations = children.allocations(database, log.uuid)
            auditTerminal(log.uuid, shadow, log)
            check(isContractUuid(log.uuid) && log.durationSeconds in 0..86_400 && log.timerActiveElapsedMillis in 0..86_400_000 &&
                log.timerControlGeneration >= 0 && log.timerNextCommandSequence > 0 && log.accumulatedPauseMillis >= 0 &&
                log.timerTimezone in ZoneId.getAvailableZoneIds()) { "TIMER_STORAGE_INVALID" }
            if (segments.isNotEmpty()) validateSegments(log, segments)
            val source = original?.first?.let { roundTimerIntent(it.intentJson) }
            val pendingHead = source?.takeIf { it.context.head !in known }?.restartFrontier?.let { ref ->
                requireNotNull(scope) { "TIMER_PROFILE_REQUIRED" }
                NextRestartBindingStore(database).captured(scope.access, ref, source.timer.planQueueWatermark)
                ref.head
            }
            original?.let { (row, start) ->
                check(row.accountId == access.session.authentication.userId && start.command.sessionId == sessionId &&
                    Instant.parse(start.command.occurredAt).toEpochMilli() == log.startTime && start.command.timezone == log.timerTimezone) {
                    "TIMER_START_CHANGED"
                }
                auditCommand(row, start.command, access.session.authentication.userId)
            }
            if (shadow != null) {
                check(log.endTime != null) { "TIMER_FACT_INVALID" }
                val mapped = NextCommonFactMapper.duration(shadow, habit, log)
                check(mapped.session == log && mapped.allocations == allocations) { "TIMER_FACT_INVALID" }
                // A remote completed fact is already a full immutable duration proof. Do not
                // manufacture a local start or recompute its allocations from wall timestamps.
            } else {
                val (row, start) = requireNotNull(original) { "TIMER_START_PROOF_REQUIRED" }
                check(row.serverInstanceId == null || row.serverInstanceId == access.session.serverInstanceId &&
                    row.syncEpoch == access.session.syncEpoch) { "TIMER_START_CONTEXT_CHANGED" }
                check(start.capturedDeviceId == access.capturedDeviceId) { "TIMER_START_DEVICE_CHANGED" }
                val policy = NextTimerPolicyStore(database).policy(access, log.uuid)
                validateSegments(log, segments)
                check(log.timerNextCommandSequence > 1 && log.timerControlGeneration > 0 && log.timerLastCommandAt != null)
                val commands = commandOrigins(log.uuid).sortedBy { it.second.sequence }
                check(commands.size == log.timerNextCommandSequence - 1 && commands.map { it.second.sequence } == (1 until log.timerNextCommandSequence).toList()) {
                    "TIMER_COMMAND_CHAIN_REQUIRED"
                }
                commands.forEach { auditCommand(it.first, it.second, access.session.authentication.userId) }
                var running = true
                for ((index, entry) in commands.withIndex()) {
                    val command = entry.second
                    if (index == 0) require(command == start.command)
                    else when (command.commandType) {
                        "pause" -> { require(running); running = false }
                        "resume" -> { require(!running); running = true }
                        "stop" -> require(log.endTime != null && index == commands.lastIndex)
                        else -> error("TIMER_COMMAND_CHAIN_INVALID")
                    }
                    require(command.sequence == 1 || command.expectedControlGeneration == log.timerControlGeneration)
                    source?.let { birthSource ->
                        val next = requireNotNull(roundTimerIntent(entry.first.intentJson))
                        require(next.context.head == birthSource.context.head && next.capturedDeviceId == birthSource.capturedDeviceId)
                    }
                }
                check(log.endTime != null || log.isPaused == !running) { "TIMER_STATE_CHANGED" }
                check(Instant.parse(commands.last().second.occurredAt).toEpochMilli() == log.timerLastCommandAt) { "TIMER_COMMAND_TIME_CHANGED" }
                if (log.endTime == null) {
                    check(log.pausedAt == if (log.isPaused) log.timerLastCommandAt else null) { "TIMER_PAUSE_CHANGED" }
                    commands.lastOrNull { it.second.commandType == "pause" }?.second?.activeElapsedMs?.let {
                        check(log.timerActiveElapsedMillis == it) { "TIMER_ELAPSED_CHANGED" }
                    }
                }
                val runs = commands.map { it.second }.filter { it.commandType in setOf("start", "resume") }
                check(runs.size == segments.size) { "TIMER_SEGMENT_PROOF_REQUIRED" }
                for ((segment, command) in segments.zip(runs)) {
                    val closing = commands.getOrNull(command.sequence)?.second
                    check(segment.sequence == command.sequence && segment.startedAt == Instant.parse(command.occurredAt).toEpochMilli() &&
                        segment.endedAt == closing?.let { require(it.commandType in setOf("pause", "stop")); Instant.parse(it.occurredAt).toEpochMilli() }) {
                        "TIMER_SEGMENT_PROOF_CHANGED"
                    }
                }
                if (log.endTime == null) {
                    check(allocations.isEmpty()) { "TIMER_ACTIVE_ALLOCATION_INVALID" }
                } else {
                    check(!log.isPaused && log.pausedAt == null &&
                        log.timerActiveElapsedMillis / 1000 == log.durationSeconds.toLong() &&
                        log.timerActiveElapsedMillis in policy.targetSeconds.toLong() * 1000..policy.maxDurationSeconds.toLong() * 1000) {
                        "TIMER_COMPLETION_INVALID"
                    }
                    val stop = commands.singleOrNull { it.second.commandType == "stop" &&
                        it.second.sequence == log.timerNextCommandSequence - 1 } ?: error("TIMER_STOP_PROOF_REQUIRED")
                    check(Instant.parse(stop.second.occurredAt).toEpochMilli() == log.endTime &&
                        stop.second.activeElapsedMs == log.timerActiveElapsedMillis) { "TIMER_STOP_CHANGED" }
                    check(allocations == DurationDayAllocator.allocate(log.uuid, habit.id, requireNotNull(log.timerTimezone),
                        segments, log.timerActiveElapsedMillis) &&
                        allocations.fold(0L) { sum, a -> Math.addExact(sum, a.durationMillis) } == log.timerActiveElapsedMillis) {
                        "TIMER_ALLOCATION_INVALID"
                    }
                }
            }
            val birth = if (scope == null) null else {
                val acceptedBirth = if (shadow == null) metadata!!.timerBirth(log.uuid) else metadata!!.birth(log.uuid)
                acceptedBirth?.let { require(it.activityUuid == habit.uuid && it in known) { "TIMER_ROUND_INVALID" } }
                if (shadow != null) {
                    require(shadow.payload["external_event_id"] == JsonPrimitive(sessionId)) { "TIMER_SESSION_ID_CHANGED" }
                    val sessionBirth = metadata.timerBirth(sessionId)
                    require(sessionBirth != null && sessionBirth == acceptedBirth) { "TIMER_SESSION_BIRTH_REQUIRED" }
                }
                source?.let { require(it.context.head in known || it.context.head == pendingHead) { "TIMER_ROUND_INVALID" }
                    acceptedBirth?.let { birth -> require(it.context.head == birth) { "TIMER_ROUND_INVALID" } } }
                if (shadow != null) requireNotNull(acceptedBirth) { "TIMER_ROUND_BIRTH_REQUIRED" }
                else acceptedBirth ?: run {
                    requireNotNull(source) { "TIMER_ROUND_SOURCE_REQUIRED" }
                    require(source.capturedDeviceId == scope.access.deviceId && source.context.head?.activityUuid == habit.uuid)
                    require(database.nextRequestDao().acceptance(NEXT_TIMER, original.first.requestId) == null) {
                        "TIMER_ROUND_BIRTH_REQUIRED"
                    }
                    requireNotNull(source.context.head)
                }
            }
            auditedSessions?.sessions?.add(TimerTrustEvidence.Session(log, birth, segments, allocations))
            if (recovery || birth == head) {
                visible += log
                if (log.endTime == null) { active = log; activeSegments = segments }
                else {
                    allocations.forEach { allocation ->
                        val date = LocalDate.parse(allocation.localDate)
                        totals[date] = Math.addExact(totals[date] ?: 0L, allocation.durationMillis)
                    }
                }
            }
          }
        }
        // A verified revert can remove the displayed projection and its day rows. The original
        // device's evidence remains available for recovery after that removal.
        // Start receipts independently identify sessions even if both the log and archive
        // were lost. A cancelled local start normally has no completed duration shadow.
        for (chunk in unseen.chunked(128)) {
            val shadows = acceptedFactRows(database, chunk)
            for (id in chunk) {
                currentCoroutineContext().ensureActive()
                val fact = if (shadows == null) accepted(id) else shadows[id]?.let { decodeAccepted(id, it, true) }
                auditTerminal(id, fact, null)
            }
        }
        if (recoveryScope != null) recoveryScope.borrow(database, tokens)
        else if (displayScope != null) displayScope.borrow(database, tokens)
        else check(observedAccess() == access && (scope == null || tokens.localSyncAccess() == scope.access)) { "TIMER_SESSION_CHANGED" }
        return TimerHistory(today, Math.multiplyExact(habit.targetValue.toLong(), 60L), totals, visible, active, activeSegments, head)
    }

    /** Stream the retained index once; a habit's lifetime command count is not a read limit. */
    private suspend fun originalStarts(activity: String): Map<String, Pair<NextRequestOriginEntity, NextTimerIntent>> {
        val starts = linkedMapOf<String, Pair<NextRequestOriginEntity, NextTimerIntent>>()
        val page = ArrayList<String>(128)
        sql.query("SELECT requestId FROM next_request_origins WHERE kind=? AND (intentJson LIKE ? OR requestId IN " +
            "(SELECT commandId FROM timer_command_outbox WHERE activityUuid=?))", arrayOf(NEXT_TIMER, "%$activity%", activity)).use { c ->
            while (c.moveToNext()) {
                currentCoroutineContext().ensureActive()
                check(c.getType(0) == Cursor.FIELD_TYPE_STRING)
                page += c.getString(0)
                if (page.size == 128) {
                    originalStartPage(page, activity, starts)
                    page.clear()
                }
            }
        }
        if (page.isNotEmpty()) originalStartPage(page, activity, starts)
        return starts
    }

    /** Batch only SELECT hints, with the identical raw row hash and per-row oversized fallback. */
    private suspend fun originalStartPage(ids: List<String>, activity: String,
        starts: MutableMap<String, Pair<NextRequestOriginEntity, NextTimerIntent>>) {
        val originHints = NextRequestSql.boundedRowHashes(sql, "next_request_origins", "requestId", ids, NEXT_TIMER)
        if (originHints == null) {
            for (id in ids) {
                requireNotNull(NextRequestSql.rowHash(database, "next_request_origins", "kind=? AND requestId=?", arrayOf(NEXT_TIMER, id)))
                val row = requireNotNull(database.nextRequestDao().origin(NEXT_TIMER, id))
                val hash = NextRequestSql.rowHash(database, "timer_command_outbox", "id=?", arrayOf(row.queueId))
                collectStart(row, decodeNextTimerIntent(row.intentJson),
                    hash?.let { database.timeLogDao().getTimerCommand(row.queueId) }, hash, activity, starts)
            }
            return
        }
        require(ids.all { originHints[it] != null })
        val rows = database.nextRequestDao().origins(NEXT_TIMER, ids)
        require(rows.size == ids.size && rows.map { it.requestId }.toSet() == ids.toSet())
        // These original rows were just audited and bounded to 2 MiB. Decode on one CPU
        // dispatch per page, not one Room -> Default -> Room round trip per retained row.
        // Keep the same strict decoder and cancellation checkpoints; SQL stays in Room.
        val decoded = withContext(Dispatchers.Default) {
            rows.associate { row ->
                currentCoroutineContext().ensureActive()
                row.requestId to decodeNextTimerIntent(row.intentJson)
            }
        }
        val queueIds = rows.map { it.queueId }
        val queueHints = NextRequestSql.boundedRowHashes(sql, "timer_command_outbox", "id", queueIds)
        if (queueHints == null) {
            for (row in rows) {
                val hash = NextRequestSql.rowHash(database, "timer_command_outbox", "id=?", arrayOf(row.queueId))
                collectStart(row, decoded.getValue(row.requestId),
                    hash?.let { database.timeLogDao().getTimerCommand(row.queueId) }, hash, activity, starts)
            }
            return
        }
        val present = queueIds.filter { queueHints[it] != null }
        val queued = if (present.isEmpty()) emptyList() else database.timeLogDao().getTimerCommands(present)
        val commands = queued.associateBy { it.id }
        require(commands.size == queued.size && commands.keys == present.toSet())
        for (row in rows) collectStart(row, decoded.getValue(row.requestId),
            commands[row.queueId], queueHints[row.queueId], activity, starts)
    }

    private suspend fun collectStart(row: NextRequestOriginEntity, intent: NextTimerIntent,
        queued: TimerCommandEntity?, queuedHash: String?,
        activity: String, starts: MutableMap<String, Pair<NextRequestOriginEntity, NextTimerIntent>>) {
        currentCoroutineContext().ensureActive()
        require(row.queueId > 0)
        val command = intent.command
        require(command.commandId == row.requestId && isContractUuid(command.sessionId))
        require((queued == null) == (queuedHash == null))
        queued?.let {
            require(it.id == row.queueId && queuedHash == row.sourceHash && timerRequest(it) == command.copy(startPolicy = null))
        }
        if (command.commandType == "start" && command.startPolicy != null && command.activityUuid == activity) {
            command.startPolicy.validate()
            require(intent.planQueueWatermark != null && intent.planQueueWatermark >= 0 &&
                (intent.planPredecessorId == null || isContractUuid(intent.planPredecessorId)) &&
                (intent.capturedDeviceId == null || isContractUuid(intent.capturedDeviceId)))
            check(starts.put(command.sessionId, row to intent) == null) { "TIMER_DUPLICATE_START" }
        }
    }

    private suspend fun accepted(id: String, duration: Boolean = true): SyncV2Change? {
        NextRequestSql.rowHash(database, "sync_entity_state", "entityType=? AND entityUuid=?", arrayOf("activity_event", id)) ?: return null
        val state = requireNotNull(database.syncOutboxDao().getState("activity_event", id))
        return decodeAccepted(id, state, duration)
    }

    private fun decodeAccepted(id: String, state: com.dayforge.data.local.entity.SyncEntityStateEntity,
        duration: Boolean): SyncV2Change {
        check(!state.deleted && state.payloadJson != null && state.payloadHash == syncPayloadHash(state.payloadJson)) { "TIMER_FACT_INVALID" }
        val body = Json.parseToJsonElement(state.payloadJson).jsonObject
        return SyncV2Change(0, "activity_event", id, "upsert", state.revision, body,
            body.getValue("updated_at").jsonPrimitive.content).also {
                if (duration) NextCommonFactMapper.validateDurationSnapshot(it) else NextCommonFactMapper.validateOrdinaryFactSnapshot(it)
            }
    }

    private suspend fun acceptedReverts(habit: HabitEntity, selectedSession: String? = null): Map<String, List<String>> {
        val ids = sql.query("SELECT entityUuid FROM sync_entity_state WHERE entityType=? AND payloadJson LIKE ? AND payloadJson LIKE ?" +
            if (selectedSession == null) "" else " AND payloadJson LIKE ?",
            if (selectedSession == null) arrayOf("activity_event", "%${habit.uuid}%", "%\"event_type\"%:%\"revert\"%")
            else arrayOf("activity_event", "%${habit.uuid}%", "%\"event_type\"%:%\"revert\"%", "%$selectedSession%"))
            .use { c -> buildList { while (c.moveToNext()) add(c.getString(0)) } }
        return ids.mapNotNull { id ->
            val state = requireNotNull(accepted(id, duration = false))
            if (state.payload["activity_uuid"] == JsonPrimitive(habit.uuid) && state.payload["event_type"] == JsonPrimitive("revert"))
                NextCommonFactMapper.revert(state, habit) to id else null
        }.groupBy({ it.first }, { it.second })
    }

    private suspend fun commandOrigins(session: String): List<Pair<NextRequestOriginEntity, TimerCommandRequest>> {
        val ids = sql.query("SELECT requestId FROM next_request_origins WHERE kind=? AND (intentJson LIKE ? OR requestId IN " +
            "(SELECT commandId FROM timer_command_outbox WHERE sessionUuid=?))", arrayOf(NEXT_TIMER, "%$session%", session))
            .use { c -> buildList { while (c.moveToNext()) add(c.getString(0)) } }
        return ids.mapNotNull { id ->
            requireNotNull(NextRequestSql.rowHash(database, "next_request_origins", "kind=? AND requestId=?", arrayOf(NEXT_TIMER, id)))
            val row = requireNotNull(database.nextRequestDao().origin(NEXT_TIMER, id))
            val command = decodeNextTimerIntent(row.intentJson).command
            if (command.sessionId == session) row to command else null
        }.also { rows -> require(rows.map { it.second.sequence }.distinct().size == rows.size) }
    }

    /** Verify retained original journals with their OWN capture, not today's device/epoch. Read-only. */
    private suspend fun auditCommand(origin: NextRequestOriginEntity, command: TimerCommandRequest, account: String) {
        val args = arrayOf<Any>(NEXT_TIMER, origin.requestId)
        val originHash = requireNotNull(NextRequestSql.rowHash(database, "next_request_origins", "kind=? AND requestId=?", args))
        require(origin.accountId == account && origin.protocol == 5 && origin.queueId > 0 && command.commandId == origin.requestId)
        val transmissionHash = NextRequestSql.rowHash(database, "next_transmissions", "kind=? AND requestId=?", args)
        val acceptanceHash = NextRequestSql.rowHash(database, "next_acceptances", "kind=? AND requestId=?", args)
        val sent = if (transmissionHash == null) null else requireNotNull(database.nextRequestDao().transmission(NEXT_TIMER, origin.requestId)).also {
            require(it.protocol == 5 && it.accountId == account && it.queueId == origin.queueId &&
                (origin.serverInstanceId == null || it.serverInstanceId == origin.serverInstanceId && it.syncEpoch == origin.syncEpoch) &&
                it.wireHash == nextRequestHash(it.wireBytes))
            require(validateNextTimerEnvelope(origin.intentJson, it.wireBytes, it.deviceId) == command)
        }
        if (acceptanceHash == null) {
            require(NextRequestSql.rowHash(database, "timer_command_outbox", "id=?", arrayOf(origin.queueId)) == origin.sourceHash)
            require(timerRequest(requireNotNull(database.timeLogDao().getTimerCommand(origin.queueId))) == command.copy(startPolicy = null))
        } else {
            requireNotNull(sent)
            val receipt = requireNotNull(database.nextRequestDao().acceptance(NEXT_TIMER, origin.requestId))
            require(receipt.originHash == originHash && receipt.transmissionHash == transmissionHash &&
                receipt.resultHash == nextRequestHash(receipt.resultJson.toByteArray(Charsets.UTF_8)))
            val result = decodeFrozenSyncRequest(receipt.resultJson.toByteArray(Charsets.UTF_8), TimerCommandResult.serializer())
            require(result.status == "applied")
            NextTimerResultMapper.validate(command, result, sent.deviceId)
            require(database.timeLogDao().getTimerCommand(origin.queueId) == null)
        }
    }

    private fun validateSegments(log: TimeLogEntity, segments: List<TimerSegmentEntity>) {
        check(segments.isNotEmpty() && segments.first().startedAt == log.startTime &&
            segments.all { it.sessionUuid == log.uuid && it.sequence > 0 && it.startedAt >= log.startTime &&
                (it.endedAt == null || it.endedAt >= it.startedAt) } && segments.zipWithNext().all { (a, b) ->
                a.sequence < b.sequence && a.endedAt != null && a.endedAt <= b.startedAt } &&
            segments.count { it.endedAt == null } == if (log.endTime != null || log.isPaused) 0 else 1) { "TIMER_FAILURE_INVALID_SEGMENTS" }
    }

    private fun auditStorage(habitId: Long, selectedSession: String? = null) {
        for ((table, where, args, text, optional) in listOf(
            Storage("timelogs", "habitId=?", arrayOf<Any>(habitId), setOf("uuid", "timerTimezone"), setOf("endTime", "pausedAt", "timerLastCommandAt", "timerElapsedRealtimeAnchor", "timerBootCount")),
            Storage("timelog_day_allocations", "habitId=?", arrayOf<Any>(habitId), setOf("sessionUuid", "localDate", "timezone"), emptySet()),
            Storage("timer_segments", "sessionUuid IN (SELECT uuid FROM timelogs WHERE habitId=?)", arrayOf<Any>(habitId), setOf("sessionUuid"), setOf("endedAt"))
        )) sql.query("SELECT * FROM $table WHERE $where" + if (selectedSession == null) "" else
            if (table == "timelogs") " AND uuid=?" else " AND sessionUuid=?",
            if (selectedSession == null) args else args + selectedSession).use { c ->
            while (c.moveToNext()) for (i in 0 until c.columnCount) {
                val name = c.getColumnName(i)
                check((name in optional && c.isNull(i)) || c.getType(i) == if (name in text) Cursor.FIELD_TYPE_STRING else Cursor.FIELD_TYPE_INTEGER) { "TIMER_STORAGE_INVALID" }
                if (name in storageInts && !c.isNull(i)) check(c.getLong(i) in Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong()) { "TIMER_STORAGE_INVALID" }
                if (name == "isPaused") check(c.getLong(i) in 0..1) { "TIMER_STORAGE_INVALID" }
            }
        }
    }
    private data class Storage(val table: String, val where: String, val args: Array<Any>, val text: Set<String>, val optional: Set<String>)
    private val storageInts = setOf("durationSeconds", "timerNextCommandSequence", "timerControlGeneration", "timerBootCount", "sequence")
}
