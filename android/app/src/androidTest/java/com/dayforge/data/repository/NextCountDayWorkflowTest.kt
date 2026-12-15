package com.dayforge.data.repository

import androidx.room.withTransaction
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.dayforge.data.api.dto.*
import com.dayforge.data.local.entity.CompletionEntity
import com.dayforge.data.appearance.MaterialSocketServer
import com.dayforge.domain.model.CountDayPolicy
import java.time.Instant
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Real account preferences, file Room and loopback original-request/receipt boundary. */
@RunWith(AndroidJUnit4::class)
class NextCountDayWorkflowTest : NextCoreRequestFixture() {
    private var roundProfile = false

    private suspend fun <T> writeCountSource(block: suspend () -> T): T =
        if (roundProfile) producer().writeRounds(producer().captureRounds(), block) else producer().write(local(), block)

    private suspend fun startRounds() {
        register()
        val (http, _) = channel()
        establishFixtureRounds(http)
        roundProfile = true
    }

    private suspend fun firstCountAfterReplacement(target: Int?) {
        startRounds()
        writeCountSource { db.habitDao().update(habit.copy(name = "A")) }
        val a = db.syncOutboxDao().getAll().single()
        writeCountSource { db.habitDao().update(habit.copy(name = "B")) }
        val b = db.syncOutboxDao().getAll().last()
        var replyEnabled = true
        val (http, server) = channel { input ->
            if (input.path.endsWith("/identity")) reply(input)
            else if (!replyEnabled) null
            else fixtureRoundSuccessReply(input) { body ->
                if (target != null && wireOrIdentity(input) == a.operationId) JsonObject(body + ("activity" to
                    JsonObject(body.getValue("activity").jsonObject + ("target_value" to JsonPrimitive(target))))) else body
            }
        }
        val core = sender(http)
        assertEquals(NextOperationAcceptance.COMMITTED, core.sendAndAcceptOperation(access(), a.operationId))
        replyEnabled = false; rejected { core.sendOperation(access(), b.operationId) }
        val alias = requireNotNull(db.nextStructuralCausalDao().supersession(b.operationId))
        val frozen = transmission(NEXT_OPERATION, alias.replacementId).wireBytes.copyOf()
        val first = countAt(2); val origin = originalIntent(first); val day = requireNotNull(rule())
        assertNotNull(roundOperationIntent(origin.intentJson))
        assertEquals(alias.replacementId, requireNotNull(countPlanFrontier(origin.intentJson)).actualId)
        assertEquals(b.operationId, day.planPredecessorId); assertEquals(CountDayPolicy(10, false), day.policy)
        assertEquals(NextRequestException.Reason.CAUSAL_PREDECESSOR_PENDING,
            (rejected { core.sendOperation(access(), first.operationId) } as NextRequestException).reason)
        storage.reopen(); assertEquals(day, rule()); assertEquals(origin, originalIntent(first))
        assertArrayEquals(frozen, transmission(NEXT_OPERATION, alias.replacementId).wireBytes)
        replyEnabled = true
        val reopened = sender(http)
        assertEquals(NextOperationAcceptance.COMMITTED, reopened.sendAndAcceptOperation(access(), alias.replacementId))
        if (target == null) assertEquals(NextOperationAcceptance.COMMITTED, reopened.sendAndAcceptOperation(access(), first.operationId))
        else {
            assertEquals(NextRequestException.Reason.COUNT_START_CONFIG_CHANGED,
                (rejected { reopened.sendOperation(access(), first.operationId) } as NextRequestException).reason)
            assertNull(db.nextRequestDao().transmission(NEXT_OPERATION, first.operationId))
        }
        assertEquals(day, rule()); assertEquals(1, count("completions"))
        val current = requireNotNull(db.habitDao().getHabitById(habit.id))
        val history = CountHistoryReader(db, tokens, sessions).read(current, java.time.LocalDate.parse("2026-10-06"))
        assertEquals(CountDayPolicy(10, false), history.todayPolicy); assertEquals(2L, history.todayQuantity)
        assertTrue(server.requests.filter { it.path.endsWith("/push") }.all {
            it.path == "/api/v2/sync/rounds/push" && "count_plan_frontier" !in it.body.toString(Charsets.UTF_8) &&
                Json.parseToJsonElement(it.body.toString(Charsets.UTF_8)).jsonObject["challenge_contract"] == JsonPrimitive(1)
        })
    }
    @Test fun firstCountAfterReplacementPreservesRuleAndSendsOnlyTheRoundContract() = runBlocking<Unit> {
        firstCountAfterReplacement(null)
    }
    @Test fun firstCountKeepsDisplayedRuleAndBlocksDifferentAcceptedTarget() = runBlocking<Unit> {
        firstCountAfterReplacement(8)
    }
    private suspend fun countAt(value: Int = 1, stamp: String = time, zone: String = "Asia/Shanghai"):
        com.dayforge.data.local.entity.SyncOutboxEntity {
        val current = requireNotNull(db.habitDao().getHabitById(habit.id))
        val instant = Instant.parse(stamp)
        val fact = CompletionEntity(habitId = current.id, habitUuid = current.uuid, uuid = UUID.randomUUID().toString(),
            date = instant.atZone(java.time.ZoneId.of(zone)).toLocalDate().atStartOfDay(java.time.ZoneId.of(zone)).toInstant().toEpochMilli(),
            actualCompletedAt = instant.toEpochMilli(), value = value, recordedTimezone = zone)
        writeCountSource {
            NextCountDayStore(db).capture(current, fact)
            db.completionDao().insertForSync(fact)
        }
        return db.syncOutboxDao().getAll().last { it.entityUuid == fact.uuid }
    }
    private suspend fun rule(date: String = "2026-10-06") = db.withTransaction {
        NextCountDayStore(db).read(requireNotNull(db.habitDao().getHabitById(habit.id)), date)
    }
    private fun accepted(input: MaterialSocketServer.Input): MaterialSocketServer.Reply =
        if (input.path.endsWith("/identity")) reply(input) else
            fixtureRoundSuccessReply(input)

