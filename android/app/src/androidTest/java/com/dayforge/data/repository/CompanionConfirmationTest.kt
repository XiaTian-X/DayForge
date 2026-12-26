package com.dayforge.data.repository

import androidx.room.withTransaction
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.dayforge.data.api.encodeSyncRequest
import com.dayforge.data.api.dto.RoundSyncPushRequest
import com.dayforge.data.local.entity.CompletionEntity
import com.dayforge.data.local.entity.HabitEntity
import com.dayforge.data.local.entity.SyncOutboxEntity
import com.dayforge.data.local.entity.TimerCommandEntity
import com.dayforge.data.model.FailMode
import com.dayforge.data.model.HabitType
import com.dayforge.domain.model.initialChallengeRoundHead
import com.dayforge.domain.service.DurationDayAllocator
import java.io.IOException
import java.time.LocalDate
import java.time.ZoneId
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** No character or UI callback participates. Exercise the real structural origin boundary. */
@RunWith(AndroidJUnit4::class)
class CompanionConfirmationTest : NextObjectEditorFixture() {
    private val marker = "companion_confirmation"

    private suspend fun initialize(type: HabitType = HabitType.CHECK_IN, mode: FailMode = FailMode.LOOSE) {
        habit = habit.copy(habitType = type, targetValue = if (type == HabitType.COUNTING) 8 else 1,
            targetCycles = 1, failMode = mode)
        timerHabit = timerHabit.copy(targetCycles = 1)
        db.withTransaction {
            val sql = db.openHelper.writableDatabase
            sql.execSQL("UPDATE sync_control SET suppressOutbox=1 WHERE id=1")
            db.habitDao().update(habit)
            db.habitDao().update(timerHabit)
            sql.execSQL("UPDATE sync_control SET suppressOutbox=0 WHERE id=1")
        }
        startFixtureRounds()
    }

    private fun reader() = WidgetFactReader(db, tokens, sessions, preferences, CountHistoryReader(db, tokens, sessions))
    private suspend fun read() = reader().read(requireNotNull(db.habitDao().getVisibleHabitById(habit.id)))
    private suspend fun plans(row: HabitEntity) = db.syncOutboxDao().getAll()
        .filter { it.entityUuid == row.uuid && it.recordType == "habit" }.sortedBy { it.id }

    private suspend fun confirmed(row: SyncOutboxEntity, original: HabitEntity): NextRoundOperationIntent {
        val raw = originalIntent(row)
        val typed = requireNotNull(roundOperationIntent(raw.intentJson))
        val proof = requireNotNull(typed.confirmation)
        val restored = NextStructureMapper.confirmedPlan(typed)
        assertTrue(restored.isActive)
        assertFalse(requireNotNull(db.habitDao().getHabitById(original.id)).isActive)
        assertEquals(NextStructureMapper.writePlan(original), NextStructureMapper.writePlan(restored))
        assertEquals(original.uuid, typed.operation.entityUuid)
        assertEquals(initialChallengeRoundHead(original.uuid), typed.context.head)
        assertEquals(1, proof.days)
        assertEquals(ZoneId.systemDefault().id, proof.zoneId)
        assertEquals(typed, roundOperationIntent(encodeSyncRequest(NextRoundOperationIntent.serializer(), typed).decodeToString()))
        val wire = encodeSyncRequest(RoundSyncPushRequest.serializer(), RoundSyncPushRequest(
            1, typed.capturedDeviceId, listOf(typed.operation), listOf(typed.context)))
        assertFalse(marker in wire.decodeToString())
        assertEquals(typed.operation, validateNextOperationEnvelope(raw.intentJson, wire, typed.capturedDeviceId))
        val album = CompanionAlbumRepository(db, tokens, sessions).read(access().session)
        assertFalse(album.incomplete)
        val record = album.entries.single()
        assertEquals(typed.context.head, record.head)
        assertTrue(record.qualified)
        assertEquals(proof.days, record.days)
        assertEquals(original.name, record.title)
        return typed
    }

