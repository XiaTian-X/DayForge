package com.dayforge.data.repository

import android.os.SystemClock
import android.util.Log
import androidx.room.withTransaction
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.dayforge.data.api.NextSyncHttp
import com.dayforge.data.api.dto.*
import com.dayforge.data.appearance.MaterialSocketServer
import com.dayforge.data.local.CountTrustRuntime
import com.dayforge.data.local.CountTrustRetirementReason
import com.dayforge.data.repository.NextRestartWorkflowNativeFault.Kind
import com.dayforge.data.repository.NextRestartWorkflowNativeFault.Targets
import com.dayforge.data.local.entity.*
import com.dayforge.domain.model.*
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/** Real Room, original offline producer, HTTP envelope, common receipt and contiguous Plan log. */
@RunWith(AndroidJUnit4::class)
class NextRestartWorkflowTest : NextObjectEditorFixture() {
    private val json = Json { encodeDefaults = true }
    private val history = mutableListOf<ChallengeRoundRecord>()
    private val changes = mutableListOf<SyncV2Change>()
    private val wires = mutableListOf<ByteArray>()
    private var revision = 1L
    private var cursor = 20L
    private var dropReply = false
    private var rejectRestart = false
    private var rejectionCode = "CHALLENGE_STATE_CONFLICT"
    private var canonicalCreated = time
    private var protocol = 5
    private val births = mutableListOf<ChallengeBirth>()
    private val policies = mutableMapOf<String, TimerStartPolicy>()
    private val timerStarts = mutableMapOf<String, TimerCommandRequest>()
    private val eventResults = mutableMapOf<String, NextSyncOperationResult>()
    private val timerWires = mutableListOf<ByteArray>()
    private lateinit var serverPlan: HabitEntity

    @Before fun finitePlan() = runBlocking<Unit> {
        habit = habit.copy(targetCycles = 3, isActive = false)
        timerHabit = timerHabit.copy(targetCycles = 3)
        serverPlan = habit
        db.withTransaction {
            db.openHelper.writableDatabase.execSQL("UPDATE sync_control SET suppressOutbox=1 WHERE id=1")
            db.habitDao().update(habit)
            db.habitDao().update(timerHabit)
            db.openHelper.writableDatabase.execSQL("UPDATE sync_control SET suppressOutbox=0 WHERE id=1")
        }
        history += ChallengeRoundRecord(initialChallengeRoundHead(habit.uuid), null, null, null)
    }
    private fun metadata() = ChallengeMetadata(1, listOf(ChallengeCheckpoint(history.last().head, history.toList()),
        ChallengeCheckpoint(initialChallengeRoundHead(timerHabit.uuid), listOf(ChallengeRoundRecord(initialChallengeRoundHead(timerHabit.uuid), null, null, null)))), births.toList())
    private fun plan(row: HabitEntity, revision: Long) = SyncV2Change(0, "plan_node", row.uuid, "upsert", revision,
        JsonObject(NextStructureMapper.writePlan(row) + mapOf("public_id" to JsonPrimitive(row.uuid), "revision" to JsonPrimitive(revision),
            "created_at" to JsonPrimitive(canonicalCreated), "updated_at" to JsonPrimitive(time), "deleted_at" to JsonNull)), time, id(4))
    private fun merger(http: NextSyncHttp) = NextSyncMergeStore(db, tokens, sessions,
        OneTimeAcceptedEventStore(db, tokens, sessions, OneTimeLocalIntentStore(db, tokens, sessions, preferences)),
        NextTimerRequestStore(db, tokens, sessions, sender(http)))
    private fun restart(http: NextSyncHttp) = NextChallengeRestartRepository(db, tokens, sessions, http)
    private suspend fun current() = requireNotNull(db.habitDao().getHabitById(habit.id))
    private suspend fun propose(http: NextSyncHttp): NextRestartReference {
        val snapshot = editor.habit(habit.id)
        return restart(http).restart(requireNotNull(snapshot.value), requireNotNull(snapshot.authority))
    }
    private suspend fun initialize(timer: Boolean = false, check: Boolean = false, strict: Boolean = false): NextSyncHttp {
        if (timer || check) {
            habit = habit.copy(habitType = if (timer) com.dayforge.data.model.HabitType.TIMER else com.dayforge.data.model.HabitType.CHECK_IN,
                targetValue = 1, isActive = true,
                failMode = if (strict) com.dayforge.data.model.FailMode.STRICT else habit.failMode,
                planMetadata = requireNotNull(habit.planMetadata).copy(targetUnit = if (timer) "second" else null))
            serverPlan = habit
            db.withTransaction {
                db.openHelper.writableDatabase.execSQL("UPDATE sync_control SET suppressOutbox=1 WHERE id=1")
                db.habitDao().update(habit)
                db.openHelper.writableDatabase.execSQL("UPDATE sync_control SET suppressOutbox=0 WHERE id=1")
            }
        }
        register()
        val (http, _) = channel { input ->
            if (input.path.endsWith("/identity")) reply(input, protocol)
            else if (input.path.startsWith("/api/v2/sync/rounds/changes")) {
                val from = input.target.substringAfter("cursor=").substringBefore('&').toLong()
                val meta = metadata()
                MaterialSocketServer.Reply(json.encodeToString(RoundSyncPullResponse(changes.filter { it.sequence > from }, cursor,
                    false, time, 1, meta.checkpoints, meta.births)).toByteArray())
            } else if (input.path == "/api/v2/timers/rounds/commands") {
                timerWires += input.body.copyOf()
                val body = json.decodeFromString<RoundTimerCommandBatchRequest>(input.body.toString(Charsets.UTF_8))
                val command = body.commands.single()
                command.startPolicy?.let { policies[command.sessionId] = it; timerStarts[command.sessionId] = command }
                val policy = policies.getValue(command.sessionId)
                if (births.none { it.entityUuid == command.sessionId }) births += ChallengeBirth("timer_session", command.sessionId, body.contexts.single().head!!)
                val state = when (command.commandType) { "cancel" -> "cancelled"; "stop" -> "completed"; "pause" -> "paused"; else -> "running" }
                val originalStart = timerStarts.getValue(command.sessionId)
                val session = TimerSessionResponse(command.sessionId, habit.uuid, state, id(4), 1, command.sequence,
                    command.sequence + 1, originalStart.occurredAt, command.occurredAt, endedAt = command.occurredAt.takeIf { state in setOf("cancelled", "completed") },
                    timezone = requireNotNull(originalStart.timezone), isCountdown = policy.isCountdown, targetSeconds = policy.targetSeconds,
                    maxDurationSeconds = policy.maxDurationSeconds, activeElapsedMs = command.activeElapsedMs ?: 0,
                    completedEventId = command.sessionId.takeIf { state == "completed" })
                if (state == "completed" && births.none { it.entityType == "activity_event" && it.entityUuid == command.sessionId }) {
                    births += ChallengeBirth("activity_event", command.sessionId, body.contexts.single().head!!)
                    val localLog = runBlocking { requireNotNull(db.timeLogDao().getTimeLogByUuid(command.sessionId)) }
                    val day = java.time.Instant.parse(originalStart.occurredAt).atZone(java.time.ZoneId.of(session.timezone)).toLocalDate()
                    val allocations = runBlocking { db.timeLogDao().getDayAllocations(command.sessionId) }
                    val payload = buildJsonObject {
                        put("public_id", command.sessionId); put("revision", 1); put("created_at", command.occurredAt); put("updated_at", command.occurredAt); put("deleted_at", JsonNull)
                        put("activity_uuid", habit.uuid); put("event_type", "duration_session"); put("value", JsonNull)
                        put("duration_seconds", localLog.durationSeconds); put("duration_milliseconds", localLog.timerActiveElapsedMillis)
                        put("started_at", originalStart.occurredAt); put("ended_at", command.occurredAt); put("reverts_event_uuid", JsonNull)
                        put("occurred_at", command.occurredAt); put("local_date", day.toString()); put("timezone", session.timezone)
                        put("note", ""); put("source_type", "app"); put("source_device_id", id(4)); put("external_event_id", command.sessionId)
                        put("metadata", buildJsonObject { put("timer_session_id", command.sessionId) }); put("received_at", command.occurredAt)
                        put("day_allocations", JsonArray(allocations.map { a -> buildJsonObject {
                            put("local_date", a.localDate); put("timezone", a.timezone); put("duration_milliseconds", a.durationMillis)
                        } }))
                    }
                    changes += SyncV2Change(++cursor, "activity_event", command.sessionId, "upsert", 1, payload, command.occurredAt, id(4))
                }
                val meta = metadata()
                MaterialSocketServer.Reply(json.encodeToString(RoundTimerCommandBatchResponse(listOf(TimerCommandResult(command.commandId,
                    command.sessionId, "applied", session = session)), time, 1, meta.checkpoints, meta.births)).toByteArray())
            } else {
                assertEquals("/api/v2/sync/rounds/push", input.path)
                wires += input.body.copyOf()
                val body = json.decodeFromString<RoundSyncPushRequest>(input.body.toString(Charsets.UTF_8))
                val operation = body.operations.single()
                if (operation.entityType == "activity_event") {
                    val head = requireNotNull(body.contexts.single().head)
                    assertTrue(history.any { it.head == head })
                    val existing = eventResults[operation.operationId]
                    val result = existing?.copy(status = "already_applied") ?: run {
                        births += ChallengeBirth("activity_event", operation.entityUuid, head)
                        val ordinary = json.decodeFromString<NextSyncPushResponse>(successReply(input, 1).bytes.toString(Charsets.UTF_8)).results.single()
                        eventResults[operation.operationId] = ordinary
                        val canonical = requireNotNull(ordinary.entity)
                        changes += SyncV2Change(++cursor, "activity_event", operation.entityUuid, "upsert", 1,
                            canonical, canonical.getValue("updated_at").jsonPrimitive.content, id(4))
                        ordinary
                    }
                    val meta = metadata()
                    return@channel MaterialSocketServer.Reply(json.encodeToString(RoundSyncPushResponse(listOf(result), 1,
                        meta.checkpoints, meta.births)).toByteArray())
                }
                if (operation.entityType == "plan_node") {
                    assertEquals(revision, operation.baseRevision)
                    val canonical = JsonObject(operation.payload + mapOf("public_id" to JsonPrimitive(habit.uuid), "revision" to JsonPrimitive(++revision),
                        "created_at" to JsonPrimitive(canonicalCreated), "updated_at" to JsonPrimitive(time), "deleted_at" to JsonNull))
                    serverPlan = NextStructureMapper.readPlan(canonical, habit.uuid, revision).copy(id = habit.id)
                    changes += SyncV2Change(++cursor, "plan_node", habit.uuid, "upsert", revision, canonical, time, id(4))
                    val meta = metadata()
                    return@channel MaterialSocketServer.Reply(json.encodeToString(RoundSyncPushResponse(listOf(NextSyncOperationResult(
                        operation.operationId, "plan_node", habit.uuid, "applied", revision, entity = canonical)), 1, meta.checkpoints, meta.births)).toByteArray())
                }
                assertEquals("challenge_round", operation.entityType)
                assertNull(body.contexts.single().head)
                val intent = json.decodeFromJsonElement<ChallengeRestartIntent>(operation.payload)
                val existing = history.singleOrNull { it.restartOperationUuid == operation.operationId }
                val result = if (rejectRestart) NextSyncOperationResult(operation.operationId, operation.entityType,
                    operation.entityUuid, "conflict", errorCode = rejectionCode) else {
                    val record = existing ?: ChallengeRoundRecord(ChallengeRoundHead(habit.uuid, intent.roundUuid,
                        intent.expectedGeneration + 1), id(4), operation.operationId, intent).also {
                        assertEquals(history.last().head.roundUuid, intent.expectedRoundUuid)
                        assertEquals(revision, intent.expectedPlanRevision)
                        history += it
                        serverPlan = serverPlan.copy(isActive = true)
                        revision++
                        changes += SyncV2Change(++cursor, "challenge_round", it.head.roundUuid, "upsert", 1,
                            json.encodeToJsonElement(it).jsonObject, time, id(4))
                        changes += plan(serverPlan, revision).copy(sequence = ++cursor)
                    }
                    NextSyncOperationResult(operation.operationId, operation.entityType, operation.entityUuid,
                        if (existing == null) "applied" else "already_applied", 1, entity = json.encodeToJsonElement(record).jsonObject)
                }
                val meta = metadata()
                if (dropReply) { dropReply = false; null } else MaterialSocketServer.Reply(json.encodeToString(
                    RoundSyncPushResponse(listOf(result), 1, meta.checkpoints, meta.births)).toByteArray())
            }
        }
        val metricChange = SyncV2Change(0, "metric", metric.uuid, "upsert", 1,
            JsonObject(NextStructureMapper.writeMetric(metric) + mapOf("public_id" to JsonPrimitive(metric.uuid), "revision" to JsonPrimitive(1),
                "created_at" to JsonPrimitive(time), "updated_at" to JsonPrimitive(time), "deleted_at" to JsonNull)), time)
        val meta = metadata()
        merger(http).bootstrap(access(), null, RoundSyncBootstrapResponse(listOf(plan(habit, 1), plan(timerHabit, 1), metricChange),
            cursor, time, emptyList(), 1, meta.checkpoints, meta.births))
        return http
    }
    private suspend fun durable() = db.withTransaction { nextRestartDatabaseProof(db) }
    private val nativeFault = NextRestartWorkflowNativeFault()
    private fun installFaultOnFreshConnection() {
        storage.isolatedBuilder = { context -> buildDiagnosticFaultDatabase(context, nativeFault, storage.queryCallback) }
        nativeFault.installOnNextOpen()
        storage.reopen()
        assertTrue(db.openHelper.writableDatabase.isOpen)
        editor = NextObjectEditor(db, tokens, sessions, icons)
        creator = NextObjectCreator(db, tokens, sessions, icons)
    }
    private fun reopenWithoutFault() {
        storage.reopen()
        assertTrue(db.openHelper.writableDatabase.isOpen)
        nativeFault.requireColdFaultAbsent()
        editor = NextObjectEditor(db, tokens, sessions, icons)
        creator = NextObjectCreator(db, tokens, sessions, icons)
    }
    private suspend fun mainImage() = db.withTransaction { NextReplicaStorageProof(db).readInTransaction().contents }
    private suspend fun acceptedPlan(reference: NextRestartReference) = db.withTransaction {
        NextRestartStore(db).acceptedPlan(access(), reference)
    }
    private fun runtime(http: NextSyncHttp) = NextSyncRuntime(db, tokens, sessions, http, preferences)

