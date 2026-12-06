package com.dayforge.data.repository

import androidx.room.withTransaction
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.dayforge.data.local.RemoteTimerTerminalStorage
import com.dayforge.data.local.entity.RemoteTimerTerminalEntity
import com.dayforge.data.local.entity.TimeLogEntity
import com.dayforge.data.local.entity.TimerSegmentEntity
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Inject real SQLite trigger effects after the approved write; inspect the executed effect before rolling back. */
@RunWith(AndroidJUnit4::class)
class RemoteTimerTerminalWriteSetTest : NextCoreRequestFixture() {
    private fun sample(session: String) = RemoteTimerTerminalEntity(session, id(1), id(2), id(3), id(4), id(5),
        timerHabit.uuid, id(6), "[]", "{}", "{}", "[]")

    private suspend fun withSegment(): Pair<RemoteTimerTerminalEntity, List<TimerSegmentEntity>> {
        register()
        val row = sample(id(20))
        db.withTransaction {
            db.timeLogDao().insertForSync(TimeLogEntity(habitId = timerHabit.id, uuid = row.sessionUuid, startTime = millis,
                endTime = null, durationSeconds = 0, date = millis, timerNextCommandSequence = 2, timerControlGeneration = 1,
                timerLastCommandAt = millis, timerTimezone = "Asia/Shanghai"))
            db.timeLogDao().insertTimerSegment(TimerSegmentEntity(sessionUuid = row.sessionUuid, sequence = 1, startedAt = millis))
        }
        return row to db.timeLogDao().getTimerSegments(row.sessionUuid)
    }

    @Test fun earlierMetricMutationDuringChunkInsertRollsBackAndLargeUnrelatedContentIsPreserved() = runBlocking<Unit> {
        val (row, segments) = withSegment()
        val sql = db.openHelper.writableDatabase
        // A legitimate SQLite payload larger than a CursorWindow stays native and independently readable.
        sql.execSQL("CREATE TABLE retained_large_material(id INTEGER PRIMARY KEY, content BLOB NOT NULL)")
        sql.execSQL("INSERT INTO retained_large_material VALUES(1,zeroblob(3145728))")
        sql.execSQL("CREATE TRIGGER remote_stage_metric AFTER INSERT ON remote_timer_terminals BEGIN " +
            "UPDATE metrics SET name='interleaved metric' WHERE id=${metric.id}; END")
        val original = requireNotNull(db.metricDao().getMetricById(metric.id))
        val failure = rejected { db.withTransaction {
            val guard = RemoteTimerTerminalWriteSet.capture(db, row, segments)
            val blocked = rejected { guard.apply() }
            assertEquals("TIMER_REMOTE_WRITE_SET_CHANGED", blocked.message)
            assertEquals("interleaved metric", db.metricDao().getMetricById(metric.id)?.name)
            assertNotNull(RemoteTimerTerminalStorage(db).read(row.sessionUuid))
            assertTrue(db.timeLogDao().getTimerSegments(row.sessionUuid).isEmpty())
            throw blocked
        } }
        assertEquals("TIMER_REMOTE_WRITE_SET_CHANGED", failure.message)
        storage.reopen()
        assertEquals(original, db.metricDao().getMetricById(metric.id))
        assertEquals(segments, db.timeLogDao().getTimerSegments(row.sessionUuid))
        db.withTransaction { assertNull(RemoteTimerTerminalStorage(db).read(row.sessionUuid)) }
        val reopened = db.openHelper.writableDatabase
        reopened.execSQL("DROP TRIGGER remote_stage_metric")
        db.withTransaction { RemoteTimerTerminalWriteSet.capture(db, row, segments).apply() }
        reopened.query("SELECT length(content),substr(content,3145728,1) FROM retained_large_material").use {
            assertTrue(it.moveToFirst()); assertEquals(3_145_728L, it.getLong(0)); assertArrayEquals(byteArrayOf(0), it.getBlob(1))
            assertFalse(it.moveToNext())
        }
    }

    @Test fun sameValueWriteToAnotherSessionOnSegmentDeletionCannotPassAsAnAllowedMutation() = runBlocking<Unit> {
        val (row, segments) = withSegment()
        val other = sample(id(355))
        val existing = db.withTransaction {
            val storage = RemoteTimerTerminalStorage(db)
            storage.insert(other)
            requireNotNull(storage.read(other.sessionUuid))
        }
        val sql = db.openHelper.writableDatabase
        sql.execSQL("CREATE TRIGGER remote_stage_same_value AFTER DELETE ON timer_segments BEGIN " +
            "UPDATE remote_timer_terminals SET evidenceHash=evidenceHash WHERE sessionUuid='${other.sessionUuid}'; END")
        val failure = rejected { db.withTransaction {
            val generation = requireNotNull(CountTrustRecoveryControl.read(db)).generation
            val guard = RemoteTimerTerminalWriteSet.capture(db, row, segments)
            val blocked = rejected { guard.apply() }
            assertEquals("TIMER_REMOTE_WRITE_SET_CHANGED", blocked.message)
            assertEquals(generation + 3, requireNotNull(CountTrustRecoveryControl.read(db)).generation)
            assertEquals(existing, RemoteTimerTerminalStorage(db).read(other.sessionUuid))
            assertTrue(db.timeLogDao().getTimerSegments(row.sessionUuid).isEmpty())
            throw blocked
        } }
        assertEquals("TIMER_REMOTE_WRITE_SET_CHANGED", failure.message)
        storage.reopen()
        assertEquals(segments, db.timeLogDao().getTimerSegments(row.sessionUuid))
        db.withTransaction {
            val store = RemoteTimerTerminalStorage(db)
            assertNull(store.read(row.sessionUuid)); assertEquals(existing, store.read(other.sessionUuid))
        }
    }
}
