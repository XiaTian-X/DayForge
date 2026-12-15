package com.dayforge.data.repository

import androidx.room.withTransaction
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.dayforge.data.api.NextSyncHttp
import com.dayforge.data.api.dto.*
import com.dayforge.data.appearance.MaterialSocketServer
import com.dayforge.data.local.entity.NextRecoveryStateEntity
import com.dayforge.domain.model.*
import java.time.Instant
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Runtime-level chains reuse the physical Room/DataStore/actual socket fixture. */
@RunWith(AndroidJUnit4::class)
class NextSyncRuntimeTest : NextCoreRequestFixture() {
    private val deferredCommitFault = NextSyncDeferredCommitFault()
    private val faults = OnceExistingFixtureFault(deferredCommitFault)
    init { storage.isolatedBuilder = { context -> buildDiagnosticFaultDatabase(context, faults, storage.queryCallback) } }
    private val json = Json { encodeDefaults = true }
    private fun runtime(http: NextSyncHttp) = NextSyncRuntime(db, tokens, sessions, http, preferences)
    private fun merger(http: NextSyncHttp): NextSyncMergeStore {
        val core = sender(http)
        val timers = NextTimerRequestStore(db, tokens, sessions, core)
        val local = OneTimeLocalIntentStore(db, tokens, sessions, preferences)
        return NextSyncMergeStore(db, tokens, sessions,
            OneTimeAcceptedEventStore(db, tokens, sessions, local, timerRequests = timers), timers)
    }
    private fun canonical(type: String, id: String, body: JsonObject, revision: Long = 1, sequence: Long = 0,
        deleting: Boolean = false) = SyncV2Change(sequence, type, id, if (deleting) "delete" else "upsert", revision,
        JsonObject(body + mapOf("public_id" to JsonPrimitive(id), "revision" to JsonPrimitive(revision),
            "created_at" to JsonPrimitive(time), "updated_at" to JsonPrimitive(time),
            "deleted_at" to if (deleting) JsonPrimitive(time) else JsonNull)), time)
    private fun baseline(cursor: Long = 20) = NextSyncBootstrapResponse(listOf(
        canonical("plan_node", habit.uuid, NextStructureMapper.writePlan(habit)),
        canonical("plan_node", timerHabit.uuid, NextStructureMapper.writePlan(timerHabit)),
        canonical("metric", metric.uuid, NextStructureMapper.writeMetric(metric))), cursor, time,
        if (habit.completionPolicy == "one_and_done") listOf(OneTimeProjection(habit.uuid, OneTimeState(0, null, null))) else emptyList())
    private fun roundPage(changes: List<SyncV2Change>, cursor: Long, more: Boolean = false,
        births: List<ChallengeBirth> = emptyList()) = MaterialSocketServer.Reply(json.encodeToString(
        RoundSyncPullResponse(changes, cursor, more, time, 1, requireNotNull(fixtureRoundMetadata).checkpoints,
            births)).toByteArray())

    private fun empty(cursor: Long) = NextSyncPullResponse(emptyList(), cursor, false, time)
    private suspend fun initial(http: NextSyncHttp) = merger(http).bootstrap(access(), null, baseline())
    private fun renamed(sequence: Long, revision: Long, name: String) = canonical("metric", metric.uuid,
        JsonObject(NextStructureMapper.writeMetric(metric) + ("name" to JsonPrimitive(name))), revision, sequence)

    @Test fun roundMetricUploadAndIncrementalPagesCommitOnlyRoomCursorAndColdResume() = runBlocking {
        register()
        val pulls = mutableListOf<Long>()
        val (http, _) = channel { input -> when (input.path) {
            com.dayforge.data.api.MaterialHttpRoute.IDENTITY_PATH -> reply(input)
            "/api/v2/sync/rounds/push" -> fixtureRoundSuccessReply(input, revision = 2)
            "/api/v2/sync/rounds/changes" -> {
                val cursor = input.target.substringAfter("cursor=").substringBefore('&').toLong()
                pulls += cursor
                if (cursor == 20L) roundPage(listOf(renamed(21, 3, "Remote edit")), 21, more = true)
                else roundPage(emptyList(), cursor)
            }
            else -> error("Unexpected route: " + input.path)
        } }
        establishFixtureRounds(http)
        val row = editMetric("Local edit")
        runtime(http).syncRounds()
        assertEquals(listOf(20L, 21L), pulls)
        assertEquals("Remote edit", db.metricDao().getMetricByUuid(metric.uuid)!!.name)
        assertNull(db.syncOutboxDao().getById(row.id))
        assertNotNull(db.nextRequestDao().acceptance(NEXT_OPERATION, row.operationId))
        assertEquals(21L, merger(http).state(access(), true)!!.cursor)
        assertEquals(0L, tokens.syncCursor.first())
        assertNotNull(preferences.lastSyncTimestamp.first())
        storage.reopen()
        runtime(http).syncRounds()
        assertEquals(21L, merger(http).state(access(), true)!!.cursor)
        assertEquals("Remote edit", db.metricDao().getMetricByUuid(metric.uuid)!!.name)
    }

