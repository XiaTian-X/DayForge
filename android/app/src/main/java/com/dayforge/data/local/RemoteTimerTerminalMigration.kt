package com.dayforge.data.local

import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import java.util.Locale

/** Exactly the Room 21 -> 22 additions. Existing timers, local segments and receipts remain untouched. */
object RemoteTimerTerminalMigration : Migration(21, 22) {
    internal const val VERSION = 22
    internal const val ROOM_IDENTITY = "521071623eadab6b520bd0ae98b85093"
    internal const val TABLE = "remote_timer_terminals"
    internal const val INDEX_NAME = "index_remote_timer_terminals_habitUuid"
    internal const val CREATE = "CREATE TABLE `remote_timer_terminals` (`sessionUuid` TEXT NOT NULL, `part` INTEGER NOT NULL, " +
        "`habitUuid` TEXT NOT NULL, `parts` INTEGER NOT NULL, `totalBytes` INTEGER NOT NULL, `evidenceHash` TEXT NOT NULL, " +
        "`payload` BLOB NOT NULL, PRIMARY KEY(`sessionUuid`, `part`))"
    internal const val INDEX = "CREATE INDEX `index_remote_timer_terminals_habitUuid` ON `remote_timer_terminals` (`habitUuid`)"
    internal val objects: Map<String, Pair<String, String?>> by lazy {
        buildMap {
            put(TABLE, "table" to CREATE)
            put("sqlite_autoindex_${TABLE}_1", "index" to null)
            put(INDEX_NAME, "index" to INDEX)
            NextReplicaFenceSql.terminalDefinitions().forEach { (name, ddl) ->
                put(name, "trigger" to ddl.replaceFirst("CREATE TRIGGER IF NOT EXISTS ", "CREATE TRIGGER "))
            }
            CountTrustSchema.terminalDirtyTriggers.forEach { (name, ddl) -> put(name, "trigger" to ddl) }
        }
    }

    private val reservedNames by lazy { objects.keys.mapTo(hashSetOf()) { it.lowercase(Locale.ROOT) } }

    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL(CREATE)
        db.execSQL(INDEX)
        NextReplicaFenceSql.terminalDefinitions().values.forEach(db::execSQL)
        if (CountTrustRuntime.isControlledDatabase(db)) CountTrustSchema.terminalDirtyTriggers.values.forEach(db::execSQL)
    }

    internal fun requireEmpty(db: SupportSQLiteDatabase) {
        check(db.inTransaction())
        db.query("SELECT 1 FROM main.remote_timer_terminals LIMIT 1").use { check(!it.moveToFirst()) { "REMOTE_TIMER_MIGRATION_NOT_EMPTY" } }
    }

    internal fun previousSchema(rows: List<List<String?>>): List<List<String?>> = strip(rows, objects)

    /** An unowned Room installation has neither the original nor the new COUNT guards. */
    internal fun previousUnownedSchema(rows: List<List<String?>>): List<List<String?>> {
        require(rows.none { it.getOrNull(1)?.startsWith(CountTrustSchema.DIRTY_PREFIX, ignoreCase = true) == true })
        return strip(rows, objects - CountTrustSchema.terminalDirtyTriggers.keys)
    }

    private fun strip(rows: List<List<String?>>, definitions: Map<String, Pair<String, String?>>): List<List<String?>> {
        val seen = mutableSetOf<String>()
        val previous = rows.filter { row ->
            require(row.size == 4 && row.take(3).all { it != null })
            val name = requireNotNull(row[1])
            val expected = definitions[name]
            if (expected == null) {
                require(!TABLE.equals(row[2], ignoreCase = true) && name.lowercase(Locale.ROOT) !in reservedNames)
                true
            } else {
                require(seen.add(name) && row[0] == expected.first && row[2] == TABLE && row[3] == expected.second) {
                    "REMOTE_TIMER_MIGRATION_SCHEMA_CHANGED"
                }
                false
            }
        }
        require(seen == definitions.keys) { "REMOTE_TIMER_MIGRATION_OBJECT_MISSING" }
        return previous
    }
}
