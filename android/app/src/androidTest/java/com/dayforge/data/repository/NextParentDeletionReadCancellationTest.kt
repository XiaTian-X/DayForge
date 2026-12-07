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
        val caller: Job,
        val inTransaction: () -> Boolean
    ) : RoomDatabase.QueryCallback {
        val reason = CancellationException("Caller cancelled during final parent proof")
        private enum class Step { INITIAL_ORIGIN, INITIAL_QUEUE, RECEIPT, RETIRE, ABSENCE,
            PENDING_LIST, DEAD_LETTERS, FINAL_ORIGIN, FINAL_QUEUE, CANCELLED }

        private class Transaction(var depth: Int = 1, var next: Step = Step.INITIAL_ORIGIN)
        private val transaction = ThreadLocal<Transaction>()
        @Volatile var cancelled = false
            private set
        @Volatile var sawOuterEnd = false
            private set

        override fun onQuery(sqlQuery: String, bindArgs: List<Any?>) {
            // Room reports these callbacks synchronously. Nested DAO transactions keep the
            // outer writer's sequence, and a different connection/thread cannot advance it.
            val tx = transaction.get()
            if (sqlQuery.startsWith("BEGIN ") && sqlQuery.endsWith("TRANSACTION")) {
                if (tx == null) transaction.set(Transaction()) else tx.depth++
                return
            }
            if (tx == null) return
            if (sqlQuery == "END TRANSACTION") {
                if (--tx.depth == 0) {
                    if (tx.next == Step.CANCELLED) sawOuterEnd = true
                    transaction.remove()
                }
                return
            }
            val origin = sqlQuery == "SELECT * FROM next_request_origins WHERE kind=? AND requestId=?" &&
                bindArgs == listOf(NEXT_OPERATION, parent.operationId)
            val queue = sqlQuery == "SELECT * FROM sync_outbox WHERE id=?" && bindArgs == listOf(parent.id)
            when (tx.next) {
                Step.INITIAL_ORIGIN -> if (origin) tx.next = Step.INITIAL_QUEUE
                Step.INITIAL_QUEUE -> if (queue) tx.next = Step.RECEIPT
                Step.RECEIPT -> if (sqlQuery.startsWith("INSERT OR ABORT INTO `next_acceptances`") &&
                    bindArgs.getOrNull(1) == child.operationId) tx.next = Step.RETIRE
                Step.RETIRE -> if (sqlQuery == "DELETE FROM sync_outbox WHERE id = ?" &&
                    bindArgs == listOf(child.id)) tx.next = Step.ABSENCE
                Step.ABSENCE -> if (sqlQuery == "SELECT * FROM sync_outbox WHERE operationId = ?" &&
                    bindArgs == listOf(child.operationId)) tx.next = Step.PENDING_LIST
                Step.PENDING_LIST -> if (sqlQuery == "SELECT * FROM sync_outbox WHERE deadLetteredAt IS NULL ORDER BY id")
                    tx.next = Step.DEAD_LETTERS
                Step.DEAD_LETTERS -> if (sqlQuery == "SELECT * FROM sync_outbox WHERE deadLetteredAt IS NOT NULL ORDER BY deadLetteredAt, id")
                    tx.next = Step.FINAL_ORIGIN
                Step.FINAL_ORIGIN -> if (origin) tx.next = if (target == ParentRead.ORIGIN) Step.CANCELLED else Step.FINAL_QUEUE
                Step.FINAL_QUEUE -> if (queue) tx.next = Step.CANCELLED
                Step.CANCELLED -> return
            }
            if (tx.next == Step.CANCELLED) {
                check(inTransaction()) { "Final parent read ran outside the Room transaction" }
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
        register()
        val (http, server) = channel { fixtureRoundSuccessReply(it) }
        establishFixtureRounds(http)
        val child = observation()
        val store = sender(http)
        val delivery = requireNotNull(store.sendOperation(access(), child.operationId))
        // A historical hard delete removes the parent row immediately. Journal that actual
        // deletion under the displayed round, keeping the child delivery outstanding.
        writeFixtureSource { db.metricDao().delete(requireNotNull(db.metricDao().getMetricByUuid(metric.uuid))) }
        val parent = db.syncOutboxDao().getEntityIntents("metric", metric.uuid).single { it.action == "delete" }
        val parentOrigin = originalIntent(parent)
        assertNull(db.metricDao().getMetricByUuid(metric.uuid))
        assertEquals(parent.operationId, requireNotNull(roundOperationIntent(parentOrigin.intentJson)).context.sourceUuid)
        assertEquals(child.operationId, requireNotNull(roundOperationIntent(originalIntent(child).intentJson)).context.sourceUuid)
        val sent = transmission(NEXT_OPERATION, child.operationId).wireBytes.copyOf()
        assertArrayEquals(sent, server.requests.single { it.path == "/api/v2/sync/rounds/push" }.body)
        val requests = server.requests.size
        val before = db.withTransaction { NextReplicaStorageProof(db).readInTransaction().contents }
        val task = async(start = CoroutineStart.LAZY) { store.acceptOperation(delivery) }
        val probe = Watch(child, parent, target, task) { db.inTransaction() }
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
        assertTrue("The same writer reached the final parent $target read", probe.cancelled)
        assertTrue("The outer Room transaction reached END before the file was reopened", probe.sawOuterEnd)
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
