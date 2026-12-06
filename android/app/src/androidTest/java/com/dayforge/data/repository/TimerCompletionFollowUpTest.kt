package com.dayforge.data.repository

import android.content.Intent
import androidx.room.withTransaction
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.dayforge.data.api.dto.*
import com.dayforge.data.appearance.MaterialSocketServer
import com.dayforge.data.local.dao.MetricLogDao
import com.dayforge.data.local.entity.*
import com.dayforge.data.model.FailMode
import com.dayforge.domain.model.*
import com.dayforge.domain.service.DurationDayAllocator
import com.dayforge.ui.components.MetricValueInput
import com.dayforge.ui.metrics.LinkedMetricCoordinator
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.produceIn
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Real file Room/producer/editor/ACK proof; logical recorded times avoid another stopwatch wait. */
@RunWith(AndroidJUnit4::class)
class TimerCompletionFollowUpTest : NextObjectEditorFixture() {
    private val json = Json { encodeDefaults = true }
    private fun writer() = NextTimerWriter(db, tokens, sessions)
    private fun goalHabits() = HabitRepository(db.habitDao(), db.completionDao(), db.timeLogDao(), db,
        nextObjectEditor = editor, timerWriter = writer())
    private fun promptMetrics(logs: MetricLogDao = db.metricLogDao()) = MetricRepository(db, db.metricDao(), logs,
        db.habitDao(), db.habitMetricLinkDao(), nextObjectEditor = editor, timerWriter = writer())
    private suspend fun proof() = db.withTransaction { nextRestartDatabaseProof(db) }
    private suspend fun view(source: TimerActionAuthority) = sessions.exclusive {
        db.withTransaction { writer().completionInTransaction(timerHabit.id, source) }
    }
    private suspend fun goal() {
        val edit = goalHabits().getHabitForEditing(timerHabit.id)
        goalHabits().updateHabit(requireNotNull(edit.value).copy(targetCycles = 1, failMode = FailMode.STRICT), editAuthority = edit.authority)
        timerHabit = requireNotNull(db.habitDao().getHabitById(timerHabit.id))
    }
    private suspend fun complete(first: Int = 20, at: Long = millis): TimerActionAuthority {
        writer().write(timerHabit.id, writer().capture(timerHabit.id)) {
            db.timeLogDao().insertSyncedTimer(TimeLogEntity(habitId = timerHabit.id, uuid = id(first), startTime = at,
                endTime = null, durationSeconds = 0, date = at, timerNextCommandSequence = 2,
                timerControlGeneration = 1, timerLastCommandAt = at, timerTimezone = "Asia/Shanghai"),
                TimerCommandEntity(commandId = id(first + 1), sessionUuid = id(first), sequence = 1, commandType = "start",
                    occurredAt = at, expectedControlGeneration = 0, activityUuid = timerHabit.uuid, timezone = "Asia/Shanghai"),
                TimerSegmentEntity(sessionUuid = id(first), sequence = 1, startedAt = at))
        }
        val source = requireNotNull(writer().capture(timerHabit.id))
        val log = requireNotNull(db.timeLogDao().getActiveTimeLog())
        writer().write(timerHabit.id, source) {
            db.timeLogDao().finishTimerAndQueue(log.id, at + 60_000, 60, 0, 3, 60_000,
                TimerCommandEntity(commandId = id(first + 2), sessionUuid = log.uuid, sequence = 2, commandType = "stop",
                    occurredAt = at + 60_000, expectedControlGeneration = 1, activeElapsedMillis = 60_000), false)
            db.timeLogDao().replaceDayAllocations(log.uuid,
                DurationDayAllocator.allocate(log.uuid, timerHabit.id, "Asia/Shanghai", db.timeLogDao().getTimerSegments(log.uuid), 60_000))
        }
        return source
    }

