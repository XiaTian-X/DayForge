package com.dayforge.data.repository

import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.dayforge.data.local.entity.HabitEntity
import java.util.UUID
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Conflict expectations come from the sync contract, with actual merger and disk state. */
@RunWith(AndroidJUnit4::class)
class SyncConflictDurabilityTest : SyncPersistenceFixture() {
    private val fault = SyncConflictNativeFault()
    override val nativeFactory: SupportSQLiteOpenHelper.Factory get() = fault
    private fun goal(title: String) = buildJsonObject { put("node_kind", "goal"); put("title", title) }
    private val canonical = goal("Server title")
    private val base = goal("Base title")
    private lateinit var sentId: String

    private suspend fun prepareConflict(): HabitEntity {
        val uuid = UUID.randomUUID().toString()
        merger.apply(listOf(com.dayforge.data.api.dto.SyncV2Change(1, "plan_node", uuid, "upsert",
            1, base, "2026-09-20T00:00:00Z")))
        val habit = requireNotNull(database.habitDao().getHabitByUuid(uuid))
        database.habitDao().update(habit.copy(name = "Sent snapshot"))
        val sent = database.syncOutboxDao().getAll().single()
        sentId = sent.operationId
        database.syncOutboxDao().markPrepared(sent.id, uuid, sent.action, goal("Sent snapshot").toString(),
            1, base.toString(), 1)
        database.habitDao().update(habit.copy(name = "Newest local edit"))
        return habit
    }

    private suspend fun recordHistoricalConflict(habit: HabitEntity, tombstone: Boolean = false) {
        val sent = database.syncOutboxDao().getAll().first()
        val latest = requireNotNull(database.habitDao().getHabitByUuid(habit.uuid))
        val server = if (tombstone) JsonObject(canonical +
            ("deleted_at" to JsonPrimitive("2026-09-20T00:00:00Z"))) else canonical
        merger.preserveConflictAtomically(sent.recordType, sent.entityUuid, sent.operationId,
            sent.action, sent.referenceUuid, sent.baseRevision, "plan_node", sent.wireEntityUuid,
            2, base, goal(latest.name), server, listOf("title"), "overlapping_fields", "REVISION_CONFLICT", "title changed")
    }

    private suspend fun preserveConflict(tombstone: Boolean = false): HabitEntity {
        val habit = prepareConflict()
        recordHistoricalConflict(habit, tombstone)
        reopen()
        return habit
    }

    private fun resolution(id: Long): Pair<String, String?> = database.openHelper.readableDatabase
        .query("SELECT status, resolution, resolvedAt FROM sync_conflicts WHERE id = ?", arrayOf(id)).use {
            assertTrue(it.moveToFirst())
            if (it.getString(0) == "resolved") assertTrue(it.getLong(2) > 0)
            it.getString(0) to if (it.isNull(1)) null else it.getString(1)
        }

    private suspend fun rejectGoal(): HabitEntity {
        val habit = insertGoal("Rejected local goal")
        val sent = database.syncOutboxDao().getAll().single()
        database.syncOutboxDao().markPrepared(sent.id, habit.uuid, sent.action, goal(habit.name).toString(), null, null, 1)
        database.syncOutboxDao().markDeadLetter(sent.id, "INVALID_PAYLOAD", "INVALID_PAYLOAD: invalid goal", 2)
        reopen()
        return habit
    }

    @Test fun historical_conflict_keeps_newest_intent_base_and_server_versions_across_reopen() = runBlocking {
        val habit = preserveConflict()
        val conflict = database.syncConflictDao().getUnresolved().single()
        assertEquals("Newest local edit", json.parseToJsonElement(conflict.localPayloadJson).jsonObject.getValue("title").jsonPrimitive.content)
        assertEquals("Base title", json.parseToJsonElement(conflict.basePayloadJson!!).jsonObject.getValue("title").jsonPrimitive.content)
        assertEquals(canonical, json.parseToJsonElement(conflict.serverPayloadJson))
        assertEquals(sentId, conflict.operationId)
        assertEquals(habit.uuid, conflict.localEntityUuid)
        assertEquals(habit.uuid, conflict.wireEntityUuid)
        assertEquals("habit", conflict.recordType)
        assertEquals("plan_node", conflict.entityType)
        assertEquals("upsert", conflict.action)
        // The actual habits trigger carries its type for later delete ordering.
        assertEquals("GOAL", conflict.referenceUuid)
        assertEquals(1L, conflict.baseRevision)
        assertEquals(2L, conflict.serverRevision)
        assertEquals("[\"title\"]", conflict.conflictingFieldsJson)
        assertEquals("overlapping_fields", conflict.conflictKind)
        assertEquals("REVISION_CONFLICT", conflict.errorCode)
        assertEquals("title changed", conflict.message)
        assertEquals("Server title", database.habitDao().getHabitByUuid(habit.uuid)!!.name)
        assertEquals(0L, tokens.syncCursor.first())
        assertEquals(0, database.syncOutboxDao().count())
        assertTrue(repository.hasPendingChanges())
        reopen()
        assertEquals(conflict, database.syncConflictDao().getUnresolved().single())
    }

