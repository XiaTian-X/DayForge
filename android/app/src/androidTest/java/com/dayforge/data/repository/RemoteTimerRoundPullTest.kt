package com.dayforge.data.repository

import androidx.room.withTransaction
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.dayforge.data.api.NextSyncHttp
import com.dayforge.data.api.dto.*
import com.dayforge.data.appearance.MaterialSocketServer
import com.dayforge.data.local.RemoteTimerTerminalStorage
import com.dayforge.data.local.entity.TimerCommandEntity
import com.dayforge.domain.model.ChallengeRestartIntent
import com.dayforge.domain.model.ChallengeRoundRecord
import com.dayforge.domain.model.advanceChallenge
import com.dayforge.domain.model.initialChallengeRoundHead
import java.io.IOException
import java.time.Instant
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Drives the real rounds transport and guarded Room page commit with an independently responding HTTPS peer. */
@RunWith(AndroidJUnit4::class)
class RemoteTimerRoundPullTest : NextCoreRequestFixture() {
    private val cursorFault = NextRoundCursorIgnoreFault()
    init { storage.isolatedBuilder = { buildDiagnosticFaultDatabase(it, cursorFault) } }

    private val codec = Json { encodeDefaults = true }
    private val session get() = id(20)
    private val peerDevice get() = id(88)
    private val observation get() = id(87)
    private val end get() = Instant.ofEpochMilli(millis + 60_000).toString()
    private lateinit var http: NextSyncHttp
    private lateinit var socket: MaterialSocketServer
    private lateinit var startCommand: TimerCommandEntity
    @Volatile private var publishCompletion = false
    @Volatile private var removal: SyncV2Change? = null
    private val statusEntered = CountDownLatch(1)
    private val releaseStatus = CountDownLatch(1)
    @Volatile private var holdStatus = false
    @Volatile private var publishedStatus: RoundActiveTimerResponse? = null

    private fun remoteMetadata(extra: SyncV2Change? = null): ChallengeMetadata {
        val head = initialChallengeRoundHead(timerHabit.uuid)
        return requireNotNull(fixtureRoundMetadata).copy(births = listOf(
            ChallengeBirth("timer_session", session, head), ChallengeBirth("activity_event", session, head)) +
            listOfNotNull(extra?.takeIf { it.entityType == "activity_event" }?.let { ChallengeBirth("activity_event", it.entityUuid, head) }))
    }

    private fun namedStatus(): RoundActiveTimerResponse {
        val metadata = remoteMetadata()
        val terminal = TimerSessionResponse(session, timerHabit.uuid, "completed", peerDevice, 2, 3, 4, time,
            end, end, "Asia/Shanghai", false, 60, 180, 60_000, end, session)
        return RoundActiveTimerResponse(terminal, end, 1, metadata.checkpoints, metadata.births)
    }

    /** The status follows the fact page. This activity has since restarted and unrelated facts exist. */
    private fun laterAccountStatus(): RoundActiveTimerResponse {
        val original = namedStatus()
        val previous = original.checkpoints.single { it.head.activityUuid == timerHabit.uuid }
        val other = original.checkpoints.single { it.head.activityUuid == habit.uuid }
        val intent = ChallengeRestartIntent(timerHabit.uuid, id(1200), previous.head.roundUuid, previous.head.generation, 1)
        val next = advanceChallenge(previous.head, intent, 1)
        val fullHistory = ChallengeCheckpoint(next, previous.records + ChallengeRoundRecord(next, peerDevice, id(1201), intent))
        val added = buildList {
            for (i in 1..8) {
                add(ChallengeBirth("timer_session", id(1300 + i), previous.head))
                add(ChallengeBirth("activity_event", id(1300 + i), previous.head))
            }
            for (i in 1..16) add(ChallengeBirth("activity_event", id(1400 + i), other.head))
        }
        return original.copy(serverTime = Instant.parse(end).plusSeconds(5).toString(),
            checkpoints = original.checkpoints.filterNot { it == previous } + fullHistory,
            births = listOf(original.births.last()) + added + original.births.first())
    }