    @Test fun originalCompletedDayAndLaterActiveTimerRemainEligibleWithoutRecapturingTheActiveSession() = runBlocking<Unit> {
        goal(); val source = complete()
        val original = view(source)
        assertTrue(original.goalReached); assertEquals(1, original.progress)
        val intent = Intent().also { original.claim.attach(it) }
        assertEquals(original.claim, TimerCompletionFollowUpClaim.read(intent))
        start(session = 30, command = 31)
        val active = requireNotNull(db.timeLogDao().getActiveTimeLog())
        assertNotEquals(source.sessionUuid, active.uuid)
        assertEquals(original, writer().goalDisplay(original.claim))
        val before = proof()
        rejected { writer().goalDisplay(original.claim.copy(source = source.copy(nextSequence = 3))) }
        rejected { writer().goalDisplay(original.claim.copy(source = source.copy(habitUuid = id(91)))) }
        assertEquals(before, proof())
        assertEquals(active, db.timeLogDao().getActiveTimeLog())
    }

    @Test fun goalConfirmationRejectsChangedPlanThenContinuesOrArchivesWithoutErasingHistory() = runBlocking<Unit> {
        goal(); val source = complete(); val displayed = view(source).claim
        val session = requireNotNull(source.sessionUuid)
        val logs = db.timeLogDao().getAllTimeLogsForHabit(timerHabit.id)
        val segments = db.timeLogDao().getTimerSegments(session)
        val allocations = db.timeLogDao().getDayAllocations(session)
        val edited = goalHabits().getHabitForEditing(timerHabit.id)
        goalHabits().updateHabit(requireNotNull(edited.value).copy(name = "Edited after display"), editAuthority = edited.authority)
        val before = proof()
        rejected { goalHabits().applyTimerGoal(app, displayed, true) }
        assertEquals(before, proof())
        goalHabits().applyTimerGoal(app, view(source).claim, false)
        assertEquals(FailMode.LOOSE, db.habitDao().getHabitById(timerHabit.id)!!.failMode)
        assertTrue(db.habitDao().getHabitById(timerHabit.id)!!.isActive)
        goalHabits().applyTimerGoal(app, view(source).claim, true, source.sessionUuid)
        assertFalse(db.habitDao().getHabitById(timerHabit.id)!!.isActive)
        assertTrue(view(source).goalReached) // No isActive/STRICT escape for a late automatic prompt.
        assertEquals(logs, db.timeLogDao().getAllTimeLogsForHabit(timerHabit.id))
        assertEquals(segments, db.timeLogDao().getTimerSegments(session))
        assertEquals(allocations, db.timeLogDao().getDayAllocations(session))
        assertTrue(db.syncOutboxDao().getAll().any { it.entityUuid == timerHabit.uuid })
    }

    @Test fun automaticMetricWaitsForGoalAndExplicitFollowUpRetainsOriginalCompletionThroughActualWrites() = runBlocking<Unit> {
        goal(); val source = complete()
        producer().write(local()) {
            db.habitMetricLinkDao().insert(HabitMetricLinkEntity(habitId = timerHabit.id, habitUuid = timerHabit.uuid,
                metricId = metric.id, metricUuid = metric.uuid, coefficient = 1.0, showInHabitDetail = true, promptOnComplete = true))
        }
        val coordinator = LinkedMetricCoordinator(app, preferences, promptMetrics(), goalHabits(), timerWriter = writer())
        coordinator.showPromptAfterTimerStop(timerHabit.id, source)
        assertNull(coordinator.postCheckInState.value)
        goalHabits().applyTimerGoal(app, view(source).claim, true, source.sessionUuid)
        coordinator.showPromptAfterTimerStop(timerHabit.id, source)
        assertNull(coordinator.postCheckInState.value)
        coordinator.showPromptAfterTimerGoal(timerHabit.id, source)
        val prompt = requireNotNull(coordinator.postCheckInState.value?.timerPrompt)
        val values = listOf(MetricValueInput(metric.id, 4.0))
        withContext(Dispatchers.Main) {
            assertTrue(coordinator.recordMetricValues(timerHabit.id, values, expectedTimerPrompt = prompt))
            assertTrue(coordinator.recordMetricValues(timerHabit.id, values, expectedTimerPrompt = prompt))
        }
        assertEquals(1, db.metricLogDao().countAll())
        coordinator.showPromptAfterTimerGoal(timerHabit.id, source)
        val next = requireNotNull(coordinator.postCheckInState.value?.timerPrompt)
        tokens.saveSyncDeviceId(id(94))
        val before = proof()
        withContext(Dispatchers.Main) {
            assertFalse(coordinator.recordMetricValues(timerHabit.id, values, expectedTimerPrompt = next))
        }
        assertEquals(before, proof())
    }

