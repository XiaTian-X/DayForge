package com.dayforge.data.repository

import androidx.room.withTransaction
import com.dayforge.data.api.NextSyncHttp
import com.dayforge.data.api.decodeFrozenSyncRequest
import com.dayforge.data.api.dto.NextSyncOperationResult
import com.dayforge.data.api.dto.ChallengeBirth
import com.dayforge.data.api.dto.RoundSyncPushRequest
import com.dayforge.data.api.dto.RoundSyncPushResponse
import com.dayforge.data.api.dto.validateRoundResultBinding
import com.dayforge.data.api.dto.NextSyncPushResponse
import com.dayforge.data.api.encodeSyncRequest
import com.dayforge.data.appearance.MaterialSocketServer
import com.dayforge.data.local.CountTrustSchema
import com.dayforge.data.local.entity.*
import com.dayforge.data.local.toDisplayMillis
import com.dayforge.domain.model.CountDayPolicy
import com.dayforge.domain.model.initialChallengeRoundHead
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.*

/** The small summary case sends every historical event over loopback. Other cases construct
 * historical terminal envelopes outside the measured foreground command. Every fact,
 * origin and day comes from the original producer; every constructed acceptance is checked by
 * the original request validator and complete original history reader before qualification.
 * This helper never issues a trusted root or grants a SQL capability.
 */
internal class CountTrustProductionCostSeed(private val fixture: NextCoreRequestFixture) {
    data class Seed(val history: Int, val habits: List<HabitEntity>, val today: LocalDate,
        val zone: ZoneId, val http: NextSyncHttp, val facts: List<CompletionEntity>)
    private data class Entry(val fact: CompletionEntity, val queue: SyncOutboxEntity,
        val origin: NextRequestOriginEntity, val sourceHash: String, val originHash: String,
        val day: CountDayEntity)