    private fun facts(): List<SyncV2Change> {
        fun row(seq: Long, type: String, id: String, fields: JsonObject) = SyncV2Change(seq, type, id, "upsert", 1,
            JsonObject(fields + buildJsonObject {
                put("public_id", id); put("revision", 1); put("created_at", end); put("updated_at", end); put("deleted_at", JsonNull)
                put("occurred_at", end); put("received_at", end); put("local_date", "2026-10-06"); put("timezone", "Asia/Shanghai")
                put("source_type", "app"); put("source_device_id", peerDevice); put("note", "peer")
            }), end, peerDevice)
        return listOf(row(21, "metric_observation", observation, buildJsonObject {
            put("metric_uuid", metric.uuid); put("value", "12.125"); put("unit", "kg")
            put("external_event_id", JsonNull); put("metadata", buildJsonObject {})
        }), row(22, "activity_event", session, buildJsonObject {
            put("activity_uuid", timerHabit.uuid); put("event_type", "duration_session"); put("value", JsonNull)
            put("duration_seconds", 60); put("duration_milliseconds", 60_000); put("started_at", time); put("ended_at", end)
            put("external_event_id", session); put("reverts_event_uuid", JsonNull)
            put("metadata", buildJsonObject { put("timer_session_id", session) })
            put("day_allocations", JsonArray(listOf(buildJsonObject {
                put("local_date", "2026-10-06"); put("timezone", "Asia/Shanghai"); put("duration_milliseconds", 60_000)
            })))
        }))
    }

    private fun revert(): SyncV2Change {
        val id = id(92)
        val earlier = facts().last()
        val body = JsonObject(earlier.payload - "day_allocations" + buildJsonObject {
            put("public_id", id); put("event_type", "revert"); put("reverts_event_uuid", session)
            put("external_event_id", JsonNull); put("metadata", buildJsonObject {})
            for (field in listOf("duration_seconds", "duration_milliseconds", "started_at", "ended_at")) put(field, JsonNull)
        })
        return earlier.copy(sequence = 23, entityUuid = id, payload = body)
    }

    private suspend fun parentTombstone(): SyncV2Change {
        val prior = requireNotNull(db.syncOutboxDao().getState("plan_node", timerHabit.uuid))
        val body = JsonObject(Json.parseToJsonElement(requireNotNull(prior.payloadJson)).jsonObject + buildJsonObject {
            put("revision", prior.revision + 1); put("updated_at", end); put("deleted_at", end)
        })
        return SyncV2Change(23, "plan_node", timerHabit.uuid, "delete", prior.revision + 1, body, end, peerDevice)
    }

    private fun respond(input: MaterialSocketServer.Input): MaterialSocketServer.Reply = when (input.path) {
        "/api/v2/system/identity", "/api/v2/timers/rounds/commands" -> reply(input)
        "/api/v2/sync/rounds/changes" -> {
            val cursor = Regex("[?&]cursor=([0-9]+)").find(input.target)!!.groupValues[1].toLong()
            val tail = removal
            val changes = (if (publishCompletion && cursor == 20L) facts() else emptyList()) + listOfNotNull(tail?.takeIf { it.sequence > cursor })
            val source = if (publishCompletion) remoteMetadata(tail?.takeIf { it.sequence > cursor }) else requireNotNull(fixtureRoundMetadata)
            val deliveredEvents = changes.filter { it.entityType == "activity_event" }.mapTo(hashSetOf()) { it.entityUuid }
            val metadata = source.copy(births = source.births.filter { it.entityUuid in deliveredEvents })
            val response = RoundSyncPullResponse(changes, changes.lastOrNull()?.sequence ?: cursor, false, end,
                1, metadata.checkpoints, metadata.births)
            MaterialSocketServer.Reply(codec.encodeToString(response).toByteArray())
        }
        "/api/v2/timers/rounds/session/$session" -> {
            check(input.method == "GET" && input.target.contains("device_id=" + id(4)) && input.target.contains("challenge_contract=1"))
            statusEntered.countDown()
            if (holdStatus) check(releaseStatus.await(14, TimeUnit.SECONDS))
            MaterialSocketServer.Reply(codec.encodeToString(publishedStatus ?: namedStatus()).toByteArray(), allowClientClose = true)
        }
        else -> error("Unexpected route ${input.path}")
    }

