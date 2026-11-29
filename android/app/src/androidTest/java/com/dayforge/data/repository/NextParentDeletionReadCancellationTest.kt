package com.dayforge.data.repository

import androidx.room.RoomDatabase
import androidx.room.withTransaction
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.dayforge.data.local.entity.SyncOutboxEntity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** An ordinary caller cancels while the writer re-reads a missing parent's deletion proof. */
@RunWith(AndroidJUnit4::class)
class NextParentDeletionReadCancellationTest : NextCoreRequestFixture() {
    private enum class ParentRead { ORIGIN, QUEUE }

    private class Watch(
        val child: SyncOutboxEntity,
        val parent: SyncOutboxEntity,
        val target: ParentRead,
        val caller: Job
    ) : RoomDatabase.QueryCallback {
        val reason = CancellationException("Caller cancelled during final parent proof")
        var sawInitialProof = false
        var sawReceipt = false
        var sawRetirement = false
        var sawAbsenceCheck = false
        var cancelled = false

        override fun onQuery(sqlQuery: String, bindArgs: List<Any?>) {
            val origin = sqlQuery == "SELECT * FROM next_request_origins WHERE kind=? AND requestId=?" &&
                bindArgs == listOf(NEXT_OPERATION, parent.operationId)
            val queue = sqlQuery == "SELECT * FROM sync_outbox WHERE id=?" && bindArgs == listOf(parent.id)
            if (!sawReceipt && origin) sawInitialProof = true
            if (sawInitialProof && sqlQuery.startsWith("INSERT OR ABORT INTO `next_acceptances`") &&
                bindArgs.getOrNull(1) == child.operationId) sawReceipt = true
            if (sawReceipt && sqlQuery == "DELETE FROM sync_outbox WHERE id = ?" && bindArgs == listOf(child.id))
                sawRetirement = true
            if (sawRetirement && sqlQuery == "SELECT * FROM sync_outbox WHERE operationId = ?" &&
                bindArgs == listOf(child.operationId)) sawAbsenceCheck = true
            if (!cancelled && sawAbsenceCheck && (if (target == ParentRead.ORIGIN) origin else queue)) {
                cancelled = true
                caller.cancel(reason)
            }
        }
    }

    @Volatile private var watch: Watch? = null
    init {
        storage.queryCallback = object : RoomDatabase.QueryCallback {
            override fun onQuery(sqlQuery: String, bindArgs: List<Any?>) {
                watch?.onQuery(sqlQuery, bindArgs)
            }
        }
    }

    @Test fun cancellingAtFinalParentOriginRollsBackAndRetries() = runBlocking<Unit> {
        cancelAndRetry(ParentRead.ORIGIN)
    }

    @Test fun cancellingAtFinalParentQueueRollsBackAndRetries() = runBlocking<Unit> {
        cancelAndRetry(ParentRead.QUEUE)
    }

    private suspend fun cancelAndRetry(target: ParentRead) = coroutineScope {
        val child = observation()
        register()
        val (http, server) = channel { successReply(it) }
        val store = sender(http)
        val delivery = requireNotNull(store.sendOperation(access(), child.operationId))
        // Exercise the supported historical hard-delete layout using the journalled producer.
        producer().write(local()) { db.metricDao().delete(metric) }
        val parent = db.syncOutboxDao().getEntityIntents("metric", metric.uuid).single { it.action == "delete" }
        val parentOrigin = originalIntent(parent)
        val sent = transmission(NEXT_OPERATION, child.operationId).wireBytes.copyOf()
        val requests = server.requests.size
        val before = db.withTransaction { NextReplicaStorageProof(db).readInTransaction().contents }
        val task = async(start = CoroutineStart.LAZY) { store.acceptOperation(delivery) }
        val probe = Watch(child, parent, target, task)
        watch = probe
        try {
            task.start()
            try {
                task.await()
                fail("Acceptance returned after late caller cancellation")
            } catch (error: CancellationException) {
                assertTrue(generateSequence<Throwable>(error) { it.cause }.any { it === probe.reason })
            }
        } finally {
            watch = null
        }
        assertTrue(probe.sawInitialProof && probe.sawReceipt && probe.sawRetirement && probe.sawAbsenceCheck)
        assertTrue(probe.cancelled)
        storage.reopen()
        assertEquals(before, db.withTransaction { NextReplicaStorageProof(db).readInTransaction().contents })
        assertUnaccepted(child)
        assertEquals(parentOrigin, originalIntent(parent))
        assertArrayEquals(sent, transmission(NEXT_OPERATION, child.operationId).wireBytes)
        assertEquals(NextOperationAcceptance.COMMITTED, sender(http).acceptOperation(delivery))
        assertNull(db.metricDao().getMetricByUuid(metric.uuid))
        assertNull(db.metricLogDao().getLogByUuid(child.entityUuid))
        assertFalse(requireNotNull(db.syncOutboxDao().getState("metric_observation", child.entityUuid)).deleted)
        assertNull(db.syncOutboxDao().getById(child.id))
        assertEquals(parent, db.syncOutboxDao().getById(parent.id))
        storage.reopen()
        assertEquals(NextOperationAcceptance.REPLAYED, sender(http).sendAndAcceptOperation(access(), child.operationId))
        assertEquals(requests, server.requests.size)
    }
}