    @Test fun checkConfirmationSurvivesLostResponseAndColdRetryWithoutChangingTheWire() = runBlocking<Unit> {
        initialize()
        val repo = creatingHabits()
        val captured = repo.prepareCompletion(habit.id)
        repo.logCompletion(app, habit.id, authority = captured.edit.authority, expectedHabitUuid = habit.uuid)
        val view = repo.readCompletionAfter(captured, true).followUp
        assertTrue(plans(habit).isEmpty())
        repo.applyCompletionGoal(app, view, true)
        val plan = plans(habit).single()
        val saved = originalIntent(plan)
        val typed = confirmed(plan, habit)
        assertEquals(view.claim.date, typed.confirmation!!.date)
        rejected { repo.applyCompletionGoal(app, view, true) }
        assertEquals(listOf(plan), plans(habit))
        var dropped = false
        val (http, server) = channel { input ->
            if (wireOrIdentity(input) == plan.operationId && !dropped) {
                dropped = true
                null
            } else fixtureRoundSuccessReply(input)
        }
        val fact = db.syncOutboxDao().getAll().single { it.recordType == "completion" }
        val store = sender(http)
        assertEquals(NextOperationAcceptance.COMMITTED, store.sendAndAcceptOperation(access(), fact.operationId))
        assertTrue(rejected { store.sendAndAcceptOperation(access(), plan.operationId) } is IOException)
        val bytes = transmission(NEXT_OPERATION, plan.operationId).wireBytes.copyOf()
        assertFalse(marker in bytes.decodeToString())
        storage.reopen()
        assertEquals(saved, originalIntent(plan))
        assertEquals(NextOperationAcceptance.COMMITTED, sender(http).sendAndAcceptOperation(access(), plan.operationId))
        val packets = server.requests.filter { it.path.endsWith("/push") && wireOrIdentity(it) == plan.operationId }
        assertEquals(2, packets.size)
        packets.forEach { assertArrayEquals(bytes, it.body) }
        assertEquals(NextOperationAcceptance.REPLAYED, sender(http).sendAndAcceptOperation(access(), plan.operationId))
        assertEquals(saved, originalIntent(plan))
        assertEquals(typed, confirmed(plan, habit))
        assertTrue(db.syncOutboxDao().getAll().isEmpty())
    }

    @Test fun widgetUsesFrozenCountDaysAndRebasedArchiveKeepsOnlyOriginalConfirmation() = runBlocking<Unit> {
        initialize(HabitType.COUNTING, FailMode.STRICT)
        val repo = creatingHabits()
        repo.logCompletion(app, habit.id, 8)
        repo.logCompletion(app, habit.id)
        val first = read()
        assertEquals(9L, first.count!!.todayQuantity)
        assertEquals(1, first.targetProgress)
        repo.applyWidgetGoal(app, first.claim, false)
        val continued = read()
        assertEquals(FailMode.LOOSE, continued.habit.failMode)
        val previous = plans(habit).single()
        val before = originalIntent(previous)
        assertFalse(marker in before.intentJson)
        assertArrayEquals(before.intentJson.toByteArray(), encodeSyncRequest(NextRoundOperationIntent.serializer(),
            requireNotNull(roundOperationIntent(before.intentJson))))
        repo.applyWidgetGoal(app, continued.claim, true)
        val plan = plans(habit).last()
        val saved = originalIntent(plan)
        val typed = confirmed(plan, continued.habit)
        assertEquals(continued.claim.date, typed.confirmation!!.date)
        val (http, _) = channel { fixtureRoundSuccessReply(it) }
        val store = sender(http)
        val queued = db.syncOutboxDao().getAll().sortedBy { it.id }
        assertEquals(4, queued.size)
        for (row in queued) {
            assertEquals(NextOperationAcceptance.COMMITTED, store.sendAndAcceptOperation(access(), row.operationId))
        }
        val replacement = requireNotNull(db.nextStructuralCausalDao().supersession(plan.operationId))
        val next = requireNotNull(db.nextRequestDao().origin(NEXT_OPERATION, replacement.replacementId))
        assertFalse(marker in next.intentJson)
        assertNull(requireNotNull(roundOperationIntent(next.intentJson)).confirmation)
        assertEquals(saved, originalIntent(plan))
        assertEquals(NextOperationAcceptance.REPLAYED, sender(http).sendAndAcceptOperation(access(), plan.operationId))
        assertEquals(typed, confirmed(plan, continued.habit))
    }

