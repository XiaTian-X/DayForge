package com.dayforge.data.local

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.serialization.json.*
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/** Production 13→14 migration, final Room validation and cold reopen; no data reconstruction. */
@RunWith(AndroidJUnit4::class)
class NextChallengeMigrationTest {
    private lateinit var context: Context
    private var room: HabitDatabase? = null
    private val schema by lazy {
        Json.parseToJsonElement(InstrumentationRegistry.getInstrumentation().context.assets
            .open("com.dayforge.data.local.HabitDatabase/13.json").bufferedReader().use { it.readText() })
            .jsonObject.getValue("database").jsonObject
    }
    private val entities get() = schema.getValue("entities").jsonArray.map { it.jsonObject }
    @Before fun setup() {
        context = ApplicationProvider.getApplicationContext()
        check(context.packageName == "com.dayforge.testbed")
        HabitDatabaseProvider.clearInstanceForTesting(); context.deleteDatabase("habit_database")
        assertEquals("524307869b791fde05e3bd4497ef798b", schema.getValue("identityHash").jsonPrimitive.content)
    }
    @After fun cleanup() {
        room?.close(); HabitDatabaseProvider.clearInstanceForTesting(); context.deleteDatabase("habit_database")
    }
    private fun open(): SupportSQLiteDatabase {
        room?.close(); HabitDatabaseProvider.clearInstanceForTesting()
        room = HabitDatabaseProvider.getInstance(context)
        return room!!.openHelper.writableDatabase
    }
    private fun rows(db: SupportSQLiteDatabase, query: String) = db.query(query).use { c ->
        buildList { while (c.moveToNext()) add(List(c.columnCount) { i -> when (c.getType(i)) {
            android.database.Cursor.FIELD_TYPE_NULL -> null
            android.database.Cursor.FIELD_TYPE_BLOB -> "blob:" + c.getBlob(i).joinToString("") { "%02x".format(it) }
            else -> c.getString(i)
        } }) }
    }
    private fun snapshot(db: SupportSQLiteDatabase) = entities.associate { entity ->
        val table = entity.getValue("tableName").jsonPrimitive.content
        val columns = entity.getValue("fields").jsonArray.joinToString(",") { "`${it.jsonObject.getValue("columnName").jsonPrimitive.content}`" }
        table to rows(db, "SELECT $columns FROM `$table` ORDER BY rowid")
    }
    private fun ddl(db: SupportSQLiteDatabase) = rows(db, "SELECT type,name,tbl_name,sql FROM sqlite_master " +
        "WHERE name NOT LIKE 'sqlite_%' AND name NOT LIKE 'room_%' AND name NOT LIKE 'replica_fence_%' AND name NOT LIKE 'count_trust_dirty_%' AND tbl_name NOT IN ('count_trust_control','count_trust_root','count_trust_nodes','count_trust_routes','count_command_results','count_command_intents','count_command_status','count_command_recovery_roots','count_command_nodes','timer_metric_stops','remote_timer_terminals') AND tbl_name NOT IN ('next_replica_fence','next_recovery_audits','next_abandoned_requests','next_recovery_audit_payloads','next_config_imports','next_config_import_payloads','next_restart_materializations','next_restart_plan_proofs','next_sync_state','next_challenge_state','next_challenge_rounds','next_challenge_births') ORDER BY type,name")
    private fun seed(block: (SupportSQLiteDatabase) -> Unit = {}) {
        FrameworkSQLiteOpenHelperFactory().create(SupportSQLiteOpenHelper.Configuration.builder(context)
            .name("habit_database").callback(object : SupportSQLiteOpenHelper.Callback(13) {
                override fun onCreate(db: SupportSQLiteDatabase) {
                    entities.forEach { entity ->
                        val table = entity.getValue("tableName").jsonPrimitive.content
                        fun sql(value: JsonElement) = value.jsonPrimitive.content.replace("\${TABLE_NAME}", table)
                        db.execSQL(sql(entity.getValue("createSql")))
                        entity["indices"]?.jsonArray.orEmpty().forEach { db.execSQL(sql(it.jsonObject.getValue("createSql"))) }
                    }
                    schema.getValue("setupQueries").jsonArray.forEach { db.execSQL(it.jsonPrimitive.content) }
                }
                override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = error("Unexpected upgrade")
            }).build()).use { helper ->
            val db = helper.writableDatabase
            db.execSQL("INSERT INTO sync_control(id,suppressOutbox) VALUES(1,0)")
            db.execSQL("""INSERT INTO next_sync_state(accountId,serverInstanceId,syncEpoch,deviceId,generation,cursor,bootstrapHash,batchHash,id)
                VALUES('account','server','epoch','device',7,12,'frozen-bootstrap','frozen-batch',1)""")
            db.execSQL("""INSERT INTO next_request_origins(kind,requestId,queueId,protocol,accountId,serverInstanceId,syncEpoch,sourceHash,intentJson)
                VALUES('sync_operation','original',1,5,'account',NULL,NULL,'frozen-source','{"untouched":true}')""")
            db.execSQL("""INSERT INTO next_transmissions(kind,requestId,queueId,protocol,accountId,serverInstanceId,syncEpoch,deviceId,wireHash,wireBytes)
                VALUES('sync_operation','original',1,5,'account','server','epoch','device','frozen-wire',X'007FFF')""")
            SyncSchemaCallback.onOpen(db)
            block(db)
        }
    }
    @Test fun oldRowsDdlAndFrozenBytesSurviveWithoutInventingBirths() {
        var before = emptyMap<String, List<List<String?>>>()
        var structure = emptyList<List<String?>>()
        var cursorColumns = emptyList<List<String?>>()
        seed { before = snapshot(it); structure = ddl(it); cursorColumns = rows(it, "PRAGMA table_info(next_sync_state)") }
        assertEquals(25, entities.size)
        repeat(2) {
            val db = open()
            assertCurrentHabitSchema(db); assertEquals(before, snapshot(db)); assertEquals(structure, ddl(db))
            assertEquals(cursorColumns, rows(db, "PRAGMA table_info(next_sync_state)").dropLast(1))
            assertEquals(listOf(listOf("0")), rows(db, "SELECT challengeContract FROM next_sync_state"))
            for (table in listOf("next_challenge_rounds", "next_challenge_births", "next_challenge_state"))
                assertTrue(rows(db, "SELECT * FROM $table").isEmpty())
            assertTrue(rows(db, "PRAGMA foreign_key_check").isEmpty())
            assertEquals(listOf(listOf("ok")), rows(db, "PRAGMA integrity_check"))
        }
    }
    @Test fun occupiedNewTableFailsWithoutOverwritingOldRowsOrOriginalIdentity() {
        seed { it.execSQL("CREATE TABLE next_challenge_rounds(unproven TEXT)"); it.execSQL("INSERT INTO next_challenge_rounds VALUES('keep')") }
        assertNotNull(runCatching { open() }.exceptionOrNull())
        room!!.close()
        SQLiteDatabase.openDatabase(context.getDatabasePath("habit_database").path, null, SQLiteDatabase.OPEN_READONLY).use { raw ->
            assertEquals(13, raw.version)
            raw.rawQuery("SELECT * FROM next_sync_state", null).use { assertEquals(-1, it.getColumnIndex("challengeContract")) }
            raw.rawQuery("SELECT unproven FROM next_challenge_rounds", null).use { assertTrue(it.moveToFirst()); assertEquals("keep", it.getString(0)) }
            raw.rawQuery("SELECT identity_hash FROM room_master_table WHERE id=42", null).use {
                assertTrue(it.moveToFirst()); assertEquals("524307869b791fde05e3bd4497ef798b", it.getString(0))
            }
        }
    }
    @Test fun finalRoomValidationFailureRollsBackTableIndicesAndAllowsExactRetry() {
        seed { it.execSQL("ALTER TABLE one_time_transmissions RENAME TO unavailable_transmissions") }
        assertNotNull(runCatching { open() }.exceptionOrNull())
        room!!.close()
        SQLiteDatabase.openDatabase(context.getDatabasePath("habit_database").path, null, SQLiteDatabase.OPEN_READWRITE).use { raw ->
            assertEquals(13, raw.version)
            raw.rawQuery("SELECT * FROM next_sync_state", null).use { assertEquals(-1, it.getColumnIndex("challengeContract")) }
            raw.rawQuery("SELECT name FROM sqlite_master WHERE tbl_name='next_challenge_rounds'", null).use { assertFalse(it.moveToFirst()) }
            raw.execSQL("ALTER TABLE unavailable_transmissions RENAME TO one_time_transmissions")
        }
        assertCurrentHabitSchema(open())
    }
    @Test fun fakeVersion13IdentityCannotAcquireRoundAuthority() {
        seed { it.execSQL("UPDATE room_master_table SET identity_hash='unproven' WHERE id=42") }
        assertNotNull(runCatching { open() }.exceptionOrNull())
        room!!.close()
        SQLiteDatabase.openDatabase(context.getDatabasePath("habit_database").path, null, SQLiteDatabase.OPEN_READONLY).use { raw ->
            assertEquals(13, raw.version)
            raw.rawQuery("SELECT name FROM sqlite_master WHERE tbl_name='next_challenge_rounds'", null).use { assertFalse(it.moveToFirst()) }
        }
    }