    @Test fun completeSnapshotRemovesCleanStaleCacheButDoesNotDeleteFrozenLocalWork() = runBlocking {
        register()
        val (http, _) = channel()
        val store = merger(http)
        val state = initial(http)
        val pending = editMetric("Keep local work")
        val snapshot = baseline(30).copy(changes = baseline().changes.filter { it.entityUuid == habit.uuid })
        val next = store.bootstrap(access(), state, snapshot)
        assertEquals(30L, next.cursor)
        assertNull(db.habitDao().getHabitByUuid(timerHabit.uuid))
        assertEquals("Keep local work", db.metricDao().getMetricByUuid(metric.uuid)!!.name)
        assertEquals(pending, db.syncOutboxDao().getById(pending.id))
        assertNotNull(db.nextRequestDao().origin(NEXT_OPERATION, pending.operationId))
        assertEquals(next, store.bootstrap(access(), state, snapshot)) // Exact replay cannot overwrite newer work.
    }

    @Test fun multipleSameEntityRevisionsAndTypedRemoteDeleteAreAtomicAndNeverGenerateOutbox() = runBlocking {
        register(); val (http, _) = channel(); val store = merger(http); val state = initial(http)
        val tombstone = canonical("metric", metric.uuid, NextStructureMapper.writeMetric(metric), 4, 24, true)
        val next = store.page(access(), state, NextSyncPullResponse(listOf(
            renamed(21, 2, "First"), renamed(23, 3, "Second"), tombstone), 24, false, time))
        assertEquals(24L, next.cursor); assertNull(db.metricDao().getMetricByUuid(metric.uuid))
        assertTrue(db.syncOutboxDao().getState("metric", metric.uuid)!!.deleted)
        assertTrue(db.syncOutboxDao().getAll().isEmpty())
        storage.reopen(); assertEquals(next, merger(http).state(access()))
    }

    @Test fun incrementalLogTimestampDoesNotRewriteEntityTimeOrOrderCursor() = runBlocking {
        register(); val (http, _) = channel(); val store = merger(http); val state = initial(http)
        val first = renamed(21, 2, "Offline revision").copy(changedAt = "2026-10-07T01:00:00.123456Z")
        val second = renamed(22, 3, "Clock-independent log").copy(changedAt = "2026-10-05T01:00:00Z")
        val next = store.page(access(), state, NextSyncPullResponse(listOf(first, second), 22, false, time))
        assertEquals(22L, next.cursor)
        val saved = requireNotNull(db.metricDao().getMetricByUuid(metric.uuid))
        assertEquals("Clock-independent log", saved.name)
        assertEquals(Instant.parse(time).toEpochMilli(), saved.updatedAt)
        assertEquals(second.payload.toString(), db.syncOutboxDao().getState("metric", metric.uuid)!!.payloadJson)
        assertTrue(db.syncOutboxDao().getAll().isEmpty())
        storage.reopen(); assertEquals(next, merger(http).state(access()))
    }

    @Test fun malformedEntityOrTransportTimeStillRollsBackTheWholeIncrementalPage() = runBlocking {
        register(); val (http, _) = channel(); val store = merger(http); val state = initial(http)
        val valid = renamed(21, 2, "Must roll back")
        val last = renamed(22, 3, "Invalid second revision")
        val invalid = listOf(JsonNull, JsonPrimitive(123), JsonPrimitive("not-an-instant")).map { value ->
            last.copy(payload = JsonObject(last.payload + ("updated_at" to value)))
        } + listOf(last.copy(payload = JsonObject(last.payload - "updated_at")), last.copy(changedAt = "not-an-instant"))
        for (change in invalid) {
            rejected { store.page(access(), state, NextSyncPullResponse(listOf(valid, change), 22, false, time)) }
            assertEquals(state, store.state(access()))
            assertEquals(metric.name, db.metricDao().getMetricByUuid(metric.uuid)!!.name)
            assertEquals(1L, db.syncOutboxDao().getState("metric", metric.uuid)!!.revision)
            assertTrue(db.syncOutboxDao().getAll().isEmpty())
        }
    }

