package com.dayforge.data.local

import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import java.time.LocalDate
import java.time.ZoneOffset
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.*

/** Stored v20 timer and observation rows have no relationship from an observation to a particular Stop. */
abstract class LegacyTimerHintUpgradeFixture : CountCommandMigrationFixture() {
    internal val withHistoryId = 101L
    internal val withoutHistoryId = 102L
    internal val withHistoryUuid get() = id(101)
    internal val withoutHistoryUuid get() = id(102)
    internal val withHistoryName = "Evening practice"
    internal val withoutHistoryName = "Morning practice"
    internal val historyMetricName = "Breath score"
    internal val historyNote = "Original independent measurement"
    internal val unrelatedNote = "Unrelated historical value"

    internal suspend fun upgradeLegacyTimerHints(): HabitDatabase {
        // Use the old controlled 19 -> 20 edge to produce its original authenticated primary.
        source { sql ->
            sql.execSQL("DELETE FROM next_rejections")
            sql.execSQL("DELETE FROM next_transmissions")
        }
        val schema20 = asset(20)
        val config = SupportSQLiteOpenHelper.Configuration.builder(context).name("habit_database")
            .callback(object : SupportSQLiteOpenHelper.Callback(20) {
                override fun onCreate(db: SupportSQLiteDatabase) = error("Expected the original v19 source")
                override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) {
                    check(oldVersion == 19 && newVersion == 20)
                    CountCommandMigration.migrate(db)
                    db.execSQL("UPDATE room_master_table SET identity_hash=? WHERE id=42",
                        arrayOf(schema20.getValue("identityHash").jsonPrimitive.content))
                }
            }).build()
        val original = CountTrustOpenHelperFactory(context).create(config).use { helper ->
            val sql = helper.writableDatabase
            assertEquals(20, sql.version)
            TimerMetricStopV21Schema.requireIdentity(sql, 20)
            sql.query("SELECT name FROM sqlite_master WHERE name='timer_metric_stops'").use { assertFalse(it.moveToFirst()) }
            sql.beginTransaction()
            try {
                populateV20(sql)
                val witness = businessWitness(sql)
                sql.setTransactionSuccessful()
                witness
            } finally { sql.endTransaction() }
        }
        // Exact fe2e5819 StableHabitBinding/HabitDevicePreferences JSON, including the explicit
        // nullable generation. Hash suffixes are pinned v20 fixture bytes, independent of the reader.
        migrationPreferenceStore.edit { values ->
            for ((habit, hash) in listOf(
                withHistoryUuid to "c27927ee21424c52450b59ef6ef3f8c95aa071c216e282ebe2f72f8137681114",
                withoutHistoryUuid to "5e1504be8d5275813ca0f43fcdae383004ee584cb09db1856825eb8a1051257c"
            )) {
                val binding = """{"accountId":"${id(1)}","serverInstanceId":"${id(2)}","provisionalAuthenticationGeneration":null,"habitUuid":"$habit"}"""
                val key = stringPreferencesKey("stable_habit_preferences_v1_$hash")
                check(values[key] == null)
                values[key] = """{"binding":$binding,"pending":true,"pendingEpoch":"${id(3)}"}"""
            }
        }
        return openCurrent().also { db ->
            val sql = db.openHelper.writableDatabase
            assertEquals(CURRENT_HABIT_VERSION, sql.version)
            TimerMetricStopV21Schema.requireIdentity(sql, CURRENT_HABIT_VERSION)
            assertEquals(original, businessWitness(db))
            sql.query("SELECT 1 FROM timer_metric_stops").use { assertFalse(it.moveToFirst()) }
        }
    }

    internal fun businessWitness(db: HabitDatabase): JsonObject = businessWitness(db.openHelper.writableDatabase)

    private fun businessWitness(sql: SupportSQLiteDatabase): JsonObject {
        val rows = snapshot(sql).contents.getValue("tables").jsonObject
        val tables = listOf("habits", "metrics", "habit_metric_links", "metric_logs", "completions", "timelogs",
            "timer_segments", "timelog_day_allocations", "sync_outbox", "timer_command_outbox",
            "local_fact_submissions", "completion_metric_prompts", "count_command_results", "count_command_intents",
            "count_command_status", "next_request_origins", "next_transmissions", "next_acceptances")
        return JsonObject(tables.associateWith(rows::getValue))
    }

    private fun populateV20(sql: SupportSQLiteDatabase) {
        val day = LocalDate.now(ZoneOffset.UTC).minusDays(1)
        val midnight = day.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()
        val first = midnight + 12 * 3_600_000L
        for ((habit, name) in listOf(withHistoryId to withHistoryName, withoutHistoryId to withoutHistoryName)) {
            sql.execSQL("""INSERT INTO habits
                (id,name,description,habitType,iconResId,colorHex,schedule,targetValue,isCountdown,isActive,
                 uuid,failMode,activityRate,activityRateUpdatedAt,createdAt,updatedAt)
                VALUES(?,?,'','TIMER',1,'#123456','{"type":"daily"}',1,0,1,?,'STRICT',100,?,?,?)""",
                arrayOf<Any>(habit, name, id(habit.toInt()), first, first, first))
        }
        val metrics = listOf(201 to historyMetricName, 202 to "Tempo", 203 to "Unlinked score")
        for ((metric, name) in metrics) {
            sql.execSQL("""INSERT INTO metrics
                (id,name,description,unit,decimalPlaces,aggregationType,iconResId,colorHex,isActive,uuid,createdAt,updatedAt)
                VALUES(?,?,'','points',1,'average',1,'#123456',1,?,?,?)""",
                arrayOf<Any>(metric, name, id(metric), first, first))
        }
        for ((habit, metric) in listOf(101 to 201, 102 to 202)) {
            sql.execSQL("""INSERT INTO habit_metric_links
                (habitId,habitUuid,metricId,metricUuid,coefficient,showInHabitDetail,promptOnComplete,isActive,uuid,createdAt,updatedAt)
                VALUES(?,?,?,?,1,1,1,1,?,?,?)""", arrayOf<Any>(habit, id(habit), metric, id(metric), id(habit + 200), first, first))
        }
        // Reconstruct the v20 persisted terminal shape, including the two original commands,
        // segment and UTC day allocation. Neither old timer has a per-Stop observation receipt.
        for ((habit, sequenceBase) in listOf(101 to 400, 102 to 500)) {
            val session = id(sequenceBase)
            val start = first + (habit - 101) * 3_600_000L
            val end = start + 60_000L
            sql.execSQL("""INSERT INTO timelogs
                (habitId,startTime,endTime,durationSeconds,isPaused,accumulatedPauseMillis,timerNextCommandSequence,
                 timerControlGeneration,timerLastCommandAt,timerTimezone,timerActiveElapsedMillis,date,uuid,createdAt,updatedAt)
                VALUES(?,?,?,60,0,0,3,1,?,'UTC',60000,?,?,?,?)""", arrayOf<Any>(habit, start, end, end, midnight, session, start, end))
            sql.execSQL("INSERT INTO timer_segments(sessionUuid,sequence,startedAt,endedAt) VALUES(?,1,?,?)",
                arrayOf<Any>(session, start, end))
            sql.execSQL("""INSERT INTO timelog_day_allocations(sessionUuid,habitId,localDate,localDateEpoch,timezone,durationMillis)
                VALUES(?,?,?,?,'UTC',60000)""", arrayOf<Any>(session, habit, day.toString(), midnight))
            sql.execSQL("""INSERT INTO timer_command_outbox
                (commandId,sessionUuid,sequence,commandType,occurredAt,expectedControlGeneration,activityUuid,timezone,attemptCount,createdAt)
                VALUES(?,?,1,'start',?,0,?,'UTC',0,?)""", arrayOf<Any>(id(sequenceBase + 1), session, start, id(habit), start))
            sql.execSQL("""INSERT INTO timer_command_outbox
                (commandId,sessionUuid,sequence,commandType,occurredAt,expectedControlGeneration,activeElapsedMillis,attemptCount,createdAt)
                VALUES(?,?,2,'stop',?,1,60000,0,?)""", arrayOf<Any>(id(sequenceBase + 2), session, end, end))
        }
        for ((metric, note) in listOf(201 to historyNote, 203 to unrelatedNote)) {
            val at = first + 900_000L
            sql.execSQL("""INSERT INTO metric_logs
                (metricId,date,value,unit,note,uuid,createdAt,updatedAt,recordedTimezone,recordedLocalDate,timeMetadataSource)
                VALUES(?,?,7.5,'points',?,?,?,?,'UTC',?,'captured')""",
                arrayOf<Any>(metric, at, note, id(metric + 400), at, at, day.toString()))
        }
        // The real v20 sync triggers produced both original metric operations.
        sql.query("SELECT entityUuid FROM sync_outbox WHERE recordType='metric_log' ORDER BY entityUuid").use { cursor ->
            assertEquals(listOf(id(601), id(603)), buildList { while (cursor.moveToNext()) add(cursor.getString(0)) })
        }
    }
}