    @Test fun originalDaySurvivesGoalIncreaseDecreaseDirectionChangeUndoAllAndColdReopen() = runBlocking<Unit> {
        val first = countAt(6)
        val original = requireNotNull(rule())
        assertEquals(CountDayPolicy(10, false), original.policy)
        for ((target, direction) in listOf(15 to true, 5 to false)) {
            writeCountSource { db.habitDao().update(requireNotNull(db.habitDao().getHabitById(habit.id)).copy(
                targetValue = target, isCountdown = direction)) }
            val row = countAt(1)
            assertEquals(original, rule())
            assertEquals(original.policy.toJson(), Json.parseToJsonElement(originalIntent(row).intentJson).jsonObject
                .getValue("payload").jsonObject["count_policy"])
        }
        writeCountSource { db.completionDao().deleteByHabitId(habit.id) }
        assertTrue(db.completionDao().getByHabitOnce(habit.id).isEmpty())
        assertEquals(original, rule())
        val again = countAt(2)
        val next = countAt(3, stamp = "2026-10-07T00:00:00Z")
        assertEquals(CountDayPolicy(10, false), rule()!!.policy)
        assertEquals(CountDayPolicy(5, false), rule("2026-10-07")!!.policy)
        assertEquals(listOf(2, 3), db.completionDao().getByHabitOnce(habit.id).map { it.value })
        val origins = listOf(first, again, next).map { originalIntent(it) }
        storage.reopen()
        assertEquals(original, rule())
        assertEquals(origins, listOf(first, again, next).map { originalIntent(it) })
    }

