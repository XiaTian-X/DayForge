package com.dayforge.data.repository

import android.content.Intent
import android.os.Build
import android.os.ParcelFileDescriptor
import android.util.Base64
import androidx.activity.ComponentActivity
import androidx.room.withTransaction
import androidx.test.platform.app.InstrumentationRegistry
import com.dayforge.data.api.NextSyncHttp
import com.dayforge.data.api.NextSyncHttpFailure
import com.dayforge.data.api.dto.*
import com.dayforge.data.api.encodeSyncRequest
import com.dayforge.data.local.DatabaseEpochGraph
import com.dayforge.data.local.LocalSyncAccess
import com.dayforge.data.local.RemoteTimerTerminalStorage
import com.dayforge.data.local.entity.MetricEntity
import com.dayforge.data.local.entity.MetricLogEntity
import com.dayforge.data.local.entity.NextSyncStateEntity
import com.dayforge.data.local.entity.SyncEntityStateEntity
import com.dayforge.data.local.entity.TimeLogDayAllocationEntity
import com.dayforge.data.local.entity.TimeLogEntity
import com.dayforge.data.model.HabitSchedule
import com.dayforge.data.model.HabitType
import com.dayforge.domain.model.IconReference
import com.dayforge.domain.model.ObjectAppearance
import com.dayforge.domain.service.TimerManager
import com.dayforge.domain.service.TimerService
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.util.UUID
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.*

