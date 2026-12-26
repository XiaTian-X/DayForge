package com.dayforge

import android.content.Context
import androidx.room.withTransaction
import com.dayforge.data.local.DatabaseRuntimeHost
import com.dayforge.data.local.HabitDatabase
import com.dayforge.data.local.LocalDataSession
import com.dayforge.data.local.entity.TimeLogEntity
import com.dayforge.data.local.entity.TimerCommandEntity
import com.dayforge.data.model.HabitType
import com.dayforge.data.repository.NEXT_OPERATION
import com.dayforge.data.repository.NEXT_TIMER
import com.dayforge.data.repository.NextRequestSql
import com.dayforge.data.repository.TimerCompletionFollowUpClaim
import com.dayforge.data.repository.nextRestartDatabaseProof
import com.dayforge.data.repository.roundOperationIntent
import com.dayforge.data.repository.roundTimerIntent
import com.dayforge.data.repository.timerRequest
import com.dayforge.domain.model.TimerStopOrigin
import com.dayforge.domain.model.initialChallengeRoundHead
import com.dayforge.domain.model.isContractUuid
import com.dayforge.domain.service.DurationDayAllocator
import kotlinx.serialization.json.JsonPrimitive
import org.json.JSONArray
import org.json.JSONObject

/** Read the original Android facts. No receipt is interpreted as a write permission. */
internal class ContinuityProof(
    private val host: DatabaseRuntimeHost,
    private val owner: LocalDataSession,
    private val device: String,
    private val stretch: String,
    private val reading: String
) {
    private val head = initialChallengeRoundHead(reading)

    private suspend fun HabitDatabase.hashes() = mapOf(
        "queue" to nextRestartDatabaseProof(this, only = setOf("sync_outbox", "next_request_origins", "timer_metric_stops")),
        "facts" to nextRestartDatabaseProof(this, only = setOf("completions")),
        "timer" to nextRestartDatabaseProof(this, only = setOf("timelogs", "timer_segments",
            "timelog_day_allocations", "timer_command_outbox"))
    )

    suspend fun verifyUnchanged(expected: JSONObject) = host.withGraph { graph ->
        val actual = graph.database.withTransaction { graph.database.hashes() }
        check(actual.all { (field, hash) -> hash == expected.getString(field) })
    }

    /** Keep the old immutable origins bound to their own operations across new commands. */
    suspend fun origins(): Map<String, String> = host.withGraph { graph ->
        val db = graph.database
        db.withTransaction {
            val requests = db.syncOutboxDao().getAll().map { NEXT_OPERATION to it.operationId } +
                db.timeLogDao().getPendingTimerCommands().map { NEXT_TIMER to it.commandId }
            val result = requests.associate { (kind, id) ->
                "$kind/$id" to requireNotNull(NextRequestSql.rowHash(db, "next_request_origins",
                    "kind=? AND requestId=?", arrayOf(kind, id)))
            }
            check(result.size == requests.size)
            result
        }
    }

    suspend fun confirmTimer(app: Context, session: String) = host.withGraph { graph ->
        val stop = graph.nextTimerWriter.pendingMetricStops().single()
        check(stop.sessionUuid == session && stop.ownerSession == owner && stop.goalPending)
        val source = requireNotNull(stop.source)
        val claim = requireNotNull(stop.goal)
        check(source.sessionUuid == session && source.habitUuid == reading && source.nextSequence == 4)
        check(claim == TimerCompletionFollowUpClaim.displayed(stop.habit, source))
        graph.habitRepository.applyTimerGoal(app, claim, complete = true, stopSessionUuid = session)
        check(graph.database.timerMetricStopDao().get(session) == stop.row.copy(goalStage = "resolved"))
        check(graph.nextTimerWriter.pendingMetricStops().isEmpty())
    }

    suspend fun state(phase: String, checkFact: String): JSONObject = host.withGraph { graph ->
        val db = graph.database
        val count = when (phase) {
            "check" -> 0
            "running" -> 1
            "paused" -> 2
            "settled", "confirmed", "restored" -> 4
            else -> error("Unrecognized stage")
        }
        val confirmed = phase == "confirmed" || phase == "restored"
        val pending = phase == "settled"
        val data = db.withTransaction {
            val result = JSONObject()
            db.hashes().forEach { (key, value) -> result.put(key, value) }
            db.checkRecords(checkFact, count, confirmed)
            val dao = db.timeLogDao()
            val commands = dao.getPendingTimerCommands()
            check(dao.countRejectedTimerCommands() == 0 && dao.countPendingTimerCommands() == count)
            check(commands.map { it.commandType } == listOf("start", "pause", "resume", "stop").take(count))
            val session = commands.firstOrNull()?.sessionUuid
            val log = session?.let {
                check(isContractUuid(it))
                db.checkTimer(it, commands, confirmed)
            }
            val millis = log?.timerActiveElapsedMillis ?: 0L
            val allocated = if (log == null) 0L else dao.getDayAllocations(log.uuid).sumOf { it.durationMillis }
            check(allocated == if (count == 4) millis else 0L)
            check(dao.getActiveTimeLog() == log?.takeUnless { count == 4 })
            val stage = when {
                pending -> "pending"
                confirmed -> "resolved"
                else -> "none"
            }
            check(db.timerMetricStopDao().outstanding(null).size == if (pending) 1 else 0)
            result.put("commands", JSONArray(commands.map { it.commandType })).put("session", session ?: JSONObject.NULL)
                .put("state", when (count) { 0 -> "none"; 1 -> "running"; 2 -> "paused"; else -> "stopped" })
                .put("goal", stage).put("millis", millis).put("allocated", allocated)
        }
        if (pending) {
            val pendingStop = graph.nextTimerWriter.pendingMetricStops().single()
            val source = requireNotNull(pendingStop.source)
            check(pendingStop.sessionUuid == data.getString("session") && pendingStop.ownerSession == owner)
            check(pendingStop.goalPending && pendingStop.stopSequence == 4 && source.sessionUuid == pendingStop.sessionUuid)
            check(source.habitUuid == reading && source.challengeHead == head && source.nextSequence == 4)
            check(pendingStop.goal == TimerCompletionFollowUpClaim.displayed(pendingStop.habit, source))
        } else check(graph.nextTimerWriter.pendingMetricStops().isEmpty())
        data
    }

    private suspend fun HabitDatabase.origin(kind: String, id: String, row: Long) =
        requireNotNull(nextRequestDao().origin(kind, id)).also { original ->
            check(original.kind == kind && original.protocol == 5 && original.requestId == id && original.queueId == row)
            check(original.accountId == owner.authentication.userId && original.serverInstanceId == owner.serverInstanceId &&
                original.syncEpoch == owner.syncEpoch)
            val table = if (kind == NEXT_OPERATION) "sync_outbox" else "timer_command_outbox"
            check(NextRequestSql.rowHash(this, table, "id=?", arrayOf(row)) == original.sourceHash)
            check(NextRequestSql.rowHash(this, "next_request_origins", "kind=? AND requestId=?",
                arrayOf(kind, id)) == NextRequestSql.immutableOriginHash(original))
        }

    private suspend fun HabitDatabase.checkRecords(checkFact: String, count: Int, confirmed: Boolean) {
        check(isContractUuid(checkFact))
        val habit = requireNotNull(habitDao().getVisibleHabitByUuid(stretch))
        check(!habit.isActive && habit.habitType == HabitType.CHECK_IN && habit.name == "Stretch" &&
            habit.targetValue == 1 && habit.targetCycles == 1)
        val fact = completionDao().getAllCompletionsOnce().single()
        check(fact.habitId == habit.id && fact.uuid == checkFact && fact.habitUuid == stretch && fact.value == 1)
        val items = syncOutboxDao().getAll()
        check(syncOutboxDao().countDeadLetters() == 0)
        val checked = initialChallengeRoundHead(stretch)
        val plans = mutableListOf<String>()
        val awards = mutableListOf<String>()
        for (item in items) {
            check(item.action == "upsert")
            val record = origin(NEXT_OPERATION, item.operationId, item.id)
            check(record.sourceHash == NextRequestSql.sourceHash(item))
            val source = requireNotNull(roundOperationIntent(record.intentJson))
            val operation = source.operation
            check(source.capturedDeviceId == device && operation.operationId == item.operationId &&
                operation.entityUuid == item.entityUuid)
            when (item.recordType) {
                "completion" -> {
                    check(item.entityUuid == checkFact && item.referenceUuid == stretch)
                    check(source.context.head == checked && source.confirmation == null &&
                        operation.payload["activity_uuid"] == JsonPrimitive(stretch))
                }
                "habit" -> {
                    plans += item.entityUuid
                    check(source.context.head == initialChallengeRoundHead(item.entityUuid))
                    source.confirmation?.let {
                        check(it.days == 1)
                        awards += item.entityUuid
                    }
                }
                else -> error("Unexpected non-timer operation")
            }
        }
        check(items.size == plans.size + 1)
        val expectedPlans = buildList {
            add(stretch)
            add(stretch)
            if (count != 0) add(reading)
            if (confirmed) add(reading)
        }
        check(plans == expectedPlans)
        check(awards == if (confirmed) listOf(stretch, reading) else listOf(stretch))
        check((habitDao().getVisibleHabitByUuid(reading) == null) == (count == 0))
        for ((table, expected) in mapOf(
            "timelogs" to if (count == 0) 0 else 1, "timer_metric_stops" to if (count == 4) 1 else 0,
            "next_request_origins" to items.size + count
        )) {
            openHelper.writableDatabase.query("SELECT COUNT(*) FROM $table").use { c ->
                check(c.moveToFirst() && c.getInt(0) == expected)
            }
        }
    }

    private suspend fun HabitDatabase.checkTimer(
        session: String,
        commands: List<TimerCommandEntity>,
        confirmed: Boolean
    ): TimeLogEntity {
        val habit = requireNotNull(habitDao().getVisibleHabitByUuid(reading))
        check(habit.isActive == !confirmed && habit.habitType == HabitType.TIMER && habit.name == "Read" &&
            habit.targetValue == 1 && !habit.isCountdown && habit.targetCycles == 1)
        val dao = timeLogDao()
        val log = dao.getAllTimeLogsForHabit(habit.id).single()
        check(log.uuid == session && log.habitId == habit.id && log.timerControlGeneration == 1)
        val count = commands.size
        check(commands.map { it.commandId }.distinct().size == count)
        check(log.timerNextCommandSequence == count + 1 && log.timerLastCommandAt == commands.last().occurredAt)
        for ((index, row) in commands.withIndex()) {
            check(row.sessionUuid == session && row.sequence == index + 1)
            check(row.expectedControlGeneration == if (index == 0) 0 else 1)
            val original = origin(NEXT_TIMER, row.commandId, row.id)
            val typed = requireNotNull(roundTimerIntent(original.intentJson))
            val command = typed.timer.command
            check(typed.capturedDeviceId == device && typed.context.head == head)
            check(command.copy(startPolicy = null) == timerRequest(row))
            if (index == 0) {
                check(row.activityUuid == reading && row.timezone == log.timerTimezone && row.occurredAt == log.startTime)
                val policy = requireNotNull(command.startPolicy)
                check(policy.targetSeconds == 60 && !policy.isCountdown && policy.maxDurationSeconds == 180)
            } else check(command.startPolicy == null)
        }
        val segments = dao.getTimerSegments(session)
        val allocations = dao.getDayAllocations(session)
        val first = segments.first()
        check(first.sequence == 1 && first.startedAt == log.startTime)
        val total = log.timerActiveElapsedMillis
        if (count == 1) {
            check(first.endedAt == null && total == 0L && !log.isPaused && log.timerElapsedRealtimeAnchor != null)
        } else {
            val pause = commands[1]
            check(first.endedAt == pause.occurredAt && pause.activeElapsedMillis == pause.occurredAt - first.startedAt)
            check(requireNotNull(pause.activeElapsedMillis) > 0)
            if (count == 2) {
                check(total == pause.activeElapsedMillis && log.isPaused && log.pausedAt == pause.occurredAt)
            }
        }
        if (count < 4) {
            check(segments.size == 1 && allocations.isEmpty() && log.endTime == null && log.durationSeconds == 0)
            check(timerMetricStopDao().get(session) == null && log.accumulatedPauseMillis == 0L)
        } else {
            val resume = commands[2]
            val stop = commands[3]
            check(segments.size == 2 && resume.occurredAt > commands[1].occurredAt)
            check(segments.last().let { it.sequence == 3 && it.startedAt == resume.occurredAt && it.endedAt == stop.occurredAt })
            check(log.accumulatedPauseMillis == resume.occurredAt - commands[1].occurredAt)
            check(total in 60_000L..180_000L && total == stop.activeElapsedMillis)
            check(segments.sumOf { requireNotNull(it.endedAt) - it.startedAt } == total)
            check(!log.isPaused && log.endTime == stop.occurredAt && log.durationSeconds.toLong() == total / 1000)
            check(allocations == DurationDayAllocator.allocate(session, habit.id, requireNotNull(log.timerTimezone), segments, total))
            check(allocations.count { it.durationMillis >= 60_000L } == 1)
            val row = requireNotNull(timerMetricStopDao().get(session))
            check(row.stopCommandId == stop.commandId && row.stopSequence == 4 && row.stoppedAt == stop.occurredAt)
            check(row.habitUuid == reading && row.accountId == owner.authentication.userId && row.deviceId == device)
            check(row.origin == TimerStopOrigin.SCREEN.name && row.metricStage == "inactive" && row.goalClaim != null)
            check(row.goalStage == if (confirmed) "resolved" else "pending")
        }
        return log
    }
}