    @Test fun timerPromptCleanupRetryCannotDuplicateCommittedMetrics() = runBlocking<Unit> {
        goal()
        linkMetric()
        val source = complete()
        goalHabits().applyTimerGoal(app, view(source).claim, false, source.sessionUuid)
        val prefs = io.mockk.spyk(preferences)
        io.mockk.coEvery { prefs.setNeverAskAgain(any(), any(), true) } throws IllegalStateException("PREFERENCE_UNAVAILABLE")
        val coordinator = LinkedMetricCoordinator(app, prefs, promptMetrics(), goalHabits(), timerWriter = writer())
        coordinator.showPromptAfterTimerGoal(timerHabit.id, source)
        val prompt = requireNotNull(coordinator.postCheckInState.value?.timerPrompt)
        val values = listOf(MetricValueInput(metric.id, 4.0))
        withContext(Dispatchers.Main) {
            assertFalse(coordinator.recordMetricValues(timerHabit.id, values, expectedTimerPrompt = prompt, neverAskAgain = true))
        }
        assertEquals(1, db.metricLogDao().countAll())
        assertEquals(values, prompt.submitted)
        val queued = db.syncOutboxDao().getAll()
        val saved = requireNotNull(db.timerMetricStopDao().get(requireNotNull(source.sessionUuid)))
        assertEquals("saved", saved.metricStage)
        storage.reopen()
        editor = NextObjectEditor(db, tokens, sessions, icons)
        val reopened = LinkedMetricCoordinator(app, preferences, promptMetrics(), goalHabits(), timerWriter = writer())
        reopened.showTimerStopEntry(timerHabit.id, saved.sessionUuid)
        val review = requireNotNull(reopened.postCheckInState.value)
        assertNotNull(review.timerReview)
        assertNull(review.timerPrompt)
        assertTrue(review.linkedMetrics.isEmpty())
        reopened.finishSavedTimer(review, null)
        assertEquals("delivered", db.timerMetricStopDao().get(saved.sessionUuid)?.metricStage)
        assertEquals(1, db.metricLogDao().countAll())
        assertEquals(queued, db.syncOutboxDao().getAll())
        assertTrue(preferences.getNeverAskAgain(source.session(), timerHabit.uuid).first())
    }

    private suspend fun linkMetric() {
        producer().write(local()) {
            db.habitMetricLinkDao().insert(HabitMetricLinkEntity(habitId = timerHabit.id, habitUuid = timerHabit.uuid,
                metricId = metric.id, metricUuid = metric.uuid, coefficient = 1.0, showInHabitDetail = true, promptOnComplete = true))
        }
    }