    private suspend fun openRounds() {
        register()
        val pair = channel(::respond)
        http = pair.first; socket = pair.second
        establishFixtureRounds(http)
    }

    private suspend fun initialize() {
        openRounds()
        startCommand = start()
        val timers = NextTimerRequestStore(db, tokens, sessions, sender(http))
        assertEquals(NextOperationAcceptance.COMMITTED, timers.sendAndAccept(access(), startCommand.commandId))
    }

    private fun runtime() = NextSyncRuntime(db, tokens, sessions, http, preferences)
    private fun statusRequests() = socket.requests.count { it.path == "/api/v2/timers/rounds/session/$session" }

    private suspend fun original() = db.withTransaction {
        val sql = db.openHelper.writableDatabase
        listOf("next_request_origins", "next_transmissions", "next_acceptances").map {
            requireNotNull(NextRequestSql.rowHash(sql, it, "kind=? AND requestId=?", arrayOf(NEXT_TIMER, startCommand.commandId)))
        }
    }

    private suspend fun assertUncommitted() = db.withTransaction {
        assertEquals(20L, db.nextSyncStateDao().rows().single().cursor)
        assertNull(db.metricLogDao().getLogByUuid(observation))
        assertNull(db.syncOutboxDao().getState("metric_observation", observation))
        assertNull(db.syncOutboxDao().getState("activity_event", session))
        assertNull(requireNotNull(db.timeLogDao().getTimeLogByUuid(session)).endTime)
        assertTrue(db.timeLogDao().getDayAllocations(session).isEmpty())
        assertNull(RemoteTimerTerminalStorage(db).read(session))
    }