    @Test fun cursorAbortIgnoreAndLateCacheMutationRollBackWholePageThenExactRetryWorks() = runBlocking {
        register(); val (http, _) = channel(); val store = merger(http); val state = initial(http)
        val page = NextSyncPullResponse(listOf(renamed(21, 2, "Must commit together")), 21, false, time)
        for (kind in listOf(OnceExistingFixtureFault.Kind.CURSOR_ABORT, OnceExistingFixtureFault.Kind.CURSOR_IGNORE, OnceExistingFixtureFault.Kind.CURSOR_METRIC)) {
            faults.arm(kind, OnceExistingFixtureFault.Targets(metricUuid = metric.uuid))
            faults.requireFailure(rejected { store.page(access(), state, page) }); faults.clear()
            assertEquals(state, store.state(access()))
            assertEquals(metric.name, db.metricDao().getMetricByUuid(metric.uuid)!!.name)
            assertEquals(1L, db.syncOutboxDao().getState("metric", metric.uuid)!!.revision)
        }
        val next = store.page(access(), state, page)
        assertEquals(21L, next.cursor); assertEquals("Must commit together", db.metricDao().getMetricByUuid(metric.uuid)!!.name)
        assertEquals(next, store.page(access(), state, page))
    }

    @Test fun lateCursorTriggerCannotChangeOrDeleteOriginalCountDayWhileCommittingAnotherEntity() = runBlocking {
        register()
        val (http, _) = channel { fixtureRoundSuccessReply(it) }
        establishFixtureRounds(http)
        val state = requireNotNull(merger(http).state(access(), true))
        val first = completion()
        assertEquals(NextOperationAcceptance.COMMITTED, sender(http).sendAndAcceptOperation(access(), first.operationId))
        val day = requireNotNull(db.countDayDao().get(habit.id, "2026-10-06"))
        val origin = originalIntent(first)
        val metadata = requireNotNull(fixtureRoundMetadata)
        val page = RoundSyncPullResponse(listOf(renamed(21, 2, "Together with count rule")), 21, false, time,
            1, metadata.checkpoints, metadata.births)
        for (kind in listOf(OnceExistingFixtureFault.Kind.CURSOR_DAY_UPDATE, OnceExistingFixtureFault.Kind.CURSOR_DAY_DELETE)) {
            faults.arm(kind, OnceExistingFixtureFault.Targets(activityUuid = habit.uuid))
            faults.requireFailure(rejected { merger(http).page(access(), state, page) })
            storage.reopen(); assertTrue(db.openHelper.writableDatabase.isOpen)
            faults.requireColdRollback(); faults.clear()
            assertEquals(state, merger(http).state(access(), true))
            assertEquals(day, db.countDayDao().get(habit.id, day.localDate))
            assertEquals(origin, originalIntent(first))
            assertEquals(3, db.completionDao().getCompletionByUuid(first.entityUuid)!!.value)
            assertEquals(metric.name, db.metricDao().getMetricByUuid(metric.uuid)!!.name)
            assertNotNull(db.nextRequestDao().acceptance(NEXT_OPERATION, first.operationId))
        }
        assertEquals(21L, merger(http).page(access(), state, page).cursor)
        assertEquals(day, db.countDayDao().get(habit.id, day.localDate))
    }

    @Test fun malformedLatePageEntryCannotCommitEarlierValidEntryOrCursor() = runBlocking {
        register(); val (http, _) = channel(); val store = merger(http); val state = initial(http)
        val broken = renamed(22, 3, "Broken").let { it.copy(payload = JsonObject(it.payload + ("decimal_places" to JsonPrimitive("2")))) }
        rejected { store.page(access(), state, NextSyncPullResponse(listOf(renamed(21, 2, "First"), broken), 22, false, time)) }
        assertEquals(state, store.state(access())); assertEquals(metric.name, db.metricDao().getMetricByUuid(metric.uuid)!!.name)
    }

