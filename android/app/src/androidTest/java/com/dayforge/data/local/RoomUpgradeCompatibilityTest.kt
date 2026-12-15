package com.dayforge.data.local

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.room.withTransaction
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.cash.turbine.test
import com.dayforge.data.repository.NextReplicaCompatibilityViews
import com.dayforge.data.repository.NextReplicaStorageProof
import java.io.File
import java.util.UUID
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.*
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Library upgrade regression: fixtures use the committed old schema, not new Room-generated DDL. */
@RunWith(AndroidJUnit4::class)
class RoomUpgradeCompatibilityTest {
    @get:Rule val storage = PhysicalDatabaseRule()
    private lateinit var context: Context
    private val seedName = "room-upgrade-v2-${UUID.randomUUID()}.db"
    private val instant = 1789129800456L
    private fun committedSchema(version: Int): JsonObject {
        val text = InstrumentationRegistry.getInstrumentation().context.assets
            .open("com.dayforge.data.local.HabitDatabase/$version.json").bufferedReader().use { it.readText() }
        return Json.parseToJsonElement(text).jsonObject.getValue("database").jsonObject
    }
    private val schema by lazy { committedSchema(2) }
    private val tables get() = schema.getValue("entities").jsonArray.map {
        it.jsonObject.getValue("tableName").jsonPrimitive.content
    }

    @Before fun setup() {
        context = ApplicationProvider.getApplicationContext()
        check(context.packageName == "com.dayforge.testbed")
        // Deliberately pin the pre-upgrade identity: regenerating a changed schema cannot bless this fixture.
        assertEquals("62d3fb801611543fbe1062b9713ffd2c", schema.getValue("identityHash").jsonPrimitive.content)
    }

    private fun open(): HabitDatabase = storage.reopen()

    @After fun releaseSeed() {
        if (::context.isInitialized && context.packageName == "com.dayforge.testbed") {
            check(context.deleteDatabase(seedName) || !context.getDatabasePath(seedName).exists())
        }
    }

    private fun rows(db: SupportSQLiteDatabase, query: String): List<List<String?>> = db.query(query).use { cursor ->
        buildList {
            while (cursor.moveToNext()) add(List(cursor.columnCount) { column ->
                if (cursor.isNull(column)) null else cursor.getString(column)
            })
        }
    }

    private fun snapshot(db: SupportSQLiteDatabase) = tables.associateWith { table ->
        // Compare every original column, including frozen requests, across additive migrations.
        val columns = schema.getValue("entities").jsonArray.first {
            it.jsonObject.getValue("tableName").jsonPrimitive.content == table
        }.jsonObject.getValue("fields").jsonArray.joinToString(",") {
            "`${it.jsonObject.getValue("columnName").jsonPrimitive.content}`"
        }
        rows(db, "SELECT $columns FROM `$table` ORDER BY rowid")
    }

    private fun structure(db: SupportSQLiteDatabase) = rows(db,
        "SELECT type, name, sql FROM sqlite_master WHERE name NOT LIKE 'sqlite_%' " +
            "AND name NOT LIKE 'replica_fence_%' AND tbl_name NOT IN ('next_replica_fence','next_recovery_audits','next_abandoned_requests','next_recovery_audit_payloads','next_config_imports','next_config_import_payloads','next_restart_materializations','next_restart_plan_proofs','next_challenge_state','next_challenge_rounds','next_challenge_births','count_days','next_sync_state','next_rejections','next_structural_dependencies','next_structural_supersessions','local_fact_submissions', 'completion_metric_prompts', 'one_time_transmissions', 'next_recovery_state', 'next_request_origins', 'next_transmissions', 'next_acceptances') " +
            "AND NOT (type = 'table' AND name IN ('habits', 'completions', 'metrics')) " +
            "AND name NOT IN ('sync_habits_update','sync_metrics_update') ORDER BY type, name")