    private suspend fun fact(n: Int, quantity: Int): CompletionEntity {
        val date = java.time.LocalDate.parse("2026-10-06")
        val zone = java.time.ZoneId.of("Asia/Shanghai")
        val row = current()
        val original = CompletionEntity(habitId = row.id, habitUuid = row.uuid, uuid = id(n), value = quantity,
            date = date.atStartOfDay(zone).toInstant().toEpochMilli(), actualCompletedAt = millis,
            recordedTimezone = zone.id, recordedLocalDate = date.toString())
        val saved = producer().writeRounds(producer().captureRounds()) {
            NextCountDayStore(db).capture(row, original)
            db.completionDao().insert(original)
        }
        return original.copy(id = saved)
    }
    private suspend fun countHistory() = CountHistoryReader(db, tokens, sessions).read(current(), java.time.LocalDate.parse("2026-10-06"))
    private fun checks() = CheckHistoryReader(db, tokens, sessions)
    private fun checkCalculator() = com.dayforge.domain.service.HabitStatusCalculator(
        com.dayforge.domain.service.FailureChecker(db.completionDao(), db.timeLogDao(), checkHistoryReader = checks()),
        db.completionDao(), db.timeLogDao(), checkHistoryReader = checks())
    private fun checkWidgets() = WidgetFactReader(db, tokens, sessions, preferences, CountHistoryReader(db, tokens, sessions), checks())
    private fun checkRepository() = HabitRepository(db.habitDao(), db.completionDao(), db.timeLogDao(), db,
        nextObjectEditor = editor, nextObjectCreator = creator, checkHistoryReader = checks(), widgetFactReader = checkWidgets(),
        recurringHabitReader = RecurringHabitReader(db, tokens, sessions, editor))
    private fun checkService() = com.dayforge.domain.service.CheckInService(checkRepository(), db.completionDao(), db.timeLogDao())
    private fun checkEntry(row: HabitEntity, n: Int, date: java.time.LocalDate): CompletionEntity {
        val zone = java.time.ZoneId.systemDefault()
        return CompletionEntity(habitId = row.id, habitUuid = row.uuid, uuid = id(n), value = 1,
            date = date.atStartOfDay(zone).toInstant().toEpochMilli(),
            actualCompletedAt = date.atTime(12, 0).atZone(zone).toInstant().toEpochMilli(),
            recordedTimezone = zone.id, recordedLocalDate = date.toString())
    }

    private suspend fun checkFact(n: Int, date: java.time.LocalDate): CompletionEntity {
        val original = checkEntry(current(), n, date)
        val saved = producer().writeRounds(producer().captureRounds()) { db.completionDao().insert(original) }
        return original.copy(id = saved)
    }

    // Prepare one round's history together. Each insert still creates its own event,
    // outbox row and audited origin. Never share a captured scope across a restart.
    private suspend fun prepareThreeDays(firstId: Int, day: java.time.LocalDate) {
        val row = current()
        val writer = producer()
        writer.writeRounds(writer.captureRounds()) {
            repeat(3) { index ->
                val fact = checkEntry(row, firstId + index, day.minusDays(index.toLong()))
                assertTrue(db.completionDao().insert(fact) > 0L)
            }
        }
    }

    private suspend fun album(): List<CompanionMemory> {
        val value = CompanionAlbumRepository(db, tokens, sessions).read(access().session)
        assertFalse("Missing original confirmation or history", value.incomplete)
        return value.entries
    }

    @Test fun realConfirmationsRemainDistinctAfterColdOpenTwoRestartsAndReplacementAck() = runBlocking<Unit> {
        val http = initialize(check = true)
        val day = com.dayforge.util.DateTimeUtils.today()
        val initial = initialChallengeRoundHead(habit.uuid)
        prepareThreeDays(1200, day)
        assertTrue(album().isEmpty())
        checkRepository().applyCompletionGoal(app, checkWidgets().read(current()), complete = true)
        // The first reader runs only after the original database has closed. No companion UI
        // or receipt-handling callback has collected this outcome.
        storage.reopen()
        editor = NextObjectEditor(db, tokens, sessions, icons)
        val first = CompanionMemory(initial, habit.name, 3, 3, 3, true)
        assertEquals(listOf(first), album())
        val second = propose(http)
        assertEquals(0, checkCalculator().calculate(current()).targetProgress)
        prepareThreeDays(1210, day)
        checkRepository().applyCompletionGoal(app, checkWidgets().read(current()), complete = true)
        val expected = listOf(first.copy(head = second.head), first)
        assertEquals(expected, album())
        val third = propose(http)
        checkFact(1220, day)
        assertEquals(expected, album())
        storage.reopen()
        runtime(http).syncRounds()
        assertEquals(0, count("sync_outbox"))
        assertTrue(wires.none { it.toString(Charsets.UTF_8).contains("companion_confirmation") })
        val expectedBirths = (1200..1202).map { ChallengeBirth("activity_event", id(it), initial) } +
            (1210..1212).map { ChallengeBirth("activity_event", id(it), second.head) } +
            ChallengeBirth("activity_event", id(1220), third.head)
        assertEquals(7, births.size)
        assertEquals(expectedBirths.toSet(), births.toSet())
        assertEquals(third.head, checks().read(current()).roundHead)
        assertEquals(1, checkCalculator().calculate(current()).targetProgress)
        storage.reopen()
        assertEquals(expected, album())
        val before = durable()
        assertEquals(expected, album())
        assertEquals(before, durable())
    }

    @Test fun undoOnlyChangesItsOriginalRoundAndStrictGapIsCheckedBeforeArchiving() = runBlocking<Unit> {
        val http = initialize(check = true, strict = true)
        val day = com.dayforge.util.DateTimeUtils.today()
        val old = (0..3).map { checkFact(1230 + it, day.minusDays(it.toLong())) }
        checkRepository().applyCompletionGoal(app, checkWidgets().read(current()), complete = true)
        val first = album().single()
        assertEquals(4, first.confirmedDays)
        assertTrue(first.qualified)
        val next = propose(http)
        val latest = checkFact(1240, day)
        checkRepository().undoCompletion(app, old[1].id, authority = editor.habit(habit.id).authority)
        // The missing scheduled day invalidates a strict round despite the three remaining
        // qualifying dates. The archived/inactive flag does not override that rule.
        val changed = first.copy(days = 3, qualified = false)
        assertEquals(changed, album().single())
        assertEquals(next.head, checks().read(current()).roundHead)
        assertEquals(latest.uuid, checks().read(current()).completions.single().uuid)
        storage.reopen()
        runtime(http).syncRounds()
        assertEquals(changed, album().single())
        assertEquals(latest.uuid, checks().read(current()).completions.single().uuid)
    }