    @Test fun authenticRejectionIsDurablePreservesOriginalBytesAndDoesNotStopIndependentFacts() = runBlocking {
        register()
        val (setup, _) = channel()
        establishFixtureRounds(setup)
        val rejectedRow = editMetric("Rejected local edit")
        val fact = recordRuntimeMetricObservation(expectedRound = true, note = "captured\nvalue")
        var rejectedPosts = 0
        val accepted = mutableListOf<SyncV2Change>()
        val (http, _) = channel { input -> when (input.path) {
            com.dayforge.data.api.MaterialHttpRoute.IDENTITY_PATH -> reply(input)
            "/api/v2/sync/rounds/push" -> if (wireOrIdentity(input) == rejectedRow.operationId) {
                rejectedPosts++
                reply(input)
            } else fixtureRoundSuccessReply(input) { entity ->
                accepted += SyncV2Change(21, "metric_observation", fact.entityUuid, "upsert", 1, entity,
                    entity.getValue("updated_at").jsonPrimitive.content)
                entity
            }
            "/api/v2/sync/rounds/changes" -> {
                val cursor = input.target.substringAfter("cursor=").substringBefore('&').toLong()
                roundPage(accepted.filter { it.sequence > cursor }, 21)
            }
            else -> error("Unexpected route: " + input.path)
        } }
        assertTrue(rejected { runtime(http).syncRounds() } is NextSyncAttention)
        assertEquals(rejectedRow, db.syncOutboxDao().getById(rejectedRow.id))
        assertNull(db.syncOutboxDao().getById(fact.id))
        assertNotNull(db.nextRequestDao().acceptance(NEXT_OPERATION, fact.operationId))
        val rejectedResult = db.nextSyncStateDao().rejections().single()
        assertEquals(rejectedRow.operationId, rejectedResult.requestId)
        val original = transmission(NEXT_OPERATION, rejectedRow.operationId).wireBytes.copyOf()
        assertNull(preferences.lastSyncTimestamp.first())
        storage.reopen()
        assertTrue(rejected { runtime(http).syncRounds() } is NextSyncAttention)
        assertEquals(1, rejectedPosts)
        assertEquals(rejectedResult, db.nextSyncStateDao().rejections().single())
        assertArrayEquals(original, transmission(NEXT_OPERATION, rejectedRow.operationId).wireBytes)
    }

    @Test fun failedHttpKeepsOriginalRequestForExactColdReplayAndCannotMarkSyncSuccessful() = runBlocking {
        register()
        val requests = mutableListOf<ByteArray>()
        val (http, _) = channel { input -> when (input.path) {
            com.dayforge.data.api.MaterialHttpRoute.IDENTITY_PATH -> reply(input)
            "/api/v2/sync/rounds/push" -> {
                requests += input.body.copyOf()
                if (requests.size == 1) null else fixtureRoundSuccessReply(input, revision = 2)
            }
            "/api/v2/sync/rounds/changes" -> roundPage(emptyList(), 20)
            else -> error("Unexpected route: " + input.path)
        } }
        establishFixtureRounds(http)
        val state = merger(http).state(access(), true)
        val row = editMetric("Lost response")
        rejected { runtime(http).syncRounds() }
        assertEquals(state, merger(http).state(access(), true))
        assertNull(preferences.lastSyncTimestamp.first())
        assertEquals(row, db.syncOutboxDao().getById(row.id))
        val frozen = transmission(NEXT_OPERATION, row.operationId).wireBytes.copyOf()
        storage.reopen()
        runtime(http).syncRounds()
        assertEquals(2, requests.size)
        requests.forEach { assertArrayEquals(frozen, it) }
        assertNull(db.syncOutboxDao().getById(row.id))
        assertNotNull(db.nextRequestDao().acceptance(NEXT_OPERATION, row.operationId))
        assertEquals(20L, merger(http).state(access(), true)!!.cursor)
    }

    @Test fun candidateIsNotActiveAndAccountDeviceRawIntegerAndStaleGenerationCannotAdvanceIt() = runBlocking {
        register(); val (http, _) = channel(); val store = merger(http)
        val captured = access()
        db.nextRecoveryDao().insert(NextRecoveryStateEntity(id(1), id(2), id(3), id(4), 1,
            NextRecoveryStateEntity.ACCEPTED_DATA, 0, 19, "a".repeat(64)))
        assertNull(store.state(captured))
        val state = store.bootstrap(captured, null, baseline())
        assertEquals(19L, db.nextRecoveryDao().state()!!.candidateCursor)
        register(device = id(99)); rejected { store.page(captured, state, empty(20)) }
        register(); assertEquals(state, store.state(access()))
        db.openHelper.writableDatabase.execSQL("UPDATE next_sync_state SET id=4294967297")
        rejected { store.state(access()) }
        db.openHelper.writableDatabase.execSQL("UPDATE next_sync_state SET id=1")
        val next = store.page(access(), state, NextSyncPullResponse(listOf(renamed(21, 2, "new")), 21, false, time))
        rejected { store.page(access(), state, NextSyncPullResponse(listOf(renamed(22, 3, "stale")), 22, false, time)) }
        assertEquals(next, store.state(access()))
        sessions.exclusive {
            val job = launch(start = CoroutineStart.UNDISPATCHED) { store.page(captured, next, empty(22)) }
            assertTrue(job.isActive); job.cancelAndJoin()
        }
        assertEquals(next, store.state(access()))
    }