    suspend fun create(history: Int, sendHistory: Boolean = false): Seed = with(fixture) {
        require(history in setOf(8, 80, 730) && (!sendHistory || history == 8))
        register()
        val zone = ZoneId.systemDefault(); val today = LocalDate.now(zone)
        val born = today.minusDays(history / 2L + 1).atStartOfDay(zone).toInstant()
        val first = habit.copy(name = "Household A", targetValue = 3, isCountdown = false,
            createdAt = born.toEpochMilli(), updatedAt = born.toEpochMilli(),
            planMetadata = requireNotNull(habit.planMetadata).copy(creationTimestamp = born.toString(), timezone = zone.id))
        val second = first.copy(id = 0, uuid = id(4801), name = "Household B", targetValue = 7)
        db.withTransaction {
            val sql = db.openHelper.writableDatabase
            sql.execSQL("UPDATE sync_control SET suppressOutbox=1 WHERE id=1")
            db.habitDao().delete(timerHabit)
            db.habitDao().update(first)
            db.habitDao().insert(second)
            sql.execSQL("UPDATE sync_control SET suppressOutbox=0 WHERE id=1")
        }
        // The first authoritative snapshot owns both the link and its shadow. Bootstrap
        // must still reject a pre-existing local link with neither a shadow nor an ACK.
        val link = HabitMetricLinkEntity(habitId = first.id, habitUuid = first.uuid,
            metricId = metric.id, metricUuid = metric.uuid, promptOnComplete = true,
            uuid = id(9800), createdAt = millis, updatedAt = millis)
        assertNull(db.habitMetricLinkDao().getLinkByUuid(link.uuid))
        assertNull(db.syncOutboxDao().getState("activity_metric_link", link.uuid))
        fun received(entity: JsonObject): JsonObject {
            val now = JsonPrimitive(Instant.ofEpochMilli(System.currentTimeMillis()).toString())
            return JsonObject(entity + mapOf("created_at" to now, "updated_at" to now, "received_at" to now))
        }
        val (http, server) = channel { fixtureRoundSuccessReply(it, edit = ::received) }
        val baseline = establishFixtureRounds(http, links = listOf(link), planTime = born.toString())
        val rows = listOf(first, second).map { requireNotNull(db.habitDao().getHabitByUuid(it.uuid)) }
        assertEquals(rows.map { initialChallengeRoundHead(it.uuid) }.toSet(), baseline.checkpoints.map { it.head }.toSet())
        assertTrue(baseline.births.isEmpty())
        val structural = listOf("plan_node", "metric", "activity_metric_link").flatMap { db.syncOutboxDao().getStatesForType(it) }
        assertEquals(4, structural.size)
        val restored = requireNotNull(db.habitMetricLinkDao().getLinkByUuid(link.uuid))
        assertTrue(restored.id > 0L)
        assertEquals(link.copy(id = restored.id), restored)
        val linkShadow = structural.single { it.entityType == "activity_metric_link" && it.entityUuid == link.uuid }
        assertEquals(1L, linkShadow.revision)
        assertFalse(linkShadow.deleted)
        assertEquals(syncPayloadHash(requireNotNull(linkShadow.payloadJson)), linkShadow.payloadHash)
        habit = rows.first()
        preferences.setNeverAskAgain(local(), habit.uuid, false)
        assertEquals(0, count("sync_outbox")); assertEquals(0, count("completions"))
        val core = requireNotNull(tokens.localCoreWriteAccess())
        val registered = access()
        val producer = producer()
        suspend fun verifyHistory(facts: List<CompletionEntity>) {
            val dates = (1..history / 2).map { today.minusDays(it.toLong()).toString() }
            assertEquals(history, facts.size)
            for (row in rows) {
                assertEquals(born.toEpochMilli(), row.createdAt)
                val owned = facts.filter { it.habitId == row.id }
                assertEquals(dates, owned.map { it.recordedLocalDate })
                assertTrue(owned.all { it.habitUuid == row.uuid && it.recordedTimezone == zone.id && it.value == 1 })
            }
            for (table in listOf("completions", "count_days", "next_request_origins", "next_transmissions", "next_acceptances", "next_challenge_births"))
                assertEquals(table, history, count(table))
            val shadows = db.syncOutboxDao().getStatesForType("activity_event")
            assertEquals(history, shadows.size)
            assertEquals(facts.map { it.uuid }.toSet(), shadows.map { it.entityUuid }.toSet())
            assertEquals(history + structural.size, count("sync_entity_state"))
            structural.forEach { assertEquals(it, db.syncOutboxDao().getState(it.entityType, it.entityUuid)) }
            // The measured foreground action must be the first command issued in this dataset.
            for (table in listOf("count_command_intents", "count_command_status", "count_command_results"))
                assertEquals(table, 0, count(table))
            assertEquals(0, count("sync_outbox"))
            require(tokens.localCoreWriteAccess() == core && tokens.isCurrentSyncAuthority(registered))
            require(LocalDate.now(zone) == today && ZoneId.systemDefault() == zone)
        }
        suspend fun insert(index: Int): CompletionEntity {
            currentCoroutineContext().ensureActive()
            require(LocalDate.now(zone) == today && ZoneId.systemDefault() == zone)
            val row = rows[index % 2]; val day = today.minusDays(index / 2L + 1)
            val at = day.atTime(12, 0).atZone(zone).toInstant()
            val fact = CompletionEntity(habitId = row.id, habitUuid = row.uuid,
                date = day.toDisplayMillis(zone), value = 1, actualCompletedAt = at.toEpochMilli(),
                createdAt = at.toEpochMilli(), recordedTimezone = zone.id, recordedLocalDate = day.toString())
            NextCountDayStore(db).capture(row, fact)
            return fact.copy(id = db.completionDao().insertForSync(fact))
        }
        if (sendHistory) {
            val original = sender(http)
            val facts = List(history) { index ->
                val fact = producer.writeRounds(producer.captureRounds()) { insert(index) }
                val queue = db.syncOutboxDao().getAll().single()
                assertEquals(fact.uuid, queue.entityUuid)
                val origin = originalIntent(queue)
                assertEquals(NextRequestSql.sourceHash(queue), origin.sourceHash)
                val source = requireNotNull(roundOperationIntent(origin.intentJson))
                assertEquals(initialChallengeRoundHead(requireNotNull(fact.habitUuid)), source.context.head)
                val delivered = requireNotNull(original.sendOperation(registered, queue.operationId))
                assertEquals(NextOperationAcceptance.COMMITTED, original.acceptOperation(delivered))
                db.withTransaction {
                    original.requireAcceptedCountInTransaction(registered, queue.operationId)
                    assertEquals(origin, originalIntent(queue))
                }
                requireNotNull(db.completionDao().getCompletionByUuid(fact.uuid)).also { actual ->
                    assertEquals(fact.copy(createdAt = actual.createdAt), actual)
                }
            }
            assertEquals(history, server.requests.count { it.path == "/api/v2/sync/rounds/push" })
            sessions.exclusive { db.withTransaction { verifyHistory(facts) } }
            return@with Seed(history, rows, today, zone, http, facts)
        }
        val produced = producer.writeRounds(producer.captureRounds()) { List(history) { insert(it) } }
        val acceptedFacts = sessions.exclusive {
            require(tokens.localCoreWriteAccess() == core && tokens.isCurrentSyncAuthority(registered))
            db.withTransaction {
                val sql = db.openHelper.writableDatabase
                val native = CountTrustRows(sql)
                val mutable = setOf("completions", "sync_outbox", "next_transmissions", "next_acceptances", "sync_entity_state",
                    "next_challenge_births", "next_challenge_state")
                val unchanged = (CountTrustSchema.BUSINESS_TABLES - mutable).associateWith { table -> native.read(table).map { it.value } }
                val entries = produced.map { fact ->
                    val queue = db.syncOutboxDao().getEntityIntents("completion", fact.uuid).single()
                    val origin = requireNotNull(originalIntent(queue))
                    val sourceHash = requireNotNull(NextRequestSql.rowHash(db, "sync_outbox", "id=?", arrayOf(queue.id)))
                    assertEquals(sourceHash, NextRequestSql.sourceHash(queue)); assertEquals(sourceHash, origin.sourceHash)
                    assertEquals(core.session.authentication.userId, origin.accountId)
                    assertEquals(5, origin.protocol); assertEquals(queue.id, origin.queueId)
                    val day = requireNotNull(NextCountDayStore(db).read(rows.single { it.id == fact.habitId }, fact.recordedLocalDate))
                    assertEquals(origin.requestId, day.originRequestId)
                    Entry(fact, queue, origin, sourceHash, requireNotNull(NextRequestSql.rowHash(db,
                        "next_request_origins", "kind=? AND requestId=?", arrayOf(NEXT_OPERATION, origin.requestId))), day)
                }
                val births = produced.map { fact -> ChallengeBirth("activity_event", fact.uuid,
                    initialChallengeRoundHead(requireNotNull(fact.habitUuid))) }
                val mapped = entries.zip(births).map { (entry, birth) ->
                    currentCoroutineContext().ensureActive()
                    val operation = decodeNextOperationIntent(entry.origin.intentJson)
                    val source = requireNotNull(roundOperationIntent(entry.origin.intentJson))
                    assertEquals(birth.head, source.context.head); assertNull(countPlanFrontier(entry.origin.intentJson))
                    assertEquals("activity_event", operation.entityType); assertEquals("upsert", operation.action)
                    val device = requireNotNull(registered.deviceId)
                    val request = RoundSyncPushRequest(1, device, listOf(operation), listOf(source.context))
                    val wire = encodeSyncRequest(RoundSyncPushRequest.serializer(), request)
                    assertEquals(operation, validateNextOperationEnvelope(entry.origin.intentJson, wire, device))
                    db.nextRequestDao().insertTransmission(NextTransmissionEntity(NEXT_OPERATION, entry.origin.requestId,
                        entry.queue.id, 5, entry.origin.accountId, requireNotNull(registered.session.serverInstanceId),
                        requireNotNull(registered.session.syncEpoch), device, nextRequestHash(wire), wire))
                    val response = decodeFrozenSyncRequest(successReply(MaterialSocketServer.Input("POST",
                        "/api/v2/sync/rounds/push", emptyMap(), wire), edit = ::received).bytes, NextSyncPushResponse.serializer())
                    val result = response.results.single()
                    assertEquals("applied", result.status)
                    validateRoundResultBinding(request, RoundSyncPushResponse(listOf(result), 1, baseline.checkpoints, listOf(birth)))
                    val change = NextOrdinaryResultMapper.validate(operation, result, device)
                    val owner = rows.single { it.uuid == entry.fact.habitUuid }
                    val actual = NextCommonFactMapper.completion(change, owner, entry.fact)
                    assertEquals(entry.fact.copy(createdAt = actual.createdAt), actual)
                    val shadow = SyncEntityStateEntity(change.entityType, change.entityUuid, change.revision,
                        payloadJson = change.payload.toString(), payloadHash = syncPayloadHash(change.payload.toString()))
                    NextRequestSql.requireOutboxEnabled(sql)
                    sql.execSQL("UPDATE sync_control SET suppressOutbox=1 WHERE id=1")
                    assertEquals(actual.id, db.completionDao().upsert(actual)); db.syncOutboxDao().upsertState(shadow)
                    sql.execSQL("UPDATE sync_control SET suppressOutbox=0 WHERE id=1")
                    val sentHash = requireNotNull(NextRequestSql.rowHash(db, "next_transmissions", "kind=? AND requestId=?",
                        arrayOf(NEXT_OPERATION, entry.origin.requestId)))
                    val bytes = encodeSyncRequest(NextSyncOperationResult.serializer(), result)
                    decodeFrozenSyncRequest(bytes, NextSyncOperationResult.serializer())
                    db.nextRequestDao().insertAcceptance(NextAcceptanceEntity(NEXT_OPERATION, entry.origin.requestId,
                        entry.originHash, sentHash, nextRequestHash(bytes), bytes.toString(Charsets.UTF_8)))
                    assertEquals(entry.sourceHash, NextRequestSql.rowHash(db, "sync_outbox", "id=?", arrayOf(entry.queue.id)))
                    db.syncOutboxDao().deleteById(entry.queue.id)
                    actual
                }
                // Merge all independently bound births in this same history transaction.
                val metadata = baseline.copy(checkpoints = baseline.checkpoints.sortedBy { it.head.activityUuid },
                    births = births.sortedBy { it.entityUuid })
                assertEquals(metadata, NextChallengeStore(db).acknowledgeInTransaction(registered, metadata))
                val original = sender(http)
                for (entry in entries) {
                    currentCoroutineContext().ensureActive()
                    original.requireAcceptedCountInTransaction(registered, entry.origin.requestId)
                    assertEquals(entry.origin, db.nextRequestDao().origin(NEXT_OPERATION, entry.origin.requestId))
                    assertEquals(entry.day, NextCountDayStore(db).read(rows.single { it.id == entry.fact.habitId }, entry.fact.recordedLocalDate))
                }
                val reader = RecurringCompletionEvidenceReader(db, tokens, sessions)
                for (row in rows) {
                    val evidence = reader.readInTransaction(row, today)
                    val expected = mapped.filter { it.habitId == row.id }
                    assertEquals(expected.toSet(), evidence.completions.toSet())
                    assertEquals(expected.map { LocalDate.parse(it.recordedLocalDate) }.associateWith {
                        CountDayPolicy(row.targetValue, false) }, evidence.policies)
                    assertTrue(evidence.unknownDates.isEmpty())
                    assertEquals(initialChallengeRoundHead(row.uuid), evidence.roundHead)
                }
                assertEquals(unchanged, unchanged.keys.associateWith { table -> native.read(table).map { it.value } })
                verifyHistory(mapped)
                mapped to metadata
            }
        }
        fixtureRoundMetadata = acceptedFacts.second
        require(LocalDate.now(zone) == today && ZoneId.systemDefault() == zone)
        Seed(history, rows, today, zone, http, acceptedFacts.first)
    }
}