    @Test fun firstCountAndFutureEditRequireExactPriorAcksInBothSendEntrypoints() = runBlocking<Unit> {
        startRounds()
        writeCountSource { db.habitDao().update(habit.copy(name = "Before counting")) }
        val before = db.syncOutboxDao().getAll().single()
        val first = countAt(6)
        writeCountSource { db.habitDao().update(requireNotNull(db.habitDao().getHabitById(habit.id)).copy(targetValue = 15)) }
        val after = db.syncOutboxDao().getAll().last()
        val second = countAt(1)
        register()
        val (http, server) = channel(::accepted)
        val core = sender(http)
        for (request in listOf(first, second)) {
            assertEquals(NextRequestException.Reason.CAUSAL_PREDECESSOR_PENDING,
                (rejected { core.sendOperation(access(), request.operationId) } as NextRequestException).reason)
            assertNull(db.nextRequestDao().transmission(NEXT_OPERATION, request.operationId))
        }
        core.sendAndAcceptOperation(access(), before.operationId)
        assertEquals(NextRequestException.Reason.CAUSAL_PREDECESSOR_PENDING,
            (rejected { core.sendAndAcceptOperation(access(), after.operationId) } as NextRequestException).reason)
        assertNull(db.nextRequestDao().transmission(NEXT_OPERATION, after.operationId))
        assertEquals(NextOperationAcceptance.COMMITTED, core.sendAndAcceptOperation(access(), first.operationId))
        core.sendAndAcceptOperation(access(), after.operationId)
        assertEquals(NextOperationAcceptance.COMMITTED, core.sendAndAcceptOperation(access(), second.operationId))
        assertEquals(15, db.habitDao().getHabitById(habit.id)!!.targetValue)
        assertEquals(10, rule()!!.targetValue)
        assertEquals(7, db.completionDao().getByHabitOnce(habit.id).sumOf { it.value })
        assertEquals(4, server.requests.count { it.path.endsWith("/push") })
    }

    @Test fun deliveredUnacceptedFactStillBlocksEditAndColdReplayKeepsOriginalBytes() = runBlocking<Unit> {
        startRounds()
        val first = countAt(3)
        val origin = originalIntent(first)
        writeCountSource { db.habitDao().update(habit.copy(targetValue = 5, isCountdown = true)) }
        val edit = db.syncOutboxDao().getAll().last()
        register()
        val (http, server) = channel(::accepted)
        sender(http).sendOperation(access(), first.operationId)
        val bytes = transmission(NEXT_OPERATION, first.operationId).wireBytes.copyOf()
        storage.reopen()
        assertEquals(NextRequestException.Reason.CAUSAL_PREDECESSOR_PENDING,
            (rejected { sender(http).sendAndAcceptOperation(access(), edit.operationId) } as NextRequestException).reason)
        assertEquals(NextOperationAcceptance.COMMITTED, sender(http).sendAndAcceptOperation(access(), first.operationId))
        assertArrayEquals(bytes, transmission(NEXT_OPERATION, first.operationId).wireBytes)
        assertEquals(origin, originalIntent(first))
        sender(http).sendAndAcceptOperation(access(), edit.operationId)
        assertEquals(CountDayPolicy(10, false), rule()!!.policy)
        assertEquals(2, server.requests.count { it.path.endsWith("/push") && wireOrIdentity(it) == first.operationId })
    }