    @Test fun liveStopMenuTracksTheVisiblePlanAndCurrentPromptEligibility() = runBlocking<Unit> {
        linkMetric()
        val stop = requireNotNull(complete().sessionUuid)
        val writer = writer()
        val captured = requireNotNull(writer.metricStop(timerHabit.id, stop))
        val menu = writer.pendingStopChanges.map { writer.pendingMetricStops().map { it.habit.name } }
            .distinctUntilChanged().produceIn(this)
        suspend fun expect(vararg names: String) {
            assertEquals(names.toList(), kotlinx.coroutines.withTimeout(15_000) { menu.receive() })
        }
        try {
            expect(timerHabit.name)
            val edit = goalHabits().getHabitForEditing(timerHabit.id)
            val renamed = requireNotNull(edit.value).copy(name = "Renamed timer")
            goalHabits().updateHabit(renamed, editAuthority = edit.authority)
            expect(renamed.name)
            val link = db.habitMetricLinkDao().getAllLinksForHabit(timerHabit.id).single()
            producer().write(local()) { db.habitMetricLinkDao().update(link.copy(promptOnComplete = false)) }
            expect()
            producer().write(local()) { db.habitMetricLinkDao().update(link) }
            expect(renamed.name)
            val current = goalHabits().getHabitForEditing(timerHabit.id)
            goalHabits().deleteHabit(requireNotNull(current.value), authority = current.authority)
            expect()
            assertNotNull(db.habitDao().getHabitByUuid(timerHabit.uuid))
            assertNull(db.habitDao().getVisibleHabitByUuid(timerHabit.uuid))
            assertTrue(writer.pendingMetricStops(timerHabit.id).isEmpty())
            rejected { writer.metricStop(timerHabit.id, stop) }
            rejected { writer.skipMetricStop(captured) }
            assertEquals("pending", db.timerMetricStopDao().get(stop)?.metricStage)
        } finally { menu.cancel() }
    }

    @Test fun twoUnfilledStopsSurviveColdReopenAndIndependentObservationIsNeverAdopted() = runBlocking<Unit> {
        linkMetric()
        val first = requireNotNull(complete().sessionUuid)
        val second = requireNotNull(complete(80, millis + 90_000).sessionUuid)
        val independent = promptMetrics().getMetricForEditing(metric.id)
        promptMetrics().recordValue(metric.id, 4.0, "", authority = independent.authority)
        storage.reopen()
        editor = NextObjectEditor(db, tokens, sessions, icons)
        val writer = writer()
        assertEquals(listOf(first, second), writer.pendingMetricStops(timerHabit.id).map { it.sessionUuid })
        val coordinator = LinkedMetricCoordinator(app, preferences, promptMetrics(), goalHabits(), timerWriter = writer)
        coordinator.showTimerStopEntry(timerHabit.id, second)
        val prompt = requireNotNull(coordinator.postCheckInState.value?.timerPrompt)
        val queued = db.syncOutboxDao().getAll().filter { it.recordType == "metric_log" }.size
        assertTrue(coordinator.recordMetricValues(timerHabit.id, listOf(MetricValueInput(metric.id, 4.0)), expectedTimerPrompt = prompt))
        assertEquals(2, db.metricLogDao().countAll())
        assertEquals(queued + 1, db.syncOutboxDao().getAll().count { it.recordType == "metric_log" })
        assertEquals(listOf(first), writer.pendingMetricStops().map { it.sessionUuid })
        writer.skipMetricStop(requireNotNull(writer.metricStop(timerHabit.id, first)))
        assertTrue(writer.pendingMetricStops().isEmpty())
        assertEquals("skipped", db.timerMetricStopDao().get(first)?.metricStage)
        assertEquals("delivered", db.timerMetricStopDao().get(second)?.metricStage)
    }

    @Test fun competingConfirmedInputsCanSaveOnlyOneBatchForTheirOriginalStop() = runBlocking<Unit> {
        linkMetric()
        val source = complete()
        val ticket = promptMetrics().getMetricForEditing(metric.id)
        val coordinatorInputs = (1..2).map { value -> async(Dispatchers.IO) {
            runCatching {
                promptMetrics().recordValues(listOf(MetricValueDraft(metric.id, value.toDouble(), "")),
                    authority = ticket.authority, expectedMetrics = listOf(requireNotNull(ticket.value)),
                    promptHabit = timerHabit, promptTimer = source)
            }
        } }.awaitAll()
        assertEquals(1, coordinatorInputs.count { it.isSuccess })
        assertEquals("TIMER_METRICS_ALREADY_HANDLED", coordinatorInputs.single { it.isFailure }.exceptionOrNull()?.message)
        val saved = requireNotNull(db.timerMetricStopDao().get(requireNotNull(source.sessionUuid)))
        assertEquals("saved", saved.metricStage)
        val receipt = Json.decodeFromString<StopMetricSubmission>(requireNotNull(saved.submission)).entries.single()
        val fact = requireNotNull(db.metricLogDao().getLogByUuid(receipt.observationUuid))
        assertEquals(receipt.value, fact.value, 0.0)
        assertEquals(listOf(fact.uuid), db.syncOutboxDao().getAll().filter { it.recordType == "metric_log" }.map { it.entityUuid })
        assertEquals(1, db.metricLogDao().countAll())
    }

