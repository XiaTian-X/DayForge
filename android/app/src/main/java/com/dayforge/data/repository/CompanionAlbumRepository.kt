package com.dayforge.data.repository

import com.dayforge.data.local.HabitDatabase
import com.dayforge.data.local.LocalDataSession
import com.dayforge.data.local.TokenManager
import com.dayforge.data.local.businessDate
import com.dayforge.data.local.entity.HabitEntity
import com.dayforge.data.model.HabitType
import com.dayforge.domain.model.ChallengeRoundHead
import com.dayforge.domain.model.CheckHistory
import com.dayforge.domain.model.CountSummary
import com.dayforge.domain.model.TimerHistory
import com.dayforge.domain.service.AccountSessionCoordinator
import com.dayforge.domain.service.FailureCheckerUtils
import com.dayforge.domain.service.StrictFailureState
import java.time.LocalDate
import java.time.ZoneId
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject

/** One leaf per verified original round. No request bytes, source facts or credentials escape. */
internal data class CompanionMemory(val head: ChallengeRoundHead, val title: String, val days: Int,
    val target: Int, val confirmedDays: Int, val qualified: Boolean)

internal data class CompanionAlbum(val entries: List<CompanionMemory>, val incomplete: Boolean)

/** SELECT-only, account-bound reconstruction. Never adopts a closure or restart lacking an explicit confirmation. */
internal class CompanionAlbumRepository(private val db: HabitDatabase, private val tokens: TokenManager,
    private val sessions: AccountSessionCoordinator) {
    private val replica = ReplicaPresentationRepository(db, tokens, sessions)
    private val completions = RecurringCompletionEvidenceReader(db, tokens, sessions)
    private val timers = TimerHistoryReader(db, tokens, sessions)

    val changes: Flow<Unit> get() = combine(db.invalidationTracker.createFlow(
        "habits", "completions", "count_days", "timelogs", "timer_segments", "timelog_day_allocations",
        "sync_entity_state", "sync_outbox", "timer_command_outbox", "remote_timer_terminals",
        "next_sync_state", "next_challenge_state", "next_challenge_births", "next_challenge_rounds",
        "next_request_origins", "next_transmissions", "next_acceptances", "next_rejections",
        "next_structural_dependencies", "next_structural_supersessions", "next_abandoned_requests",
        "next_restart_materializations", "next_restart_plan_proofs", "next_replica_fence"
    ), tokens.personalDisplayChanges) { _, _ -> Unit }

    suspend fun read(expected: LocalDataSession): CompanionAlbum =
        sessions.exclusive(AccountSessionCoordinator.Work.FACT_HISTORY_READ) { readWhileAccountLocked(expected) }

    /** Equipment changes hold this same account lock across verification and preference CAS. */
    internal suspend fun readWhileAccountLocked(expected: LocalDataSession): CompanionAlbum =
        RecurringDisplayReadScope.withSnapshotWhileAccountLocked(db, tokens, sessions, prepareCountProof = false) { scope ->
            val (core, rounds) = scope.borrow(db, tokens)
            check(core.session == expected && replica.isOpenWhileAccountLocked() &&
                tokens.currentOrdinaryDisplaySession() == expected && core.capabilities?.contains("sync.read") != false) {
                "COMPANION_ALBUM_ACCESS_CHANGED"
            }
            val requests = confirmationRequests()
            if (rounds == null || requests.isEmpty()) return@withSnapshotWhileAccountLocked CompanionAlbum(emptyList(), requests.isNotEmpty())

            val audit = NextStructuralCausalStore(db)
            var incomplete = false
            val records = linkedMapOf<ChallengeRoundHead, CompanionMemory>()
            // Reuse only the local result of this snapshot's complete retained-history audit.
            val ordinary = mutableMapOf<String, RecurringCompletionEvidenceReader.Retained>()
            val duration = mutableMapOf<String, TimerTrustEvidence>()
            for ((id, linked) in requests) {
                if (!linked) { incomplete = true; continue }
                currentCoroutineContext().ensureActive()
                val origin = requireNotNull(db.nextRequestDao().origin(NEXT_OPERATION, id))
                val source = roundOperationIntent(origin.intentJson)
                if (source == null) { incomplete = true; continue }
                val confirmation = requireNotNull(source.confirmation)
                val head = requireNotNull(source.context.head)
                val original = NextStructureMapper.confirmedPlan(source)
                val current = db.habitDao().getVisibleHabitByUuid(head.activityUuid)
                if (current == null || current.completionPolicy != "recurring" ||
                    !verifiedOrigin(id, origin.queueId, source, rounds, audit)) {
                    incomplete = true
                    continue
                }
                if (head in records) continue
                val day = LocalDate.parse(confirmation.date)
                val zone = ZoneId.of(confirmation.zoneId)
                val progress = if (original.habitType == HabitType.TIMER) {
                    val evidence = duration.getOrPut(current.uuid) { timers.retainedInTransaction(current, day, scope) }
                    timerProgress(original, head, day, zone, evidence)
                } else {
                    val evidence = ordinary.getOrPut(current.uuid) { completions.retainedInTransaction(current, day, scope) }
                    ordinaryProgress(original, head, day, zone, evidence)
                }
                if (progress == null || (progress.days < confirmation.days || progress.failed) &&
                    !CompanionAlbumCoverage(db, rounds).explainsCorrection(current, head, progress.ids,
                        original.habitType == HabitType.TIMER)) {
                    incomplete = true
                    continue
                }
                val target = requireNotNull(original.targetCycles)
                records[head] = CompanionMemory(head, original.name, progress.days, target, confirmation.days,
                    !progress.failed && progress.days >= target)
            }
            CompanionAlbum(records.values.toList(), incomplete)
        }

    // A metric note can equal the marker name without having a structural dependency.
    // Check the top-level key before treating a missing round or dependency as missing proof.
    private suspend fun confirmationRequests(): List<Pair<String, Boolean>> = buildList {
        db.openHelper.writableDatabase.query(
            """SELECT o.requestId,d.operationId,o.intentJson FROM next_request_origins o LEFT JOIN next_structural_dependencies d
               ON d.kind=o.kind AND d.operationId=o.requestId
               WHERE o.kind=? AND instr(o.intentJson, '"companion_confirmation"')>0
               ORDER BY d.logicalOrder DESC""", arrayOf(NEXT_OPERATION)).use { cursor ->
            while (cursor.moveToNext()) {
                currentCoroutineContext().ensureActive()
                val fields = Json.parseToJsonElement(cursor.getString(2)).jsonObject
                if ("companion_confirmation" in fields) add(cursor.getString(0) to !cursor.isNull(1))
            }
        }
    }

    private suspend fun verifiedOrigin(id: String, queue: Long, source: NextRoundOperationIntent,
        rounds: NextRoundWriteScope, audit: NextStructuralCausalStore): Boolean {
        val head = requireNotNull(source.context.head)
        val uuid = head.activityUuid
        check(source.operation.operationId == id && source.operation.entityUuid == uuid)
        val restart = source.restartFrontier
        if (restart != null) {
            check(restart.head == head)
            // A local projection may legally remain on a rejected restart. Its
            // descendants must not grant a leaf before the conflict is resolved.
            var link: NextRestartReference? = restart
            var watermark = queue
            val store = NextRestartStore(db)
            while (link != null) {
                val ref = link
                val key = arrayOf<Any>(NEXT_OPERATION, ref.operationId)
                if (db.nextSyncStateDao().rejection(NEXT_OPERATION, ref.operationId) != null ||
                    NextRequestSql.rowHash(db, "next_abandoned_requests", "kind=? AND requestId=?", key) != null)
                    return false
                val original = store.original(rounds.access, ref.operationId)
                check(original.reference == ref && original.row.queueId < watermark)
                watermark = original.row.queueId
                link = original.value.restartFrontier
            }
        } else if (!rounds.completionRounds.contains(uuid, head) &&
            rounds.pendingInitials[uuid]?.head != head) return false
        val chain = try {
            audit.recoveryLineage(id, rounds.access)
        } catch (failure: NextRequestException) {
            if (failure.reason == NextRequestException.Reason.LOCALLY_ABANDONED) return false
            throw failure
        }
        val logical = chain.links.single { it.logicalKey.requestId == id }
        check(logical.entityType == "plan_node" && logical.entityUuid == uuid && logical.logicalQueueId == queue &&
            logical.actualKey.requestId == chain.actualRequestId && logical.dependencyHash != null)
        return chain.links.none { it.state == NextRecoveryRequestState.PERMANENT_REJECTION }
    }

    private class Progress(val days: Int, val failed: Boolean, val ids: Set<String>)

    private fun ordinaryProgress(plan: HabitEntity, head: ChallengeRoundHead, day: LocalDate, zone: ZoneId,
        evidence: RecurringCompletionEvidenceReader.Retained): Progress? {
        val facts = evidence.byRound[head].orEmpty()
        val ids = facts.mapTo(hashSetOf()) { it.uuid }
        if (plan.habitType == HabitType.CHECK_IN) {
            val history = CheckHistory(day, facts, head)
            return Progress(history.qualifiedDates.size, FailureCheckerUtils.checkHasFailed(plan, history, zone), ids)
        }
        check(plan.habitType == HabitType.COUNTING)
        val quantities = mutableMapOf<LocalDate, Long>()
        for (fact in facts) {
            val date = fact.businessDate
            if (date !in evidence.policies) return null
            quantities[date] = Math.addExact(quantities[date] ?: 0L, fact.value.toLong())
        }
        val summary = CountSummary.fromValues(day,
            CountSummary.Values.create(evidence.policies, quantities, emptySet(), emptyMap()),
            evidence.policies[day], head, null)
        return Progress(summary.qualifiedDates.size, FailureCheckerUtils.countHasFailed(plan, summary, zone), ids)
    }

    private fun timerProgress(plan: HabitEntity, head: ChallengeRoundHead, day: LocalDate, zone: ZoneId,
        evidence: TimerTrustEvidence): Progress? {
        val round = evidence.sessions.filter { it.head == head }
        val active = round.singleOrNull { it.log.endTime == null }
        val history = TimerHistory(day, Math.multiplyExact(plan.targetValue.toLong(), 60L), evidence.completedMillis(head),
            round.map { it.log }, active?.log, active?.segments.orEmpty(), head)
        val result = FailureCheckerUtils.timerFailure(plan, history, zone)
        if (result == StrictFailureState.AWAITING_TIMER_SETTLEMENT) return null
        return Progress(history.qualifiedDates.size, result == StrictFailureState.FAILED,
            round.filter { it.log.endTime != null }.mapTo(hashSetOf()) { it.log.uuid })
    }
}
