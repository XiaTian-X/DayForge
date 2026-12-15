package com.dayforge.data.repository

import androidx.room.withTransaction
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.dayforge.data.api.dto.*
import com.dayforge.data.appearance.MaterialSocketServer
import com.dayforge.domain.model.initialChallengeRoundHead
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Real file Room + original requests + loopback HTTP; no clock-based dependency ordering. */
@RunWith(AndroidJUnit4::class)
class NextTimerStartOrderTest : NextCoreRequestFixture() {
    private val codec = Json { encodeDefaults = true }
    private val policy = TimerStartPolicy(60, false, 180)
    private val planPath = "/api/v2/sync/rounds/push"
    private val timerPath = "/api/v2/timers/rounds/commands"
    private var serverPlanRevision = 1L
    private var appliedStart: ByteArray? = null

    private fun timerReply(input: MaterialSocketServer.Input): MaterialSocketServer.Reply {
        if (input.path == "/api/v2/system/identity") return reply(input)
        assertEquals("POST", input.method)
        val head = initialChallengeRoundHead(timerHabit.uuid)
        if (input.path == planPath) {
            val request = codec.decodeFromString<RoundSyncPushRequest>(input.body.toString(Charsets.UTF_8))
            val op = request.operations.single()
            assertEquals("plan_node", op.entityType)
            assertEquals(timerHabit.uuid, op.entityUuid)
            assertEquals(ChallengeSourceContext(op.operationId, head), request.contexts.single())
            assertEquals(serverPlanRevision, op.baseRevision)
            return fixtureRoundSuccessReply(input, ++serverPlanRevision)
        }
        assertEquals(timerPath, input.path)
        val body = input.body.toString(Charsets.UTF_8)
        val request = codec.decodeFromString<RoundTimerCommandBatchRequest>(body)
        val command = request.commands.single()
        assertEquals(id(4), request.deviceId)
        assertEquals(ChallengeSourceContext(command.commandId, head), request.contexts.single())
        assertEquals("start", command.commandType)
        assertEquals(1, command.sequence)
        assertEquals(0, command.expectedControlGeneration)
        assertNull(command.expectedRevision)
        assertEquals(policy, command.startPolicy)
        assertFalse(body.contains("planQueueWatermark"))
        val previous = appliedStart
        val status = if (previous == null) {
            appliedStart = input.body.copyOf()
            "applied"
        } else {
            assertArrayEquals(previous, input.body)
            "already_applied"
        }
        val timer = TimerSessionResponse(command.sessionId, timerHabit.uuid, "running", id(4), 1, 1, 2,
            command.occurredAt, command.occurredAt, timezone = "Asia/Shanghai", isCountdown = policy.isCountdown,
            targetSeconds = policy.targetSeconds, maxDurationSeconds = policy.maxDurationSeconds, activeElapsedMs = 0)
        val result = TimerCommandResult(command.commandId, command.sessionId, status, session = timer)
        val birth = ChallengeBirth("timer_session", command.sessionId, head)
        val response = RoundTimerCommandBatchResponse(listOf(result), time, 1,
            requireNotNull(fixtureRoundMetadata).checkpoints, listOf(birth))
        return MaterialSocketServer.Reply(codec.encodeToString(response).toByteArray())
    }

    private suspend fun assertPredecessorPending(send: suspend () -> Unit) {
        val error = rejected(send)
        assertTrue(error.toString(), error is NextRequestException)
        assertEquals(NextRequestException.Reason.CAUSAL_PREDECESSOR_PENDING, (error as NextRequestException).reason)
    }