    @Test fun tokenInvalidationAfterMetricInsertRollsBackRowsAndOutboxUnderOriginalCompletion() = runBlocking<Unit> {
        goal(); val source = complete()
        producer().write(local()) {
            db.habitMetricLinkDao().insert(HabitMetricLinkEntity(habitId = timerHabit.id, habitUuid = timerHabit.uuid,
                metricId = metric.id, metricUuid = metric.uuid, coefficient = 1.0, showInHabitDetail = true, promptOnComplete = true))
        }
        goalHabits().applyTimerGoal(app, view(source).claim, false, source.sessionUuid)
        val metricSnapshot = promptMetrics().getMetricForEditing(metric.id)
        val originalAuthentication = requireNotNull(tokens.authenticationSnapshot())
        var inserted = false
        val invalidating = object : MetricLogDao by db.metricLogDao() {
            override suspend fun insertAll(logs: List<MetricLogEntity>): List<Long> {
                val ids = db.metricLogDao().insertAll(logs)
                inserted = db.metricLogDao().countAll() == 1
                tokens.clearRejectedRefresh(originalAuthentication)
                return ids
            }
        }
        val before = proof()
        rejected {
            promptMetrics(invalidating).recordValues(listOf(MetricValueDraft(metric.id, 7.0)), authority = metricSnapshot.authority,
                expectedMetrics = listOf(requireNotNull(metricSnapshot.value)), promptHabit = timerHabit, promptTimer = source)
        }
        assertTrue(inserted); assertEquals(before, proof()); assertEquals(0, db.metricLogDao().countAll())
    }

    @Test fun terminalEndTimeWithoutOriginalStopOrAllocationsCannotAuthorizeGoal() = runBlocking<Unit> {
        goal(); val source = complete(); val claim = view(source).claim
        db.openHelper.writableDatabase.execSQL("UPDATE timer_command_outbox SET commandType='pause' WHERE commandId=?", arrayOf(id(22)))
        val before = proof()
        rejected { writer().goalDisplay(claim) }
        assertEquals(before, proof())
        db.openHelper.writableDatabase.execSQL("UPDATE timer_command_outbox SET commandType='stop' WHERE commandId=?", arrayOf(id(22)))
        db.timeLogDao().deleteDayAllocations(requireNotNull(source.sessionUuid))
        val noAllocations = proof()
        rejected { writer().goalDisplay(claim) }
        assertEquals(noAllocations, proof())
    }

    @Test fun completedGoalCannotAdoptNewAuthenticationReplicaOrDevice() = runBlocking<Unit> {
        register(); goal(); val source = complete(); val claim = view(source).claim
        val before = proof()
        tokens.saveDeviceRegistration(id(95), caps, true, 2)
        rejected { writer().goalDisplay(claim) }
        tokens.saveDeviceRegistration(id(4), caps, true, 3)
        tokens.saveServerIdentity(id(2), id(96))
        rejected { writer().goalDisplay(claim) }
        tokens.saveServerIdentity(id(2), id(3))
        tokens.saveLoginSession("new-auth", "new-refresh", "member", id(1), false)
        rejected { writer().goalDisplay(claim) }
        assertEquals(before, proof())
    }