    private suspend fun historicalDdl(database: HabitDatabase, sql: SupportSQLiteDatabase): List<List<String?>> {
        val raw = database.withTransaction { NextReplicaStorageProof(database).readInTransaction() }
        val historical = NextReplicaCompatibilityViews.projected(raw)
        val versions = historical.map { it.contents.getValue("user_version").jsonPrimitive.int }
        assertEquals(listOf(21, 20, 19, 18), versions)
        for ((version, view) in versions.zip(historical)) {
            val master = view.contents.getValue("tables").jsonObject.getValue("room_master_table").jsonArray.single().jsonObject
            assertEquals(committedSchema(version).getValue("identityHash"), master.getValue("identity_hash").jsonObject.getValue("value"))
        }
        val retainedNames = historical.last().contents.getValue("schema").jsonArray.mapTo(mutableSetOf()) {
            it.jsonObject.getValue("name").jsonObject.getValue("value").jsonPrimitive.content
        }
        // Each compatibility edge validates its added objects. Compare the actual SQL
        // of the retained objects against the original, independently observed v2 DDL.
        return structure(sql).filter { it[1] in retainedNames }
    }

    private fun insert(db: SupportSQLiteDatabase, table: String, overrides: Map<String, Any?>) {
        val entity = schema.getValue("entities").jsonArray.first {
            it.jsonObject.getValue("tableName").jsonPrimitive.content == table
        }.jsonObject
        val values = ContentValues()
        entity.getValue("fields").jsonArray.forEach {
            val field = it.jsonObject
            if (field.getValue("notNull").jsonPrimitive.boolean) {
                val name = field.getValue("columnName").jsonPrimitive.content
                if (field.getValue("affinity").jsonPrimitive.content == "TEXT") values.put(name, "") else values.put(name, 0)
            }
        }
        overrides.forEach { (key, value) -> when (value) {
            null -> values.putNull(key)
            is String -> values.put(key, value)
            is Int -> values.put(key, value)
            is Long -> values.put(key, value)
            is Double -> values.put(key, value)
            else -> error("Unsupported fixture value")
        } }
        db.insert(table, SQLiteDatabase.CONFLICT_ABORT, values)
    }

