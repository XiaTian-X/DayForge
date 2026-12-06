package com.dayforge.data.local

import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

internal const val CURRENT_HABIT_VERSION = 22

/** Exact committed final schema identity; frozen migration source identities stay literal. */
internal fun currentHabitIdentity(): String = Json.parseToJsonElement(
    InstrumentationRegistry.getInstrumentation().context.assets
        .open("com.dayforge.data.local.HabitDatabase/$CURRENT_HABIT_VERSION.json").bufferedReader().use { it.readText() })
    .jsonObject.getValue("database").jsonObject.getValue("identityHash").jsonPrimitive.content

/** Check the precise added schema as well as the existing fixtures' historical business rows and DDL. */
internal fun assertCurrentHabitSchema(sql: androidx.sqlite.db.SupportSQLiteDatabase) {
    org.junit.Assert.assertEquals(CURRENT_HABIT_VERSION, sql.version)
    val rows = sql.query("SELECT type,name,tbl_name,sql FROM main.sqlite_master ORDER BY name").use { c ->
        buildList { while (c.moveToNext()) add(List(4) { i -> if (c.isNull(i)) null else c.getString(i) }) }
    }
    val unenrolled = !CountTrustRuntime.isControlledDatabase(sql) &&
        sql.query("SELECT 1 FROM main.count_trust_control LIMIT 1").use { !it.moveToFirst() }
    val historical = if (unenrolled) RemoteTimerTerminalMigration.previousUnownedSchema(rows)
        else RemoteTimerTerminalMigration.previousSchema(rows)
    TimerMetricStopV21Schema.previousSchema(historical)
    sql.query("SELECT identity_hash FROM room_master_table WHERE id=42").use {
        org.junit.Assert.assertTrue(it.moveToNext())
        org.junit.Assert.assertEquals(currentHabitIdentity(), it.getString(0))
        org.junit.Assert.assertFalse(it.moveToNext())
    }
}