    @Test fun finalCommitFailureMustBeProvedByColdReopenNotByUncommittedWalVisibility() = runBlocking {
        register(); val (http, _) = channel(); val state = initial(http)
        deferredCommitFault.installOnNextOpen()
        storage.reopen()
        val store = merger(http)
        assertEquals(state, store.state(access()))
        val originalOwner = requireNotNull(com.dayforge.data.local.CountTrustRuntime.forDatabase(db))
        val before = db.withTransaction { NextReplicaStorageProof(db).readInTransaction().contents }
        val page = NextSyncPullResponse(listOf(renamed(21, 2, "Cannot commit")), 21, false, time)
        deferredCommitFault.arm()
        val failure = rejected { store.page(access(), state, page) }
        deferredCommitFault.requireActualCommitConstraint(failure)
        assertTrue(originalOwner.isRetired)
        assertTrue(com.dayforge.data.local.CountTrustRetirementReason.UNKNOWN_END in originalOwner.retirementReasons)
        storage.reopen()
        assertNotSame(originalOwner, requireNotNull(com.dayforge.data.local.CountTrustRuntime.forDatabase(db)))
        val after = db.withTransaction { NextReplicaStorageProof(db).readInTransaction().contents }
        assertEquals(before, after)
        deferredCommitFault.requireNotReinstalled()
        assertEquals(state, merger(http).state(access()))
        assertEquals(metric.name, db.metricDao().getMetricByUuid(metric.uuid)!!.name)
        assertEquals(21L, merger(http).page(access(), state, page).cursor)
        assertEquals("Cannot commit", db.metricDao().getMetricByUuid(metric.uuid)!!.name)
    }

    @Test fun transientTimerFailureIsNotPermanentRejectionAndColdRetryKeepsOriginalBytes() = runBlocking {
        register()
        val sent = mutableListOf<ByteArray>()
        val birth = ChallengeBirth("timer_session", id(20), initialChallengeRoundHead(timerHabit.uuid))
        val (http, _) = channel { input -> when (input.path) {
            com.dayforge.data.api.MaterialHttpRoute.IDENTITY_PATH -> reply(input)
            "/api/v2/timers/rounds/commands" -> {
                val request = json.decodeFromString<RoundTimerCommandBatchRequest>(input.body.toString(Charsets.UTF_8))
                val command = request.commands.single()
                assertEquals("start", command.commandType)
                assertEquals(birth.head, request.contexts.single().head)
                sent += input.body.copyOf()
                val retry = sent.size == 1
                val result = if (retry) TimerCommandResult(command.commandId, command.sessionId, "rejected",
                    errorCode = "MISSING_PREDECESSOR")
                else TimerCommandResult(command.commandId, command.sessionId, "applied", session = TimerSessionResponse(
                    command.sessionId, timerHabit.uuid, "running", id(4), 1, 1, 2, time, time,
                    timezone = "Asia/Shanghai", isCountdown = false, targetSeconds = 60,
                    maxDurationSeconds = 180, activeElapsedMs = 0))
                MaterialSocketServer.Reply(json.encodeToString(RoundTimerCommandBatchResponse(listOf(result), time,
                    1, requireNotNull(fixtureRoundMetadata).checkpoints, if (retry) emptyList() else listOf(birth))).toByteArray())
            }
            "/api/v2/sync/rounds/changes" -> roundPage(emptyList(), 20, births = if (sent.size > 1) listOf(birth) else emptyList())
            else -> error("Unexpected route: " + input.path)
        } }
        establishFixtureRounds(http)
        val command = start()
        assertTrue(rejected { runtime(http).syncRounds() } is NextSyncRetryRequired)
        assertEquals(command, db.timeLogDao().getTimerCommand(command.id))
        assertTrue(db.nextSyncStateDao().rejections().isEmpty())
        assertNull(preferences.lastSyncTimestamp.first())
        storage.reopen()
        runtime(http).syncRounds()
        assertEquals(2, sent.size)
        assertArrayEquals(sent[0], sent[1])
        assertTrue(db.timeLogDao().getPendingTimerCommands().isEmpty())
        assertNull(db.timeLogDao().getTimeLogByUuid(command.sessionUuid)!!.endTime)
        assertNotNull(preferences.lastSyncTimestamp.first())
    }
}