    @Test fun laterChallengeHeadCannotReuseAnEarlierRoundCompletionToArchiveTheNewRound() = runBlocking<Unit> {
        register()
        val state = NextSyncStateEntity(id(1), id(2), id(3), id(4), 1, 0, "a".repeat(64), "b".repeat(64), challengeContract = 1)
        val initial = ChallengeRoundRecord(initialChallengeRoundHead(timerHabit.uuid), null, null, null)
        val other = ChallengeRoundRecord(initialChallengeRoundHead(habit.uuid), null, null, null)
        val metadata = ChallengeMetadata(1, listOf(ChallengeCheckpoint(initial.head, listOf(initial)),
            ChallengeCheckpoint(other.head, listOf(other))), emptyList())
        db.withTransaction {
            NextChallengeStore(db).mergeInTransaction(access(), null, state, metadata)
            db.nextSyncStateDao().insert(state)
        }
        goal(); val source = complete(); val claim = view(source).claim
        val next = ChallengeRoundRecord(ChallengeRoundHead(timerHabit.uuid, id(71), 1), id(4), id(72),
            ChallengeRestartIntent(timerHabit.uuid, id(71), initial.head.roundUuid, 0, 1))
        db.withTransaction { NextChallengeStore(db).acknowledgeInTransaction(access(), metadata.copy(checkpoints = listOf(
            ChallengeCheckpoint(next.head, listOf(initial, next)), ChallengeCheckpoint(other.head, listOf(other))))) }
        val before = proof()
        rejected { goalHabits().applyTimerGoal(app, claim, true) }
        rejected { writer().publishPrompt(timerHabit.id, source) { fail("No earlier-round metric publication") } }
        assertEquals(before, proof())
        assertTrue(requireNotNull(db.habitDao().getHabitById(timerHabit.id)).isActive)
    }

    private fun timerReply(input: MaterialSocketServer.Input): MaterialSocketServer.Reply {
        if (input.path == "/api/v2/system/identity") return reply(input)
        assertEquals("POST", input.method)
        if (input.path == "/api/v2/sync/rounds/push") return fixtureRoundSuccessReply(input)
        assertEquals("/api/v2/timers/rounds/commands", input.path)
        val request = json.decodeFromString<RoundTimerCommandBatchRequest>(input.body.toString(Charsets.UTF_8))
        val command = request.commands.single()
        val head = initialChallengeRoundHead(timerHabit.uuid)
        assertEquals(id(4), request.deviceId)
        assertEquals(listOf(ChallengeSourceContext(command.commandId, head)), request.contexts)
        assertEquals(id(20), command.sessionId)
        val ended = when (command.commandId) {
            id(21) -> false
            id(22) -> true
            else -> error("Unexpected timer source")
        }
        assertEquals(if (ended) "stop" else "start", command.commandType)
        assertEquals(if (ended) 2 else 1, command.sequence)
        assertEquals(millis + if (ended) 60_000L else 0L, java.time.Instant.parse(command.occurredAt).toEpochMilli())
        val state = TimerSessionResponse(command.sessionId, timerHabit.uuid, if (ended) "completed" else "running", id(4),
            1, command.sequence, command.sequence + 1, time, command.occurredAt,
            endedAt = command.occurredAt.takeIf { ended }, timezone = "Asia/Shanghai", isCountdown = false,
            targetSeconds = 60, maxDurationSeconds = 180, activeElapsedMs = if (ended) 60_000 else 0,
            completedEventId = command.sessionId.takeIf { ended })
        val births = listOf(ChallengeBirth("timer_session", command.sessionId, head)) +
            if (ended) listOf(ChallengeBirth("activity_event", command.sessionId, head)) else emptyList()
        return withFixtureRoundMetadata(MaterialSocketServer.Reply(json.encodeToString(TimerCommandBatchResponse(listOf(
            TimerCommandResult(command.commandId, command.sessionId, "applied", session = state)), command.occurredAt)).toByteArray()), births)
    }