    @Test fun offlineEditsCannotOvertakeStartAndDirectSendAlsoChecksExactAcceptedPredecessor() = runBlocking<Unit> {
        val (http, server) = channel(::timerReply)
        register()
        establishFixtureRounds(http)
        writeFixtureSource { db.habitDao().update(timerHabit.copy(name = "Before timer")) }
        val before = db.syncOutboxDao().getAll().single()
        val started = start()
        writeFixtureSource { db.habitDao().update(db.habitDao().getHabitById(timerHabit.id)!!.copy(targetValue = 5)) }
        val after = db.syncOutboxDao().getAll().last()
        val original = requireNotNull(db.nextRequestDao().origin(NEXT_TIMER, started.commandId))
        val source = requireNotNull(roundTimerIntent(original.intentJson))
        assertEquals(ChallengeSourceContext(started.commandId, initialChallengeRoundHead(timerHabit.uuid)), source.context)
        assertEquals(id(4), source.capturedDeviceId)
        assertEquals(before.operationId, source.timer.planPredecessorId)
        val watermark = requireNotNull(source.timer.planQueueWatermark)
        assertTrue(before.id <= watermark && watermark < after.id)
        assertEquals(policy, source.timer.command.startPolicy)
        assertTrue(server.requests.isEmpty())

        val core = sender(http)
        val timers = NextTimerRequestStore(db, tokens, sessions, core)
        assertPredecessorPending { timers.sendAndAccept(access(), started.commandId) }
        assertNull(db.nextRequestDao().transmission(NEXT_TIMER, started.commandId))
        assertTrue(server.requests.all { it.path == "/api/v2/system/identity" })
        val planDelivery = requireNotNull(core.sendOperation(access(), before.operationId))
        assertNull(db.nextRequestDao().acceptance(NEXT_OPERATION, before.operationId))
        assertPredecessorPending { timers.sendAndAccept(access(), started.commandId) }
        assertNull(db.nextRequestDao().transmission(NEXT_TIMER, started.commandId))
        assertEquals(NextOperationAcceptance.COMMITTED, core.acceptOperation(planDelivery))
        assertPredecessorPending { core.sendAndAcceptOperation(access(), after.operationId) }
        assertNull(db.nextRequestDao().transmission(NEXT_OPERATION, after.operationId))
        assertEquals(1, count("next_transmissions"))

        assertEquals(NextOperationAcceptance.COMMITTED, timers.sendAndAccept(access(), started.commandId))
        assertEquals(NextOperationAcceptance.COMMITTED, core.sendAndAcceptOperation(access(), after.operationId))
        val mutations = server.requests.filter { it.method == "POST" }
        assertEquals(listOf(planPath, timerPath, planPath), mutations.map { it.path })
        assertEquals(before.operationId, wireOrIdentity(mutations.first()))
        val replacement = requireNotNull(db.nextStructuralCausalDao().supersession(after.operationId))
        assertEquals(after.id, replacement.originalQueueId)
        assertEquals(replacement.replacementId, wireOrIdentity(mutations.last()))
        assertNotNull(db.nextRequestDao().acceptance(NEXT_OPERATION, replacement.replacementId))
        val frozen = transmission(NEXT_TIMER, started.commandId).wireBytes.copyOf()
        assertArrayEquals(frozen, mutations[1].body)
        val envelope = codec.decodeFromString<RoundTimerCommandBatchRequest>(frozen.toString(Charsets.UTF_8))
        assertEquals(source.timer.command, envelope.commands.single())
        assertEquals(source.context, envelope.contexts.single())
        assertEquals(5, db.habitDao().getHabitById(timerHabit.id)!!.targetValue)
        assertEquals(original, db.nextRequestDao().origin(NEXT_TIMER, started.commandId))
        val receipt = requireNotNull(db.nextRequestDao().acceptance(NEXT_TIMER, started.commandId))
        val calls = server.requests.size

        storage.reopen()
        assertEquals(policy, db.withTransaction {
            NextTimerPolicyStore(db).policy(requireNotNull(tokens.localCoreWriteAccess()), started.sessionUuid)
        })
        assertNotNull(db.timeLogDao().getTimeLogByUuid(started.sessionUuid))
        assertEquals(NextOperationAcceptance.REPLAYED,
            NextTimerRequestStore(db, tokens, sessions, sender(http)).sendAndAccept(access(), started.commandId))
        assertEquals(calls, server.requests.size)
        assertEquals(receipt, db.nextRequestDao().acceptance(NEXT_TIMER, started.commandId))
        assertArrayEquals(frozen, transmission(NEXT_TIMER, started.commandId).wireBytes)
    }

    @Test fun deliveredButUnacceptedStartStillBlocksFutureEditAndColdReplayKeepsOriginalBytes() = runBlocking<Unit> {
        val (http, server) = channel(::timerReply)
        register()
        establishFixtureRounds(http)
        val started = start()
        writeFixtureSource { db.habitDao().update(timerHabit.copy(targetValue = 2)) }
        val after = db.syncOutboxDao().getAll().single()
        val original = requireNotNull(db.nextRequestDao().origin(NEXT_TIMER, started.commandId))
        val source = requireNotNull(roundTimerIntent(original.intentJson))
        assertNull(source.timer.planPredecessorId)
        assertTrue(requireNotNull(source.timer.planQueueWatermark) < after.id)
        assertTrue(server.requests.isEmpty())
        val delivered = requireNotNull(NextTimerRequestStore(db, tokens, sessions, sender(http)).send(access(), started.commandId))
        assertEquals("applied", delivered.result.results.single().status)
        val frozen = transmission(NEXT_TIMER, started.commandId).wireBytes.copyOf()
        assertArrayEquals(frozen, server.requests.single { it.path == timerPath }.body)
        assertNull(db.nextRequestDao().acceptance(NEXT_TIMER, started.commandId))

        storage.reopen()
        val core = sender(http)
        assertPredecessorPending { core.sendAndAcceptOperation(access(), after.operationId) }
        assertNull(db.nextRequestDao().transmission(NEXT_OPERATION, after.operationId))
        val timers = NextTimerRequestStore(db, tokens, sessions, core)
        val retry = requireNotNull(timers.send(access(), started.commandId))
        assertEquals("already_applied", retry.result.results.single().status)
        assertEquals(delivered.result.results.single(), retry.result.results.single().copy(status = "applied"))
        assertEquals(delivered.challengeMetadata, retry.challengeMetadata)
        assertEquals(NextOperationAcceptance.COMMITTED, timers.accept(retry))
        assertEquals(NextOperationAcceptance.REPLAYED, timers.accept(delivered))
        assertArrayEquals(frozen, transmission(NEXT_TIMER, started.commandId).wireBytes)
        assertEquals(original, db.nextRequestDao().origin(NEXT_TIMER, started.commandId))
        assertEquals(delivered.requestId, db.nextRequestDao().acceptance(NEXT_TIMER, started.commandId)!!.requestId)
        assertEquals(NextOperationAcceptance.COMMITTED, core.sendAndAcceptOperation(access(), after.operationId))
        val mutations = server.requests.filter { it.method == "POST" }
        assertEquals(listOf(timerPath, timerPath, planPath), mutations.map { it.path })
        mutations.take(2).forEach { assertArrayEquals(frozen, it.body) }
        assertEquals(after.operationId, wireOrIdentity(mutations.last()))
        assertEquals(2, db.habitDao().getHabitById(timerHabit.id)!!.targetValue)
    }
}