    @Test fun authenticatedMixedPageUsesOneStatusWithoutPriorControlLostAndSurvivesOfflineColdRead() = runBlocking<Unit> {
        initialize()
        runtime().syncRounds()
        assertEquals(0, statusRequests()) // A's own accepted start and an ordinary empty page.
        val before = db.nextSyncStateDao().rows().single()
        val proof = original()
        val oldSegments = db.timeLogDao().getTimerSegments(session)
        val fullStatus = laterAccountStatus()
        publishedStatus = fullStatus
        publishCompletion = true
        runtime().syncRounds()
        assertEquals(1, statusRequests())
        assertFalse(socket.requests.any { it.path.endsWith("/heartbeat") })
        val after = db.nextSyncStateDao().rows().single()
        assertEquals(22L, after.cursor); assertEquals(before.generation + 1, after.generation)
        assertEquals(12.125, requireNotNull(db.metricLogDao().getLogByUuid(observation)).value, 0.0)
        storage.reopen()
        val history = TimerHistoryReader(db, tokens, sessions).read(requireNotNull(db.habitDao().getHabitByUuid(timerHabit.uuid)))
        assertNull(history.activeLog)
        assertEquals(60_000L, history.completedMillis.getValue(java.time.LocalDate.parse("2026-10-06")))
        val log = requireNotNull(db.timeLogDao().getTimeLogByUuid(session))
        assertEquals(2, log.timerControlGeneration); assertEquals(4, log.timerNextCommandSequence)
        assertEquals(Instant.parse(end).toEpochMilli(), log.timerLastCommandAt)
        val stored = db.withTransaction { requireNotNull(RemoteTimerTerminalStorage(db).read(session)) }
        assertEquals(oldSegments, RemoteTimerPrefixCodec.decode(stored.prefixJson).second)
        val checkpoint = fullStatus.checkpoints.single { it.head.activityUuid == timerHabit.uuid }
        assertEquals(listOf(0, 1), checkpoint.records.map { it.head.generation })
        val births = remoteMetadata().births.reversed()
        val expected = fullStatus.copy(checkpoints = listOf(checkpoint), births = births)
        assertEquals(expected, codec.decodeFromString<RoundActiveTimerResponse>(stored.statusJson))
        assertEquals(codec.encodeToString(expected), stored.statusJson)
        val fullJson = codec.encodeToString(fullStatus)
        val storedBytes = db.withTransaction {
            db.openHelper.writableDatabase.query("SELECT SUM(length(payload)) FROM remote_timer_terminals WHERE sessionUuid=?",
                arrayOf(session)).use { c -> check(c.moveToFirst()); c.getLong(0) }
        }
        val unsigned = stored.copy(evidenceHash = "")
        fun bytesWith(status: String) = Json.encodeToString(unsigned.copy(statusJson = status)).encodeToByteArray().size.toLong()
        assertEquals(bytesWith(stored.statusJson), storedBytes)
        val fullBytes = bytesWith(fullJson)
        assertTrue("archive bytes complete=$fullBytes scoped=$storedBytes", fullBytes > storedBytes)
        android.util.Log.i("RemoteTimerEvidence", "status bytes complete=${fullJson.encodeToByteArray().size} " +
            "scoped=${stored.statusJson.encodeToByteArray().size}; archive bytes complete=$fullBytes scoped=$storedBytes")
        assertTrue(db.timeLogDao().getTimerSegments(session).isEmpty())
        assertEquals(proof, original())
        runtime().syncRounds()
        assertEquals(1, statusRequests()); assertEquals(22L, db.nextSyncStateDao().rows().single().cursor)
        assertEquals(stored, db.withTransaction { RemoteTimerTerminalStorage(db).read(session) })

        // The same durable terminal can later be reverted in a wholly independent authenticated page.
        val undo = revert()
        removal = undo
        val days = db.timeLogDao().getDayAllocations(session)
        db.withTransaction { db.timeLogDao().deleteDayAllocations(session); assertEquals(1, db.timeLogDao().delete(log)) }
        val lostBeforeUndo = rejected { runtime().syncRounds() }
        assertTrue(lostBeforeUndo.toString(), lostBeforeUndo is IllegalStateException)
        assertEquals("TIMER_REMOTE_TERMINAL_PROJECTION_MISSING", lostBeforeUndo.message)
        assertEquals(22L, db.nextSyncStateDao().rows().single().cursor)
        assertNull(db.syncOutboxDao().getState("activity_event", undo.entityUuid))
        assertEquals(stored, db.withTransaction { RemoteTimerTerminalStorage(db).read(session) })
        assertEquals(proof, original())

        db.withTransaction { assertEquals(log.id, db.timeLogDao().insertForSync(log)); db.timeLogDao().upsertDayAllocations(days) }
        runtime().syncRounds()
        assertRemoved(undo, proof)
        assertEquals(stored, db.withTransaction { RemoteTimerTerminalStorage(db).read(session) })
        assertEquals(1, statusRequests())
    }