    @Test fun choosing_local_rebases_latest_intent_with_new_operation_and_rejects_double_resolution() = runBlocking {
        val habit = preserveConflict()
        val conflict = database.syncConflictDao().getUnresolved().single()
        repository.resolveConflictUseLocal(conflict.id)
        reopen()
        val pending = database.syncOutboxDao().getAll().single()
        assertNotEquals(conflict.operationId, pending.operationId)
        assertEquals(2L, pending.baseRevision)
        assertEquals(conflict.serverPayloadJson, pending.basePayloadJson)
        assertEquals(conflict.localPayloadJson, pending.payloadJson)
        assertNotNull(pending.attemptedAt)
        assertEquals("Newest local edit", database.habitDao().getHabitByUuid(habit.uuid)!!.name)
        assertEquals(2L, database.syncOutboxDao().getState("plan_node", habit.uuid)!!.revision)
        assertEquals("resolved" to "local", resolution(conflict.id))
        assertTrue(runCatching { repository.resolveConflictUseLocal(conflict.id) }.exceptionOrNull() is IllegalStateException)
        assertEquals(listOf(pending), database.syncOutboxDao().getAll())
    }

    @Test fun choosing_server_is_durable_and_does_not_reupload_local_intent() = runBlocking {
        val habit = preserveConflict()
        val conflict = database.syncConflictDao().getUnresolved().single()
        repository.resolveConflictUseServer(conflict.id)
        reopen()
        assertEquals("resolved" to "server", resolution(conflict.id))
        assertEquals("Server title", database.habitDao().getHabitByUuid(habit.uuid)!!.name)
        assertEquals(0, database.syncOutboxDao().count())
        assertFalse(repository.hasPendingChanges())
        assertTrue(runCatching { repository.resolveConflictUseServer(conflict.id) }.exceptionOrNull() is IllegalStateException)
    }

    @Test fun choosing_local_cannot_resurrect_a_server_tombstone() = runBlocking {
        val habit = preserveConflict(tombstone = true)
        val conflict = database.syncConflictDao().getUnresolved().single()
        assertNull(database.habitDao().getHabitByUuid(habit.uuid))
        assertTrue(runCatching { repository.resolveConflictUseLocal(conflict.id) }.exceptionOrNull() is IllegalStateException)
        reopen()
        assertEquals(conflict, database.syncConflictDao().getUnresolved().single())
        assertNull(database.habitDao().getHabitByUuid(habit.uuid))
        assertEquals(0, database.syncOutboxDao().count())
        repository.resolveConflictUseServer(conflict.id)
        reopen()
        assertFalse(repository.hasPendingChanges())
    }

    @Test fun failed_conflict_insert_rolls_back_server_merge_shadow_and_queue_removal() = runBlocking {
        val habit = prepareConflict()
        val originalState = database.syncOutboxDao().getState("plan_node", habit.uuid)
        fault.arm(SyncConflictNativeFault.Operation.CONFLICT_INSERT, habit.uuid)
        fault.requireRejected(runCatching { recordHistoricalConflict(habit) }.exceptionOrNull())
        reopen()
        assertEquals("Newest local edit", database.habitDao().getHabitByUuid(habit.uuid)!!.name)
        assertEquals(originalState, database.syncOutboxDao().getState("plan_node", habit.uuid))
        assertEquals(0, database.syncConflictDao().countUnresolved())
        val pending = database.syncOutboxDao().getAll()
        assertEquals(2, pending.size)
        assertNotNull(pending.first().attemptedAt)
        assertNull(pending.last().attemptedAt)
        assertEquals(0L, tokens.syncCursor.first())
        fault.requireReleasedByReopen()
        assertEquals(sentId, pending.first().operationId)
        recordHistoricalConflict(habit)
        reopen()
        assertEquals(1, database.syncConflictDao().countUnresolved())
        assertEquals(0, database.syncOutboxDao().count())
    }

