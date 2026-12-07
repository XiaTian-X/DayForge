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

    private fun installLargeSample() {
        val sql = db.openHelper.writableDatabase
        sql.execSQL("CREATE TABLE retained_large_material(id INTEGER PRIMARY KEY, content BLOB NOT NULL)")
        sql.execSQL("INSERT INTO retained_large_material VALUES(1,zeroblob(3145728))")
    }

    private fun assertLargeSample() {
        db.openHelper.writableDatabase.query(
            "SELECT id,typeof(content),length(content),content=zeroblob(3145728) FROM main.retained_large_material"
        ).use { row ->
            assertTrue(row.moveToFirst())
            assertEquals(1L, row.getLong(0)); assertEquals("blob", row.getString(1))
            assertEquals(3_145_728L, row.getLong(2)); assertEquals(1, row.getInt(3))
            assertFalse(row.moveToNext())
        }
    }

    @Test fun earlierMetricMutationDuringChunkInsertRollsBackAndLargeUnrelatedContentIsPreserved() = runBlocking<Unit> {
        val (row, segments) = withSegment()
        val sql = db.openHelper.writableDatabase
        // The write-set inspector must handle one real SQLite row larger than a CursorWindow.
        installLargeSample()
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
        assertLargeSample()
        assertFalse(sql.inTransaction())
        sql.execSQL("DROP TRIGGER main.remote_stage_metric")
        sql.execSQL("DROP TABLE main.retained_large_material")
        storage.reopen()
        assertEquals(original, db.metricDao().getMetricById(metric.id))
        assertEquals(segments, db.timeLogDao().getTimerSegments(row.sessionUuid))
        db.withTransaction { assertNull(RemoteTimerTerminalStorage(db).read(row.sessionUuid)) }
        // Recreate only the large-row fixture; the successful original transaction must preserve it too.
        installLargeSample()
        db.withTransaction { RemoteTimerTerminalWriteSet.capture(db, row, segments).apply() }
        assertLargeSample()
        val accepted = db.withTransaction { requireNotNull(RemoteTimerTerminalStorage(db).read(row.sessionUuid)) }
        db.openHelper.writableDatabase.execSQL("DROP TABLE main.retained_large_material")
        storage.reopen()
        assertEquals(original, db.metricDao().getMetricById(metric.id))
        assertTrue(db.timeLogDao().getTimerSegments(row.sessionUuid).isEmpty())
        db.withTransaction { assertEquals(accepted, RemoteTimerTerminalStorage(db).read(row.sessionUuid)) }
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
        val generation = db.withTransaction { requireNotNull(CountTrustRecoveryControl.read(db)).generation }
        val failure = rejected { db.withTransaction {
            val guard = RemoteTimerTerminalWriteSet.capture(db, row, segments)
            val blocked = rejected { guard.apply() }
            assertEquals("TIMER_REMOTE_WRITE_SET_CHANGED", blocked.message)
            assertEquals(generation + 3, requireNotNull(CountTrustRecoveryControl.read(db)).generation)
            assertEquals(existing, RemoteTimerTerminalStorage(db).read(other.sessionUuid))
            assertTrue(db.timeLogDao().getTimerSegments(row.sessionUuid).isEmpty())
            throw blocked
        } }
        assertEquals("TIMER_REMOTE_WRITE_SET_CHANGED", failure.message)
        assertFalse(sql.inTransaction())
        db.withTransaction { assertEquals(generation, requireNotNull(CountTrustRecoveryControl.read(db)).generation) }
        sql.execSQL("DROP TRIGGER main.remote_stage_same_value")
        storage.reopen()
        assertEquals(segments, db.timeLogDao().getTimerSegments(row.sessionUuid))
        db.withTransaction {
            val store = RemoteTimerTerminalStorage(db)
            assertNull(store.read(row.sessionUuid)); assertEquals(existing, store.read(other.sessionUuid))
        }
    }
}