    private suspend fun assertRemoved(change: SyncV2Change, originals: List<String>) {
        assertEquals(23L, db.nextSyncStateDao().rows().single().cursor)
        assertNull(db.timeLogDao().getTimeLogByUuid(session))
        assertTrue(db.timeLogDao().getDayAllocations(session).isEmpty())
        assertTrue(db.timeLogDao().getTimerSegments(session).isEmpty())
        assertEquals(12.125, requireNotNull(db.metricLogDao().getLogByUuid(observation)).value, 0.0)
        val shadow = requireNotNull(db.syncOutboxDao().getState(change.entityType, change.entityUuid))
        assertEquals(change.operation == "delete", shadow.deleted)
        assertEquals(change.revision, shadow.revision)
        assertEquals(change.payload, Json.parseToJsonElement(requireNotNull(shadow.payloadJson)))
        val duration = requireNotNull(db.syncOutboxDao().getState("activity_event", session))
        assertEquals(facts().last().payload, Json.parseToJsonElement(requireNotNull(duration.payloadJson)))
        val archive = requireNotNull(db.withTransaction { RemoteTimerTerminalStorage(db).read(session) })
        assertEquals(facts().last(), codec.decodeFromString<SyncV2Change>(archive.eventJson))
        assertEquals(peerDevice, requireNotNull(codec.decodeFromString<RoundActiveTimerResponse>(archive.statusJson).session).controllerDeviceId)
        assertNull(RemoteTimerPrefixCodec.decode(archive.prefixJson).second.single().endedAt)
        assertEquals(originals, original())
    }

    @Test fun completedAndRevertedInOnePageRequireTheExactAcceptedSourceAndSameBirth() = runBlocking<Unit> {
        initialize()
        val originals = original()
        val undo = revert()
        publishCompletion = true
        removal = undo.copy(originDeviceId = id(90))
        val failure = rejected { runtime().syncRounds() }
        assertTrue(failure.toString(), failure is IllegalStateException)
        assertEquals("TIMER_REMOTE_TERMINAL_REVERT_SOURCE", failure.message)
        assertUncommitted()
        assertNull(db.syncOutboxDao().getState("activity_event", undo.entityUuid))
        assertEquals(originals, original())

        removal = undo
        runtime().syncRounds()
        storage.reopen(); assertRemoved(undo, originals)
        val history = TimerHistoryReader(db, tokens, sessions).read(requireNotNull(db.habitDao().getHabitByUuid(timerHabit.uuid)))
        assertTrue(history.completedMillis.isEmpty())
        assertNull(history.activeLog)
        runtime().syncRounds(); assertRemoved(undo, originals)
        assertEquals(2, statusRequests())
    }

    @Test fun completedThenParentDeletedPreservesOriginalAndPeerProofDuringColdRecovery() = runBlocking<Unit> {
        initialize()
        val originals = original()
        val deleted = parentTombstone()
        removal = deleted
        publishCompletion = true
        runtime().syncRounds()
        storage.reopen(); assertRemoved(deleted, originals)
        assertNull(db.habitDao().getHabitByUuid(timerHabit.uuid))
        val calls = socket.requests.size
        val hash = db.withTransaction { NextReplicaStorageProof(db).readInTransaction().hash }
        val audit = NextReplicaLocalProofPipeline(db, tokens, sessions, preferences, http).readValidated(app, access(), hash)
        assertFalse(audit.hasUnfinishedTimer)
        assertFalse(ReplicaRecordKey("activity_event", session) in audit.projectionGaps)
        assertFalse(audit.activationAuthorized)
        assertEquals(calls, socket.requests.size)
        runtime().syncRounds(); assertRemoved(deleted, originals)
        assertEquals(1, statusRequests())
    }

    @Test fun ordinaryForeignDurationWithoutLocalActivityNeedsNoNamedStatus() = runBlocking<Unit> {
        openRounds()
        publishCompletion = true
        runtime().syncRounds()
        assertEquals(0, statusRequests())
        assertEquals(22L, db.nextSyncStateDao().rows().single().cursor)
        assertEquals(12.125, requireNotNull(db.metricLogDao().getLogByUuid(observation)).value, 0.0)
        assertEquals(Instant.parse(end).toEpochMilli(), requireNotNull(db.timeLogDao().getTimeLogByUuid(session)).endTime)
        assertNull(db.withTransaction { RemoteTimerTerminalStorage(db).read(session) })
        storage.reopen()
        val history = TimerHistoryReader(db, tokens, sessions).read(requireNotNull(db.habitDao().getHabitByUuid(timerHabit.uuid)))
        assertEquals(60_000L, history.completedMillis.getValue(java.time.LocalDate.parse("2026-10-06")))
    }

