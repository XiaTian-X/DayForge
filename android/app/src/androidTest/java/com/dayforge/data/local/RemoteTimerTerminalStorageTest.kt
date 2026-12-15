package com.dayforge.data.local

import androidx.room.withTransaction
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.dayforge.data.local.entity.RemoteTimerTerminalEntity
import com.dayforge.data.repository.CountCommandSchemaBridge
import com.dayforge.data.repository.CountTrustSeal
import com.dayforge.data.repository.NextProtocolAdmission
import com.dayforge.data.repository.NextReplicaSourceClosure
import com.dayforge.data.repository.NextReplicaStorageProof
import com.dayforge.data.repository.NextReplicaV21StorageView
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class RemoteTimerTerminalStorageTest : CountCommandMigrationFixture() {
    private class TestRollback : RuntimeException()

    private fun raw(version: Int, block: (SupportSQLiteDatabase) -> Unit) {
        val config = SupportSQLiteOpenHelper.Configuration.builder(context).name("habit_database")
            .callback(object : SupportSQLiteOpenHelper.Callback(version) {
                override fun onCreate(db: SupportSQLiteDatabase) = error("Missing fixture")
                override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = error("Unexpected upgrade")
            }).build()
        FrameworkSQLiteOpenHelperFactory().create(config).use { block(it.writableDatabase) }
    }

    /** Use the real Keystore-backed 19 -> 21 initialization before capturing the 21 source. */
    private fun original21() {
        source()
        val config = SupportSQLiteOpenHelper.Configuration.builder(context).name("habit_database")
            .callback(object : SupportSQLiteOpenHelper.Callback(21) {
                override fun onCreate(db: SupportSQLiteDatabase) = error("Missing v19 fixture")
                override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) {
                    check(oldVersion == 19 && newVersion == 21)
                    CountCommandMigration.migrate(db)
                    TimerMetricStopMigration.migrate(db)
                    db.execSQL("UPDATE room_master_table SET identity_hash=? WHERE id=42", arrayOf(TimerMetricStopV21Schema.ROOM_V21))
                }
            }).build()
        CountTrustOpenHelperFactory(context).create(config).use { assertEquals(21, it.writableDatabase.version) }
    }

    private fun witness(session: Int = 80) = RemoteTimerTerminalEntity(id(session), id(1), id(2), id(3), id(4),
        id(5), id(6), id(7), """[{"sequence":1}]""", """{"elapsed_ms":1645}""", """{"revision":3}""",
        """{"prefix":"${"原段".repeat(13_000)}"}""")

    private fun scalar(sql: SupportSQLiteDatabase, query: String): Long = sql.query(query).use {
        check(it.moveToFirst())
        it.getLong(0).also { _ -> check(!it.moveToNext()) }
    }

    @Test(timeout = 150_000) fun preservesEntireV21ImageIncludingOpenSegmentStartReceiptAndExistingMetricStop() = runBlocking<Unit> {
        original21()
        val account = access()
        lateinit var old: com.dayforge.data.repository.ReplicaStorageProof
        lateinit var header: CountTrustSeal.Header
        raw(21) { sql ->
            sql.beginTransaction()
            try {
                sql.execSQL("UPDATE sync_control SET suppressOutbox=1 WHERE id=1")
                sql.execSQL("""INSERT INTO habits(id,name,description,habitType,iconResId,colorHex,schedule,targetValue,isCountdown,isActive,
                    uuid,failMode,activityRate,activityRateUpdatedAt,createdAt,updatedAt)
                    VALUES(11,'原计时','','TIMER',1,'000000','{}',1,0,1,?,'none',0,0,1234,1234)""", arrayOf(id(6)))
                sql.execSQL("""INSERT INTO timelogs(id,habitId,startTime,durationSeconds,isPaused,accumulatedPauseMillis,
                    timerNextCommandSequence,timerControlGeneration,timerLastCommandAt,timerTimezone,timerActiveElapsedMillis,date,uuid,createdAt,updatedAt)
                    VALUES(5,11,1234,0,0,0,2,1,1234,'UTC',0,1234,?,1234,1234)""", arrayOf(id(80)))
                sql.execSQL("INSERT INTO timer_segments VALUES(17,?,1,1234,NULL)", arrayOf(id(80)))
                sql.execSQL("INSERT INTO next_acceptances VALUES('timer_command',?,'source','bytes','receipt','原 start')", arrayOf(id(90)))
                sql.execSQL("""INSERT INTO timer_metric_stops(sessionUuid,stopSequence,stopCommandId,stoppedAt,habitUuid,accountId,
                    authenticationGeneration,origin,goalStage,metricStage) VALUES(?,2,?,5758,?,?,?,'original','done','done')""",
                    arrayOf(id(81), id(91), id(6), id(1), id(8)))
                sql.execSQL("UPDATE sync_control SET suppressOutbox=0 WHERE id=1")
                header = oldCountRoot(sql, account, dirty = false)
                old = snapshot(sql)
                sql.setTransactionSuccessful()
            } finally { sql.endTransaction() }
        }
        val db = openCurrent()
        db.withTransaction {
            val current = NextReplicaStorageProof(db).readInTransaction()
            val projected = requireNotNull(NextReplicaV21StorageView.project(current))
            assertEquals(old.contents, projected.contents)
            assertEquals(old.hash, projected.hash)
            assertTrue(NextReplicaSourceClosure.matchesStorage(current, null, NextReplicaSourceClosure.storage(old, null)))
            assertEquals(header, CountTrustSeal.read(db.openHelper.writableDatabase))
            CountTrustRuntime.maintenance(db) {
                assertTrue(CountCommandSchemaBridge.pending(db, account))
                CountCommandSchemaBridge.advance(db, account)
                assertFalse(CountCommandSchemaBridge.pending(db, account))
            }
            assertEquals(header.root, CountTrustSeal.read(db.openHelper.writableDatabase)!!.root)
        }
        val cold = openCurrent()
        assertEquals(0L, scalar(cold.openHelper.writableDatabase, "SELECT count(*) FROM remote_timer_terminals"))
        assertEquals(1L, scalar(cold.openHelper.writableDatabase, "SELECT count(*) FROM timer_segments WHERE id=17 AND endedAt IS NULL"))
    }

    @Test(timeout = 150_000) fun completeGroupSurvivesColdOpenAndOnlyChangesWithinSuccessfulTransactions() = runBlocking<Unit> {
        val db = openCurrent()
        val row = witness()
        val first = RemoteTimerTerminalStorage(db)
        db.withTransaction {
            val sql = db.openHelper.writableDatabase
            sql.execSQL("UPDATE sync_control SET suppressOutbox=1 WHERE id=1")
            val before = scalar(sql, "SELECT generation FROM count_trust_control")
            first.insert(row)
            val chunks = scalar(sql, "SELECT count(*) FROM remote_timer_terminals")
            assertTrue(chunks >= 3)
            assertEquals(before + chunks, scalar(sql, "SELECT generation FROM count_trust_control"))
            assertEquals(1L, scalar(sql, "SELECT dirty FROM count_trust_control"))
            first.insert(row)
            assertEquals(before + chunks, scalar(sql, "SELECT generation FROM count_trust_control"))
            sql.execSQL("UPDATE remote_timer_terminals SET payload=payload WHERE part=0")
            assertEquals(before + chunks + 1, scalar(sql, "SELECT generation FROM count_trust_control"))
            assertTrue(runCatching { first.insert(row.copy(statusJson = "{}")) }.isFailure)
            assertTrue(NextProtocolAdmission.hasNextState(db))
            assertNull(NextReplicaV21StorageView.project(NextReplicaStorageProof(db).readInTransaction()))
            sql.execSQL("""INSERT INTO next_replica_fence(recoveryId,accountId,serverInstanceId,oldEpoch,newEpoch,
                authenticationGeneration,deviceId,capabilityRevision,sourceHash,mode,id) VALUES(?,?,?,?,?,?,?,1,?,'frozen',1)""",
                arrayOf(id(10), id(1), id(2), id(3), id(13), id(14), id(4), "a".repeat(64)))
            val frozen = scalar(sql, "SELECT generation FROM count_trust_control")
            assertTrue(runCatching { sql.execSQL("DELETE FROM remote_timer_terminals") }.isFailure)
            assertTrue(runCatching { sql.execSQL("UPDATE remote_timer_terminals SET payload=payload WHERE part=0") }.isFailure)
            assertEquals(frozen, scalar(sql, "SELECT generation FROM count_trust_control"))
            sql.execSQL("UPDATE next_replica_fence SET mode='closed' WHERE id=1")
            sql.execSQL("DELETE FROM next_replica_fence WHERE id=1")
            sql.execSQL("UPDATE sync_control SET suppressOutbox=0 WHERE id=1")
        }
        val cold = openCurrent()
        assertFalse(db.isOpen)
        val store = RemoteTimerTerminalStorage(cold)
        val sealed = cold.withTransaction {
            assertEquals(setOf(row.sessionUuid), store.idsForHabit(row.habitUuid))
            requireNotNull(store.read(row.sessionUuid))
        }
        assertEquals(row, sealed.copy(evidenceHash = ""))
        assertTrue(sealed.evidenceHash.isNotEmpty())
        val stop = TestRollback()
        val failure = runCatching { cold.withTransaction { store.insert(witness(81)); throw stop } }.exceptionOrNull()
        assertTrue(failure is TestRollback)
        cold.withTransaction {
            assertNull(store.read(id(81)))
            assertEquals(sealed, store.read(row.sessionUuid))
        }
        cold.clearAllData()
        val cleared = openCurrent()
        cleared.withTransaction {
            val clean = RemoteTimerTerminalStorage(cleared)
            assertTrue(clean.idsForHabit(row.habitUuid).isEmpty())
            assertNull(clean.read(row.sessionUuid))
        }
    }

    @Test(timeout = 150_000) fun missingRenumberedExtraMixedAndTruncatedChunksFailReadWithoutOverwritingOriginal() = runBlocking<Unit> {
        val db = openCurrent()
        val store = RemoteTimerTerminalStorage(db)
        val row = witness()
        val other = witness(81).copy(prefixJson = "异".repeat(29_000))
        db.withTransaction { store.insert(row); store.insert(other) }
        val id = row.sessionUuid
        suspend fun damage(update: (SupportSQLiteDatabase) -> Unit) {
            val undo = TestRollback()
            val error = runCatching {
                db.withTransaction {
                    update(db.openHelper.writableDatabase)
                    assertTrue(runCatching { store.read(id) }.isFailure)
                    assertTrue(runCatching { store.insert(row) }.isFailure)
                    throw undo
                }
            }.exceptionOrNull()
            assertTrue(error is TestRollback)
            db.withTransaction { assertEquals(row, store.read(id)!!.copy(evidenceHash = "")) }
        }
        damage { it.execSQL("DELETE FROM remote_timer_terminals WHERE sessionUuid=? AND part=1", arrayOf(id)) }
        damage { it.execSQL("UPDATE remote_timer_terminals SET part=parts WHERE sessionUuid=? AND part=1", arrayOf(id)) }
        damage { it.execSQL("INSERT INTO remote_timer_terminals SELECT sessionUuid,parts,habitUuid,parts,totalBytes,evidenceHash,payload " +
            "FROM remote_timer_terminals WHERE sessionUuid=? AND part=0", arrayOf(id)) }
        damage { it.execSQL("UPDATE remote_timer_terminals SET payload=(SELECT payload FROM remote_timer_terminals WHERE sessionUuid=? AND part=1) " +
            "WHERE sessionUuid=? AND part=1", arrayOf(other.sessionUuid, id)) }
        damage { it.execSQL("UPDATE remote_timer_terminals SET habitUuid=? WHERE sessionUuid=? AND part=1", arrayOf(this@RemoteTimerTerminalStorageTest.id(66), id)) }
        damage { it.execSQL("UPDATE remote_timer_terminals SET payload=X'' WHERE sessionUuid=? AND part=parts-1", arrayOf(id)) }
    }

    @Test(timeout = 150_000) fun missingArchiveFenceRejectsColdControlledOpenBeforeAnyRepair() = runBlocking<Unit> {
        openCurrent().close()
        HabitDatabaseProvider.clearInstanceForTesting()
        raw(22) { it.execSQL("DROP TRIGGER replica_fence_remote_timer_terminals_delete") }
        assertTrue(runCatching { openCurrent() }.isFailure)
        raw(22) {
            assertEquals(0L, scalar(it, "SELECT count(*) FROM sqlite_master WHERE name='replica_fence_remote_timer_terminals_delete'"))
            assertEquals(3L, scalar(it, "SELECT count(*) FROM sqlite_master WHERE name LIKE 'count_trust_dirty_remote_timer_terminals_%'"))
        }
    }
}