    @Test fun dayFactOutboxAndOriginalProofRollbackOnCancellationOriginAndLateDayDamage() = runBlocking<Unit> {
        val faults = OnceExistingFixtureFault()
        storage.isolatedBuilder = { context -> buildDiagnosticFaultDatabase(context, faults, storage.queryCallback) }
        storage.reopen()
        assertTrue(db.openHelper.writableDatabase.isOpen)
        fun assertEmpty() {
            for (table in listOf("count_days", "completions", "sync_outbox", "next_request_origins")) {
                assertEquals(table, 0, count(table))
            }
        }
        for (kind in listOf(OnceExistingFixtureFault.Kind.WIDGET_ORIGIN_ABORT,
            OnceExistingFixtureFault.Kind.COUNT_ORIGIN_DAY_UPDATE)) {
            faults.arm(kind, OnceExistingFixtureFault.Targets(activityUuid = habit.uuid))
            faults.requireFailure(rejected { countAt(2) })
            faults.clear()
            assertEmpty()
        }
        val cancellation = CancellationException("cancel before commit")
        try {
            writeCountSource {
                val fact = CompletionEntity(habitId = habit.id, habitUuid = habit.uuid, date = millis, actualCompletedAt = millis,
                    recordedTimezone = "Asia/Shanghai")
                NextCountDayStore(db).capture(habit, fact)
                db.completionDao().insertForSync(fact)
                assertEquals(1, count("count_days")); assertEquals(1, count("completions")); assertEquals(1, count("sync_outbox"))
                throw cancellation
            }
            fail("Cancellation must propagate")
        } catch (caught: CancellationException) { assertTrue(generateSequence<Throwable>(caught) { it.cause }.any { it === cancellation }) }
        storage.reopen()
        assertEmpty()
        val accepted = countAt(2)
        assertEquals(accepted.id, originalIntent(accepted).queueId)
        assertEquals(10, requireNotNull(rule()).targetValue)
        assertEquals(2, db.completionDao().getByHabitOnce(habit.id).single().value)
    }

    @Test fun sameLiteralBusinessDayInDifferentZonesRetainsOneOriginalRule() = runBlocking<Unit> {
        countAt(2, "2026-10-05T16:30:00Z", "Asia/Shanghai")
        writeCountSource { db.habitDao().update(habit.copy(targetValue = 15, isCountdown = true)) }
        countAt(3, "2026-10-06T20:00:00Z", "UTC")
        assertEquals(1, count("count_days")); assertEquals(CountDayPolicy(10, false), rule()!!.policy)
        assertEquals(listOf("2026-10-06", "2026-10-06"), db.completionDao().getByHabitOnce(habit.id).map { it.recordedLocalDate })
        assertEquals(5, db.completionDao().getByHabitOnce(habit.id).sumOf { it.value })
    }

    @Test fun damagedBirthRuleCannotBeReplacedByCurrentConfigurationOrRetargetAnotherAccountDevice() = runBlocking<Unit> {
        countAt(2)
        val original = requireNotNull(rule())
        db.openHelper.writableDatabase.execSQL("UPDATE count_days SET targetValue=11")
        rejected { rule() }
        rejected { countAt(1) }
        assertEquals(1, count("completions")); assertEquals(1, count("sync_outbox"))
        db.openHelper.writableDatabase.execSQL("UPDATE count_days SET targetValue=10")
        assertEquals(original, rule())
        register(id(4))
        val first = db.syncOutboxDao().getAll().single()
        // Registration captured before the first count binds device identity. This day was
        // born before registration, so account context still cannot be replaced on send.
        tokens.saveLoginSession("synthetic-other", "synthetic-refresh", "other", id(90), false)
        tokens.saveServerIdentity(id(2), id(3)); tokens.saveDeviceRegistration(id(4), caps, true, 2)
        val (http, server) = channel(::accepted)
        rejected { sender(http).sendOperation(access(), first.operationId) }
        assertTrue(server.requests.none { it.path.endsWith("/push") })
        assertNull(db.nextRequestDao().transmission(NEXT_OPERATION, first.operationId))
    }