    @Test fun coldHistoryRejectsRetainedLiveSegmentMissingArchiveAndMissingProjection() = runBlocking<Unit> {
        initialize()
        val originalRows = original()
        val old = db.timeLogDao().getTimerSegments(session).single()
        assertNull(old.endedAt)
        publishCompletion = true
        runtime().syncRounds()
        val completed = requireNotNull(db.timeLogDao().getTimeLogByUuid(session))
        val days = db.timeLogDao().getDayAllocations(session)
        val shadow = requireNotNull(db.syncOutboxDao().getState("activity_event", session))
        val sealed = requireNotNull(db.withTransaction { RemoteTimerTerminalStorage(db).read(session) })
        assertEquals(listOf(old), RemoteTimerPrefixCodec.decode(sealed.prefixJson).second)

        suspend fun requireColdRejection(reason: String) {
            storage.reopen()
            val failure = rejected {
                TimerHistoryReader(db, tokens, sessions).read(requireNotNull(db.habitDao().getHabitByUuid(timerHabit.uuid)))
            }
            assertTrue(failure.toString(), failure is IllegalStateException)
            assertEquals(reason, failure.message)
            assertEquals(shadow, db.syncOutboxDao().getState("activity_event", session))
            assertEquals(originalRows, original())
        }

        db.timeLogDao().insertTimerSegment(old)
        requireColdRejection("TIMER_REMOTE_TERMINAL_LIVE_SEGMENTS")

        db.withTransaction {
            db.timeLogDao().deleteTimerSegments(session)
            val sql = db.openHelper.writableDatabase
            sql.execSQL("DELETE FROM remote_timer_terminals WHERE sessionUuid=?", arrayOf(session))
            assertNull(RemoteTimerTerminalStorage(db).read(session))
        }
        requireColdRejection("TIMER_REMOTE_TERMINAL_REQUIRED")
        assertEquals(completed, db.timeLogDao().getTimeLogByUuid(session))

        db.withTransaction {
            db.timeLogDao().deleteDayAllocations(session)
            assertEquals(1, db.timeLogDao().delete(completed))
        }
        requireColdRejection("TIMER_REMOTE_TERMINAL_REQUIRED")
        assertNull(db.timeLogDao().getTimeLogByUuid(session))
        assertTrue(db.timeLogDao().getDayAllocations(session).isEmpty())

        db.withTransaction {
            assertEquals(completed.id, db.timeLogDao().insertForSync(completed))
            db.timeLogDao().upsertDayAllocations(days)
            db.openHelper.writableDatabase.execSQL("DELETE FROM next_request_origins WHERE kind=? AND requestId=?",
                arrayOf(NEXT_TIMER, startCommand.commandId))
        }
        storage.reopen()
        val orphan = rejected { TimerHistoryReader(db, tokens, sessions).read(requireNotNull(db.habitDao().getHabitByUuid(timerHabit.uuid))) }
        assertTrue(orphan.toString(), orphan is IllegalStateException)
        assertEquals("TIMER_REMOTE_ORIGINAL_SOURCE_MISSING", orphan.message)
        assertEquals(completed, db.timeLogDao().getTimeLogByUuid(session))
        assertEquals(shadow, db.syncOutboxDao().getState("activity_event", session))
        db.withTransaction {
            val sql = db.openHelper.writableDatabase
            val args = arrayOf<Any>(NEXT_TIMER, startCommand.commandId)
            assertNull(NextRequestSql.rowHash(sql, "next_request_origins", "kind=? AND requestId=?", args))
            assertEquals(originalRows.drop(1), listOf("next_transmissions", "next_acceptances").map {
                NextRequestSql.rowHash(sql, it, "kind=? AND requestId=?", args)
            })
        }
        assertEquals(1, statusRequests())
    }

