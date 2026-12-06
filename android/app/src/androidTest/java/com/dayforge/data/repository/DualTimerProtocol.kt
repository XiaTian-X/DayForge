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
        val phases = listOf("A-start", "B-takeover", "A-fenced", "B-stop")
        val sharedKeys = setOf("account", "server", "epoch", "installation_a", "device_a", "installation_b",
            "device_b", "habit", "session", "round", "start_command", "takeover_command", "stop_command")
    }

    val added = mutableMapOf<String, String>()
    private val db get() = graph.database
    private val device = requireNotNull(access.deviceId)
    private val session get() = shared.getValue("session")
    private suspend fun <T : Any> wire(block: suspend (NextSyncHttp.Session) -> T): T =
        requireNotNull(http.session(access, requireFirstRelease = true, block = block))

    suspend fun run(phase: String): JsonObject {
        check("timer.control" in access.capabilities && "sync.read" in access.capabilities)
        check(("structure.write" in access.capabilities) == (phase.first() == 'A'))
        return when (phase) {
            "A-start" -> start()
            "B-takeover" -> takeControl()
            "A-fenced" -> fenced()
            "B-stop" -> stop()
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
        wire {
            check(it.roundActive().session == null && it.roundStatus(session).session == ack.timer)
            val snapshot = it.roundBootstrap()
            val event = snapshot.changes.single { row -> row.entityType == "activity_event" }
            check(event.entityUuid == session && event.payload.getValue("duration_milliseconds").jsonPrimitive.long == expected)
            val allocation = event.payload.getValue("day_allocations").jsonArray.single().jsonObject
            check(allocation.getValue("duration_milliseconds").jsonPrimitive.long == expected &&
                allocation.getValue("local_date").jsonPrimitive.content == start.atZone(ZoneId.of(timer.timezone)).toLocalDate().toString() &&
                allocation.getValue("timezone").jsonPrimitive.content == timer.timezone)
        }
        added["stop_command"] = ack.command.commandId
        return buildJsonObject {
            put("generation", lease.session.controlGeneration); put("heartbeat_at", heartbeat.toString())
            put("before_heartbeat_at", timer.lastHeartbeatAt); put("duration_ms", expected); put("wire_sha256", nextRequestHash(ack.bytes)); put("wire_base64", Base64.encodeToString(ack.bytes, Base64.NO_WRAP))
            put("replay", "already_applied")
        }
    }
}