    @Test fun acknowledgedStopAfterQueueDrainAndColdReopenStillNeedsTheCompleteOriginalReceipt() = runBlocking<Unit> {
        register()
        val (http, server) = channel(::timerReply)
        establishFixtureRounds(http)
        goal(); val source = complete(); val original = view(source)
        val head = initialChallengeRoundHead(timerHabit.uuid)
        assertEquals(head, source.challengeHead)
        val plan = db.syncOutboxDao().getAll().single()
        assertEquals(timerHabit.uuid, plan.entityUuid)
        assertEquals(NextOperationAcceptance.COMMITTED, sender(http).sendAndAcceptOperation(access(), plan.operationId))
        val timers = NextTimerRequestStore(db, tokens, sessions, sender(http))
        assertEquals(2, timers.pushPending(access()))
        assertTrue(db.timeLogDao().getPendingTimerCommands().isEmpty())
        val calls = server.requests.filter { it.method == "POST" }
        assertEquals(listOf("/api/v2/sync/rounds/push", "/api/v2/timers/rounds/commands", "/api/v2/timers/rounds/commands"),
            calls.map { it.path })
        assertArrayEquals(transmission(NEXT_OPERATION, plan.operationId).wireBytes, calls.first().body)
        val receipts = listOf(id(21), id(22)).mapIndexed { index, commandId ->
            val originalCommand = requireNotNull(roundTimerIntent(requireNotNull(db.nextRequestDao().origin(NEXT_TIMER, commandId)).intentJson))
            val wire = transmission(NEXT_TIMER, commandId).wireBytes
            assertArrayEquals(calls[index + 1].body, wire)
            val request = json.decodeFromString<RoundTimerCommandBatchRequest>(wire.toString(Charsets.UTF_8))
            assertEquals(listOf(originalCommand.timer.command), request.commands)
            assertEquals(listOf(originalCommand.context), request.contexts)
            requireNotNull(db.nextRequestDao().acceptance(NEXT_TIMER, commandId))
        }
        val terminal = requireNotNull(json.decodeFromString<TimerCommandResult>(receipts.last().resultJson).session)
        assertEquals("completed", terminal.state); assertEquals(id(20), terminal.completedEventId)
        assertEquals(60_000L, terminal.activeElapsedMs)
        storage.reopen()
        val reopened = view(source)
        assertEquals(setOf(NextChallengeBirthEntity("timer_session", id(20), head.roundUuid),
            NextChallengeBirthEntity("activity_event", id(20), head.roundUuid)), db.nextChallengeDao().births().toSet())
        // successReply's authoritative plan ACK owns updated_at; the local projection stores
        // milliseconds. Every business field and the original completion claim remain exact.
        assertEquals(java.time.Instant.parse("2026-10-06T00:00:01.000123Z").toEpochMilli(), reopened.habit.updatedAt)
        assertEquals(original.habit, reopened.habit.copy(updatedAt = original.habit.updatedAt))
        assertEquals(original.progress, reopened.progress)
        assertEquals(original.claim, reopened.claim)
        assertEquals(reopened, writer().goalDisplay(original.claim))
        val saved = receipts.last()
        val dao = db.nextRequestDao()
        assertEquals(receipts, listOf(id(21), id(22)).map { dao.acceptance(NEXT_TIMER, it) })
        val sql = db.openHelper.writableDatabase
        sql.execSQL("UPDATE next_acceptances SET resultHash='broken' WHERE kind=? AND requestId=? AND resultHash=?",
            arrayOf(NEXT_TIMER, id(22), saved.resultHash))
        assertEquals(saved.copy(resultHash = "broken"), dao.acceptance(NEXT_TIMER, id(22)))
        val before = proof()
        rejected { writer().goalDisplay(original.claim) }
        assertEquals(before, proof())
        sql.execSQL("UPDATE next_acceptances SET resultHash=? WHERE kind=? AND requestId=? AND resultHash='broken'",
            arrayOf(saved.resultHash, NEXT_TIMER, id(22)))
        assertEquals(saved, dao.acceptance(NEXT_TIMER, id(22)))
        assertEquals(reopened, writer().goalDisplay(original.claim))
    }
}