    @Test fun failed_local_resolution_outbox_insert_rolls_back_fact_shadow_and_resolution() = runBlocking {
        val habit = preserveConflict()
        val conflict = database.syncConflictDao().getUnresolved().single()
        val shadow = database.syncOutboxDao().getState("plan_node", habit.uuid)
        fault.arm(SyncConflictNativeFault.Operation.OUTBOX_INSERT, conflict.localEntityUuid)
        fault.requireRejected(runCatching { repository.resolveConflictUseLocal(conflict.id) }.exceptionOrNull())
        reopen()
        assertEquals(conflict, database.syncConflictDao().getUnresolved().single())
        assertEquals(shadow, database.syncOutboxDao().getState("plan_node", habit.uuid))
        assertEquals("Server title", database.habitDao().getHabitByUuid(habit.uuid)!!.name)
        assertEquals(0, database.syncOutboxDao().count())
        fault.requireReleasedByReopen()
        repository.resolveConflictUseLocal(conflict.id)
        reopen()
        assertEquals(1, database.syncOutboxDao().count())
        assertEquals("resolved" to "local", resolution(conflict.id))
    }

    @Test fun failed_resolution_status_update_keeps_the_conflict_actionable() = runBlocking {
        preserveConflict()
        val conflict = database.syncConflictDao().getUnresolved().single()
        fault.arm(SyncConflictNativeFault.Operation.RESOLUTION_UPDATE, conflict.id)
        fault.requireRejected(runCatching { repository.resolveConflictUseServer(conflict.id) }.exceptionOrNull())
        reopen()
        assertEquals(conflict, database.syncConflictDao().getUnresolved().single())
        assertTrue(repository.hasPendingChanges())
        fault.requireReleasedByReopen()
        repository.resolveConflictUseServer(conflict.id)
        reopen()
        assertFalse(repository.hasPendingChanges())
    }

    @Test fun rejection_survives_reopen_without_automatic_retry_and_manual_retry_uses_new_id() = runBlocking {
        rejectGoal()
        val dead = database.syncOutboxDao().getDeadLetters().single()
        assertEquals("INVALID_PAYLOAD", dead.errorCode)
        assertEquals("INVALID_PAYLOAD: invalid goal", dead.lastError)
        assertNotNull(dead.deadLetteredAt)
        assertNotNull(dead.attemptedAt)
        assertEquals(0L, tokens.syncCursor.first())
        reopen()
        assertEquals(dead, database.syncOutboxDao().getDeadLetters().single())
        repository.retryDeadLetter(dead.id)
        reopen()
        val retried = database.syncOutboxDao().getAll().single()
        assertNotEquals(dead.operationId, retried.operationId)
        assertNull(retried.payloadJson)
        assertNull(retried.attemptedAt)
        assertNull(retried.baseRevision)
        assertNull(retried.basePayloadJson)
        assertNull(retried.deadLetteredAt)
        assertNull(retried.errorCode)
        assertNull(retried.lastError)
        assertEquals(0, database.syncOutboxDao().getDeadLetters().size)
        assertTrue(repository.hasPendingChanges())
    }

    @Test fun discard_failed_delete_persists_recovery_intent_and_keeps_rejection() = runBlocking {
        rejectGoal()
        val dead = database.syncOutboxDao().getDeadLetters().single()
        fault.arm(SyncConflictNativeFault.Operation.DEAD_LETTER_DELETE, dead.id)
        fault.requireRejected(runCatching { repository.discardDeadLetter(dead.id) }.exceptionOrNull())
        reopen()
        assertFalse(tokens.isSyncBootstrapped.first())
        assertEquals(listOf(dead), database.syncOutboxDao().getDeadLetters())
        fault.requireReleasedByReopen()
        repository.discardDeadLetter(dead.id)
        reopen()
        assertEquals(0, database.syncOutboxDao().getDeadLetters().size)
        assertFalse(tokens.isSyncBootstrapped.first())
    }

}