    @Test fun regularArchiveNeverGrantsAndThePrivateMarkerHasStrictShape() = runBlocking<Unit> {
        initialize()
        val repo = creatingHabits()
        repo.updateIsActive(habit.id, false, app)
        val old = originalIntent(plans(habit).single())
        val plain = requireNotNull(roundOperationIntent(old.intentJson))
        assertNull(plain.confirmation)
        assertFalse(marker in old.intentJson)
        assertArrayEquals(old.intentJson.toByteArray(), encodeSyncRequest(NextRoundOperationIntent.serializer(), plain))
        val fields = Json.parseToJsonElement(old.intentJson).jsonObject
        val valid = buildJsonObject {
            put("days", 1)
            put("date", "2026-12-19")
            put("zone_id", "Asia/Shanghai")
        }
        val bad = listOf(JsonNull, JsonPrimitive(true), JsonObject(valid + ("days" to JsonPrimitive("1"))),
            JsonObject(valid + ("days" to JsonPrimitive(0))), JsonObject(valid + ("extra" to JsonNull)),
            JsonObject(valid + ("date" to JsonPrimitive("2026-02-30"))),
            JsonObject(valid + ("zone_id" to JsonPrimitive("not/a_zone"))))
        for (value in bad) rejected { roundOperationIntent(JsonObject(fields + (marker to value)).toString()) }
        val active = plain.operation.copy(payload = NextStructureMapper.writePlan(habit))
        rejected { plain.copy(operation = active, confirmation = CompanionConfirmation(1, "2026-12-19", "Asia/Shanghai")) }
        assertEquals(old, originalIntent(plans(habit).single()))
    }

    @Test fun missingStrictDaysCannotBeTurnedIntoAConfirmationByArchiving() = runBlocking<Unit> {
        initialize(mode = FailMode.STRICT)
        val past = LocalDate.now().minusDays(3)
        val at = past.atTime(12, 0).atZone(ZoneId.of("Etc/UTC")).toInstant().toEpochMilli()
        writeFixtureSource {
            db.completionDao().insert(CompletionEntity(habitId = habit.id, habitUuid = habit.uuid,
                uuid = id(410), value = 1, date = past.atStartOfDay(ZoneId.of("Etc/UTC")).toInstant().toEpochMilli(),
                actualCompletedAt = at, recordedTimezone = "Etc/UTC",
                recordedLocalDate = past.toString()))
        }
        val view = read()
        assertTrue(view.hasFailed)
        assertEquals(1, view.targetProgress)
        creatingHabits().applyWidgetGoal(app, view.claim, true)
        val plan = originalIntent(plans(habit).single())
        assertFalse(marker in plan.intentJson)
        assertNull(requireNotNull(roundOperationIntent(plan.intentJson)).confirmation)
    }

    @Test fun timerGoalUsesCommittedAllocationsAndTheOriginalStopDecision() = timerGoal(true)
    @Test fun timerGoalWithoutStopDialogUsesTheSameAuthenticatedHistory() = timerGoal(false)

    private fun timerGoal(throughStop: Boolean) = runBlocking<Unit> {
        initialize()
        val writer = NextTimerWriter(db, tokens, sessions)
        val repo = HabitRepository(db.habitDao(), db.completionDao(), db.timeLogDao(), db,
            nextObjectEditor = editor, timerWriter = writer)
        start()
        val source = requireNotNull(writer.capture(timerHabit.id))
        val log = requireNotNull(db.timeLogDao().getActiveTimeLog())
        writer.write(timerHabit.id, source) {
            db.timeLogDao().finishTimerAndQueue(log.id, millis + 60_000, 60, 0, 3, 60_000,
                TimerCommandEntity(commandId = id(22), sessionUuid = log.uuid, sequence = 2, commandType = "stop",
                    occurredAt = millis + 60_000, expectedControlGeneration = 1, activeElapsedMillis = 60_000), false)
            db.timeLogDao().replaceDayAllocations(log.uuid,
                DurationDayAllocator.allocate(log.uuid, timerHabit.id, "Asia/Shanghai", db.timeLogDao().getTimerSegments(log.uuid), 60_000))
        }
        val claim = TimerCompletionFollowUpClaim.displayed(timerHabit, source)
        val before = db.timeLogDao().getDayAllocations(log.uuid)
        assertEquals(60_000L, before.sumOf { it.durationMillis })
        assertTrue(plans(timerHabit).isEmpty())
        repo.applyTimerGoal(app, claim, true, log.uuid.takeIf { throughStop })
        confirmed(plans(timerHabit).single(), timerHabit)
        assertEquals(before, db.timeLogDao().getDayAllocations(log.uuid))
        assertNull(db.timeLogDao().getActiveTimeLog())
        if (throughStop) assertEquals("resolved", requireNotNull(db.timerMetricStopDao().get(log.uuid)).goalStage)
    }
}