    @Test(timeout = 150_000) fun finalRoomValidationRollsBackAllOldCellsAndSchemaBeforeRealRetry() {
        var original: JsonObject? = null
        var damaged: JsonObject? = null
        seed { sql ->
            original = migrationValidationImage(sql)
            // Keep the table so original COUNT dirty guards can install. The actual
            // generated Room TableInfo validator must reject this payload-column shape.
            sql.execSQL("ALTER TABLE one_time_transmissions RENAME COLUMN operationJson TO unavailable_operationJson")
            damaged = migrationValidationImage(sql)
        }
        val failure = runCatching { open() }.exceptionOrNull()
        requireFinalRoomMigrationValidationFailure(failure, "one_time_transmissions", "operationJson")
        room!!.close()
        SQLiteDatabase.openDatabase(context.getDatabasePath("habit_database").path, null, SQLiteDatabase.OPEN_READWRITE).use { raw ->
            assertEquals(13, raw.version)
            assertEquals(requireNotNull(damaged), migrationValidationImage(raw))
            raw.execSQL("ALTER TABLE one_time_transmissions RENAME COLUMN unavailable_operationJson TO operationJson")
            // Explicit repair may reformat DDL quoting; the failed migration above must
            // preserve all DDL, and this repair must preserve every typed data cell/rowid.
            assertEquals(requireNotNull(original).getValue("tables"), migrationValidationImage(raw).getValue("tables"))
        }
        val sql = open()
        assertCurrentHabitSchema(sql)
        CountCommandStorageInitialization.verifyMandatory(sql)
    }


}