    private suspend fun race(refresh: Boolean, expectedFailure: (Exception) -> Boolean,
        action: suspend (Deferred<Unit>) -> Unit) = supervisorScope {
        initialize()
        val origin = original()
        publishCompletion = true; holdStatus = true
        val work = async(Dispatchers.IO) {
            if (refresh) runtime().refreshChallengeCache() else runtime().syncRounds()
            Unit
        }
        try {
            assertTrue(withContext(Dispatchers.IO) { statusEntered.await(45, TimeUnit.SECONDS) })
            action(work)
        } finally { releaseStatus.countDown() }
        try { work.await(); fail("Intervening change must prevent the old page from committing") }
        catch (failure: Exception) { if (!expectedFailure(failure)) throw failure }
        assertEquals(1, statusRequests())
        storage.reopen(); assertUncommitted(); assertEquals(origin, original())
    }

    @Test fun cancellationDuringNamedStatusLeavesBothFactsAndCursorUnchanged() = runBlocking<Unit> {
        race(refresh = true, expectedFailure = { it is CancellationException }) { it.cancel() }
        assertNull(db.timeLogDao().getTimerSegments(session).single().endedAt)
    }

    @Test fun changingDeviceCapabilitiesWhileStatusIsOutstandingCannotPublishTheOldPage() = runBlocking<Unit> {
        race(refresh = true, expectedFailure = { failure ->
            failure is IOException && failure.message == "SYNC_SESSION_CHANGED" ||
                failure is NextRequestException && failure.reason == NextRequestException.Reason.STALE_ACCESS
        }) {
            withTimeout(10_000) { sessions.exclusive { tokens.saveDeviceRegistration(id(4), caps - "structure.write", false, 2) } }
        }
        assertNull(db.timeLogDao().getTimerSegments(session).single().endedAt)
    }

    @Test fun newLocalPauseWhileStatusIsOutstandingPreservesItsOriginalCommandAndRejectsMixedPage() = runBlocking<Unit> {
        race(refresh = false, expectedFailure = { it.message == "TIMER_TERMINAL_LOCAL_PENDING" }) {
            val at = millis + 30_000
            val old = requireNotNull(db.timeLogDao().getTimeLogByUuid(session))
            withTimeout(10_000) {
                producer().writeRounds(producer().captureRounds()) {
                    db.timeLogDao().updatePauseAndQueue(old.id, true, at, 0, 3, at, 30_000, null, null,
                        TimerCommandEntity(commandId = id(89), sessionUuid = session, sequence = 2, commandType = "pause",
                            occurredAt = at, expectedControlGeneration = 1, activeElapsedMillis = 30_000))
                }
            }
        }
        val pending = db.timeLogDao().getPendingTimerCommands().single()
        assertEquals(id(89), pending.commandId)
        assertNotNull(db.nextRequestDao().origin(NEXT_TIMER, pending.commandId))
        assertNull(db.nextRequestDao().acceptance(NEXT_TIMER, pending.commandId))
    }

    @Test fun rejectedFinalCursorUpdateRollsBackSealAndMetricThenOriginalPageCanCommit() = runBlocking<Unit> {
        initialize()
        val evidence = original()
        val segments = db.timeLogDao().getTimerSegments(session)
        publishCompletion = true
        cursorFault.installOnNextOpen(); storage.reopen()
        assertEquals(20L, db.nextSyncStateDao().rows().single().cursor)
        cursorFault.arm()
        val failure = rejected { runtime().syncRounds() }
        cursorFault.requireActualIgnoreAndEnd(failure)
        storage.reopen(); assertUncommitted()
        assertEquals(evidence, original()); assertEquals(segments, db.timeLogDao().getTimerSegments(session))
        runtime().syncRounds()
        assertEquals(2, statusRequests()); assertEquals(22L, db.nextSyncStateDao().rows().single().cursor)
        assertEquals(evidence, original()); assertNotNull(db.metricLogDao().getLogByUuid(observation))
        cursorFault.requireNotReinstalled()
    }
}
