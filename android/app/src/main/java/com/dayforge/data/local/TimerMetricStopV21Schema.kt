package com.dayforge.data.local

import android.database.Cursor
import androidx.sqlite.db.SupportSQLiteDatabase
import java.util.Collections
import java.util.Locale

/** The entire v20 -> v21 physical delta. Strip only exact owned definitions, preserving every
 * byte and the order of every retained sqlite_master row. Table contents remain account-local. */
internal object TimerMetricStopV21Schema {
    const val VERSION = 21
    const val ROOM_V20 = "73032af79771976bf5fd94d2715d5119"
    const val ROOM_V21 = "36d6886fb19473819c5eebf42c2a9c4f"
    private const val table = TimerMetricStopMigration.TABLE
    internal val guards: Map<String, String> get() = NextReplicaFenceSql.timerStopDefinitions()
    private val objects by lazy {
        buildMap<String, Pair<String, String?>> {
            put(table, "table" to TimerMetricStopMigration.CREATE)
            put("sqlite_autoindex_${table}_1", "index" to null)
            put("index_timer_metric_stops_habitUuid", "index" to TimerMetricStopMigration.INDEX)
            guards.forEach { (name, ddl) -> put(name, "trigger" to ddl.replaceFirst("CREATE TRIGGER IF NOT EXISTS ", "CREATE TRIGGER ")) }
        }
    }
    val names: Set<String> get() = objects.keys
    fun previousSchema(current: List<List<String?>>): List<List<String?>> {
        val matched = mutableSetOf<String>()
        val previous = ArrayList<List<String?>>(current.size)
        for (row in current) {
            require(row.size == 4 && row.take(3).all { it != null }) { "COMMAND_SCHEMA_ROW" }
            val name = requireNotNull(row[1])
            val definition = objects[name]
            if (definition != null) {
                require(matched.add(name) && row[0] == definition.first && row[2] == table && row[3] == definition.second) {
                    "TIMER_STOP_SCHEMA_CHANGED"
                }
            } else {
                require(!table.equals(row[2], ignoreCase = true) && name.lowercase(Locale.ROOT) !in objects) {
                    "TIMER_STOP_SCHEMA_UNEXPECTED"
                }
                previous.add(row)
            }
        }
        require(matched == names) { "TIMER_STOP_SCHEMA_MISSING" }
        return Collections.unmodifiableList(previous)
    }
    /** The actual file/permit supplies the version; a missing table never downgrades v21. */
    fun commandSchema(version: Int, rows: List<List<String?>>): List<List<String?>> = when (version) {
        20 -> rows
        VERSION -> previousSchema(rows)
        RemoteTimerTerminalMigration.VERSION -> previousSchema(RemoteTimerTerminalMigration.previousSchema(rows))
        else -> error("COMMAND_UNKNOWN_DATABASE_VERSION")
    }
    /** Only exact previous additive layouts may authenticate a still-signed pre-upgrade COUNT header. */
    fun priorAdditiveSchemas(version: Int, rows: List<List<String?>>, v20: List<List<String?>>): List<List<List<String?>>> =
        when (version) {
            20 -> emptyList()
            VERSION -> listOf(v20)
            RemoteTimerTerminalMigration.VERSION -> listOf(RemoteTimerTerminalMigration.previousSchema(rows), v20)
            else -> error("COMMAND_UNKNOWN_DATABASE_VERSION")
        }
    /** A newly created or upgraded v21 store may acquire STOP receipts only after its first commit. */
    fun requireInitialState(sql: SupportSQLiteDatabase, version: Int = VERSION) {
        check(sql.inTransaction())
        requireIdentity(sql, version)
        if (version == 22) RemoteTimerTerminalMigration.requireEmpty(sql)
        sql.query("SELECT 1 FROM main.timer_metric_stops LIMIT 1").use {
            check(!it.moveToFirst()) { "TIMER_STOP_MIGRATION_NOT_EMPTY" }
        }
    }
    fun requireIdentity(sql: SupportSQLiteDatabase, version: Int) {
        val expected = when (version) { 20 -> ROOM_V20; VERSION -> ROOM_V21; 22 -> RemoteTimerTerminalMigration.ROOM_IDENTITY; else -> error("COMMAND_UNKNOWN_DATABASE_VERSION") }
        sql.query("SELECT id,identity_hash FROM main.room_master_table ORDER BY id LIMIT 2").use {
            require(it.moveToFirst() && it.getType(0) == Cursor.FIELD_TYPE_INTEGER && it.getLong(0) == 42L &&
                it.getType(1) == Cursor.FIELD_TYPE_STRING && it.getString(1) == expected && !it.moveToNext()) { "TIMER_STOP_ROOM_IDENTITY" }
        }
    }
}