    @Test fun missingFactWithoutUndoCannotRevokeTheOnlyLeafAndForeignSessionsCannotReadIt() = runBlocking<Unit> {
        initialize(check = true)
        val day = com.dayforge.util.DateTimeUtils.today()
        val original = (0..2).map { checkFact(1250 + it, day.minusDays(it.toLong())) }
        checkRepository().applyCompletionGoal(app, checkWidgets().read(current()), complete = true)
        val expected = album().single()
        assertTrue(expected.qualified)
        val repository = CompanionAlbumRepository(db, tokens, sessions)
        val session = access().session
        rejected { repository.read(session.copy(authentication = session.authentication.copy(userId = id(1260)))) }
        rejected { repository.read(session.copy(syncEpoch = id(1261))) }
        val facts = db.syncOutboxDao().getAll()
        // Isolated corruption: no matching business undo or revert exists.
        db.withTransaction {
            db.openHelper.writableDatabase.execSQL("UPDATE sync_control SET suppressOutbox=1 WHERE id=1")
            db.completionDao().delete(original.last())
            db.openHelper.writableDatabase.execSQL("UPDATE sync_control SET suppressOutbox=0 WHERE id=1")
        }
        val incomplete = repository.read(session)
        assertTrue(incomplete.incomplete)
        assertTrue(incomplete.entries.isEmpty())
        assertEquals(facts, db.syncOutboxDao().getAll())
        db.withTransaction {
            db.openHelper.writableDatabase.execSQL("UPDATE sync_control SET suppressOutbox=1 WHERE id=1")
            db.completionDao().insert(original.last())
            db.openHelper.writableDatabase.execSQL("UPDATE sync_control SET suppressOutbox=0 WHERE id=1")
        }
        assertEquals(expected, album().single())
        assertEquals(facts, db.syncOutboxDao().getAll())
    }

    @Test fun checkToggleUsesOnlyCurrentRoundAndUndoRetainsOldFactsAcrossColdSync() = runBlocking<Unit> {
        val http = initialize(check = true)
        assertTrue(checkService().toggleCheckIn(app, habit.id).let { it as com.dayforge.data.model.CheckInResult.Success }.completed)
        val initial = db.completionDao().getByHabitOnce(habit.id).single()
        val first = propose(http)
        assertNull(checkRepository().getTodayCompletionId(habit.id)); assertEquals(0, checkRepository().getTodayCompletionCount(habit.id))
        val added = checkService().toggleCheckIn(app, habit.id) as com.dayforge.data.model.CheckInResult.Success
        assertTrue(added.completed); assertEquals(1, added.progress)
        val firstFact = checks().read(current()).completions.single()
        val second = propose(http)
        assertTrue(checkService().toggleCheckIn(app, habit.id).let { it as com.dayforge.data.model.CheckInResult.Success }.completed)
        assertEquals(second.head, checks().read(current()).roundHead)
        val undone = checkService().toggleCheckIn(app, habit.id) as com.dayforge.data.model.CheckInResult.Success
        assertFalse(undone.completed); assertEquals(0, undone.progress); assertFalse(undone.goalReached)
        assertEquals(setOf(initial.uuid, firstFact.uuid), db.completionDao().getByHabitOnce(habit.id).mapTo(hashSetOf()) { it.uuid })
        storage.reopen(); runtime(http).syncRounds()
        val view = checks().read(current())
        assertEquals(second.head, view.roundHead); assertFalse(view.completedToday); assertNull(view.firstDate)
        assertTrue(view.qualifiedDates.isEmpty()); assertEquals(0, count("sync_outbox"))
        assertTrue(births.any { it.entityUuid == firstFact.uuid && it.head == first.head })
    }

    @Test fun checkStatusWidgetProgressAndStaleClickUseRealPendingHeadNotAllPrefetchedFacts() = runBlocking<Unit> {
        val http = initialize(check = true, strict = true); val today = com.dayforge.util.DateTimeUtils.today()
        checkFact(990, today.minusDays(2)); checkFact(991, today)
        val old = current(); val raw = db.completionDao().getByHabitOnce(habit.id)
        val oldClaim = checkWidgets().read(old).claim
        assertTrue(checkCalculator().calculate(old).completedToday)
        assertTrue(checkCalculator().calculate(old).hasFailed)
        val previous = requireNotNull(checkCalculator().calculate(old).challengeGrowth)
        assertTrue(previous.failed); assertEquals(2, previous.days)
        val ref = propose(http); val newRow = current()
        val status = checkCalculator().calculate(newRow, completions = raw)
        assertFalse(status.completedToday); assertFalse(status.hasFailed); assertEquals(0, status.targetProgress)
        assertEquals(0, status.bestStreak); assertNull(status.lastCompletionId)
        val fresh = requireNotNull(status.challengeGrowth)
        assertFalse(fresh.failed); assertEquals(0, fresh.days)
        assertEquals(ref.head, fresh.roundHead); assertNotEquals(previous.roundHead, fresh.roundHead)
        val empty = checkWidgets().read(newRow)
        assertEquals(ref.head, empty.claim.roundHead); assertFalse(empty.completed); assertEquals(0, empty.targetProgress)
        val before = durable(); assertEquals("FACT_WIDGET_ROUND_CHANGED", rejected {
            checkService().widgetAction(app, oldClaim, "toggle") }.message); assertEquals(before, durable())
        assertTrue(checkService().widgetAction(app, empty.claim, "toggle").completed)
        assertEquals(1, checkCalculator().calculate(current()).targetProgress)
        assertEquals(1, checkWidgets().read(current()).targetProgress)
        storage.reopen(); assertEquals(ref.head, checks().read(current()).roundHead)
    }

    @Test fun hiddenCheckFactCorruptionAndMissingBirthFailReadOnlyWithoutRepairingHistory() = runBlocking<Unit> {
        val http = initialize(check = true)
        val original = checkFact(992, com.dayforge.util.DateTimeUtils.today())
        runtime(http).syncRounds(); val ref = propose(http)
        assertTrue(checks().read(current()).completions.isEmpty())
        db.openHelper.writableDatabase.execSQL("UPDATE completions SET value=CAST(value AS BLOB) WHERE uuid=?", arrayOf(original.uuid))
        val damaged = durable(); rejected { checks().read(current()) }; assertEquals(damaged, durable())
        db.openHelper.writableDatabase.execSQL("UPDATE completions SET value=1 WHERE uuid=?", arrayOf(original.uuid))
        db.openHelper.writableDatabase.execSQL("DELETE FROM next_challenge_births WHERE entityUuid=?", arrayOf(original.uuid))
        val missing = durable(); rejected { checks().read(current()) }; assertEquals(missing, durable())
        assertNotNull(db.nextRequestDao().origin(NEXT_OPERATION, ref.operationId))
    }

    @Test fun checkHistoricalUndoAfterSecondRestartCannotBecomeTodaysToggleOrEraseNewRound() = runBlocking<Unit> {
        val http = initialize(check = true); val first = propose(http)
        val previous = checkFact(993, com.dayforge.util.DateTimeUtils.today())
        val second = propose(http); checkFact(994, com.dayforge.util.DateTimeUtils.today())
        checkRepository().undoCompletion(app, previous.id, authority = editor.habit(habit.id).authority)
        val history = checks().read(current())
        assertEquals(second.head, history.roundHead); assertEquals(id(994), history.todayCompletions.single().uuid)
        val surviving = requireNotNull(checkCalculator().calculate(current()).challengeGrowth)
        assertEquals(second.head, surviving.roundHead); assertEquals(1, surviving.days)
        val revert = db.nextRequestDao().origin(NEXT_OPERATION, db.syncOutboxDao().getAll().single {
            it.recordType == "completion" && it.action == "delete" && it.entityUuid == previous.uuid }.operationId)!!
        assertEquals(first.head, roundOperationIntent(revert.intentJson)!!.context.head)
        storage.reopen(); runtime(http).syncRounds()
        assertEquals(id(994), checks().read(current()).completions.single().uuid)
    }

    @Test fun checkCurrentRoundUpdatesDashboardNestedProfileAndDetailCalendarWithoutNewFactPulse() = runBlocking<Unit> {
        val http = initialize(check = true)
        val repo = checkRepository(); val metrics = creatingMetrics()
        val goal = com.dayforge.data.model.HabitDraft(id = id(995), name = "Check container",
            habitType = com.dayforge.data.model.HabitType.GOAL,
            appearance = ObjectAppearance(IconReference.Role("goal.custom"), "#123456", "theme"))
        creatingHabits().createGoal(goal, emptyList(), creationAuthority = creator.capture())
        val edit = editor.habit(habit.id)
        editingHabits().updateHabit(edit.value!!.copy(parentHabitId = goal.id), editAuthority = edit.authority)
        checkService().toggleCheckIn(app, habit.id)
        val writer = NextTimerWriter(db, tokens, sessions)
        val failure = com.dayforge.domain.service.FailureChecker(db.completionDao(), db.timeLogDao(), checkHistoryReader = checks())
        val status = com.dayforge.domain.service.HabitStatusCalculator(failure, db.completionDao(), db.timeLogDao(),
            timerWriter = writer, checkHistoryReader = checks())
        val complete = com.dayforge.domain.service.HabitCompletionCoordinator(app, checkService(), repo, metrics)
        val linked = com.dayforge.ui.metrics.LinkedMetricCoordinator(app, preferences, metrics, repo)
        val timers = com.dayforge.domain.service.HabitTimerCoordinator(
            com.dayforge.domain.service.TimerManager(app, db.habitDao(), db.timeLogDao(), writer),
            com.dayforge.domain.service.ActiveTimerStateProvider(db.timeLogDao(), repo, app, writer))
        val models = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
            listOf(
                own(com.dayforge.ui.screens.dashboard.DashboardViewModel(app, repo, complete,
                    com.dayforge.domain.service.HabitDeletionCoordinator(app, repo),
                    com.dayforge.ui.screens.dashboard.DashboardHabitListBuilder(status),
                    com.dayforge.ui.screens.dashboard.DashboardTimeWindowTicker(repo, preferences),
                    com.dayforge.domain.service.HabitLifecycleCoordinator(app, repo), timers, db.timeLogDao(),
                    db.habitDao(), preferences, db.completionDao(), metrics, linked,
                    com.dayforge.domain.service.MetricOverviewProvider(metrics))),
                own(com.dayforge.ui.screens.nested.NestedViewModel(app, db.habitDao(), db.timeLogDao(), repo,
                    com.dayforge.ui.screens.nested.NestedHabitTreeBuilder(db.habitDao(), db.completionDao(), db.timeLogDao(),
                        failure, timerWriter = writer, checkHistoryReader = checks()), complete,
                    com.dayforge.domain.service.HabitDeletionCoordinator(app, repo), preferences, linked,
                    com.dayforge.domain.service.HabitLifecycleCoordinator(app, repo), timers)),
                own(com.dayforge.ui.screens.profile.ProfileViewModel(repo, db.timeLogDao(), status, preferences)),
                own(com.dayforge.ui.screens.habitdetail.HabitDetailViewModel(app, repo, preferences, db.timeLogDao(),
                    db.completionDao(), db.habitDao(), db.habitMetricLinkDao(), db.metricDao(), db.metricLogDao()))
                    .also { it.loadHabit(habit.id) })
        }
        val dashboard = models[0] as com.dayforge.ui.screens.dashboard.DashboardViewModel
        val nested = models[1] as com.dayforge.ui.screens.nested.NestedViewModel
        val profile = models[2] as com.dayforge.ui.screens.profile.ProfileViewModel
        val detail = models[3] as com.dayforge.ui.screens.habitdetail.HabitDetailViewModel
        val observationBudgetMs = 5_000L
        suspend fun shown(phase: String, completed: Boolean, started: Long = SystemClock.elapsedRealtime()) = coroutineScope {
            val progress = if (completed) 1 else 0
            val elapsed = mutableMapOf<String, Long>()
            fun <T> watch(page: String, flow: StateFlow<T>, matches: (T) -> Boolean) =
                page to async(start = CoroutineStart.UNDISPATCHED) {
                    flow.first { matches(it) }
                    val reached = SystemClock.elapsedRealtime() - started
                    elapsed[page] = reached
                    Log.i("CheckRoundDisplay", "phase=$phase page=$page matched_ms=$reached")
                }

            val waits = mapOf(
                watch("dashboard", dashboard.habitsWithStats) { rows ->
                    rows.any { it.habit.id == habit.id && it.completedToday == completed && it.targetProgress == progress }
                },
                watch("nested", nested.topLevelHabitsWithChildren) { parents ->
                    parents.any { parent -> parent.children.any {
                        it.habit.id == habit.id && it.completedToday == completed && it.targetProgress == progress
                    } }
                },
                watch("profile", profile.todayProgress) { it == (progress to 2) },
                watch("detail", detail.uiState) {
                    !it.isLoading && !it.readError && it.habit?.id == habit.id &&
                        it.completions.isNotEmpty() == completed && it.targetProgress == progress
                }
            )
            // This deadline samples the four independent observers; their jobs remain owned by this phase.
            val remaining = (observationBudgetMs - (SystemClock.elapsedRealtime() - started)).coerceAtLeast(0L)
            withTimeoutOrNull(remaining) { waits.values.awaitAll() }
            val late = waits.keys.filter { (elapsed[it] ?: Long.MAX_VALUE) > observationBudgetMs }
            Log.i("CheckRoundDisplay", "phase=$phase budget_ms=$observationBudgetMs missed=${late.joinToString()}")
            waits.values.awaitAll()
            assertFalse(dashboard.readError.value)
            assertFalse(nested.readError.value)
            assertFalse(profile.readError.value)
        }