    /** Synthetic stored-state fixture; this does not claim that a timer ran for real time. */
    private fun seed(assertSeed: (SupportSQLiteDatabase) -> Unit = {}) {
        val helper = FrameworkSQLiteOpenHelperFactory().create(SupportSQLiteOpenHelper.Configuration.builder(context)
            .name(seedName).callback(object : SupportSQLiteOpenHelper.Callback(2) {
                override fun onConfigure(db: SupportSQLiteDatabase) { db.setForeignKeyConstraintsEnabled(true) }
                override fun onCreate(db: SupportSQLiteDatabase) {
                    schema.getValue("entities").jsonArray.forEach { element ->
                        val entity = element.jsonObject
                        val table = entity.getValue("tableName").jsonPrimitive.content
                        fun sql(value: JsonElement) = value.jsonPrimitive.content.replace("\${TABLE_NAME}", table)
                        db.execSQL(sql(entity.getValue("createSql")))
                        entity.getValue("indices").jsonArray.forEach { db.execSQL(sql(it.jsonObject.getValue("createSql"))) }
                    }
                    schema.getValue("setupQueries").jsonArray.forEach { db.execSQL(it.jsonPrimitive.content) }
                }
                override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = error("Unexpected upgrade")
            }).build())
        helper.use {
            val db = it.writableDatabase
            insert(db, "habits", mapOf("id" to 1, "uuid" to "habit", "name" to "Stored habit", "habitType" to "CHECK_IN",
                "schedule" to "{\"type\":\"daily\"}", "failMode" to "STRICT", "isActive" to 1))
            insert(db, "habits", mapOf("id" to 2, "uuid" to "timer", "name" to "Stored timer", "habitType" to "TIMER",
                "schedule" to "{\"type\":\"daily\"}", "failMode" to "STRICT", "isActive" to 1))
            insert(db, "metrics", mapOf("id" to 1, "uuid" to "metric", "name" to "Stored metric", "unit" to "kg", "aggregationType" to "average"))
            val fact = mapOf("id" to 1, "date" to instant, "createdAt" to instant, "recordedTimezone" to "Pacific/Kiritimati",
                "recordedLocalDate" to "2026-09-12", "timeMetadataSource" to "captured")
            insert(db, "completions", fact + mapOf("habitId" to 1, "habitUuid" to "habit", "uuid" to "completion", "actualCompletedAt" to instant, "value" to 3))
            insert(db, "metric_logs", fact + mapOf("metricId" to 1, "uuid" to "observation", "value" to 12.25, "unit" to "kg"))
            insert(db, "habit_metric_links", mapOf("id" to 1, "habitId" to 1, "habitUuid" to "habit", "metricId" to 1,
                "metricUuid" to "metric", "uuid" to "link", "coefficient" to 1.5, "isActive" to 1))
            insert(db, "timelogs", mapOf("id" to 1, "habitId" to 2, "uuid" to "session", "startTime" to instant,
                "endTime" to instant + 60_000, "durationSeconds" to 60, "timerActiveElapsedMillis" to 60_000,
                "timerNextCommandSequence" to 3, "timerTimezone" to "Pacific/Kiritimati"))
            insert(db, "timer_segments", mapOf("id" to 1, "sessionUuid" to "session", "sequence" to 1,
                "startedAt" to instant, "endedAt" to instant + 60_000))
            insert(db, "timelog_day_allocations", mapOf("sessionUuid" to "session", "habitId" to 2,
                "localDate" to "2026-09-12", "localDateEpoch" to 20708L, "timezone" to "Pacific/Kiritimati", "durationMillis" to 60_000))
            insert(db, "timer_command_outbox", mapOf("id" to 1, "commandId" to "finish-command", "sessionUuid" to "session",
                "sequence" to 2, "commandType" to "finish", "occurredAt" to instant + 60_000, "activeElapsedMillis" to 60_000,
                "expectedRevision" to 1, "attemptCount" to 2, "lastError" to "response lost"))
            val queued = mapOf("recordType" to "completion", "entityUuid" to "completion", "wireEntityUuid" to "completion",
                "action" to "upsert", "payloadJson" to "{\"value\":3}", "attemptedAt" to instant, "attemptCount" to 2,
                "baseRevision" to 7, "basePayloadJson" to "{\"value\":2}", "lastError" to "response lost")
            insert(db, "sync_outbox", queued + mapOf("id" to 1, "operationId" to "pending-operation"))
            insert(db, "sync_outbox", queued + mapOf("id" to 2, "operationId" to "rejected-operation", "deadLetteredAt" to instant, "errorCode" to "conflict"))
            insert(db, "sync_entity_state", mapOf("entityType" to "activity_event", "entityUuid" to "completion", "revision" to 7,
                "payloadJson" to "{\"value\":2}", "payloadHash" to "stored-hash"))
            insert(db, "sync_conflicts", mapOf("id" to 1, "operationId" to "rejected-operation", "recordType" to "completion",
                "localEntityUuid" to "completion", "wireEntityUuid" to "completion", "entityType" to "activity_event",
                "action" to "upsert", "serverRevision" to 8, "localPayloadJson" to "{\"value\":3}", "serverPayloadJson" to "{\"value\":4}",
                "conflictingFieldsJson" to "[\"value\"]", "status" to "pending"))
            SyncSchemaCallback.onOpen(db)
            assertSeed(db)
        }
        val file = context.getDatabasePath(seedName)
        val wal = File(file.path + "-wal")
        check(file.isFile && file.length() in 1..67_108_864L)
        check(!wal.exists() || wal.length() == 0L)
        storage.restoreClosedDatabase(file.readBytes())
    }

    @Test fun committedSchemaAndEveryStoredTableSurviveOpenAndReopen() = runBlocking {
        var before = emptyMap<String, List<List<String?>>>()
        var ddl = emptyList<List<String?>>()
        seed { db -> before = snapshot(db); ddl = structure(db) }
        assertEquals(13, tables.size)
        before.forEach { (table, rows) -> assertTrue("Missing fixture for $table", rows.isNotEmpty()) }
        repeat(2) {
            val db = open()
            val sql = db.openHelper.writableDatabase
            assertCurrentHabitSchema(sql)
            assertEquals(before, snapshot(sql))
            assertEquals(ddl, historicalDdl(db, sql))
            assertEquals(listOf(listOf(null, null, null, null), listOf(null, null, null, null)),
                rows(sql, "SELECT completionPolicy, oneTimeConfirmedVersion, oneTimeConfirmedHeadEventUuid, " +
                    "oneTimeConfirmedCompletionEventUuid FROM habits ORDER BY id"))
            assertEquals(listOf(listOf(null, null, null, null)), rows(sql,
                "SELECT oneTimeAction, oneTimeExpectedVersion, oneTimeExpectedHeadEventUuid, oneTimeRevertsEventUuid FROM completions"))
            assertEquals(listOf(listOf("ok")), rows(sql, "PRAGMA integrity_check"))
            assertTrue(rows(sql, "PRAGMA foreign_key_check").isEmpty())
            val completion = db.completionDao().getCompletionByUuid("completion")!!
            assertEquals(instant, completion.actualCompletedAt)
            assertEquals("Pacific/Kiritimati", completion.recordedTimezone)
            assertEquals("2026-09-12", completion.recordedLocalDate)
            assertEquals(12.25, db.metricLogDao().getLogByUuid("observation")!!.value, 0.0)
            assertEquals(1, db.syncOutboxDao().count())
            assertEquals(1, db.syncOutboxDao().countDeadLetters())
        }
    }

