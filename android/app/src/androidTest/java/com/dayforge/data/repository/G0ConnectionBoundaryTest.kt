package com.dayforge.data.repository

import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteException
import android.os.SystemClock
import android.util.Log
import androidx.room.withTransaction
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.dayforge.data.local.HabitDatabaseProvider
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** G0 capability probes on the actual disk Room/FrameworkSQLite stack, never production data.
 * A TEMP nonce is observational evidence of connection continuity, not a production trust root.
 * No incremental validator is enabled by passing this class.
 */
@RunWith(AndroidJUnit4::class)
class G0ConnectionBoundaryTest : NextCoreRequestFixture() {
    // Keep the production Room builder, guarded handle and authenticated MAIN schema.
    // Only the first physical writer gets this empty, connection-local container.
    // No native handle or general DDL capability escapes the open callback.
    private object ProbeFactory : SupportSQLiteOpenHelper.Factory {
        const val NONCE_DDL = "CREATE TEMP TABLE g0_connection_nonce (nonce TEXT NOT NULL)"

        override fun create(configuration: SupportSQLiteOpenHelper.Configuration): SupportSQLiteOpenHelper {
            check(configuration.context.packageName == "com.dayforge.testbed" && configuration.name == "habit_database")
            val parent = configuration.callback
            val callback = object : SupportSQLiteOpenHelper.Callback(parent.version) {
                private var fresh = false
                override fun onConfigure(db: SupportSQLiteDatabase) = parent.onConfigure(db)
                override fun onCreate(db: SupportSQLiteDatabase) {
                    parent.onCreate(db)
                    fresh = true
                }
                override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) =
                    parent.onUpgrade(db, oldVersion, newVersion)
                override fun onDowngrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) =
                    parent.onDowngrade(db, oldVersion, newVersion)
                override fun onOpen(db: SupportSQLiteDatabase) {
                    parent.onOpen(db)
                    // Room sets up temp_store during open. Install only after that,
                    // in the writer, and never reinstall on a connection change.
                    if (!fresh) return
                    fresh = false
                    db.beginTransactionNonExclusive()
                    try {
                        db.execSQL(NONCE_DDL)
                        db.setTransactionSuccessful()
                    } finally { db.endTransaction() }
                }
                override fun onCorruption(db: SupportSQLiteDatabase) = parent.onCorruption(db)
            }
            return FrameworkSQLiteOpenHelperFactory().create(SupportSQLiteOpenHelper.Configuration.builder(configuration.context)
                .name(configuration.name).callback(callback).noBackupDirectory(configuration.useNoBackupDirectory).build())
        }
    }
    init { storage.isolatedBuilder = { HabitDatabaseProvider.build(it, nativeFactory = ProbeFactory) } }

    private val sql get() = db.openHelper.writableDatabase

    // A synthetic tombstone outside the seeded metric. Its timestamp is a durable
    // scalar for the WAL probe. Adding a MAIN table would retire the trusted owner.
    private val probeId = id(909)
    private val probeKey = "entityType='metric' AND entityUuid=?"
    private fun probeValue() = sql.query("SELECT updatedAt FROM main.sync_entity_state WHERE $probeKey",
        arrayOf<Any>(probeId)).use { cursor ->
        check(cursor.moveToFirst() && cursor.getType(0) == android.database.Cursor.FIELD_TYPE_INTEGER)
        cursor.getLong(0).also { check(!cursor.moveToNext()) }
    }
    private fun externalWrite(outside: SQLiteDatabase, value: Long) {
        outside.execSQL("UPDATE main.sync_entity_state SET updatedAt=? WHERE $probeKey", arrayOf<Any>(value, probeId))
    }

    private fun number(database: SupportSQLiteDatabase, query: String): Long = database.query(query).use {
        check(it.moveToFirst()); it.getLong(0)
    }
    private fun text(database: SupportSQLiteDatabase, query: String): String = database.query(query).use {
        check(it.moveToFirst()); it.getString(0)
    }
    private fun external(): SQLiteDatabase {
        check(app.packageName == "com.dayforge.testbed")
        return SQLiteDatabase.openDatabase(app.getDatabasePath("habit_database").path, null,
            SQLiteDatabase.OPEN_READWRITE or SQLiteDatabase.ENABLE_WRITE_AHEAD_LOGGING)
    }
    private suspend fun prepare(): String = db.withTransaction {
        assertEquals("wal", text(sql, "PRAGMA journal_mode"))
        val denied = runCatching { sql.execSQL(ProbeFactory.NONCE_DDL) }.exceptionOrNull()
        assertTrue(denied is IllegalStateException)
        assertEquals("COUNT_TRUST_SCHEMA_DDL_DENIED", denied?.message)
        assertEquals(0L, number(sql, "SELECT count(*) FROM temp.g0_connection_nonce"))
        assertEquals(0L, number(sql, "SELECT count(*) FROM main.sqlite_master WHERE name='g0_connection_nonce'"))
        val token = UUID.randomUUID().toString()
        sql.execSQL("INSERT INTO temp.g0_connection_nonce VALUES(?)", arrayOf(token))
        assertEquals(1L, number(sql, "SELECT count(*) FROM temp.g0_connection_nonce"))
        assertEquals(token, nonce())
        sql.execSQL("INSERT INTO main.sync_entity_state(entityType,entityUuid,revision,deleted,updatedAt) " +
            "VALUES('metric',?,1,1,0)", arrayOf(probeId))
        assertEquals(0L, probeValue())
        token
    }
    private fun nonce() = sql.query("SELECT nonce FROM temp.g0_connection_nonce LIMIT 2").use { cursor ->
        check(cursor.moveToFirst() && cursor.getType(0) == android.database.Cursor.FIELD_TYPE_STRING)
        cursor.getString(0).also { check(!cursor.moveToNext()) }
    }
    private fun version() = number(sql, "PRAGMA main.data_version")

    @Test fun hundredWriterTransactionsKeepConnectionNonceAndDoNotInvalidateOwnVersion() = runBlocking<Unit> {
        val token = prepare()
        val baseline = db.withTransaction { version() }
        val times = mutableListOf<Long>()
        repeat(100) { n ->
            val started = SystemClock.elapsedRealtimeNanos()
            withContext(if (n % 2 == 0) Dispatchers.IO else Dispatchers.Default) {
                db.withTransaction {
                    assertEquals(token, nonce())
                    assertEquals("Own COMMIT must not force a cold audit", baseline, version())
                    sql.execSQL("UPDATE main.sync_entity_state SET updatedAt=updatedAt+1 WHERE $probeKey", arrayOf(probeId))
                }
            }
            times += SystemClock.elapsedRealtimeNanos() - started
        }
        db.withTransaction {
            assertEquals(100L, probeValue())
            assertEquals(token, nonce()); assertEquals(baseline, version())
            Log.i("G0Connection", "sqlite=${text(sql, "SELECT sqlite_version()")} samples=100 " +
                "transaction_ns=${times.joinToString(",")}")
        }
    }

    @Test fun externalCommitAfterReleaseIsSeenBeforeNextProtectedRead() = runBlocking<Unit> {
        val token = prepare()
        val trusted = db.withTransaction { version() }
        external().use { outside -> externalWrite(outside, 7L) }
        db.withTransaction {
            assertEquals(token, nonce())
            assertNotEquals("Never replace the trusted version after releasing the transaction", trusted, version())
            assertEquals(7L, probeValue())
        }
    }

    @Test fun writerReservationExcludesExternalCommitUntilTheProtectedTransactionEnds() = runBlocking<Unit> {
        val token = prepare()
        external().use { outside ->
            outside.rawQuery("PRAGMA busy_timeout=100", null).use { check(it.moveToFirst()) }
            val trusted = db.withTransaction {
                val initial = version()
                coroutineScope {
                    val result = async(Dispatchers.IO) {
                        try { externalWrite(outside, 9L); false }
                        catch (failure: SQLiteException) {
                            check(failure.message.orEmpty().contains("locked", ignoreCase = true) ||
                                failure.message.orEmpty().contains("busy", ignoreCase = true))
                            true
                        }
                    }
                    assertTrue("An external writer committed inside the protected boundary", result.await())
                }
                assertEquals(initial, version())
                assertEquals(0L, probeValue())
                initial
            }
            externalWrite(outside, 9L)
            db.withTransaction {
                assertEquals(token, nonce()); assertNotEquals(trusted, version())
                assertEquals(9L, probeValue())
            }
        }
    }

    @Test fun confirmedRollbackRetainsOldVersionAndData() = runBlocking<Unit> {
        val token = prepare()
        val initial = db.withTransaction { version() }
        val deliberate = IllegalArgumentException("G0_EXPECTED_ROLLBACK")
        val failure = runCatching {
            db.withTransaction {
                sql.execSQL("UPDATE main.sync_entity_state SET updatedAt=10 WHERE $probeKey", arrayOf(probeId))
                assertEquals(10L, probeValue())
                throw deliberate
            }
        }.exceptionOrNull()
        assertSame(deliberate, failure)
        db.withTransaction {
            assertEquals(token, nonce()); assertEquals(initial, version())
            assertEquals(0L, probeValue())
        }
    }

    @Test fun reopeningCannotReuseTheOldConnectionNonce() = runBlocking<Unit> {
        prepare()
        storage.reopen()
        db.withTransaction {
            assertEquals(0L, number(sql, "SELECT count(*) FROM sqlite_temp_master WHERE name='g0_connection_nonce'"))
            assertEquals(0L, probeValue())
        }
    }

    @Test fun roomObserverMaintenanceDoesNotInvalidateTheWriterNonceOrOwnVersion() = runBlocking<Unit> {
        val token = prepare()
        val initial = db.withTransaction { version() }
        coroutineScope {
            val ready = CompletableDeferred<Unit>()
            val observed = async(Dispatchers.IO) {
                withTimeout(5000) { db.metricDao().observeMetricById(metric.id).onEach {
                    if (it?.name == metric.name) ready.complete(Unit)
                }.first { it?.name == "G0 updated" } }
            }
            withTimeout(5000) { ready.await() }
            db.withTransaction { db.metricDao().update(metric.copy(name = "G0 updated")) }
            assertEquals("G0 updated", observed.await()!!.name)
        }
        db.withTransaction {
            assertEquals(token, nonce()); assertEquals(initial, version())
            assertEquals("G0 updated", db.metricDao().getMetricById(metric.id)!!.name)
        }
    }
}