        val initialStart = SystemClock.elapsedRealtime()
        // Keep the real WhileSubscribed readers alive across both mutations, including the no-new-fact restart.
        val subscriptions = listOf<StateFlow<*>>(dashboard.habitsWithStats, nested.topLevelHabitsWithChildren,
            profile.todayProgress, detail.uiState).map { flow ->
            launch(start = CoroutineStart.UNDISPATCHED) { flow.collect {} }
        }
        try {
            shown("initial_check", true, initialStart)
            val raw = db.completionDao().getByHabitOnce(habit.id)
            propose(http)
            shown("restarted", false)
            assertEquals(raw, db.completionDao().getByHabitOnce(habit.id))
            checkService().toggleCheckIn(app, habit.id)
            shown("next_check", true)
            assertEquals(2, db.completionDao().getByHabitOnce(habit.id).size)
        } finally {
            subscriptions.forEach { it.cancel() }
            withContext(NonCancellable) { subscriptions.joinAll() }
        }
    }

    @Test fun checkUndoOneOfSeveralCurrentFactsReportsActualRemainingCompletion() = runBlocking<Unit> {
        val http = initialize(check = true); propose(http)
        val today = com.dayforge.util.DateTimeUtils.today()
        val retained = checkFact(998, today); checkFact(999, today)
        val result = checkService().toggleCheckIn(app, habit.id) as com.dayforge.data.model.CheckInResult.Success
        assertTrue(result.completed); assertEquals(1, result.progress); assertFalse(result.goalReached)
        assertEquals(retained.uuid, checks().read(current()).todayCompletions.single().uuid)
        val last = checkService().toggleCheckIn(app, habit.id) as com.dayforge.data.model.CheckInResult.Success
        assertFalse(last.completed); assertEquals(0, last.progress)
    }
    private suspend fun edit(name: String) {
        val snapshot = editor.habit(habit.id)
        editingHabits().updateHabit(snapshot.value!!.copy(name = name), editAuthority = snapshot.authority)
    }
    private suspend fun localStartCancel() {
        val writer = NextTimerWriter(db, tokens, sessions)
        writer.write(habit.id, writer.capture(habit.id)) {
            db.timeLogDao().insertSyncedTimer(TimeLogEntity(habitId = habit.id, uuid = id(870), startTime = millis, endTime = null,
                durationSeconds = 0, date = millis, timerNextCommandSequence = 2, timerControlGeneration = 1,
                timerLastCommandAt = millis, timerTimezone = "Asia/Shanghai"),
                TimerCommandEntity(commandId = id(871), sessionUuid = id(870), sequence = 1, commandType = "start",
                    occurredAt = millis, expectedControlGeneration = 0, activityUuid = habit.uuid, timezone = "Asia/Shanghai"),
                TimerSegmentEntity(sessionUuid = id(870), sequence = 1, startedAt = millis))
        }
        writer.write(habit.id, writer.capture(habit.id)) {
            db.timeLogDao().deleteTimerAndQueue(db.timeLogDao().getTimeLogByUuid(id(870))!!,
                TimerCommandEntity(commandId = id(872), sessionUuid = id(870), sequence = 2, commandType = "cancel",
                    occurredAt = millis + 1000, expectedControlGeneration = 1, activeElapsedMillis = 1000))
        }
    }

    private fun timers() = TimerHistoryReader(db, tokens, sessions)
    private suspend fun timerStart(n: Int, start: Long, zone: String = "UTC"): TimeLogEntity {
        val writer = NextTimerWriter(db, tokens, sessions)
        writer.write(habit.id, writer.capture(habit.id)) {
            val day = java.time.Instant.ofEpochMilli(start).atZone(java.time.ZoneId.of(zone)).toLocalDate()
            db.timeLogDao().insertSyncedTimer(TimeLogEntity(habitId = habit.id, uuid = id(n), startTime = start, endTime = null,
                durationSeconds = 0, date = day.atStartOfDay(java.time.ZoneId.of(zone)).toInstant().toEpochMilli(),
                timerNextCommandSequence = 2, timerControlGeneration = 1, timerLastCommandAt = start, timerTimezone = zone),
                TimerCommandEntity(commandId = id(n + 1), sessionUuid = id(n), sequence = 1, commandType = "start",
                    occurredAt = start, expectedControlGeneration = 0, activityUuid = habit.uuid, timezone = zone),
                TimerSegmentEntity(sessionUuid = id(n), sequence = 1, startedAt = start))
        }
        return requireNotNull(db.timeLogDao().getTimeLogByUuid(id(n)))
    }
    private suspend fun timerFinish(n: Int, elapsed: Long) {
        val log = requireNotNull(db.timeLogDao().getTimeLogByUuid(id(n)))
        val end = log.startTime + elapsed
        val writer = NextTimerWriter(db, tokens, sessions)
        writer.write(habit.id, writer.capture(habit.id)) {
            db.timeLogDao().finishTimerAndQueue(log.id, end, (elapsed / 1000).toInt(), 0, 3, elapsed,
                TimerCommandEntity(commandId = id(n + 2), sessionUuid = log.uuid, sequence = 2, commandType = "stop",
                    occurredAt = end, expectedControlGeneration = 1, activeElapsedMillis = elapsed), false)
            db.timeLogDao().replaceDayAllocations(log.uuid, com.dayforge.domain.service.DurationDayAllocator.allocate(log.uuid,
                habit.id, log.timerTimezone!!, db.timeLogDao().getTimerSegments(log.uuid), elapsed))
        }
    }
    private fun timerCalculator() = com.dayforge.domain.service.HabitStatusCalculator(
        com.dayforge.domain.service.FailureChecker(db.completionDao(), db.timeLogDao(), timerHistoryReader = timers()),
        db.completionDao(), db.timeLogDao(), timerWriter = NextTimerWriter(db, tokens, sessions))

    @Test fun timerCurrentRoundSplitsCompletedDaysAndColdAckNeverRevivesOldPrefetchedProgress() = runBlocking<Unit> {
        val http = initialize(timer = true)
        val today = com.dayforge.util.DateTimeUtils.today()
        val todayStart = today.atStartOfDay(java.time.ZoneId.of("UTC")).toInstant().toEpochMilli()
        timerStart(1100, todayStart + 3_600_000); timerFinish(1100, 60_000)
        assertEquals(1, timerCalculator().calculate(current()).targetProgress)
        val raw = db.timeLogDao().getAllTimeLogsForHabit(habit.id)
        val ref = propose(http)
        val empty = timerCalculator().calculate(current(), timeLogs = raw)
        assertFalse(empty.completedToday); assertEquals(0, empty.targetProgress); assertEquals(0, empty.bestStreak)
        assertEquals(ref.head, requireNotNull(empty.challengeGrowth).roundHead)
        assertEquals(0, requireNotNull(empty.challengeGrowth).days)
        assertEquals(raw, db.timeLogDao().getAllTimeLogsForHabit(habit.id))
        timerStart(1110, todayStart - 60_000); timerFinish(1110, 120_000)
        val view = timers().read(current(), today)
        assertEquals(ref.head, view.roundHead); assertEquals(60L, view.todaySeconds)
        val shared = creatingHabits().getRecurringSnapshot(current())
        assertEquals(view, shared.timerHistory)
        assertEquals(ref.head, requireNotNull(shared.authority.rounds).pendingRestarts.getValue(habit.uuid).head)
        assertEquals(current(), shared.habit)
        assertEquals(setOf(today.minusDays(1), today), view.qualifiedDates)
        assertEquals(120_000L, view.completedMillis.values.sum()); assertEquals(1, view.logs.size)
        val status = timerCalculator().calculate(current(), timeLogs = raw)
        assertTrue(status.completedToday); assertEquals(2, status.targetProgress); assertEquals(2, status.bestStreak)
        assertEquals(ref.head, requireNotNull(status.challengeGrowth).roundHead)
        assertEquals(2, requireNotNull(status.challengeGrowth).days)
        val widget = NextTimerWriter(db, tokens, sessions).widgetSnapshot(current())!!
        assertEquals(ref.head, widget.history.roundHead); assertEquals(view, widget.history)
        val display = NextTimerWriter(db, tokens, sessions).statusSnapshot(current())!!
        assertEquals(display.history.roundHead, display.authority.challengeHead); assertEquals(view, display.history)
        storage.reopen(); assertEquals(view, timers().read(current(), today))
        runtime(http).syncRounds()
        val accepted = timers().read(current(), today)
        assertEquals(view.completedMillis, accepted.completedMillis); assertEquals(view.roundHead, accepted.roundHead)
        // Cold restore recreates ALL business readers against the reopened Room instance.
        // The fixture's pre-close editor must not participate in the new database transaction.
        val coldEditor = NextObjectEditor(db, tokens, sessions, icons)
        val settledSnapshot = RecurringHabitReader(db, tokens, sessions, coldEditor).read(current())
        assertEquals(accepted, settledSnapshot.timerHistory)
        val settledScope = requireNotNull(settledSnapshot.authority.rounds)
        assertFalse(settledScope.pendingRestarts.containsKey(habit.uuid))
        assertEquals(ref.head, json.decodeFromString<ChallengeMetadata>(settledScope.metadataJson)
            .checkpoints.single { it.head.activityUuid == habit.uuid }.head)
        assertEquals(0, count("timer_command_outbox")); assertEquals(2, count("timelogs"))
        assertTrue(births.any { it.entityType == "activity_event" && it.entityUuid == id(1110) && it.head == ref.head })
    }

    @Test fun hiddenTimerAllocationsAndMissingAcceptedBirthFailReadOnlyAfterRestart() = runBlocking<Unit> {
        val http = initialize(timer = true)
        timerStart(1120, millis); timerFinish(1120, 60_000)
        propose(http)
        assertTrue(timers().read(current()).completedMillis.isEmpty())
        db.openHelper.writableDatabase.execSQL("UPDATE timelog_day_allocations SET durationMillis=CAST(durationMillis AS BLOB) WHERE sessionUuid=?", arrayOf(id(1120)))
        val bad = durable(); rejected { timers().read(current()) }; assertEquals(bad, durable())
        db.openHelper.writableDatabase.execSQL("UPDATE timelog_day_allocations SET durationMillis=60000 WHERE sessionUuid=?", arrayOf(id(1120)))
        runtime(http).syncRounds()
        assertTrue(timers().read(current()).completedMillis.isEmpty())
        db.openHelper.writableDatabase.execSQL("DELETE FROM next_challenge_births WHERE entityType='activity_event' AND entityUuid=?", arrayOf(id(1120)))
        val missing = durable(); rejected { timers().read(current()) }; assertEquals(missing, durable())
    }

    @Test fun zeroTimerTargetIsRejectedAtomicallyWithoutInventingCompletion() = runBlocking<Unit> {
        initialize(timer = true)
        val snapshot = editor.habit(habit.id)
        val before = durable()
        assertTrue(rejected {
            editingHabits().updateHabit(snapshot.value!!.copy(targetValue = 0), editAuthority = snapshot.authority)
        } is IllegalArgumentException)
        assertEquals(before, durable()); assertEquals(snapshot.value, current())
        val view = timers().read(current())
        assertTrue(view.completedMillis.isEmpty()); assertTrue(view.qualifiedDates.isEmpty()); assertFalse(view.completedToday)
        assertEquals(0, count("timelogs")); assertEquals(0, count("timer_command_outbox"))
    }

    @Test fun timerDetailCalendarRefreshesOnPendingHeadWithoutDeletingCompletedHistory() = runBlocking<Unit> {
        val http = initialize(timer = true)
        val today = com.dayforge.util.DateTimeUtils.today()
        val boundary = today.atStartOfDay(java.time.ZoneId.of("UTC")).toInstant().toEpochMilli()
        timerStart(1160, boundary - 60_000); timerFinish(1160, 120_000)
        val repo = creatingHabits()
        val detail = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
            own(com.dayforge.ui.screens.habitdetail.HabitDetailViewModel(app, repo, preferences, db.timeLogDao(),
                db.completionDao(), db.habitDao(), db.habitMetricLinkDao(), db.metricDao(), db.metricLogDao()))
                .also { it.loadHabit(habit.id) }
        }
        kotlinx.coroutines.withTimeout(5000) {
            detail.uiState.first { !it.isLoading && !it.readError && it.targetProgress == 2 &&
                it.completions.mapTo(hashSetOf()) { c -> c.recordedLocalDate } == setOf(today.minusDays(1).toString(), today.toString()) }
        }
        val retained = db.timeLogDao().getAllTimeLogsForHabit(habit.id)
        val restart = propose(http)
        kotlinx.coroutines.withTimeout(5000) { detail.uiState.first {
            !it.isLoading && !it.readError && it.targetProgress == 0 && it.completions.isEmpty() && it.timeLogs.isEmpty() &&
                it.writeAuthority?.rounds?.pendingRestarts?.get(habit.uuid)?.head == restart.head
        } }
        assertEquals(retained, db.timeLogDao().getAllTimeLogsForHabit(habit.id))
        assertEquals(2, count("timelog_day_allocations"))
    }

    @Test fun timerUnsettledCurrentRoundDoesNotCompleteOrHideOtherGapsAndPauseContributesNothing() = runBlocking<Unit> {
        initialize(timer = true, strict = true)
        val today = com.dayforge.util.DateTimeUtils.today()
        val boundary = today.atStartOfDay(java.time.ZoneId.of("UTC")).toInstant().toEpochMilli()
        timerStart(1130, boundary - 2 * 86_400_000L); timerFinish(1130, 60_000)
        val active = timerStart(1140, boundary - 120_000)
        val before = durable()
        val pending = timers().read(current(), today)
        assertEquals(com.dayforge.domain.service.StrictFailureState.AWAITING_TIMER_SETTLEMENT,
            com.dayforge.domain.service.FailureCheckerUtils.timerFailure(current(), pending))
        assertFalse(pending.completedToday); assertEquals(setOf(today.minusDays(2)), pending.qualifiedDates)
        assertEquals(before, durable()); assertTrue(db.timeLogDao().getDayAllocations(active.uuid).isEmpty())
        val later = timers().read(current(), today.plusDays(2))
        assertEquals(com.dayforge.domain.service.StrictFailureState.FAILED,
            com.dayforge.domain.service.FailureCheckerUtils.timerFailure(current(), later)) // a later definite day also wins
        val writer = NextTimerWriter(db, tokens, sessions)
        writer.write(habit.id, writer.capture(habit.id)) {
            db.timeLogDao().updatePauseAndQueue(active.id, true, active.startTime + 30_000, 0, 3,
                active.startTime + 30_000, 30_000, null, null,
                TimerCommandEntity(commandId = id(1142), sessionUuid = active.uuid, sequence = 2, commandType = "pause",
                    occurredAt = active.startTime + 30_000, expectedControlGeneration = 1, activeElapsedMillis = 30_000))
        }
        val paused = timers().read(current(), today)
        assertEquals(com.dayforge.domain.service.StrictFailureState.FAILED,
            com.dayforge.domain.service.FailureCheckerUtils.timerFailure(current(), paused))
        assertFalse(paused.completedToday); assertEquals(pending.completedMillis, paused.completedMillis)
        storage.reopen(); assertEquals(paused, timers().read(current(), today))
    }

    @Test fun twoPendingRoundsReadOnlyTheirOwnCountsWithoutResettingSharedDayPolicyThenColdSync() = runBlocking {
        val http = initialize(); val first = propose(http); val firstFact = fact(910, 3)
        assertEquals(first.head, countHistory().roundHead); assertEquals(3L, countHistory().todayQuantity)
        val day = db.countDayDao().get(habit.id, "2026-10-06")!!
        val second = propose(http)
        assertEquals(0L, countHistory().todayQuantity); val secondFact = fact(911, 4)
        assertEquals(second.head, countHistory().roundHead); assertEquals(4L, countHistory().todayQuantity)
        assertEquals(day, db.countDayDao().get(habit.id, "2026-10-06"))
        assertEquals(0, count("next_acceptances")); assertEquals(0, count("next_challenge_births")); assertEquals(0, count("next_transmissions"))
        storage.reopen(); assertEquals(4L, countHistory().todayQuantity)
        runtime(http).syncRounds()
        assertEquals(0, count("sync_outbox")); assertEquals(2, count("completions")); assertEquals(4L, countHistory().todayQuantity)
        assertEquals(first.head, births.single { it.entityUuid == firstFact.uuid }.head)
        assertEquals(second.head, births.single { it.entityUuid == secondFact.uuid }.head)
        storage.reopen(); val before = wires.size; runtime(http).syncRounds(); assertEquals(before, wires.size)
        assertEquals(4L, countHistory().todayQuantity)
    }
    @Test fun actualHabitRepositoryRecordsAndUndoesCheckInOfflineAfterRestartWithOriginalIdentity() = runBlocking {
        val http = initialize(check = true); val ref = propose(http)
        val snapshot = editor.habit(habit.id)
        val recorded = editingHabits().logCompletion(app, habit.id, authority = snapshot.authority, expectedHabitUuid = habit.uuid)
        val fact = db.completionDao().getCompletionById(recorded)!!
        val source = db.syncOutboxDao().getAll().single { it.entityUuid == fact.uuid }
        assertEquals(ref, roundOperationIntent(originalIntent(source).intentJson)!!.restartFrontier)
        assertEquals(ref.head, roundOperationIntent(originalIntent(source).intentJson)!!.context.head)
        assertEquals(0, count("next_transmissions")); assertEquals(0, count("next_acceptances"))
        val undoTicket = editor.habit(habit.id)
        editingHabits().undoCompletion(app, recorded, authority = undoTicket.authority)
        assertEquals(0, count("completions")); storage.reopen(); runtime(http).syncRounds()
        assertEquals(0, count("sync_outbox")); assertEquals(0, count("completions"))
        assertTrue(births.filter { it.entityType == "activity_event" }.all { it.head == ref.head })
        assertEquals(2, births.count { it.entityType == "activity_event" })
    }
    @Test fun pendingRoundCountCannotFreezeBeforeRealRestartReceiptAndContiguousPlanProof() = runBlocking {
        val http = initialize(); val ref = propose(http); val fact = fact(912, 2)
        val source = db.syncOutboxDao().getAll().single { it.entityUuid == fact.uuid }
        val before = durable()
        val error = rejected { sender(http).sendAndAcceptOperation(access(), source.operationId) }
        assertEquals(NextRequestException.Reason.CAUSAL_PREDECESSOR_PENDING, (error as NextRequestException).reason)
        assertEquals(before, durable()); assertTrue(wires.isEmpty())
        restart(http).sendAndAccept(access(), ref.operationId)
        val realAck = durable(); rejected { sender(http).sendAndAcceptOperation(access(), source.operationId) }
        assertEquals(realAck, durable()); assertNull(db.nextRequestDao().transmission(NEXT_OPERATION, source.operationId))
        storage.reopen(); runtime(http).syncRounds()
        assertEquals(0, count("sync_outbox")); assertEquals(2L, countHistory().todayQuantity)
    }
    @Test fun twoOfflineEditsAfterRestartUseRealPlanRevisionAndOriginalSourceRetirement() = runBlocking {
        val http = initialize(); val ref = propose(http)
        edit("First new-round edit"); edit("Final new-round edit")
        val roots = db.syncOutboxDao().getAll().filter { it.recordType == "habit" }
        val originals = roots.map { originalIntent(it) }
        val firstDep = db.nextStructuralCausalDao().dependency(roots.first().operationId)!!
        assertNull(firstDep.predecessorId)
        assertEquals(0, count("next_transmissions")); assertEquals(0, count("next_acceptances"))
        storage.reopen(); runtime(http).syncRounds()
        assertEquals(0, count("sync_outbox")); assertEquals("Final new-round edit", current().name)
        assertEquals(2L, acceptedPlan(ref).first.getValue("revision").jsonPrimitive.long)
        for (original in originals) {
            assertEquals(original, db.nextRequestDao().origin(NEXT_OPERATION, original.requestId))
            assertNull(db.nextRequestDao().transmission(NEXT_OPERATION, original.requestId))
        }
        assertEquals(2, count("next_structural_supersessions"))
        val rootReplacement = db.nextStructuralCausalDao().supersession(roots.first().operationId)!!
        assertEquals(ref.operationId, rootReplacement.predecessorAcceptedRequestId)
        val replacement = db.nextRequestDao().origin(NEXT_OPERATION, rootReplacement.replacementId)!!
        assertEquals(acceptedPlan(ref).second, roundOperationIntent(replacement.intentJson)!!.restartPlanProofHash)
        storage.reopen(); val size = wires.size
        for (source in roots) assertEquals(NextOperationAcceptance.REPLAYED, sender(http).sendAndAcceptOperation(access(), source.operationId))
        assertEquals(size, wires.size)
    }
    @Test fun plainRoundStructuralReplacementRetainsPreBindingPrivateEncodingAndColdReplay() = runBlocking {
        val http = initialize(); edit("Original encoding"); edit("Second encoding")
        val rows = db.syncOutboxDao().getAll().filter { it.recordType == "habit" }
        for (row in rows) {
            val original = originalIntent(row)
            val body = json.parseToJsonElement(original.intentJson).jsonObject
            assertFalse(body.containsKey("restart_frontier")); assertFalse(body.containsKey("restart_plan_proof_hash"))
        }
        runtime(http).syncRounds(); val size = wires.size
        val replacement = db.nextStructuralCausalDao().supersession(rows.last().operationId)!!
        val bytes = db.nextRequestDao().origin(NEXT_OPERATION, replacement.replacementId)!!.intentJson
        assertFalse(json.parseToJsonElement(bytes).jsonObject.containsKey("restart_frontier"))
        storage.reopen(); assertEquals(NextOperationAcceptance.REPLAYED, sender(http).sendAndAcceptOperation(access(), rows.last().operationId))
        assertEquals(size, wires.size); assertEquals(bytes, db.nextRequestDao().origin(NEXT_OPERATION, replacement.replacementId)!!.intentJson)
    }
    @Test fun preRestartEditDoesNotBecomeNewRoundOrdinaryParentAndLaterRestartWaitsActualEditAck() = runBlocking {
        val http = initialize(); edit("Old round edit"); val first = propose(http)
        edit("New round edit"); val second = propose(http)
        val rows = db.syncOutboxDao().getAll().filter { it.recordType == "habit" }
        assertNull(db.nextStructuralCausalDao().dependency(rows.last().operationId)!!.predecessorId)
        storage.reopen(); runtime(http).syncRounds()
        assertEquals(0, count("sync_outbox")); assertEquals("New round edit", current().name)
        assertEquals(3L, acceptedPlan(first).first.getValue("revision").jsonPrimitive.long)
        assertEquals(5L, acceptedPlan(second).first.getValue("revision").jsonPrimitive.long)
    }
    @Test fun pendingRoundTimerStartAndCancelRetainOriginalBirthBeforeNextRestart() = runBlocking {
        val http = initialize(timer = true); val first = propose(http); localStartCancel(); val second = propose(http)
        val start = db.nextRequestDao().origin(NEXT_TIMER, id(871))!!
        val cancel = db.nextRequestDao().origin(NEXT_TIMER, id(872))!!
        assertEquals(first, roundTimerIntent(start.intentJson)!!.restartFrontier)
        assertEquals(first, roundTimerIntent(cancel.intentJson)!!.restartFrontier)
        assertEquals(first.head, roundTimerIntent(cancel.intentJson)!!.context.head)
        assertEquals(60, roundTimerIntent(start.intentJson)!!.timer.command.startPolicy!!.targetSeconds)
        assertEquals(0, count("next_transmissions")); assertEquals(0, count("next_acceptances"))
        storage.reopen(); runtime(http).syncRounds()
        assertEquals(0, count("timer_command_outbox")); assertEquals(0, count("sync_outbox")); assertEquals(0, count("timelogs"))
        assertEquals(first.head, births.single { it.entityUuid == id(870) }.head)
        assertEquals(3L, acceptedPlan(second).first.getValue("revision").jsonPrimitive.long)
        assertEquals(start, db.nextRequestDao().origin(NEXT_TIMER, id(871)))
        assertEquals(cancel, db.nextRequestDao().origin(NEXT_TIMER, id(872)))
        val size = timerWires.size; storage.reopen(); runtime(http).syncRounds(); assertEquals(size, timerWires.size)
    }
    @Test fun damagedRestartOriginRejectsPendingCountReadAndNewWriteWithoutPartialBusiness() = runBlocking {
        val http = initialize(); val ref = propose(http); fact(913, 2)
        val original = db.nextRequestDao().origin(NEXT_OPERATION, ref.operationId)!!
        db.openHelper.writableDatabase.execSQL("UPDATE next_request_origins SET intentJson=CAST(intentJson AS BLOB) WHERE requestId=?", arrayOf(ref.operationId))
        storage.reopen(); val bad = durable()
        rejected { countHistory() }; rejected { fact(914, 3) }; assertEquals(bad, durable())
        db.openHelper.writableDatabase.execSQL("UPDATE next_request_origins SET intentJson=? WHERE requestId=?", arrayOf(original.intentJson, ref.operationId))
        assertEquals(2L, countHistory().todayQuantity); runtime(http).syncRounds(); assertEquals(0, count("sync_outbox"))
    }
    @Test fun historicalUndoAfterSecondOfflineRestartKeepsOriginalBirthAndNewRoundQuantity() = runBlocking {
        val http = initialize(); val first = propose(http); val old = fact(915, 3)
        val second = propose(http); fact(916, 4)
        producer().writeRounds(producer().captureRounds()) { db.completionDao().delete(old) }
        val undo = db.syncOutboxDao().getAll().single { it.entityUuid == old.uuid && it.action == "delete" }
        val source = roundOperationIntent(originalIntent(undo).intentJson)!!
        assertEquals(first.head, source.context.head); assertEquals(second, source.restartFrontier)
        assertEquals(4L, countHistory().todayQuantity)
        storage.reopen(); runtime(http).syncRounds()
        assertEquals(0, count("sync_outbox")); assertEquals(1, count("completions")); assertEquals(4L, countHistory().todayQuantity)
        assertEquals(first.head, births.single { it.entityUuid == source.operation.entityUuid }.head)
    }
    @Test fun stalePreRestartActionCannotCreateAnyNewRecordOrSource() = runBlocking {
        val http = initialize(); val old = producer().captureRounds(); propose(http)
        val before = durable()
        val row = current()
        val valid = CompletionEntity(habitId = habit.id, habitUuid = habit.uuid, uuid = id(917), value = 1,
            date = java.time.LocalDate.parse("2026-10-06").atStartOfDay(java.time.ZoneId.of("Asia/Shanghai")).toInstant().toEpochMilli(),
            actualCompletedAt = millis, recordedTimezone = "Asia/Shanghai", recordedLocalDate = "2026-10-06")
        val failure = rejected { producer().writeRounds(old) {
            NextCountDayStore(db).capture(row, valid)
            db.completionDao().insert(valid)
        } }
        assertEquals("SYNC_CHALLENGE_STALE_ACTION", failure.message)
        assertEquals(before, durable()); assertEquals(0, count("completions"))
        assertEquals(0, count("count_days")); fact(917, 1)
        assertEquals(1L, countHistory().todayQuantity); assertEquals(0, count("next_acceptances"))
    }
    @Test fun coldReplacementRejectsChangedRealPlanProofInsteadOfInventingNewRevisionOrAck() = runBlocking {
        val http = initialize(); val ref = propose(http); edit("Bound offline edit")
        runtime(http).syncRounds()
        val source = db.openHelper.writableDatabase.query("SELECT originalId FROM next_structural_supersessions").use { it.moveToFirst(); it.getString(0) }
        val proof = db.nextRestartDao().planProof(ref.operationId)!!
        val changed = JsonObject(json.parseToJsonElement(proof.planJson).jsonObject + ("title" to JsonPrimitive("Altered proof"))).toString()
        db.openHelper.writableDatabase.execSQL("UPDATE next_restart_plan_proofs SET planJson=?,planHash=? WHERE operationId=?",
            arrayOf(changed, syncPayloadHash(changed), ref.operationId))
        storage.reopen(); val bad = durable(); val size = wires.size
        rejected { sender(http).sendAndAcceptOperation(access(), source) }
        assertEquals(bad, durable()); assertEquals(size, wires.size)
        db.openHelper.writableDatabase.execSQL("UPDATE next_restart_plan_proofs SET planJson=?,planHash=? WHERE operationId=?",
            arrayOf(proof.planJson, proof.planHash, ref.operationId))
        assertEquals(NextOperationAcceptance.REPLAYED, sender(http).sendAndAcceptOperation(access(), source))
        assertEquals(size, wires.size)
    }
    @Test fun replacementFinalDeferredCommitFailureKeepsOriginalSourceAndNoHalfReplacement() = runBlocking {
        installFaultOnFreshConnection()
        val http = initialize(); val ref = propose(http)
        edit("Atomic new-round edit"); restart(http).sendAndAccept(access(), ref.operationId)
        val merge = merger(http); val state = merge.state(access(), true)!!; val meta = metadata()
        merge.page(access(), state, RoundSyncPullResponse(changes.toList(), cursor, false, time, 1, meta.checkpoints, meta.births))
        val source = db.syncOutboxDao().getAll().single()
        val size = wires.size; val originalWires = wires.map { it.copyOf() }
        val before = durable(); val image = mainImage()
        val originalOwner = requireNotNull(CountTrustRuntime.forDatabase(db))
        nativeFault.arm(Kind.REPLACEMENT_DEFERRED_END, Targets(ref.operationId, source.operationId))
        val failure = rejected { sender(http).sendAndAcceptOperation(access(), source.operationId) }
        assertTrue(failure.toString(), failure.toString().contains("FOREIGN KEY", ignoreCase = true))
        nativeFault.requireTriggered(failure)
        assertTrue(originalOwner.isRetired)
        assertTrue(CountTrustRetirementReason.UNKNOWN_END in originalOwner.retirementReasons)
        // The original engine END failed. Never read through that retired owner;
        // a new connection, without TEMP faults, must prove complete disk rollback.
        reopenWithoutFault()
        assertNotSame(originalOwner, requireNotNull(CountTrustRuntime.forDatabase(db)))
        assertEquals(image, mainImage()); assertEquals(before, durable()); assertEquals(size, wires.size)
        originalWires.indices.forEach { assertArrayEquals(originalWires[it], wires[it]) }
        assertEquals(0, count("next_structural_supersessions")); assertEquals(source, db.syncOutboxDao().getAll().single())
        runtime(http).syncRounds(); assertEquals(0, count("sync_outbox")); assertEquals("Atomic new-round edit", current().name)
    }

    @Test fun offlineProducerPreservesPlanIdentityFactsAndHasNoFakeAcceptanceOrRevision() = runBlocking {
        val http = initialize()
        val row = current(); val ref = propose(http)
        assertEquals(row.copy(isActive = true, updatedAt = current().updatedAt), current())
        assertEquals(0, count("next_transmissions")); assertEquals(0, count("next_acceptances"))
        assertEquals(2, count("next_challenge_rounds")); assertEquals(0, count("next_restart_materializations"))
        val original = requireNotNull(db.nextRequestDao().origin(NEXT_OPERATION, ref.operationId))
        assertEquals(original.intentJson, db.syncOutboxDao().getByOperationId(ref.operationId)!!.payloadJson)
        assertFalse(original.intentJson.contains("expected_plan_revision"))
        assertEquals(ref, producer().captureRounds().pendingRestarts[habit.uuid])
        storage.reopen()
        assertEquals(ref, producer().captureRounds().pendingRestarts[habit.uuid])
        assertEquals(1, count("sync_outbox")); assertEquals(1L, db.syncOutboxDao().getState("plan_node", habit.uuid)!!.revision)
    }
    @Test fun runtimeCompletesTwoOfflineRestartsWithRealIntermediatePlanProofs() = runBlocking {
        val http = initialize(); val first = propose(http); val second = propose(http)
        assertEquals(first.head.generation + 1, second.head.generation)
        assertEquals(0, count("next_challenge_births")); assertEquals(2, count("sync_outbox"))
        runtime(http).syncRounds()
        assertEquals(0, count("sync_outbox")); assertEquals(2, count("next_acceptances")); assertEquals(4, count("next_challenge_rounds"))
        assertEquals(2L, acceptedPlan(first).first.getValue("revision").jsonPrimitive.long)
        assertEquals(3L, acceptedPlan(second).first.getValue("revision").jsonPrimitive.long)
        val originalWires = wires.map { it.copyOf() }
        storage.reopen()
        assertEquals(NextRestartOutcome.REPLAYED, restart(http).sendAndAccept(access(), first.operationId))
        assertEquals(NextRestartOutcome.REPLAYED, restart(http).sendAndAccept(access(), second.operationId))
        assertEquals(originalWires.size, wires.size)
        assertEquals(second.head, producer().captureRounds().let { json.decodeFromString<ChallengeMetadata>(it.metadataJson).checkpoints.single { c -> c.head.activityUuid == habit.uuid }.head })
        assertTrue(producer().captureRounds().pendingRestarts.isEmpty())
    }
    @Test fun droppedReplyReplaysSameIdAndBytesAfterColdOpenWithoutSecondRound() = runBlocking {
        val http = initialize(); val ref = propose(http); dropReply = true
        rejected { restart(http).sendAndAccept(access(), ref.operationId) }
        assertEquals(1, count("next_transmissions")); assertEquals(0, count("next_acceptances")); assertEquals(1, count("sync_outbox"))
        assertEquals(2, count("next_challenge_rounds"))
        storage.reopen(); runtime(http).syncRounds()
        assertEquals(2, wires.size); assertArrayEquals(wires[0], wires[1])
        assertEquals(2, history.size); assertEquals(3, count("next_challenge_rounds"))
        assertEquals(2L, acceptedPlan(ref).first.getValue("revision").jsonPrimitive.long)
    }
    @Test fun actualOfflineConfigurationChainSettlesBeforeRestartRevisionIsMaterialized() = runBlocking {
        val http = initialize()
        canonicalCreated = "2026-10-06T00:00:00.000000Z"
        for (name in listOf("First offline edit", "Second offline edit")) {
            val snapshot = editor.habit(habit.id)
            editingHabits().updateHabit(snapshot.value!!.copy(name = name), editAuthority = snapshot.authority)
        }
        val ref = propose(http)
        assertEquals(3, count("sync_outbox")); assertEquals(0, count("next_restart_materializations"))
        runtime(http).syncRounds()
        assertEquals(0, count("sync_outbox")); assertEquals("Second offline edit", current().name)
        val restartWire = json.decodeFromString<RoundSyncPushRequest>(wires.last().toString(Charsets.UTF_8)).operations.single()
        assertEquals(3L, json.decodeFromJsonElement<ChallengeRestartIntent>(restartWire.payload).expectedPlanRevision)
        assertEquals(4L, acceptedPlan(ref).first.getValue("revision").jsonPrimitive.long)
        assertEquals(JsonPrimitive(canonicalCreated), acceptedPlan(ref).first["created_at"])
    }
    @Test fun realOfflineStartCancelRequiresFullTerminalAckBeforeRestartCanFreeze() = runBlocking {
        val http = initialize(timer = true)
        producer().writeRounds(producer().captureRounds()) {
            db.timeLogDao().insertSyncedTimer(TimeLogEntity(habitId = habit.id, uuid = id(870), startTime = millis, endTime = null,
                durationSeconds = 0, date = millis, timerNextCommandSequence = 2, timerControlGeneration = 1,
                timerLastCommandAt = millis, timerTimezone = "Asia/Shanghai"),
                TimerCommandEntity(commandId = id(871), sessionUuid = id(870), sequence = 1, commandType = "start",
                    occurredAt = millis, expectedControlGeneration = 0, activityUuid = habit.uuid, timezone = "Asia/Shanghai"),
                TimerSegmentEntity(sessionUuid = id(870), sequence = 1, startedAt = millis))
        }
        producer().writeRounds(producer().captureRounds()) {
            db.timeLogDao().deleteTimerAndQueue(db.timeLogDao().getTimeLogByUuid(id(870))!!,
                TimerCommandEntity(commandId = id(872), sessionUuid = id(870), sequence = 2, commandType = "cancel",
                    occurredAt = millis + 1000, expectedControlGeneration = 1, activeElapsedMillis = 1000))
        }
        val ref = propose(http)
        val before = durable()
        val error = rejected { restart(http).sendAndAccept(access(), ref.operationId) }
        assertEquals(NextRequestException.Reason.CAUSAL_PREDECESSOR_PENDING, (error as NextRequestException).reason)
        assertEquals(before, durable()); assertTrue(wires.isEmpty())
        runtime(http).syncRounds()
        assertEquals(0, count("timer_command_outbox")); assertEquals(0, count("timelogs"))
        assertEquals(3, count("next_acceptances")); assertEquals(1, count("next_challenge_births"))
        assertEquals(2L, acceptedPlan(ref).first.getValue("revision").jsonPrimitive.long)
    }
    @Test fun authenticPlanBeforeLocalAckIsNotAnAcceptanceAndStillAllowsExactReplay() = runBlocking {
        val http = initialize(); val ref = propose(http); dropReply = true
        rejected { restart(http).sendAndAccept(access(), ref.operationId) }
        val merge = merger(http); val state = requireNotNull(merge.state(access(), true)); val meta = metadata()
        merge.page(access(), state, RoundSyncPullResponse(changes.toList(), cursor, false, time, 1, meta.checkpoints, meta.births))
        assertEquals(0, count("next_acceptances")); assertEquals(1, count("sync_outbox")); assertEquals(1, count("next_restart_plan_proofs"))
        rejected { acceptedPlan(ref) }
        assertEquals(ref, producer().captureRounds().pendingRestarts[habit.uuid])
        storage.reopen(); runtime(http).syncRounds()
        assertArrayEquals(wires[0], wires[1]); assertEquals(2L, acceptedPlan(ref).first.getValue("revision").jsonPrimitive.long)
    }
    @Test fun rejectedRestartHidesDependentConfirmationWithoutTouchingTheQueue() = runBlocking<Unit> {
        val http = initialize(check = true)
        val ref = propose(http)
        val day = com.dayforge.util.DateTimeUtils.today()
        repeat(3) { checkFact(1430 + it, day.minusDays(it.toLong())) }
        checkRepository().applyCompletionGoal(app, checkWidgets().read(current()), complete = true)
        assertTrue(album().single().qualified)
        rejectRestart = true
        assertEquals(NextRestartOutcome.REJECTED, restart(http).sendAndAccept(access(), ref.operationId))
        val before = durable()
        val read = CompanionAlbumRepository(db, tokens, sessions).read(access().session)
        assertTrue(read.incomplete)
        assertTrue(read.entries.isEmpty())
        assertEquals(before, durable())
    }

    @Test fun permanentConflictKeepsOriginalAndLocalProjectionWithoutConsumingQueue() = runBlocking<Unit> {
        val http = initialize(); val ref = propose(http); rejectRestart = true
        assertEquals(NextRestartOutcome.REJECTED, restart(http).sendAndAccept(access(), ref.operationId))
        assertEquals(1, count("sync_outbox")); assertEquals(1, count("next_rejections")); assertEquals(0, count("next_acceptances"))
        assertEquals(2, count("next_challenge_rounds")); assertTrue(current().isActive)
        val original = db.nextRequestDao().origin(NEXT_OPERATION, ref.operationId)
        val wire = transmission(NEXT_OPERATION, ref.operationId).wireBytes.copyOf()
        val rejection = db.nextSyncStateDao().rejections().single()
        val beforeDisplay = durable()
        val displayed = (runtime(http).readProblems() as com.dayforge.data.model.SyncProblems.Next).items.single()
        assertEquals(ref.operationId, displayed.requestId); assertEquals("challenge_restart", displayed.entityType)
        assertEquals(rejectionCode, displayed.code); assertEquals(beforeDisplay, durable()); assertEquals(1, wires.size)
        storage.reopen()
        assertTrue(rejected { runtime(http).syncRounds() } is NextSyncAttention)
        // Cursor display may advance, but source, wire and rejection are unchanged.
        assertEquals(1, count("sync_outbox")); assertEquals(1, count("next_rejections")); assertEquals(1, wires.size)
        assertEquals(original, db.nextRequestDao().origin(NEXT_OPERATION, ref.operationId))
        assertArrayEquals(wire, transmission(NEXT_OPERATION, ref.operationId).wireBytes)
        assertEquals(rejection, db.nextSyncStateDao().rejections().single()); rejected { acceptedPlan(ref) }
        val coldDisplay = durable()
        assertEquals(listOf(displayed), (runtime(http).readProblems() as com.dayforge.data.model.SyncProblems.Next).items)
        assertEquals(coldDisplay, durable()); assertEquals(1, wires.size)
    }
    @Test fun unsupportedDiscoveryDoesNotMaterializeOrSendProposal() = runBlocking {
        val http = initialize(); val ref = propose(http); protocol = 4
        val before = durable()
        assertNull(restart(http).sendAndAccept(access(), ref.operationId))
        assertEquals(before, durable()); assertTrue(wires.isEmpty())
    }
    @Test fun staleTicketAndRunningOrPausedTimerRejectWithoutChangingBusiness() = runBlocking {
        val http = initialize(); val ticket = editor.habit(habit.id)
        propose(http); val before = durable()
        rejected { restart(http).restart(ticket.value!!, ticket.authority!!) }
        assertEquals(before, durable())
        for (paused in listOf(false, true)) {
            val log = TimeLogEntity(habitId = timerHabit.id, uuid = id(if (paused) 841 else 840), startTime = millis,
                endTime = null, durationSeconds = 0, date = millis, isPaused = paused)
            db.withTransaction {
                db.openHelper.writableDatabase.execSQL("UPDATE sync_control SET suppressOutbox=1 WHERE id=1")
                db.timeLogDao().insert(log)
                db.openHelper.writableDatabase.execSQL("UPDATE sync_control SET suppressOutbox=0 WHERE id=1")
            }
            val snapshot = editor.habit(timerHabit.id); val original = durable()
            assertEquals("CHALLENGE_TIMER_UNFINISHED", rejected { restart(http).restart(snapshot.value!!, snapshot.authority!!) }.message)
            assertEquals(original, durable())
        }
    }
    @Test fun finalAcceptanceFaultRollsBackMetadataReceiptAndQueueThenColdRetryUsesOriginalBytes() = runBlocking {
        installFaultOnFreshConnection()
        val http = initialize(); val ref = propose(http)
        // Freezing the original journal is its own legitimate commit. Establish the
        // ACK baseline using a real lost response, never pretend that commit rolled back.
        dropReply = true
        val lost = rejected { restart(http).sendAndAccept(access(), ref.operationId) }
        assertTrue(generateSequence(lost) { it.cause }.any { it is java.io.IOException })
        assertEquals(1, wires.size); assertEquals(1, count("next_transmissions"))
        val frozen = requireNotNull(db.nextRequestDao().transmission(NEXT_OPERATION, ref.operationId)).wireBytes.copyOf()
        assertArrayEquals(frozen, wires.single())
        val before = durable(); val image = mainImage()
        nativeFault.arm(Kind.RECEIPT_ABORT, Targets(ref.operationId))
        val failure = rejected { restart(http).sendAndAccept(access(), ref.operationId) }
        nativeFault.requireTriggered(failure)
        assertEquals(2, wires.size); assertEquals(before, durable()); assertEquals(image, mainImage())
        reopenWithoutFault()
        assertEquals(image, mainImage()); assertEquals(before, durable())
        assertEquals(0, count("next_acceptances")); assertEquals(2, count("next_challenge_rounds")); assertEquals(1, count("sync_outbox"))
        runtime(http).syncRounds()
        assertEquals(3, wires.size); wires.forEach { assertArrayEquals(frozen, it) }
        assertArrayEquals(wires[0], wires[1]); assertEquals(2L, acceptedPlan(ref).first.getValue("revision").jsonPrimitive.long)
    }
    @Test fun originSideEffectDuringFreezeRollsBackJournalAndMaterialization() = runBlocking {
        installFaultOnFreshConnection()
        val http = initialize(); val ref = propose(http)
        val before = durable(); val image = mainImage()
        nativeFault.arm(Kind.FREEZE_ORIGIN, Targets(ref.operationId))
        val failure = rejected { restart(http).sendAndAccept(access(), ref.operationId) }
        nativeFault.requireTriggered(failure)
        assertEquals(before, durable()); assertEquals(image, mainImage())
        assertEquals(0, count("next_restart_materializations")); assertTrue(wires.isEmpty())
        reopenWithoutFault(); assertEquals(image, mainImage()); assertEquals(before, durable())
        assertEquals(0, count("next_restart_materializations")); assertTrue(wires.isEmpty())
    }
    @Test fun changedAccountOrOriginalProofCannotSendOrAcknowledge() = runBlocking {
        val http = initialize(); val ref = propose(http); val access = access()
        val original = requireNotNull(db.nextRequestDao().origin(NEXT_OPERATION, ref.operationId))
        db.openHelper.writableDatabase.execSQL("UPDATE next_request_origins SET intentJson=CAST(intentJson AS BLOB)")
        val bad = durable(); rejected { restart(http).sendAndAccept(access, ref.operationId) }; assertEquals(bad, durable())
        db.openHelper.writableDatabase.execSQL("UPDATE next_request_origins SET intentJson=?", arrayOf(original.intentJson))
        tokens.saveLoginSession("other", "other-refresh", "other", id(900), false)
        val before = durable(); rejected { restart(http).sendAndAccept(access, ref.operationId) }
        assertEquals(before, durable()); assertTrue(wires.isEmpty())
    }
    @Test fun validJsonOriginChangeCannotReplaceOriginalPrivateBodyAfterColdOpen() = runBlocking {
        val http = initialize(); val ref = propose(http)
        val original = db.nextRequestDao().origin(NEXT_OPERATION, ref.operationId)!!
        val body = json.decodeFromString<NextRestartProposal>(original.intentJson)
        val altered = body.copy(basePlan = JsonObject(body.basePlan!! + ("revision" to JsonPrimitive(2))))
        val alteredJson = json.encodeToString(altered)
        db.openHelper.writableDatabase.execSQL("UPDATE next_request_origins SET intentJson=? WHERE requestId=?", arrayOf(alteredJson, ref.operationId))
        storage.reopen(); val bad = durable()
        rejected { restart(http).sendAndAccept(access(), ref.operationId) }
        assertEquals(bad, durable()); assertTrue(wires.isEmpty()); assertEquals(0, count("next_restart_materializations"))
        db.openHelper.writableDatabase.execSQL("UPDATE next_request_origins SET intentJson=? WHERE requestId=?", arrayOf(original.intentJson, ref.operationId))
        runtime(http).syncRounds()
        assertEquals(2L, acceptedPlan(ref).first.getValue("revision").jsonPrimitive.long)
    }
    @Test fun transientReplyKeepsOriginalWireAndIsNotDurableRejection() = runBlocking {
        val http = initialize(); val ref = propose(http); rejectRestart = true; rejectionCode = "MISSING_PREDECESSOR"
        assertEquals(NextRestartOutcome.RETRY_REQUIRED, restart(http).sendAndAccept(access(), ref.operationId))
        assertEquals(0, count("next_acceptances")); assertEquals(0, count("next_rejections")); assertEquals(1, count("sync_outbox"))
        storage.reopen(); rejectRestart = false
        runtime(http).syncRounds()
        assertArrayEquals(wires[0], wires[1]); assertEquals(2, history.size)
        assertEquals(2L, acceptedPlan(ref).first.getValue("revision").jsonPrimitive.long)
    }
    @Test fun authenticatedPlanProofFaultRollsBackPageButKeepsPriorRealRestartAck() = runBlocking {
        installFaultOnFreshConnection()
        val http = initialize(); val ref = propose(http)
        // The original restart ACK precedes the Plan page and must remain committed.
        assertEquals(NextRestartOutcome.COMMITTED, restart(http).sendAndAccept(access(), ref.operationId))
        assertEquals(1, count("next_acceptances")); assertEquals(0, count("sync_outbox")); assertEquals(1, wires.size)
        val originalWire = wires.single().copyOf()
        val before = durable(); val image = mainImage()
        nativeFault.arm(Kind.PLAN_ORIGIN, Targets(ref.operationId))
        val failure = rejected { runtime(http).syncRounds() }
        nativeFault.requireTriggered(failure)
        assertEquals(before, durable()); assertEquals(image, mainImage())
        reopenWithoutFault(); assertEquals(image, mainImage()); assertEquals(before, durable())
        assertEquals(1, count("next_acceptances")); assertEquals(0, count("sync_outbox")); assertEquals(0, count("next_restart_plan_proofs"))
        assertEquals(20L, merger(http).state(access(), true)!!.cursor)
        assertEquals(1L, db.syncOutboxDao().getState("plan_node", habit.uuid)!!.revision)
        runtime(http).syncRounds()
        assertEquals(1, wires.size); assertArrayEquals(originalWire, wires.single())
        assertEquals(2L, acceptedPlan(ref).first.getValue("revision").jsonPrimitive.long)
    }
    @Test fun remoteTombstoneCannotCascadeUnsynchronizedRestartProjectionOrSources() = runBlocking {
        val http = initialize(); val ref = propose(http)
        val change = plan(serverPlan, 2).let { it.copy(sequence = 21, operation = "delete",
            payload = JsonObject(it.payload + ("deleted_at" to JsonPrimitive(time)))) }
        val merge = merger(http); val state = merge.state(access(), true)!!; val before = durable(); val meta = metadata()
        assertEquals("SYNC_LOCAL_WORK_REQUIRES_RESOLUTION", rejected {
            merge.page(access(), state, RoundSyncPullResponse(listOf(change), 21, false, time, 1, meta.checkpoints, meta.births))
        }.message)
        assertEquals(before, durable()); assertTrue(current().isActive)
        storage.reopen(); runtime(http).syncRounds()
        assertEquals(2L, acceptedPlan(ref).first.getValue("revision").jsonPrimitive.long)
    }
}