    @Test fun upgradedDatabaseRetainsRollbackTriggersAndFlowInvalidation() = runBlocking {
        seed()
        val db = open()
        val habit = db.habitDao().getHabitById(1)!!
        val before = snapshot(db.openHelper.writableDatabase)
        val injected = IllegalStateException("rollback after business and trigger writes")
        val failure = runCatching {
            db.withTransaction {
                db.habitDao().update(habit.copy(name = "Rolled back"))
                assertEquals(2, db.syncOutboxDao().count())
                throw injected
            }
        }.exceptionOrNull()
        assertSame(injected, failure)
        assertEquals(before, snapshot(db.openHelper.readableDatabase))
        db.habitDao().getHabitByIdFlow(1).test {
            assertEquals(habit, awaitItem())
            db.syncOutboxDao().observePendingCount().test {
                assertEquals(1, awaitItem())
                db.withTransaction { db.habitDao().update(habit.copy(name = "Committed")) }
                assertEquals(2, awaitItem())
                cancelAndIgnoreRemainingEvents()
            }
            assertEquals("Committed", awaitItem()!!.name)
            cancelAndIgnoreRemainingEvents()
        }
        val afterCommit = snapshot(db.openHelper.readableDatabase)
        val reopened = open()
        assertEquals(afterCommit, snapshot(reopened.openHelper.readableDatabase))
        reopened.habitDao().update(habit.copy(name = "After reopen"))
        assertEquals(3, reopened.syncOutboxDao().count())
        assertEquals(listOf("pending-operation", "habit", "habit"), reopened.syncOutboxDao().getAll().map {
            if (it.id == 1L) it.operationId else it.entityUuid
        })
    }

    @Test fun closedDatabaseRejectsSuspendingReadsAndWritesWithoutChangingStoredData() = runBlocking {
        seed()
        val db = open()
        val habit = db.habitDao().getHabitById(1)!!
        val before = snapshot(db.openHelper.readableDatabase)
        db.close()
        assertFalse(db.isOpen)

        // Room's close contract must fail promptly, not reopen or silently accept late writes.
        val readFailure = withTimeout(5_000) {
            runCatching { db.habitDao().getHabitById(1) }.exceptionOrNull()
        }
        assertTrue("Expected closed-database error, got $readFailure", readFailure is IllegalStateException)
        val writeFailure = withTimeout(5_000) {
            runCatching { db.habitDao().update(habit.copy(name = "Late write")) }.exceptionOrNull()
        }
        assertTrue("Expected closed-database error, got $writeFailure", writeFailure is IllegalStateException)
        assertFalse(db.isOpen)

        val reopened = open()
        assertEquals(before, snapshot(reopened.openHelper.readableDatabase))
        assertEquals("Stored habit", reopened.habitDao().getHabitById(1)!!.name)
    }

    @Test fun rapidWritesReachLatestFlowValueAfterCollectorCancellationAndReopen() = runBlocking {
        seed()
        var expectedName = "Stored habit"
        repeat(3) { round ->
            val db = open()
            val habit = db.habitDao().getHabitById(1)!!
            val finalName = "Round $round write 4"
            db.habitDao().getHabitByIdFlow(1).test {
                assertEquals(expectedName, awaitItem()!!.name)
                repeat(5) { write ->
                    db.withTransaction {
                        db.habitDao().update(habit.copy(name = "Round $round write $write"))
                    }
                }
                // Invalidation may coalesce intermediate values, but must deliver the final commit.
                while (awaitItem()!!.name != finalName) { /* Turbine bounds each wait. */ }
                cancelAndIgnoreRemainingEvents()
            }
            assertEquals(finalName, db.habitDao().getHabitById(1)!!.name)
            assertEquals(1 + (round + 1) * 5, db.syncOutboxDao().count())
            expectedName = finalName
            db.close()
            assertFalse(db.isOpen)
        }
        val reopened = open()
        assertEquals(expectedName, reopened.habitDao().getHabitById(1)!!.name)
        assertEquals(16, reopened.syncOutboxDao().count())
    }
}