/** B exercises the authorized protocol client. The product has no takeover button. */
internal class DualTimerProtocol(
    private val graph: DatabaseEpochGraph,
    private val access: LocalSyncAccess,
    private val http: NextSyncHttp,
    private val manager: TimerManager,
    private val shared: Map<String, String>
) {
    companion object {
        val phases = listOf("A-start", "B-takeover", "A-fenced", "B-stop", "A-reconcile")
        val sharedKeys = setOf("account", "server", "epoch", "installation_a", "device_a", "installation_b",
            "device_b", "habit", "session", "round", "start_command", "takeover_command", "stop_command",
            "metric", "observation", "metric_operation")
    }

    val added = mutableMapOf<String, String>()
    private val db get() = graph.database
    private val device = requireNotNull(access.deviceId)
    private val session get() = shared.getValue("session")
    private suspend fun <T : Any> wire(block: suspend (NextSyncHttp.Session) -> T): T =
        requireNotNull(http.session(access, requireFirstRelease = true, block = block))

    suspend fun run(phase: String): JsonObject {
        check("timer.control" in access.capabilities && "sync.read" in access.capabilities && "facts.append" in access.capabilities)
        check(("structure.write" in access.capabilities) == (phase.first() == 'A'))
        return when (phase) {
            "A-start" -> start()
            "B-takeover" -> takeControl()
            "A-fenced" -> fenced()
            "B-stop" -> stop()
            "A-reconcile" -> reconcile()
            else -> error("Unknown timer phase")
        }
    }

    private suspend fun requireBusinessUnchanged(before: RoundSyncBootstrapResponse) {
        val after = wire { it.roundBootstrap() }
        check(before.copy(serverTime = after.serverTime) == after)
    }

    private suspend fun start(): JsonObject {
        val habit = graph.habitRepository.createHabit("dual timer", "", HabitType.TIMER, 0, "#123456", HabitSchedule.Daily,
            targetValue = 1, targetCycles = 3, completionPolicy = "recurring",
            appearance = ObjectAppearance(IconReference.Role("habit.exercise"), "#123456", "theme"),
            creationAuthority = graph.nextObjectCreator.capture())
        val metricId = graph.metricRepository.createMetric(MetricEntity(name = "dual timer independent metric",
            unit = "kg", decimalPlaces = 3, iconResId = 0, colorHex = "#123456",
            appearance = ObjectAppearance(IconReference.Role("metric.weight"), "#123456", "theme")),
            creationAuthority = graph.nextObjectCreator.capture())
        added["metric"] = requireNotNull(db.metricDao().getMetricById(metricId)).uuid
        graph.businessSyncRepository.sync()
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext
        val activity = instrumentation.startActivitySync(Intent(app, ComponentActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        try {
            if (Build.VERSION.SDK_INT >= 33) instrumentation.uiAutomation.grantRuntimePermission(
                app.packageName, "android.permission.POST_NOTIFICATIONS")
            manager.startTimer(habit, 1, requireNotNull(graph.nextTimerWriter.capture(habit)))
            withTimeout(15_000) { while (db.timeLogDao().getActiveTimeLogForHabit(habit) == null) delay(50) }
            graph.businessSyncRepository.sync()
            val log = requireNotNull(db.timeLogDao().getActiveTimeLogForHabit(habit))
            val receipt = db.withTransaction {
                val command = db.openHelper.readableDatabase.query(
                    "SELECT requestId FROM next_acceptances WHERE kind=?", arrayOf(NEXT_TIMER)
                ).use { cursor -> check(cursor.count == 1 && cursor.moveToFirst()); cursor.getString(0) }
                NextAcceptedTimerProofStore(db).read(access, command)
            }
            check(receipt.command.commandType == "start" && receipt.command.sessionId == log.uuid)
            val ack = requireNotNull(receipt.result.session)
            val birth = requireNotNull(receipt.challengeMetadata).requireBirth("timer_session", log.uuid, ack.activityUuid)
            check(ack.state == "running" && ack.controllerDeviceId == device && ack.controlGeneration == 1 &&
                ack.revision == 1 && ack.nextCommandSequence == 2 && ack.completedEventId == null)
            val acknowledgedAt = Instant.parse(requireNotNull(ack.lastHeartbeatAt))
            // Only GETs follow the persisted ACK. The real foreground service must renew the lease.
            val business = wire { it.roundBootstrap() }
            var heartbeat = acknowledgedAt
            withTimeout(25_000) {
                while (heartbeat <= acknowledgedAt) {
                    delay(500)
                    val remote = requireNotNull(wire { it.roundActive() }.session)
                    check(remote.copy(lastHeartbeatAt = ack.lastHeartbeatAt) == ack)
                    heartbeat = Instant.parse(requireNotNull(remote.lastHeartbeatAt))
                }
            }
            requireBusinessUnchanged(business)
            check(db.timeLogDao().getTimeLogByUuid(log.uuid) == log && !db.timeLogDao().hasQueuedCommandsForSession(log.uuid))
            added.putAll(mapOf("habit" to ack.activityUuid, "session" to log.uuid, "round" to birth.head.roundUuid,
                "start_command" to receipt.command.commandId))
            return buildJsonObject {
                put("ack_at", acknowledgedAt.toString()); put("heartbeat_at", heartbeat.toString())
                val sent = requireNotNull(db.nextRequestDao().transmission(NEXT_TIMER, receipt.command.commandId))
                put("wire_sha256", sent.wireHash); put("wire_base64", Base64.encodeToString(sent.wireBytes, Base64.NO_WRAP))
            }
        } finally {
            withContext(NonCancellable) {
                try {
                    app.stopService(Intent(app, TimerService::class.java))
                    withTimeout(10_000) {
                        do {
                            val descriptor = instrumentation.uiAutomation.executeShellCommand(
                                "dumpsys activity services ${app.packageName}/com.dayforge.domain.service.TimerService")
                            val dump = ParcelFileDescriptor.AutoCloseInputStream(descriptor).bufferedReader().use { it.readText() }
                            if (!dump.contains("ServiceRecord{")) break
                            delay(100)
                        } while (true)
                    }
                } finally {
                    instrumentation.runOnMainSync { activity.finish() }
                    withTimeout(5_000) {
                        while (true) {
                            var destroyed = false
                            instrumentation.runOnMainSync { destroyed = activity.isDestroyed }
                            if (destroyed) break
                            delay(50)
                        }
                    }
                }
            }
        }
    }

    private suspend fun active(owner: String, generation: Int): RoundActiveTimerResponse = wire {
        val current = it.roundActive()
        val named = it.roundStatus(session)
        val timer = requireNotNull(current.session)
        check(named.session == timer && timer.sessionId == session && timer.activityUuid == shared.getValue("habit"))
        check(timer.state == "running" && timer.controllerDeviceId == shared.getValue(owner) &&
            timer.controlGeneration == generation && timer.revision == generation && timer.nextCommandSequence == generation + 1 &&
            timer.completedEventId == null)
        val birth = current.metadata().requireBirth("timer_session", session, timer.activityUuid)
        check(birth.head.roundUuid == shared.getValue("round") &&
            named.metadata().requireBirth("timer_session", session, timer.activityUuid) == birth)
        named
    }

    private class CommandAck(val command: TimerCommandRequest, val timer: TimerSessionResponse, val bytes: ByteArray)

    private suspend fun command(before: RoundActiveTimerResponse, kind: String, at: Instant): CommandAck {
        val timer = requireNotNull(before.session)
        val head = before.metadata().requireBirth("timer_session", session, timer.activityUuid).head
        val command = TimerCommandRequest(UUID.randomUUID().toString(), session, timer.nextCommandSequence, kind,
            at.toString(), timer.controlGeneration, timer.revision)
        val envelope = RoundTimerCommandBatchRequest(1, device, listOf(command), listOf(ChallengeSourceContext(command.commandId, head)))
        val bytes = encodeSyncRequest(RoundTimerCommandBatchRequest.serializer(), envelope)
        val applied = wire { it.roundCommandsFrozen(bytes) }.results.single()
        val replay = wire { it.roundCommandsFrozen(bytes) }.results.single()
        check(applied.status == "applied" && applied.errorCode == null && replay.status == "already_applied" &&
            replay.copy(status = applied.status) == applied)
        val result = requireNotNull(applied.session)
        check(result.controllerDeviceId == device && result.revision == timer.revision + 1 &&
            result.nextCommandSequence == timer.nextCommandSequence + 1)
        return CommandAck(command, result, bytes)
    }

    private suspend fun takeControl(): JsonObject {
        val prior = active("device_a", 1)
        val ack = command(prior, "takeover", Instant.ofEpochMilli(System.currentTimeMillis()))
        check(ack.timer.controlGeneration == 2 && active("device_b", 2).session == ack.timer)
        added["takeover_command"] = ack.command.commandId
        return buildJsonObject {
            put("wire_sha256", nextRequestHash(ack.bytes)); put("wire_base64", Base64.encodeToString(ack.bytes, Base64.NO_WRAP)); put("replay", "already_applied")
            put("generation", ack.timer.controlGeneration); put("revision", ack.timer.revision)
        }
    }

    private suspend fun fenced(): JsonObject {
        val before = active("device_b", 2)
        val original = db.withTransaction { NextAcceptedTimerProofStore(db).read(access, shared.getValue("start_command")) }
        val old = requireNotNull(original.result.session)
        check(old.sessionId == session && old.controllerDeviceId == device && old.controlGeneration == 1)
        val business = wire { it.roundBootstrap() }
        val rejected = try {
            wire { it.heartbeat(session, old.controlGeneration) }
            error("Former controller heartbeat succeeded")
        } catch (failure: NextSyncHttpFailure) {
            check(failure.status == 409 && failure.code == "CONTROL_LOST")
            failure
        }
        requireBusinessUnchanged(business)
        val after = active("device_b", 2)
        check(before.session == after.session && before.births == after.births && before.checkpoints == after.checkpoints)
        return buildJsonObject { put("http_status", rejected.status); put("code", rejected.code); put("generation", old.controlGeneration) }
    }

    private suspend fun stop(): JsonObject {
        val before = active("device_b", 2)
        val timer = requireNotNull(before.session)
        val business = wire { it.roundBootstrap() }
        val lease = wire { it.heartbeat(session, timer.controlGeneration) }
        val heartbeat = Instant.parse(requireNotNull(lease.session.lastHeartbeatAt))
        check(lease.accepted && lease.session.copy(lastHeartbeatAt = timer.lastHeartbeatAt) == timer &&
            heartbeat > Instant.parse(requireNotNull(timer.lastHeartbeatAt)))
        requireBusinessUnchanged(business)
        // B has append permission but no structural authority. This observation and the subsequent
        // stop both occur after A-fenced, leaving exactly two changes for A's next ordinary pull.
        val metric = requireNotNull(db.metricDao().getMetricByUuid(shared.getValue("metric")))
        val ticket = graph.metricRepository.getMetricForEditing(metric.id)
        check(ticket.value?.uuid == metric.uuid)
        val valueId = graph.metricRepository.recordValue(metric.id, 12.125, "dual independent", authority = requireNotNull(ticket.authority),
            expectedMetricUuid = metric.uuid)
        val observation = requireNotNull(db.metricLogDao().getById(valueId))
        check(observation.metricId == metric.id && observation.value == 12.125 && observation.unit == "kg")
        val source = db.syncOutboxDao().getAll().single()
        check(source.recordType == "metric_log" && source.entityUuid == observation.uuid)
        graph.businessSyncRepository.sync()
        check(db.syncOutboxDao().getAll().isEmpty() && db.nextSyncStateDao().rejections().isEmpty())
        checkNotNull(db.nextRequestDao().acceptance(NEXT_OPERATION, source.operationId))
        added["observation"] = observation.uuid
        added["metric_operation"] = source.operationId
        val start = Instant.parse(timer.startedAt)
        val changed = Instant.parse(timer.stateChangedAt)
        check(timer.targetSeconds == 60 && timer.maxDurationSeconds == 180 && !timer.isCountdown)
        val timeToTarget = 61_000L - timer.activeElapsedMs - Duration.between(changed, Instant.now()).toMillis()
        check(timeToTarget <= 65_000)
        if (timeToTarget > 0) delay(timeToTarget)
        val at = Instant.ofEpochMilli(System.currentTimeMillis())
        val expected = (timer.activeElapsedMs + Duration.between(changed, at).toMillis()).coerceAtMost(180_000L)
        val ack = command(before, "stop", at)
        check(ack.timer.state == "completed" && ack.timer.completedEventId == session && ack.timer.controlGeneration == 2 &&
            ack.timer.activeElapsedMs == expected && expected in 60_000L..180_000L)
        val allocations = wire {
            check(it.roundActive().session == null && it.roundStatus(session).session == ack.timer)
            val snapshot = it.roundBootstrap()
            val event = snapshot.changes.single { row -> row.entityType == "activity_event" }
            check(event.entityUuid == session && event.payload.getValue("duration_milliseconds").jsonPrimitive.long == expected)
            check(snapshot.changes.single { row -> row.entityType == "metric_observation" }.entityUuid == observation.uuid)
            val days = event.payload.getValue("day_allocations").jsonArray.map { item -> item.jsonObject }
            val zone = ZoneId.of(timer.timezone)
            val first = start.atZone(zone).toLocalDate()
            val last = at.atZone(zone).toLocalDate()
            val dates = days.map { row -> java.time.LocalDate.parse(row.getValue("local_date").jsonPrimitive.content) }
            check(days.isNotEmpty() && dates.distinct().size == dates.size && dates.all { date -> date >= first && date <= last })
            check(days.all { row -> row.getValue("timezone").jsonPrimitive.content == timer.timezone &&
                row.getValue("duration_milliseconds").jsonPrimitive.long > 0 })
            check(days.sumOf { row -> row.getValue("duration_milliseconds").jsonPrimitive.long } == expected)
            allocationEvidence(days)
        }
        added["stop_command"] = ack.command.commandId
        return buildJsonObject {
            put("allocations", allocations); put("generation", lease.session.controlGeneration); put("heartbeat_at", heartbeat.toString())
            put("before_heartbeat_at", timer.lastHeartbeatAt); put("duration_ms", expected); put("wire_sha256", nextRequestHash(ack.bytes)); put("wire_base64", Base64.encodeToString(ack.bytes, Base64.NO_WRAP))
            put("replay", "already_applied")
        }
    }

    private fun allocationEvidence(days: List<JsonObject>) = JsonArray(days.sortedBy { it.getValue("local_date").jsonPrimitive.content }
        .map { row -> buildJsonObject {
            put("date", row.getValue("local_date")); put("zone", row.getValue("timezone"))
            put("milliseconds", row.getValue("duration_milliseconds"))
        } })

    private data class LocalPage(val cursor: NextSyncStateEntity, val timer: TimeLogEntity, val fact: MetricLogEntity,
        val days: List<TimeLogDayAllocationEntity>, val shadows: List<SyncEntityStateEntity>)

    private suspend fun reconcile(): JsonObject {
        val metric = requireNotNull(db.metricDao().getMetricByUuid(shared.getValue("metric")))
        val timerHabit = requireNotNull(db.habitDao().getHabitByUuid(shared.getValue("habit")))
        val observation = shared.getValue("observation")
        val startCommand = shared.getValue("start_command")
        suspend fun startProof() = NextAcceptedTimerProofStore(db).read(access, startCommand).let { receipt ->
            val metadata = requireNotNull(receipt.challengeMetadata)
            check(metadata.requireBirth("timer_session", session, timerHabit.uuid).head.roundUuid == shared.getValue("round"))
            // The checkpoint legitimately gains the final event birth. Compare the durable receipt separately.
            receipt.copy(challengeMetadata = null)
        }
        val (before, local, original) = db.withTransaction {
            val original = startProof()
            check(original.command.sessionId == session && original.command.commandType == "start")
            val local = requireNotNull(db.timeLogDao().getActiveTimeLogForHabit(timerHabit.id))
            check(local.uuid == session && local.endTime == null && !db.timeLogDao().hasQueuedCommandsForSession(session))
            check(db.metricLogDao().getLogByUuid(observation) == null && db.timeLogDao().getDayAllocations(session).isEmpty())
            val before = db.nextSyncStateDao().rows().single()
            check(before.challengeContract == 1 && before.deviceId == device && before.accountId == access.session.authentication.userId)
            Triple(before, local, original)
        }
        // This is the original phone's actual business sync, including its guarded Room commit.
        // A rejection, including collision with its retained active timer, must propagate to the driver.
        graph.businessSyncRepository.sync()
        suspend fun projection(): LocalPage = db.withTransaction {
            val cursor = db.nextSyncStateDao().rows().single()
            check(cursor.deviceId == device && cursor.accountId == before.accountId &&
                cursor.serverInstanceId == before.serverInstanceId && cursor.syncEpoch == before.syncEpoch && cursor.challengeContract == 1)
            val complete = requireNotNull(db.timeLogDao().getTimeLogByUuid(session))
            check(complete.id == local.id && complete.habitId == timerHabit.id && complete.endTime != null &&
                db.timeLogDao().getActiveTimeLogForHabit(timerHabit.id) == null && complete.timerActiveElapsedMillis in 60_000L..180_000L)
            val fact = requireNotNull(db.metricLogDao().getLogByUuid(observation))
            check(fact.metricId == metric.id && fact.value == 12.125 && fact.unit == "kg" && fact.note == "dual independent")
            check(db.metricLogDao().getAllLogsForMetric(metric.id).single() == fact)
            val days = db.timeLogDao().getDayAllocations(session)
            check(days.isNotEmpty() && days.map { it.localDate }.distinct().size == days.size &&
                days.all { it.habitId == timerHabit.id && it.sessionUuid == session && it.timezone == local.timerTimezone && it.durationMillis > 0 } &&
                days.sumOf { it.durationMillis } == complete.timerActiveElapsedMillis)
            val dayProof = JsonArray(days.sortedBy { it.localDate }.map { day -> buildJsonObject {
                put("date", day.localDate); put("zone", day.timezone); put("milliseconds", day.durationMillis)
            } })
            val outbox = db.syncOutboxDao()
            val shadows = listOf("activity_event" to session, "metric_observation" to observation).map { (kind, id) ->
                val row = requireNotNull(outbox.getState(kind, id))
                val json = requireNotNull(row.payloadJson)
                val value = Json.parseToJsonElement(json).jsonObject
                check(!row.deleted && row.revision == 1L && row.payloadHash == syncPayloadHash(json))
                check(value.getValue("public_id").jsonPrimitive.content == id &&
                    value.getValue("source_device_id").jsonPrimitive.content == shared.getValue("device_b"))
                if (kind == "activity_event") {
                    check(value.getValue("duration_milliseconds").jsonPrimitive.long == complete.timerActiveElapsedMillis)
                    check(allocationEvidence(value.getValue("day_allocations").jsonArray.map { it.jsonObject }) == dayProof)
                } else check(value.getValue("metric_uuid").jsonPrimitive.content == metric.uuid && value.getValue("value").jsonPrimitive.double == fact.value)
                row
            }
            check(outbox.getAll().isEmpty() && outbox.getDeadLetters().isEmpty() &&
                db.nextSyncStateDao().rejections().isEmpty() && !db.timeLogDao().hasQueuedCommandsForSession(session))
            check(startProof() == original)
            val born = NextChallengeStore(db).activeInTransaction(access).second.requireBirth("activity_event", session, timerHabit.uuid)
            check(born.head.roundUuid == shared.getValue("round"))
            LocalPage(cursor, complete, fact, days, shadows)
        }
        val committed = projection()
        val after = committed.cursor
        check(after.cursor > before.cursor && after.generation == Math.addExact(before.generation, 1L))
        graph.businessSyncRepository.sync()
        val replay = projection()
        check(replay.cursor.cursor == after.cursor && replay.copy(cursor = after) == committed)
        return buildJsonObject {
            put("before_cursor", before.cursor); put("after_cursor", after.cursor); put("replay_cursor", replay.cursor.cursor)
            put("before_generation", before.generation); put("after_generation", after.generation)
            put("replay_generation", replay.cursor.generation)
            put("start_proof_sha256", nextRequestHash(original.proof.toByteArray(Charsets.UTF_8)))
            put("started_at_ms", committed.timer.startTime); put("ended_at_ms", requireNotNull(committed.timer.endTime))
            put("session", session); put("observation", observation); put("metric", metric.uuid); put("metric_value", committed.fact.value)
            put("start_command", original.command.commandId); put("duration_ms", committed.timer.timerActiveElapsedMillis)
            put("allocations", JsonArray(committed.days.sortedBy { it.localDate }.map { day -> buildJsonObject {
                put("date", day.localDate); put("zone", day.timezone); put("milliseconds", day.durationMillis)
            } }))
        }
    }

    /** Called under the fresh graph's account lock. The production history audit and its peer facts
     * share this Room snapshot; no network or repair is allowed to prepare it. */
    suspend fun coldHistory(warm: JsonObject): JsonObject = db.withTransaction {
        val habit = requireNotNull(db.habitDao().getHabitByUuid(shared.getValue("habit")))
        val history = graph.timerHistoryReader.readInTransaction(habit, com.dayforge.util.DateTimeUtils.today())
        val finished = history.logs.single()
        check(finished.uuid == session && finished.habitId == habit.id && finished.startTime == warm.getValue("started_at_ms").jsonPrimitive.long &&
            finished.endTime == warm.getValue("ended_at_ms").jsonPrimitive.long &&
            history.activeLog == null && history.activeSegments.isEmpty())
        val openSegments = db.timeLogDao().getTimerSegments(session).count { it.endedAt == null }
        val round = requireNotNull(history.roundHead)
        check(openSegments == 0 && round.activityUuid == habit.uuid && round.roundUuid == shared.getValue("round"))
        val zone = requireNotNull(finished.timerTimezone)
        val days = JsonArray(history.completedMillis.toSortedMap().map { (day, millis) ->
            buildJsonObject { put("date", day.toString()); put("zone", zone); put("milliseconds", millis) }
        })
        check(days == warm.getValue("allocations") && finished.timerActiveElapsedMillis == warm.getValue("duration_ms").jsonPrimitive.long)
        val metric = requireNotNull(db.metricDao().getMetricByUuid(shared.getValue("metric")))
        val fact = db.metricLogDao().getAllLogsForMetric(metric.id).single()
        check(fact.uuid == shared.getValue("observation") && fact.value == 12.125 && fact.unit == "kg" && fact.note == "dual independent")
        val shadow = requireNotNull(db.syncOutboxDao().getState("metric_observation", fact.uuid))
        val payload = requireNotNull(shadow.payloadJson)
        check(!shadow.deleted && shadow.revision == 1L && shadow.payloadHash == syncPayloadHash(payload) &&
            Json.parseToJsonElement(payload).jsonObject.getValue("source_device_id").jsonPrimitive.content == shared.getValue("device_b"))
        val cursor = db.nextSyncStateDao().rows().single()
        check(cursor.accountId == access.session.authentication.userId && cursor.serverInstanceId == access.session.serverInstanceId &&
            cursor.syncEpoch == access.session.syncEpoch && cursor.deviceId == device && cursor.challengeContract == 1 &&
            cursor.cursor == warm.getValue("replay_cursor").jsonPrimitive.long && cursor.generation == warm.getValue("replay_generation").jsonPrimitive.long)
        val ack = NextAcceptedTimerProofStore(db).read(access, shared.getValue("start_command"))
        val ackHash = nextRequestHash(ack.proof.toByteArray(Charsets.UTF_8))
        check(ackHash == warm.getValue("start_proof_sha256").jsonPrimitive.content &&
            ack.command.commandType == "start" && ack.command.sessionId == session && ack.result.session?.controllerDeviceId == device &&
            requireNotNull(ack.challengeMetadata).requireBirth("timer_session", session, habit.uuid).head == round)
        val sent = requireNotNull(db.nextRequestDao().transmission(NEXT_TIMER, ack.command.commandId))
        val terminal = requireNotNull(RemoteTimerTerminalStorage(db).read(session))
        val (former, intervals) = RemoteTimerPrefixCodec.decode(terminal.prefixJson)
        val originalInterval = intervals.single()
        check(former.id == finished.id && former.uuid == session && former.endTime == null &&
            originalInterval.sessionUuid == session && originalInterval.sequence == ack.command.sequence &&
            originalInterval.startedAt == finished.startTime && originalInterval.endedAt == null)
        val originalSource = Json.parseToJsonElement(terminal.originalProofJson).jsonArray.single().jsonObject
        check(originalSource.getValue("requestId").jsonPrimitive.content == ack.command.commandId &&
            originalSource.getValue("proof").jsonPrimitive.content == ack.proof)
        val remote = requireNotNull(Json.decodeFromString(RoundActiveTimerResponse.serializer(), terminal.statusJson).session)
        check(remote.controllerDeviceId == shared.getValue("device_b") && remote.controlGeneration == finished.timerControlGeneration &&
            remote.nextCommandSequence == finished.timerNextCommandSequence &&
            Instant.parse(remote.stateChangedAt).toEpochMilli() == finished.timerLastCommandAt)
        buildJsonObject {
            put("session", finished.uuid); put("round", round.roundUuid); put("open_segments", openSegments)
            put("started_at_ms", finished.startTime); put("ended_at_ms", requireNotNull(finished.endTime))
            put("duration_ms", finished.timerActiveElapsedMillis); put("allocations", days)
            put("metric", metric.uuid); put("observation", fact.uuid); put("metric_value", fact.value)
            put("cursor", cursor.cursor); put("generation", cursor.generation)
            put("start_command", ack.command.commandId); put("start_proof_sha256", ackHash)
            put("start_wire_sha256", nextRequestHash(sent.wireBytes))
            put("original_segment_start_ms", originalInterval.startedAt); put("original_segment_end_ms", JsonNull)
            put("terminal_control_generation", finished.timerControlGeneration)
            put("terminal_next_sequence", finished.timerNextCommandSequence)
            put("terminal_command_at_ms", requireNotNull(finished.timerLastCommandAt))
        }
    }
}