    @Test fun legacyUnknownCountIsNeverAssignedCurrentGoalWhenItsOriginalProofIsAbsent() = runBlocking<Unit> {
        db.withTransaction {
            db.openHelper.writableDatabase.execSQL("UPDATE sync_control SET suppressOutbox=1 WHERE id=1")
            db.completionDao().insertForSync(CompletionEntity(habitId = habit.id, habitUuid = habit.uuid,
                date = millis, actualCompletedAt = millis, value = 6, recordedTimezone = "Asia/Shanghai"))
            db.openHelper.writableDatabase.execSQL("UPDATE sync_control SET suppressOutbox=0 WHERE id=1")
        }
        assertEquals("COUNT_DAY_POLICY_UNKNOWN", rejected { countAt(2) }.message)
        assertEquals(0, count("count_days")); assertEquals(1, count("completions")); assertEquals(0, count("sync_outbox"))
    }

    @Test fun missingDayAfterUndoAllCannotRecaptureEditedRuleFromCurrentConfiguration() = runBlocking<Unit> {
        val first = countAt(6)
        val original = originalIntent(first)
        writeCountSource { db.completionDao().deleteByHabitId(habit.id) }
        writeCountSource { db.habitDao().update(habit.copy(targetValue = 5, isCountdown = true)) }
        val queue = db.syncOutboxDao().getAll()
        val origins = queue.map { originalIntent(it) }
        db.openHelper.writableDatabase.execSQL("DELETE FROM count_days")
        storage.reopen()
        assertEquals("COUNT_DAY_INVALID", rejected { countAt(2) }.message)
        assertEquals(0, count("count_days")); assertEquals(0, count("completions"))
        assertEquals(queue, db.syncOutboxDao().getAll())
        assertEquals(origins, queue.map { originalIntent(it) })
        assertEquals(original, originalIntent(first))
        assertNull(db.nextRequestDao().transmission(NEXT_OPERATION, first.operationId))
        countAt(2, stamp = "2026-10-07T00:00:00Z")
        assertEquals(CountDayPolicy(5, true), rule("2026-10-07")!!.policy)
        assertNull(rule())
        assertEquals(original, originalIntent(first))
    }

    @Test fun lateReceiptAndQueueTriggersCannotCommitAChangedOrMissingDayRule() = runBlocking<Unit> {
        val faults = OnceExistingFixtureFault()
        storage.isolatedBuilder = { context -> buildDiagnosticFaultDatabase(context, faults, storage.queryCallback) }
        storage.reopen()
        startRounds()
        val first = countAt(3)
        val day = requireNotNull(rule())
        val origin = originalIntent(first)
        register(); val (http, _) = channel(::accepted)
        val delivery = requireNotNull(sender(http).sendOperation(access(), first.operationId))
        val wire = transmission(NEXT_OPERATION, first.operationId).wireBytes.copyOf()
        val target = OnceExistingFixtureFault.Targets(requestId = first.operationId, queueId = first.id,
            eventUuid = first.entityUuid, habitId = habit.id, activityUuid = habit.uuid)
        for (kind in listOf(OnceExistingFixtureFault.Kind.RECEIPT_COUNT_DAY_UPDATE,
            OnceExistingFixtureFault.Kind.QUEUE_COUNT_DAY_DIRECTION, OnceExistingFixtureFault.Kind.RECEIPT_COUNT_DAY_DELETE)) {
            faults.arm(kind, target)
            faults.requireFailure(rejected { sender(http).acceptOperation(delivery) })
            faults.clear()
            storage.reopen()
            assertEquals(day, rule()); assertEquals(origin, originalIntent(first))
            assertEquals(first, db.syncOutboxDao().getById(first.id))
            assertNull(db.nextRequestDao().acceptance(NEXT_OPERATION, first.operationId))
            assertNull(db.syncOutboxDao().getState("activity_event", first.entityUuid))
            assertArrayEquals(wire, transmission(NEXT_OPERATION, first.operationId).wireBytes)
        }
        assertEquals(NextOperationAcceptance.COMMITTED, sender(http).acceptOperation(delivery))
        assertEquals(day, rule()); assertNull(db.syncOutboxDao().getById(first.id))
        assertEquals(NextOperationAcceptance.REPLAYED, sender(http).sendAndAcceptOperation(access(), first.operationId))
    }
}
