package com.dayforge.data.repository

import androidx.room.withTransaction
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.dayforge.data.api.NextSyncHttp
import com.dayforge.data.api.NextSyncReplyInvalid
import com.dayforge.data.api.dto.*
import com.dayforge.data.appearance.MaterialSocketServer
import com.dayforge.data.local.entity.*
import com.dayforge.data.model.*
import com.dayforge.domain.model.*
import kotlinx.coroutines.*
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.flow.first
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*
import java.time.Instant
import java.time.ZoneId
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Actual unified profile coordinator, not production activation or a service stopwatch. */
@RunWith(AndroidJUnit4::class)
class NextRoundSyncRuntimeTest : NextCoreRequestFixture() {
    private val cursorIgnoreFault = NextRoundCursorIgnoreFault()
    init { storage.isolatedBuilder = { context -> buildDiagnosticFaultDatabase(context, cursorIgnoreFault) } }
    private val json = Json { encodeDefaults = true }
    private lateinit var onceHabit: HabitEntity
    private val births = linkedMapOf<Pair<String, String>, ChallengeBirth>()
    private val accepted = mutableListOf<SyncV2Change>()
    private val replies = mutableMapOf<String, MaterialSocketServer.Reply>()
    private var countError: String? = null
    private var loseTimerControl = false
    private var loseFirst = false
    private var allowClosed = false
    private fun localOnce() = OneTimeLocalIntentStore(db, tokens, sessions, preferences)
    private fun runtime(http: NextSyncHttp) = NextSyncRuntime(db, tokens, sessions, http, preferences)
    private fun merger(http: NextSyncHttp) = NextSyncMergeStore(db, tokens, sessions,
        OneTimeAcceptedEventStore(db, tokens, sessions, localOnce()), NextTimerRequestStore(db, tokens, sessions, sender(http)))
    private fun initial(activity: String) = ChallengeRoundRecord(initialChallengeRoundHead(activity), null, null, null)
    private fun metadata() = ChallengeMetadata(1, listOf(habit.uuid, timerHabit.uuid).map {
        ChallengeCheckpoint(initial(it).head, listOf(initial(it))) }, births.values.toList())
    private fun canonical(type: String, uuid: String, body: JsonObject) = SyncV2Change(0, type, uuid, "upsert", 1,
        JsonObject(body + mapOf("public_id" to JsonPrimitive(uuid), "revision" to JsonPrimitive(1),
            "created_at" to JsonPrimitive(time), "updated_at" to JsonPrimitive(time), "deleted_at" to JsonNull)), time)
    private fun snapshot(): RoundSyncBootstrapResponse {
        val meta = metadata()
        return RoundSyncBootstrapResponse(listOf(habit, timerHabit, onceHabit).map {
            canonical("plan_node", it.uuid, NextStructureMapper.writePlan(it)) } + canonical("metric", metric.uuid, NextStructureMapper.writeMetric(metric)),
            20, time, listOf(OneTimeProjection(onceHabit.uuid, OneTimeState(0, null, null))), 1, meta.checkpoints, meta.births)
    }
    private suspend fun setupObjects() {
        register()
        db.withTransaction {
            db.openHelper.writableDatabase.execSQL("UPDATE sync_control SET suppressOutbox=1 WHERE id=1")
            val once = habit.copy(id = 0, uuid = id(13), name = "Independent once", habitType = HabitType.CHECK_IN,
                schedule = HabitSchedule.Once(), targetValue = 1, completionPolicy = "one_and_done", oneTimeConfirmedVersion = 0,
                appearance = ObjectAppearance(IconReference.Role("task.custom"), "#123456", "object"))
            onceHabit = once.copy(id = db.habitDao().insert(once))
            db.openHelper.writableDatabase.execSQL("UPDATE sync_control SET suppressOutbox=0 WHERE id=1")
        }
    }
    private suspend fun initialize(http: NextSyncHttp) { setupObjects(); merger(http).bootstrap(access(), null, snapshot()) }
    private fun record(result: NextSyncOperationResult) {
        val body = requireNotNull(result.entity)
        accepted += SyncV2Change(20L + accepted.size + 1, result.entityType, result.entityUuid, "upsert",
            requireNotNull(result.revision), body, body.getValue("updated_at").jsonPrimitive.content)
    }
    private fun completed(timer: TimerSessionResponse) = canonical("activity_event", timer.sessionId, buildJsonObject {
        put("activity_uuid", timer.activityUuid); put("event_type", "duration_session"); put("value", JsonNull)
        put("duration_seconds", 60); put("duration_milliseconds", 60_000); put("started_at", time)
        put("ended_at", timer.endedAt); put("occurred_at", timer.endedAt); put("received_at", time)
        put("local_date", "2026-10-06"); put("timezone", "Asia/Shanghai"); put("source_type", "app")
        put("source_device_id", id(4)); put("external_event_id", timer.sessionId); put("note", "")
        put("reverts_event_uuid", JsonNull); put("metadata", buildJsonObject { put("timer_session_id", timer.sessionId) })
        put("day_allocations", buildJsonArray { add(buildJsonObject {
            put("local_date", "2026-10-06"); put("timezone", "Asia/Shanghai"); put("duration_milliseconds", 60_000)
        }) })
    })
    private fun respond(input: MaterialSocketServer.Input): MaterialSocketServer.Reply? {
        if (input.path.endsWith("/identity")) return reply(input)
        if (input.path.endsWith("/bootstrap")) {
            assertEquals("/api/v2/sync/rounds/bootstrap", input.path)
            return MaterialSocketServer.Reply(json.encodeToString(snapshot()).toByteArray())
        }
        if (input.path.endsWith("/changes")) {
            assertEquals("/api/v2/sync/rounds/changes", input.path)
            val cursor = input.target.substringAfter("cursor=").substringBefore('&').toLong()
            val meta = metadata()
            return MaterialSocketServer.Reply(json.encodeToString(RoundSyncPullResponse(accepted.filter { it.sequence > cursor },
                20L + accepted.size, false, time, 1, meta.checkpoints, meta.births)).toByteArray())
        }
        val source: String
        val response: MaterialSocketServer.Reply
        if (input.path.endsWith("/commands")) {
            assertEquals("/api/v2/timers/rounds/commands", input.path)
            val request = json.decodeFromString<RoundTimerCommandBatchRequest>(input.body.toString(Charsets.UTF_8))
            val command = request.commands.single(); source = command.commandId
            replies[source]?.let { return it.copy(allowClientClose = allowClosed) }
            val stop = command.commandType == "stop"
            val controlLost = stop && loseTimerControl
            val terminal = stop && !controlLost
            val timer = TimerSessionResponse(command.sessionId, timerHabit.uuid, if (terminal) "completed" else "running",
                if (controlLost) id(5) else id(4), if (controlLost) 2 else 1, command.sequence, command.sequence + 1, time, command.occurredAt,
                endedAt = command.occurredAt.takeIf { terminal }, timezone = "Asia/Shanghai", isCountdown = false,
                targetSeconds = 60, maxDurationSeconds = 180, activeElapsedMs = if (terminal) 60_000 else 0,
                completedEventId = command.sessionId.takeIf { terminal })
            births["timer_session" to timer.sessionId] = ChallengeBirth("timer_session", timer.sessionId, request.contexts.single().head!!)
            if (terminal) {
                births["activity_event" to timer.sessionId] = ChallengeBirth("activity_event", timer.sessionId, request.contexts.single().head!!)
                val fact = completed(timer); accepted += fact.copy(sequence = 20L + accepted.size + 1)
            }
            val meta = metadata()
            response = MaterialSocketServer.Reply(json.encodeToString(RoundTimerCommandBatchResponse(listOf(
                TimerCommandResult(command.commandId, command.sessionId, if (controlLost) "conflict" else "applied",
                    errorCode = "CONTROL_LOST".takeIf { controlLost }, session = timer)), time, 1,
                meta.checkpoints, meta.births)).toByteArray())
        } else {
            assertEquals("/api/v2/sync/rounds/push", input.path)
            val request = json.decodeFromString<RoundSyncPushRequest>(input.body.toString(Charsets.UTF_8))
            val operation = request.operations.single(); source = operation.operationId
            replies[source]?.let { return it.copy(allowClientClose = allowClosed) }
            val error = countError.takeIf { operation.payload["count_policy"] != null }
            val results = if (error != null) listOf(NextSyncOperationResult(source, operation.entityType, operation.entityUuid,
                "rejected", errorCode = error)) else json.decodeFromString<NextSyncPushResponse>(successReply(input,
                (operation.baseRevision ?: 0) + 1) { body ->
                if (operation.payload["one_time"] is JsonObject) {
                    val intent = operation.payload.getValue("one_time").jsonObject
                    JsonObject(body + ("one_time_state_after" to buildJsonObject {
                        put("version", intent.getValue("expected_version").jsonPrimitive.int + 1); put("head_event_uuid", intent.getValue("event_uuid"))
                        put("completion_event_uuid", if (intent["action"] == JsonPrimitive("complete")) intent.getValue("event_uuid") else JsonNull)
                    }))
                } else if (operation.entityType == "plan_node") JsonObject(body + ("created_at" to JsonPrimitive(time))) else body
            }.bytes.toString(Charsets.UTF_8)).results
            if (error == null) {
                results.forEach(::record)
                if (operation.entityType == "activity_event" && operation.payload["one_time"] == null)
                    births["activity_event" to operation.entityUuid] = ChallengeBirth("activity_event", operation.entityUuid, request.contexts.single().head!!)
            }
            val meta = metadata()
            response = MaterialSocketServer.Reply(json.encodeToString(RoundSyncPushResponse(results, 1, meta.checkpoints, meta.births)).toByteArray())
            if (error != null) return response // Transient errors may become ready without a new request ID.
        }
        replies[source] = response
        if (loseFirst) { loseFirst = false; return null }
        return response.copy(allowClientClose = allowClosed)
    }
    private suspend fun countFact() {
        producer().writeRounds(producer().captureRounds()) {
            val fact = CompletionEntity(habitId = habit.id, habitUuid = habit.uuid, uuid = id(210), value = 3,
                date = Instant.ofEpochMilli(millis).atZone(ZoneId.of("Asia/Shanghai")).toLocalDate()
                    .atStartOfDay(ZoneId.of("Asia/Shanghai")).toInstant().toEpochMilli(),
                actualCompletedAt = millis, recordedTimezone = "Asia/Shanghai", recordedLocalDate = "2026-10-06")
            NextCountDayStore(db).capture(habit, fact); db.completionDao().insert(fact)
        }
    }
    private suspend fun observationFact() {
        recordRuntimeMetricObservation(expectedRound = true, note = "original")
    }
    private suspend fun onceChain() {
        repeat(2) { n -> val state = localOnce().read(onceHabit.uuid).queue.optimisticState
            localOnce().appendRounds(producer().captureRounds(), OneTimeLocalCommand(onceHabit.uuid,
                PendingOneTimeIntent(id(500 + n), OneTimeIntent(id(600 + n), if (n == 0) "complete" else "undo",
                    state.version, state.headEventUuid, state.completionEventUuid)), millis + n, "Asia/Shanghai")) }
    }
    private suspend fun timerChain() {
        producer().writeRounds(producer().captureRounds()) {
            db.timeLogDao().insertSyncedTimer(TimeLogEntity(habitId = timerHabit.id, uuid = id(20), startTime = millis,
                endTime = null, durationSeconds = 0, date = millis, timerNextCommandSequence = 2,
                timerControlGeneration = 1, timerLastCommandAt = millis, timerTimezone = "Asia/Shanghai"),
                TimerCommandEntity(commandId = id(21), sessionUuid = id(20), sequence = 1, commandType = "start", occurredAt = millis,
                    expectedControlGeneration = 0, activityUuid = timerHabit.uuid, timezone = "Asia/Shanghai"),
                TimerSegmentEntity(sessionUuid = id(20), sequence = 1, startedAt = millis))
        }
        producer().writeRounds(producer().captureRounds()) {
            db.timeLogDao().finishTimerAndQueue(db.timeLogDao().getTimeLogByUuid(id(20))!!.id, millis + 60_000, 60, 0, 3, 60_000,
                TimerCommandEntity(commandId = id(22), sessionUuid = id(20), sequence = 2, commandType = "stop",
                    occurredAt = millis + 60_000, expectedControlGeneration = 1, activeElapsedMillis = 60_000), false)
        }
    }

