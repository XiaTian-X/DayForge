package com.dayforge.data.local

import androidx.room.withTransaction
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.dayforge.data.repository.CountCommandNativeRows
import com.dayforge.data.repository.CountCommandRootAnchor
import com.dayforge.data.repository.CountCommandSchemaBridge
import com.dayforge.data.repository.CountTrustSeal
import kotlinx.serialization.json.*
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class TimerMetricStopTrustMigrationTest : CountCommandMigrationFixture() {
    private fun raw(version: Int, body: (SupportSQLiteDatabase) -> Unit) {
        FrameworkSQLiteOpenHelperFactory().create(SupportSQLiteOpenHelper.Configuration.builder(context).name("habit_database")
            .callback(object : SupportSQLiteOpenHelper.Callback(version) {
                override fun onCreate(db: SupportSQLiteDatabase) = error("Missing fixture")
                override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = error("Unexpected upgrade")
            }).build()).use { body(it.writableDatabase) }
    }

    /** Exercise the frozen 19 -> 20 controlled initialization and real Android Keystore MAC on
     * the original tables, before the 21 provider ever opens this file. */
    private suspend fun oldFile(): CountTrustSeal.Header {
        source { it.execSQL("INSERT INTO count_command_results VALUES('retained','input','fact',NULL,'历史计数','committed')") }
        CountTrustOpenHelperFactory(context).create(SupportSQLiteOpenHelper.Configuration.builder(context).name("habit_database")
            .callback(object : SupportSQLiteOpenHelper.Callback(20) {
                override fun onCreate(db: SupportSQLiteDatabase) = error("Missing v19 source")
                override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) {
                    check(oldVersion == 19 && newVersion == 20)
                    CountCommandMigration.migrate(db)
                    db.execSQL("UPDATE room_master_table SET identity_hash=? WHERE id=42", arrayOf(TimerMetricStopV21Schema.ROOM_V20))
                }
            }).build()).use { assertEquals(20, it.writableDatabase.version) }
        val access = access()
        lateinit var header: CountTrustSeal.Header
        raw(20) { sql ->
            sql.beginTransaction()
            try {
                header = oldCountRoot(sql, access, dirty = false)
                assertTrue(header.root.count > 0)
                val original = CountCommandStorageInitialization.verifyRootAnchor(sql)
                assertEquals(1L, original.header.legacyCount)
                assertEquals("LEGACY_UNENROLLED", original.native().mode)
                sql.setTransactionSuccessful()
            } finally { sql.endTransaction() }
        }
        return header
    }

    @Test(timeout = 150_000) fun signedV20HistoryMigratesWithoutChangingPrimaryAndOnlyProvedDerivedEnvelopeAdvances() = runBlocking<Unit> {
        val old = oldFile()
        var anchor: String? = null
        raw(20) { anchor = CountCommandRootAnchor.digest(CountCommandNativeRows(it) {}.root()) }
        val db = openCurrent()
        val sql = db.openHelper.writableDatabase
        assertEquals(CURRENT_HABIT_VERSION, sql.version)
        TimerMetricStopV21Schema.requireIdentity(sql, CURRENT_HABIT_VERSION)
        assertEquals(anchor, CountCommandRootAnchor.digest(CountCommandStorageInitialization.verifyRootAnchor(sql).native()))
        assertEquals(old, CountTrustSeal.read(sql))
        val access = access()
        db.withTransaction {
            requireNotNull(CountTrustRuntime.forDatabase(db)).maintenance(db) {
                assertTrue(CountCommandSchemaBridge.pending(db, access))
                CountCommandSchemaBridge.advance(db, access)
                assertFalse(CountCommandSchemaBridge.pending(db, access))
            }
        }
        val changed = requireNotNull(CountTrustSeal.read(sql))
        assertEquals(old.root, changed.root)
        assertEquals(old.generation, changed.generation)
        assertEquals(old.revision + 1L, changed.revision)
        assertTrue(CountTrustSeal().matches(changed, old.binding, schemaHash(sql)))
        sql.query("SELECT commandId,resultJson FROM count_command_results").use {
            assertTrue(it.moveToFirst()); assertEquals("retained", it.getString(0)); assertEquals("历史计数", it.getString(1))
            assertFalse(it.moveToNext())
        }
        sql.query("SELECT 1 FROM timer_metric_stops").use { assertFalse(it.moveToFirst()) }
        val cold = openCurrent().openHelper.writableDatabase
        assertEquals(anchor, CountCommandRootAnchor.digest(CountCommandStorageInitialization.verifyRootAnchor(cold).native()))
        assertEquals(changed, CountTrustSeal.read(cold))
    }

    @Test(timeout = 150_000) fun alteredV20PrimaryCannotBeReplacedByAnEmptyRootDuringUpgrade() = runBlocking<Unit> {
        oldFile()
        raw(20) { it.execSQL("UPDATE count_command_recovery_roots SET mac=zeroblob(32) WHERE id=1") }
        assertNotNull(runCatching { openCurrent() }.exceptionOrNull())
        raw(20) {
            TimerMetricStopV21Schema.requireIdentity(it, 20)
            it.query("SELECT count(*) FROM count_command_results").use { c -> assertTrue(c.moveToFirst()); assertEquals(1, c.getInt(0)) }
            it.query("SELECT name FROM sqlite_master WHERE name='timer_metric_stops'").use { c -> assertFalse(c.moveToFirst()) }
        }
    }

    @Test(timeout = 150_000) fun alteredDerivedNodeCannotBeResignedOrClassifiedAsAQualificationMiss() = runBlocking<Unit> {
        val old = oldFile()
        raw(20) { it.execSQL("UPDATE count_trust_nodes SET body=X'00' WHERE digest=?", arrayOf(old.root.digest)) }
        val db = openCurrent()
        val access = access()
        val error = runCatching {
            db.withTransaction { requireNotNull(CountTrustRuntime.forDatabase(db)).maintenance(db) {
                CountCommandSchemaBridge.advance(db, access)
            } }
        }.exceptionOrNull()
        assertTrue(error is CountCommandSchemaBridge.Invalid)
        assertEquals(old, CountTrustSeal.read(db.openHelper.writableDatabase))
    }

    @Test(timeout = 150_000) fun empty21ProjectsBackToExactNative20ButAStopCanNeverDisappearFromAnArchive() = runBlocking<Unit> {
        oldFile()
        lateinit var frozen: com.dayforge.data.repository.ReplicaStorageProof
        raw(20) { frozen = CountCommandMigrationFixture.snapshot(it) }
        val db = openCurrent()
        val current = db.withTransaction { com.dayforge.data.repository.NextReplicaStorageProof(db).readInTransaction() }
        val projected = requireNotNull(com.dayforge.data.repository.projectCountFixtureToV20(current))
        assertTrue("Retain each old table, typed cell, rootpage and native DDL", frozen.contents == projected.contents)
        assertEquals(frozen.hash, projected.hash)

        // This exercises the archive comparison only. The business writer has separate STOP-origin tests.
        val tables = current.contents.getValue("tables").jsonObject
        val populated = JsonObject(current.contents + ("tables" to JsonObject(tables +
            (TimerMetricStopMigration.TABLE to JsonArray(listOf(JsonObject(emptyMap())))))))
        val changed = com.dayforge.data.repository.ReplicaStorageProof(populated,
            com.dayforge.data.repository.syncPayloadHash(populated.toString()))
        assertNull(com.dayforge.data.repository.projectCountFixtureToV20(changed))
    }

    @Test(timeout = 150_000) fun coldCurrentStoreRejectsMissingStopFenceBeforeRoomCanRepairIt() = runBlocking<Unit> {
        val db = openCurrent()
        val first = CountCommandStorageInitialization.verifyRootAnchor(db.openHelper.writableDatabase)
        assertEquals("EMPTY", first.native().mode)
        db.close()
        HabitDatabaseProvider.clearInstanceForTesting()
        raw(CURRENT_HABIT_VERSION) { it.execSQL("DROP TRIGGER replica_fence_timer_metric_stops_update") }
        assertNotNull(runCatching { openCurrent() }.exceptionOrNull())
        raw(CURRENT_HABIT_VERSION) { it.query("SELECT name FROM sqlite_master WHERE name='replica_fence_timer_metric_stops_update'").use { c ->
            assertFalse(c.moveToFirst())
        } }
    }
}
