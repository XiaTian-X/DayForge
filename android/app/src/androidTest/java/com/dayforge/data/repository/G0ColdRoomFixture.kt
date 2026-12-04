package com.dayforge.data.repository

import androidx.room.InvalidationTracker
import androidx.room.Room
import androidx.room.withTransaction
import com.dayforge.data.local.HabitDatabase
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue

/** These two fixtures repeatedly enter an exclusive cold read in a real Room transaction.
 * Queue Room's own invalidation behind that transaction. Other threads still have no access
 * to the snapshot. Resolve the gate on every open, including a restored certificate image.
 */
abstract class G0ColdRoomFixture : G0SealedDomainFixture() {
    private val roomExecutor = ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS,
        ArrayBlockingQueue(256), { task -> Thread(task, "g0-cold-native-room") },
        ThreadPoolExecutor.AbortPolicy())

    init {
        storage.isolatedBuilder = { context ->
            Room.databaseBuilder(context, HabitDatabase::class.java, "habit_database")
                .addCallback(domainOpeningCallback()).openHelperFactory(domainGate.factory)
                .setQueryExecutor(roomExecutor).setTransactionExecutor(roomExecutor).build()
        }
    }

    @After fun closeRoomBeforeRetiringItsExecutor() = runBlocking {
        storage.recoveryCleanup {
            var failure: Throwable? = null
            try { db.close() } catch (error: Throwable) { failure = error }
            roomExecutor.shutdown()
            try {
                check(roomExecutor.awaitTermination(5, TimeUnit.SECONDS)) { "G0_COLD_ROOM_EXECUTOR_NOT_RETIRED" }
            } catch (cleanup: Throwable) {
                if (failure == null) throw cleanup else failure.addSuppressed(cleanup)
            }
            failure?.let { throw it }
            check(!db.isOpen) { "G0_COLD_ROOM_STILL_OPEN" }
        }
    }

    protected suspend fun assertRefreshAfterColdRead() {
        // FIFO barriers await actual executor work, not elapsed time or best-effort sleeps.
        roomExecutor.submit {}.get(5, TimeUnit.SECONDS)
        val before = requireNotNull(db.metricDao().getMetricById(metric.id))
        val trace = G0PhaseTrace(driverTiming = false)
        val notified = CompletableDeferred<Pair<Set<String>, Boolean>>()
        val notifications = AtomicInteger()
        var firstColdSpan = -1 // Guarded by trace.spans, shared with the Room observer.
        val observer = object : InvalidationTracker.Observer("metrics") {
            override fun onInvalidated(tables: Set<String>) {
                notifications.incrementAndGet()
                val ended = synchronized(trace.spans) {
                    firstColdSpan >= 0 && trace.spans.drop(firstColdSpan)
                        .firstOrNull { it.phase == "tx_end_outer" }?.ok == true
                }
                notified.complete(tables.toSet() to ended)
            }
        }
        db.invalidationTracker.addObserver(observer)
        try {
            roomExecutor.submit {}.get(5, TimeUnit.SECONDS)
            trace.run {
                db.withTransaction {
                    // Same business values: original outbox trigger remains quiet, but Room's
                    // real UPDATE tracking trigger must mark the TEMP invalidation row.
                    db.openHelper.writableDatabase.execSQL("UPDATE metrics SET name=?,description=?,updatedAt=? WHERE id=?",
                        arrayOf<Any>(before.name, before.description, before.updatedAt, before.id))
                    db.openHelper.writableDatabase.query("SELECT * FROM room_table_modification_log WHERE invalidated = 1").use {
                        assertTrue("actual Room trigger marked a table", it.moveToFirst())
                    }
                    domainGate.coldRead(db) {
                        assertEquals(0, notifications.get())
                        synchronized(trace.spans) { firstColdSpan = trace.spans.size }
                        db.invalidationTracker.refreshAsync()
                        assertTrue("real Room refresh is queued behind this transaction", roomExecutor.queue.isNotEmpty())
                        assertFalse(notified.isCompleted)
                        assertEquals(before, db.metricDao().getMetricById(metric.id))
                    }
                }
            }
            val (tables, actualEndObserved) = withTimeout(5_000) { notified.await() }
            assertTrue("metrics" in tables)
            assertTrue("refresh observer ran only after successful actual outer END", actualEndObserved)
            roomExecutor.submit {}.get(5, TimeUnit.SECONDS)
            assertEquals(1, notifications.get())
            assertEquals(before, db.metricDao().getMetricById(metric.id))
        } finally {
            db.invalidationTracker.removeObserver(observer)
        }
    }
}