    @Test fun observationBornAfterUploadExhaustionRequiresRetryAndOriginalSuccessorDrains() = runBlocking<Unit> {
        val pullEntered = CompletableDeferred<MaterialSocketServer.Input>()
        val releasePull = CountDownLatch(1)
        val gateOnce = AtomicBoolean(true)
        val stages = CopyOnWriteArrayList<SyncProgress>()
        val successfulCallbacks = AtomicInteger()
        val (http, server) = channel { input ->
            val response = respond(input) // Freeze the real first COUNT page before any successor exists.
            if (input.path == "/api/v2/sync/rounds/changes" && gateOnce.compareAndSet(true, false)) {
                check(response != null && input.method == "GET")
                check(pullEntered.complete(input))
                check(releasePull.await(45, TimeUnit.SECONDS)) { "Original pull response was not released" }
            }
            response
        }
        initialize(http); countFact()
        val original = db.syncOutboxDao().getAll().single()
        val originalOrigin = originalIntent(original)
        assertEquals(id(210), original.entityUuid)
        assertEquals(0, count("next_acceptances")); assertEquals(0, count("next_restart_materializations"))
        assertTrue(db.timeLogDao().getPendingTimerCommands().isEmpty())
        assertNull(preferences.lastSyncTimestamp.first())
        val coordinator = runtime(http)
        suspend fun acceptedProof(requestId: String) = sessions.exclusive {
            db.withTransaction { sender(http).recoveryAcceptedFactProof(access(), requestId) }
        }
        val first = async(Dispatchers.Default) {
            try {
                coordinator.syncRounds(progress = { stages += it }, afterSync = { successfulCallbacks.incrementAndGet() })
                null
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (error: Exception) { error } // Preserve the exact outcome for the assertion; never call it success.
        }
        var primary: Throwable? = null
        try {
            val pull = withTimeout(45_000) {
                select<MaterialSocketServer.Input> {
                    pullEntered.onAwait { it }
                    first.onAwait { throw requireNotNull(it) { "First pass ended before the original pull gate" } }
                }
            }
            assertTrue(first.isActive); assertEquals(1L, releasePull.count)
            assertEquals("20", pull.target.substringAfter("cursor=").substringBefore('&'))
            assertEquals(SyncProgress.Downloading, stages.last())
            assertEquals(1, stages.filterIsInstance<SyncProgress.UploadingChanges>().last().current)
            // This receipt/empty queue is observed after the real upload loop reached Downloading.
            val countProof = acceptedProof(original.operationId)
            assertEquals("activity_event", countProof.first.entityType); assertEquals(id(210), countProof.first.entityUuid)
            assertEquals(originalOrigin, originalIntent(original))
            val countReceipt = requireNotNull(db.nextRequestDao().acceptance(NEXT_OPERATION, original.operationId))
            val countWire = transmission(NEXT_OPERATION, original.operationId).wireBytes.copyOf()
            val countFact = requireNotNull(db.completionDao().getCompletionByUuid(id(210)))
            val countDay = requireNotNull(db.countDayDao().get(habit.id, "2026-10-06"))
            assertEquals(3, countFact.value); assertTrue(db.syncOutboxDao().getAll().isEmpty())
            assertEquals(1, server.requests.count { it.path == "/api/v2/sync/rounds/push" })
            assertEquals(0, successfulCallbacks.get()); assertNull(preferences.lastSyncTimestamp.first())

            // Use the existing formal editor/producer, outside any account lock or ambient transaction.
            val successor = recordRuntimeMetricObservation(expectedRound = true, note = "born while original pull is gated")
            val successorOrigin = originalIntent(successor)
            val localFact = requireNotNull(db.metricLogDao().getLogByUuid(successor.entityUuid))
            assertNotEquals(original.operationId, successor.operationId)
            assertNotEquals(original.id, successor.id)
            assertEquals(listOf(successor), db.syncOutboxDao().getAll())
            assertEquals(2, count("next_request_origins")); assertEquals(1, count("next_acceptances"))
            assertNull(db.nextRequestDao().transmission(NEXT_OPERATION, successor.operationId))
            assertNull(db.nextRequestDao().acceptance(NEXT_OPERATION, successor.operationId))
            assertTrue(first.isActive); assertEquals(1L, releasePull.count)
            releasePull.countDown()
            val firstFailure = withTimeout(45_000) { first.await() }
            assertTrue("The original final outstanding check must request retry, got $firstFailure", firstFailure is NextSyncRetryRequired)
            assertEquals(0, successfulCallbacks.get()); assertNull(preferences.lastSyncTimestamp.first())
            assertEquals(21L, merger(http).state(access(), true)!!.cursor) // Completed pull is retained, not full-sync success.
            assertEquals(countProof, acceptedProof(original.operationId))
            assertEquals(countReceipt, db.nextRequestDao().acceptance(NEXT_OPERATION, original.operationId))
            assertEquals(originalOrigin, originalIntent(original))
            assertEquals(countFact, db.completionDao().getCompletionByUuid(id(210)))
            assertEquals(countDay, db.countDayDao().get(habit.id, "2026-10-06"))
            assertEquals(listOf(successor), db.syncOutboxDao().getAll())
            assertEquals(successorOrigin, originalIntent(successor))
            assertEquals(localFact, db.metricLogDao().getLogByUuid(successor.entityUuid))
            assertNull(db.nextRequestDao().transmission(NEXT_OPERATION, successor.operationId))
            assertNull(db.nextRequestDao().acceptance(NEXT_OPERATION, successor.operationId))
            assertTrue(db.nextSyncStateDao().rejections().isEmpty())
            assertTrue(db.syncOutboxDao().getDeadLetters().isEmpty())
            assertTrue(db.syncConflictDao().getUnresolved().isEmpty())
            assertEquals(1, server.requests.count { it.path == "/api/v2/sync/rounds/push" })

            // The ordinary next pass, with the original immutable request, drains the successor.
            coordinator.syncRounds(afterSync = { successfulCallbacks.incrementAndGet() })
            assertEquals(1, successfulCallbacks.get()); assertNotNull(preferences.lastSyncTimestamp.first())
            assertEquals(22L, merger(http).state(access(), true)!!.cursor)
            assertTrue(db.syncOutboxDao().getAll().isEmpty()); assertTrue(db.syncOutboxDao().getDeadLetters().isEmpty())
            assertTrue(db.timeLogDao().getPendingTimerCommands().isEmpty())
            assertTrue(db.nextSyncStateDao().rejections().isEmpty()); assertTrue(db.syncConflictDao().getUnresolved().isEmpty())
            assertEquals(2, count("next_request_origins")); assertEquals(2, count("next_transmissions")); assertEquals(2, count("next_acceptances"))
            assertEquals(originalOrigin, originalIntent(original)); assertEquals(successorOrigin, originalIntent(successor))
            assertEquals(countProof, acceptedProof(original.operationId))
            assertEquals(countReceipt, db.nextRequestDao().acceptance(NEXT_OPERATION, original.operationId))
            val successorProof = acceptedProof(successor.operationId)
            assertEquals(decodeNextOperationIntent(successorOrigin.intentJson), successorProof.first)
            assertEquals("metric_observation", successorProof.first.entityType)
            assertEquals(successor.entityUuid, successorProof.first.entityUuid)
            assertEquals(listOf(countFact), db.completionDao().getAllCompletionsOnce())
            assertEquals(countDay, db.countDayDao().get(habit.id, "2026-10-06"))
            val canonical = accepted.single { it.entityUuid == successor.entityUuid }.payload
            val expectedFact = localFact.copy(
                createdAt = Instant.parse(canonical.getValue("created_at").jsonPrimitive.content).toEpochMilli(),
                updatedAt = Instant.parse(canonical.getValue("updated_at").jsonPrimitive.content).toEpochMilli())
            assertEquals(listOf(expectedFact), db.metricLogDao().getAllLogsForMetric(metric.id))
            val uploads = server.requests.filter { it.path == "/api/v2/sync/rounds/push" }
            assertEquals(listOf(original.operationId, successor.operationId), uploads.map {
                wireOperation(it).getValue("operation_id").jsonPrimitive.content })
            assertArrayEquals(countWire, uploads[0].body)
            assertArrayEquals(countWire, transmission(NEXT_OPERATION, original.operationId).wireBytes)
            assertArrayEquals(transmission(NEXT_OPERATION, successor.operationId).wireBytes, uploads[1].body)
            assertEquals(listOf("activity_event", "metric_observation"), accepted.map { it.entityType })
            assertEquals(listOf(21L, 22L), accepted.map { it.sequence })
            val pulls = server.requests.filter { it.path == "/api/v2/sync/rounds/changes" }
            assertEquals(listOf("20", "21"), pulls.map { it.target.substringAfter("cursor=").substringBefore('&') })
            assertEquals(2, server.requests.count { it.method == "POST" })
            assertFalse(server.requests.any { it.path == "/api/v2/sync/push" || it.path.endsWith("/bootstrap") })
        } catch (error: Throwable) { primary = error; throw error }
        finally {
            releasePull.countDown()
            try { withContext(NonCancellable) { withTimeout(5_000) { first.cancelAndJoin() } } }
            catch (cleanup: Throwable) {
                val originalFailure = primary
                if (originalFailure == null) throw cleanup
                if (originalFailure !== cleanup) originalFailure.addSuppressed(cleanup)
            }
        }
    }

    @Test fun realCoordinatorDrainsPlanTimerCountObservationAndOnceThenCommitsActualFactPageAndColdResume() = runBlocking {
        val (http, server) = channel(::respond); initialize(http)
        producer().writeRounds(producer().captureRounds()) { habits().updateHabit(timerHabit.copy(description = "Before start")) }
        timerChain(); countFact(); observationFact(); onceChain()
        storage.reopen(); runtime(http).syncRounds()
        assertTrue(db.syncOutboxDao().getAll().isEmpty()); assertTrue(db.timeLogDao().getPendingTimerCommands().isEmpty())
        assertEquals(2, localOnce().read(onceHabit.uuid).confirmed.version); assertNull(localOnce().read(onceHabit.uuid).confirmed.completionEventUuid)
        assertEquals(60_000L, db.timeLogDao().getDayAllocations(id(20)).single().durationMillis)
        assertEquals(60, db.timeLogDao().getTimeLogByUuid(id(20))!!.durationSeconds)
        assertEquals(3, db.completionDao().getCompletionByUuid(id(210))!!.value); assertEquals(10, db.countDayDao().get(habit.id, "2026-10-06")!!.targetValue)
        assertEquals(26L, merger(http).state(access(), true)!!.cursor); assertNotNull(preferences.lastSyncTimestamp.first())
        val posts = server.requests.filter { it.method == "POST" }; assertEquals(7, posts.size)
        assertEquals("/api/v2/sync/rounds/push", posts.first().path); assertEquals(listOf("/api/v2/timers/rounds/commands", "/api/v2/timers/rounds/commands"), posts.drop(1).take(2).map { it.path })
        val calls = posts.size; storage.reopen(); runtime(http).syncRounds()
        assertEquals(calls, server.requests.count { it.method == "POST" }); assertEquals(26L, merger(http).state(access(), true)!!.cursor)
        assertTrue(server.requests.none { it.path in setOf("/api/v2/sync/push", "/api/v2/sync/changes", "/api/v2/timers/commands") })
        val point = db.withTransaction { NextReplicaStorageProof(db).readInTransaction().hash }
        val proof = NextReplicaSchemaValidator(app, db, tokens, sessions).validate(access(), point)
        val image = storage.snapshotClosedDatabase(); val prefs = dataStore.data.first(); val totalCalls = server.requests.size
        val ledger = NextReplicaRequestProofReader(db, tokens, sessions, preferences, http).read(proof)
        assertEquals(7, ledger.states.size); assertTrue(ledger.states.values.all { it == NextRecoveryRequestState.ACCEPTED })
        assertFalse(ledger.hasUnsettledRequests); assertFalse(ledger.activationAuthorized)
        assertArrayEquals(image, storage.snapshotClosedDatabase()); assertEquals(prefs, dataStore.data.first())
        assertEquals(totalCalls, server.requests.size)
    }

    @Test fun oncePageRejectsFutureVersionAndAcceptsTheOriginalHeadsImmediateSuccessor() = runBlocking {
        val (http, _) = channel(::respond)
        initialize(http)
        onceChain()
        runtime(http).syncRounds()
        val merge = merger(http)
        val cursor = requireNotNull(merge.state(access(), true))
        val confirmed = localOnce().read(onceHabit.uuid).confirmed
        assertEquals(2, confirmed.version)
        assertEquals(id(601), confirmed.headEventUuid)
        assertNull(confirmed.completionEventUuid)
        val original = accepted.single { it.entityUuid == id(600) }
        val meta = metadata()
        fun page(before: Int, event: String, previous: String): RoundSyncPullResponse {
            val next = original.copy(sequence = cursor.cursor + 1, entityUuid = event,
                payload = JsonObject(original.payload + mapOf("public_id" to JsonPrimitive(event),
                    "one_time" to json.encodeToJsonElement(OneTimeIntent(event, "complete", before, previous, null)),
                    "one_time_state_after" to json.encodeToJsonElement(OneTimeState(before + 1, event, event)))))
            return RoundSyncPullResponse(listOf(next), next.sequence, false, time, 1, meta.checkpoints, meta.births)
        }
        rejected { merge.page(access(), cursor, page(4, id(604), id(603))) }
        assertEquals(cursor, merge.state(access(), true))
        assertEquals(confirmed, localOnce().read(onceHabit.uuid).confirmed)
        assertNull(db.completionDao().getCompletionByUuid(id(604)))
        val next = merge.page(access(), cursor, page(2, id(602), id(601)))
        assertEquals(cursor.cursor + 1, next.cursor)
        assertEquals(OneTimeState(3, id(602), id(602)), localOnce().read(onceHabit.uuid).confirmed)
    }

    @Test fun coldProfileBootstrapUsesOnlyExplicitRoutesButLegacyPendingWorkStopsBeforeNetwork() = runBlocking {
        val (http, server) = channel(::respond); setupObjects()
        val row = recordRuntimeMetricObservation(expectedRound = false, note = "captured\nvalue")
        val original = originalIntent(row)
        rejected { runtime(http).syncRounds() }; assertTrue(server.requests.isEmpty()); assertEquals(original, originalIntent(row))
        assertEquals(0, count("next_transmissions")); assertNull(preferences.lastSyncTimestamp.first())
    }

    @Test fun cleanColdBootstrapAndEmptyPagesEstablishProfileCursorAndActualSyncSuccess() = runBlocking {
        val (http, server) = channel(::respond); setupObjects(); runtime(http).syncRounds()
        assertEquals(20L, merger(http).state(access(), true)!!.cursor); assertNotNull(preferences.lastSyncTimestamp.first())
        assertTrue(server.requests.any { it.path == "/api/v2/sync/rounds/bootstrap" }); assertTrue(server.requests.none { it.method == "POST" })
        storage.reopen(); runtime(http).syncRounds(); assertEquals(1, server.requests.count { it.path.endsWith("/bootstrap") })
    }

    @Test fun lostTimerReplyKeepsOriginalWholeEnvelopeAndUnifiedColdRetryDoesNotDuplicateFact() = runBlocking {
        val (http, server) = channel(::respond); initialize(http); timerChain(); loseFirst = true
        rejected { runtime(http).syncRounds() }; assertNull(preferences.lastSyncTimestamp.first()); assertEquals(2, db.timeLogDao().getPendingTimerCommands().size)
        val frozen = transmission(NEXT_TIMER, id(21)); storage.reopen(); runtime(http).syncRounds()
        val bodies = server.requests.filter { it.path.endsWith("/commands") }.map { it.body }
        assertEquals(3, bodies.size); assertArrayEquals(frozen.wireBytes, bodies[0]); assertArrayEquals(frozen.wireBytes, bodies[1])
        assertEquals(1, accepted.size); assertEquals(21L, merger(http).state(access(), true)!!.cursor)
        assertEquals(60_000L, db.timeLogDao().getDayAllocations(id(20)).single().durationMillis)
    }

    @Test fun missingTimerPredecessorRetainsTheFrozenStopUntilColdRetryCommitsOneFact() = runBlocking<Unit> {
        val waitForStart = AtomicBoolean(true)
        val (http, server) = channel { input ->
            if (waitForStart.get() && input.path == "/api/v2/timers/rounds/commands") {
                val request = json.decodeFromString<RoundTimerCommandBatchRequest>(input.body.toString(Charsets.UTF_8))
                val command = request.commands.single()
                if (command.commandType == "stop") {
                    val result = TimerCommandResult(command.commandId, command.sessionId, "conflict",
                        errorCode = "MISSING_PREDECESSOR")
                    val meta = metadata()
                    return@channel MaterialSocketServer.Reply(json.encodeToString(
                        RoundTimerCommandBatchResponse(listOf(result), time, 1, meta.checkpoints, meta.births)
                    ).toByteArray())
                }
            }
            respond(input)
        }
        initialize(http)
        timerChain()
        val stop = db.timeLogDao().getPendingTimerCommands().single { it.commandType == "stop" }
        val completed = requireNotNull(db.timeLogDao().getTimeLogByUuid(stop.sessionUuid))
        assertTrue(rejected { runtime(http).syncRounds() } is NextSyncRetryRequired)
        val frozen = transmission(NEXT_TIMER, stop.commandId).wireBytes
        assertEquals(listOf(stop), db.timeLogDao().getPendingTimerCommands())
        assertEquals(completed, db.timeLogDao().getTimeLogByUuid(stop.sessionUuid))
        assertNull(db.nextRequestDao().acceptance(NEXT_TIMER, stop.commandId))
        assertEquals(0, count("next_rejections"))
        assertEquals(20L, merger(http).state(access(), true)!!.cursor)
        assertTrue(accepted.isEmpty())
        assertNull(preferences.lastSyncTimestamp.first())

        storage.reopen()
        waitForStart.set(false)
        runtime(http).syncRounds()
        val stops = server.requests.filter { input ->
            input.path == "/api/v2/timers/rounds/commands" &&
                json.decodeFromString<RoundTimerCommandBatchRequest>(input.body.toString(Charsets.UTF_8))
                    .commands.single().commandType == "stop"
        }
        assertEquals(2, stops.size)
        stops.forEach { assertArrayEquals(frozen, it.body) }
        assertTrue(db.timeLogDao().getPendingTimerCommands().isEmpty())
        assertNotNull(db.nextRequestDao().acceptance(NEXT_TIMER, stop.commandId))
        assertEquals(stop.sessionUuid, accepted.single().entityUuid)
        assertEquals(60_000L, db.timeLogDao().getDayAllocations(stop.sessionUuid).single().durationMillis)
        assertEquals(21L, merger(http).state(access(), true)!!.cursor)
    }

    @Test fun missingOrForeignStopAcknowledgementCannotConsumeItsCommandOrCommitTheFactPage() = runBlocking<Unit> {
        val stopReplies = AtomicInteger()
        val (http, server) = channel { input ->
            val actual = respond(input)
            if (actual == null || input.path != "/api/v2/timers/rounds/commands") return@channel actual
            val reply = json.decodeFromString<RoundTimerCommandBatchResponse>(actual.bytes.toString(Charsets.UTF_8))
            val result = reply.results.single()
            if (result.commandId != id(22)) return@channel actual
            val corrupted = when (stopReplies.getAndIncrement()) {
                0 -> emptyList()
                1 -> listOf(result.copy(commandId = id(701)))
                2 -> listOf(result.copy(sessionId = id(702)))
                else -> return@channel actual
            }
            val bytes = json.encodeToString(reply.copy(results = corrupted)).toByteArray()
            actual.copy(bytes = bytes, length = bytes.size)
        }
        initialize(http)
        timerChain()
        val stop = db.timeLogDao().getPendingTimerCommands().single { it.commandType == "stop" }
        val original = requireNotNull(db.timeLogDao().getTimeLogByUuid(stop.sessionUuid))
        repeat(3) {
            assertTrue(rejected { runtime(http).syncRounds() } is NextSyncReplyInvalid)
            storage.reopen()
            assertEquals(listOf(stop), db.timeLogDao().getPendingTimerCommands())
            assertEquals(original, db.timeLogDao().getTimeLogByUuid(stop.sessionUuid))
            assertNull(db.nextRequestDao().acceptance(NEXT_TIMER, stop.commandId))
            assertEquals(20L, merger(http).state(access(), true)!!.cursor)
            assertTrue(db.timeLogDao().getDayAllocations(stop.sessionUuid).isEmpty())
        }
        val frozen = transmission(NEXT_TIMER, stop.commandId).wireBytes
        runtime(http).syncRounds()
        val commands = server.requests.filter { it.path == "/api/v2/timers/rounds/commands" }
        assertEquals(5, commands.size) // One start and four deliveries of the original stop.
        commands.drop(1).forEach { assertArrayEquals(frozen, it.body) }
        assertEquals(stop.sessionUuid, accepted.single().entityUuid)
        assertTrue(db.timeLogDao().getPendingTimerCommands().isEmpty())
        assertEquals(60_000L, db.timeLogDao().getDayAllocations(stop.sessionUuid).single().durationMillis)
        assertEquals(21L, merger(http).state(access(), true)!!.cursor)
    }

    @Test fun permanentCountRejectionDoesNotStarveObservationAndCannotMarkWholeSyncSuccessful() = runBlocking {
        val (http, _) = channel(::respond); initialize(http); countFact(); observationFact(); countError = "COUNT_POLICY_CONFLICT"
        assertTrue(rejected { runtime(http).syncRounds() } is NextSyncAttention)
        assertEquals(1, count("next_rejections")); assertEquals(1, db.syncOutboxDao().getAll().size)
        assertEquals(1, count("next_acceptances")); assertNull(preferences.lastSyncTimestamp.first()); assertEquals(21L, merger(http).state(access(), true)!!.cursor)
    }

    @Test fun transientCountRejectionRemainsOriginalRetryAndNeverBecomesPermanentOrFakeSuccess() = runBlocking {
        val (http, server) = channel(::respond); initialize(http); countFact(); observationFact(); countError = "MISSING_PREDECESSOR"
        assertTrue(rejected { runtime(http).syncRounds() } is NextSyncRetryRequired)
        val row = db.syncOutboxDao().getAll().single(); val frozen = transmission(NEXT_OPERATION, row.operationId)
        assertEquals(0, count("next_rejections")); assertNull(preferences.lastSyncTimestamp.first()); countError = null
        storage.reopen(); runtime(http).syncRounds()
        val requests = server.requests.filter { it.path.endsWith("/push") && wireOperation(it)["operation_id"] == JsonPrimitive(row.operationId) }
        assertEquals(2, requests.size); requests.forEach { assertArrayEquals(frozen.wireBytes, it.body) }
        assertEquals(22L, merger(http).state(access(), true)!!.cursor); assertNotNull(preferences.lastSyncTimestamp.first())
    }

    @Test fun lateRejectionCheckpointFaultRollsBackProofButOriginalRequestCanRecordAndRetryUnchanged() = runBlocking {
        val (http, _) = channel(::respond); initialize(http); countFact(); countError = "COUNT_POLICY_CONFLICT"
        val row = db.syncOutboxDao().getAll().single(); val delivery = sender(http).sendOperation(access(), row.operationId)!!
        val result = json.encodeToString(delivery.result.results.single())
        rejected { sender(http).recordRejection(access(), NEXT_OPERATION, row.operationId, delivery.transmissionProof, result) }
        db.openHelper.writableDatabase.execSQL("CREATE TRIGGER round_reject AFTER INSERT ON next_rejections BEGIN UPDATE next_sync_state SET cursor=cursor+1,generation=generation+1; UPDATE next_challenge_state SET cursor=cursor+1,generation=generation+1; END")
        rejected { sender(http).recordRejection(access(), NEXT_OPERATION, row.operationId, delivery.transmissionProof, result, delivery.challengeMetadata) }
        db.openHelper.writableDatabase.execSQL("DROP TRIGGER round_reject"); assertEquals(0, count("next_rejections"))
        assertEquals(row, db.syncOutboxDao().getById(row.id)); assertEquals(20L, merger(http).state(access(), true)!!.cursor)
        sender(http).recordRejection(access(), NEXT_OPERATION, row.operationId, delivery.transmissionProof, result, delivery.challengeMetadata)
        assertEquals(1, count("next_rejections")); assertEquals(row, db.syncOutboxDao().getById(row.id)); assertEquals(20L, merger(http).state(access(), true)!!.cursor)
    }

    @Test fun mixedPlainOriginUnderProfileStopsAllQueuesBeforeAnyHttpOrConsumption() = runBlocking {
        val (http, server) = channel(::respond); initialize(http); countFact(); observationFact()
        val row = db.syncOutboxDao().getAll().first(); val original = originalIntent(row)
        val bare = json.encodeToString(roundOperationIntent(original.intentJson)!!.operation)
        db.openHelper.writableDatabase.execSQL("UPDATE next_request_origins SET intentJson=? WHERE requestId=?", arrayOf(bare, row.operationId))
        rejected { runtime(http).syncRounds() }; assertTrue(server.requests.isEmpty()); assertEquals(2, db.syncOutboxDao().getAll().size)
        assertEquals(0, count("next_transmissions")); assertEquals(0, count("next_acceptances")); assertNull(preferences.lastSyncTimestamp.first())
    }

    @Test fun actualTimerControlConflictNeedsFullMetadataAndReplyTimeAndLateFaultRollsBackBeforeUnifiedRejection() = runBlocking {
        val (http, server) = channel(::respond); initialize(http); timerChain(); observationFact(); loseTimerControl = true
        val timers = NextTimerRequestStore(db, tokens, sessions, sender(http))
        timers.sendAndAccept(access(), id(21))
        val command = db.timeLogDao().getPendingTimerCommands().single()
        val delivery = timers.send(access(), command.commandId)!!
        val result = json.encodeToString(delivery.result.results.single())
        rejected { sender(http).recordRejection(access(), NEXT_TIMER, command.commandId, delivery.transmissionProof,
            result, serverTime = delivery.result.serverTime) }
        rejected { sender(http).recordRejection(access(), NEXT_TIMER, command.commandId, delivery.transmissionProof,
            result, delivery.challengeMetadata) }
        db.openHelper.writableDatabase.execSQL("CREATE TRIGGER round_timer_reject AFTER INSERT ON next_rejections BEGIN UPDATE next_sync_state SET cursor=cursor+1,generation=generation+1; UPDATE next_challenge_state SET cursor=cursor+1,generation=generation+1; END")
        rejected { sender(http).recordRejection(access(), NEXT_TIMER, command.commandId, delivery.transmissionProof,
            result, delivery.challengeMetadata, delivery.result.serverTime) }
        db.openHelper.writableDatabase.execSQL("DROP TRIGGER round_timer_reject")
        assertEquals(0, count("next_rejections")); assertEquals(command, db.timeLogDao().getPendingTimerCommands().single())
        assertEquals(20L, merger(http).state(access(), true)!!.cursor)
        storage.reopen(); assertTrue(rejected { runtime(http).syncRounds() } is NextSyncAttention)
        assertEquals(1, count("next_rejections")); assertEquals(command, db.timeLogDao().getPendingTimerCommands().single())
        assertEquals(2, count("next_acceptances")); assertTrue(db.syncOutboxDao().getAll().isEmpty())
        assertEquals(millis + 60_000, db.timeLogDao().getTimeLogByUuid(id(20))!!.endTime)
        assertTrue(db.timeLogDao().getDayAllocations(id(20)).isEmpty())
        assertEquals(1, accepted.size); assertEquals("metric_observation", accepted.single().entityType)
        val actualBirths = db.withTransaction { NextChallengeStore(db).activeInTransaction(access()).second.births }
        assertNull(actualBirths.singleOrNull { it.entityType == "activity_event" && it.entityUuid == id(20) })
        assertEquals(21L, merger(http).state(access(), true)!!.cursor); assertNull(preferences.lastSyncTimestamp.first())
        val stopRequests = server.requests.filter { it.path.endsWith("/commands") &&
            json.parseToJsonElement(it.body.toString(Charsets.UTF_8)).jsonObject.getValue("commands").jsonArray.single()
                .jsonObject["command_id"] == JsonPrimitive(command.commandId) }
        val frozen = transmission(NEXT_TIMER, command.commandId).wireBytes
        assertEquals(2, stopRequests.size); stopRequests.forEach { assertArrayEquals(frozen, it.body) }
        val posts = server.requests.count { it.method == "POST" }; storage.reopen()
        assertTrue(rejected { runtime(http).syncRounds() } is NextSyncAttention)
        assertEquals(posts, server.requests.count { it.method == "POST" }); assertNull(preferences.lastSyncTimestamp.first())
    }

    @Test fun pageCommitFailureDoesNotUndoAcceptedUploadsOrMarkSuccessAndColdRetryOnlyReads() = runBlocking {
        val (http, server) = channel(::respond); initialize(http); countFact(); observationFact()
        assertEquals(2, db.syncOutboxDao().getAll().size); assertEquals(0, count("next_acceptances"))
        cursorIgnoreFault.installOnNextOpen()
        storage.reopen()
        assertEquals(20L, merger(http).state(access(), true)!!.cursor)
        cursorIgnoreFault.arm()
        val failure = rejected { runtime(http).syncRounds() }
        cursorIgnoreFault.requireActualIgnoreAndEnd(failure)
        assertTrue(db.syncOutboxDao().getAll().isEmpty())
        assertEquals(2, count("next_acceptances")); assertEquals(20L, merger(http).state(access(), true)!!.cursor); assertNull(preferences.lastSyncTimestamp.first())
        val posts = server.requests.count { it.method == "POST" }; assertEquals(2, posts)
        val originalPage = accepted.toList()
        assertEquals(listOf(21L, 22L), originalPage.map { it.sequence })
        assertEquals(setOf("activity_event", "metric_observation"), originalPage.map { it.entityType }.toSet())
        val beforeCold = db.withTransaction { NextReplicaStorageProof(db).readInTransaction().contents }
        val previousOwner = requireNotNull(com.dayforge.data.local.CountTrustRuntime.forDatabase(db))
        storage.reopen()
        assertNotSame(previousOwner, requireNotNull(com.dayforge.data.local.CountTrustRuntime.forDatabase(db)))
        val afterCold = db.withTransaction { NextReplicaStorageProof(db).readInTransaction().contents }
        assertEquals(beforeCold, afterCold)
        cursorIgnoreFault.requireNotReinstalled()
        assertEquals(20L, merger(http).state(access(), true)!!.cursor)
        assertEquals(2, count("next_acceptances")); assertTrue(db.syncOutboxDao().getAll().isEmpty())
        assertNull(preferences.lastSyncTimestamp.first())
        val beforeRetryRequests = server.requests.size
        runtime(http).syncRounds()
        assertEquals(posts, server.requests.count { it.method == "POST" }); assertEquals(22L, merger(http).state(access(), true)!!.cursor)
        val pulled = server.requests.drop(beforeRetryRequests).filter { it.path == "/api/v2/sync/rounds/changes" }.single()
        assertEquals("GET", pulled.method); assertEquals("20", pulled.target.substringAfter("cursor=").substringBefore('&'))
        assertEquals(originalPage, accepted)
        assertNotNull(preferences.lastSyncTimestamp.first()); assertEquals(3, db.completionDao().getCompletionByUuid(id(210))!!.value)
    }
}
