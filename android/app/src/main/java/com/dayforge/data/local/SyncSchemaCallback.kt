package com.dayforge.data.local

import androidx.room.RoomDatabase
import androidx.sqlite.db.SupportSQLiteDatabase

/** Installs schema objects that Room does not represent in exported entity metadata. */
internal object SyncSchemaCallback : RoomDatabase.Callback() {

    override fun onCreate(db: SupportSQLiteDatabase) {
        super.onCreate(db)
        if (CountTrustRuntime.isControlledDatabase(db)) CountTrustSchema.install(db, RemoteTimerTerminalMigration.VERSION)
        installSyncObjects(db, RemoteTimerTerminalMigration.VERSION)
    }

    override fun onOpen(db: SupportSQLiteDatabase) {
        super.onOpen(db)
        if (CountTrustRuntime.isControlledDatabase(db)) CountTrustSchema.preOpen(db)
        // Ensure known objects exist; never overwrite an existing definition.
        installSyncObjects(db)
    }

    /** Only the factory's original pre19 upgrade invokes this before first enrollment.
     * Existing19 files and ordinary opens retain their exact original path and definitions. */
    internal fun completeLegacyUpgradeBeforeCommandEnrollment(db: SupportSQLiteDatabase) {
        check(CountTrustRuntime.isControlledDatabase(db) && db.inTransaction())
        installSyncObjects(db, 19)
    }

    private fun installSyncObjects(database: SupportSQLiteDatabase, version: Int = database.version) {
        // Migration fixtures also open earlier schemas through this callback.
        val columns = database.query("PRAGMA table_info(habits)").use { cursor ->
            buildSet { while (cursor.moveToNext()) add(cursor.getString(1)) }
        }
        val hasAppearance = "appearance" in columns
        val habitAppearanceChanges = if (hasAppearance)
            " OR OLD.appearance IS NOT NEW.appearance OR OLD.completionPolicy IS NOT NEW.completionPolicy" else ""
        val planChanges = if ("planMetadata" in columns) " OR OLD.planMetadata IS NOT NEW.planMetadata" else ""
        val metricAppearanceChanges = if (hasAppearance) " OR OLD.appearance IS NOT NEW.appearance" else ""
        database.execSQL(
            "INSERT INTO sync_control(id, suppressOutbox) SELECT 1, 0 WHERE NOT EXISTS(SELECT 1 FROM sync_control WHERE id=1)"
        )
        createSyncTrigger(
            database = database,
            table = "habits",
            recordType = "habit",
            uuidColumn = "uuid",
            newReferenceExpression = "NEW.habitType",
            updateCondition =
                "OLD.name IS NOT NEW.name OR OLD.description IS NOT NEW.description OR " +
                    "OLD.habitType IS NOT NEW.habitType OR OLD.iconResId IS NOT NEW.iconResId OR " +
                    "OLD.colorHex IS NOT NEW.colorHex OR OLD.schedule IS NOT NEW.schedule OR " +
                    "OLD.targetValue IS NOT NEW.targetValue OR OLD.isCountdown IS NOT NEW.isCountdown OR " +
                    "OLD.isActive IS NOT NEW.isActive OR OLD.parentHabitId IS NOT NEW.parentHabitId OR " +
                    "OLD.targetCycles IS NOT NEW.targetCycles OR OLD.failMode IS NOT NEW.failMode OR " +
                    "OLD.goalSuccess IS NOT NEW.goalSuccess OR OLD.bestTime IS NOT NEW.bestTime" + habitAppearanceChanges + planChanges
        )
        createSyncTrigger(
            database = database,
            table = "completions",
            recordType = "completion",
            uuidColumn = "uuid",
            newReferenceExpression =
                "COALESCE(NEW.habitUuid, (SELECT uuid FROM habits WHERE id = NEW.habitId))",
            updateCondition =
                "OLD.date IS NOT NEW.date OR OLD.value IS NOT NEW.value OR " +
                    "OLD.actualCompletedAt IS NOT NEW.actualCompletedAt OR " +
                    "OLD.recordedTimezone IS NOT NEW.recordedTimezone OR " +
                    "OLD.recordedLocalDate IS NOT NEW.recordedLocalDate"
        )
        createSyncTrigger(
            database = database,
            table = "metrics",
            recordType = "metric",
            uuidColumn = "uuid",
            newReferenceExpression = null,
            updateCondition =
                "OLD.name IS NOT NEW.name OR OLD.description IS NOT NEW.description OR " +
                    "OLD.unit IS NOT NEW.unit OR OLD.decimalPlaces IS NOT NEW.decimalPlaces OR " +
                    "OLD.aggregationType IS NOT NEW.aggregationType OR " +
                    "OLD.targetDirection IS NOT NEW.targetDirection OR " +
                    "OLD.targetValue IS NOT NEW.targetValue OR " +
                    "OLD.targetValueUpper IS NOT NEW.targetValueUpper OR " +
                    "OLD.iconResId IS NOT NEW.iconResId OR OLD.colorHex IS NOT NEW.colorHex OR " +
                    "OLD.isActive IS NOT NEW.isActive" + metricAppearanceChanges
        )
        createSyncTrigger(
            database = database,
            table = "metric_logs",
            recordType = "metric_log",
            uuidColumn = "uuid",
            newReferenceExpression = "(SELECT uuid FROM metrics WHERE id = NEW.metricId)",
            updateCondition =
                "OLD.date IS NOT NEW.date OR OLD.value IS NOT NEW.value OR " +
                    "OLD.unit IS NOT NEW.unit OR OLD.note IS NOT NEW.note OR " +
                    "OLD.recordedTimezone IS NOT NEW.recordedTimezone OR " +
                    "OLD.recordedLocalDate IS NOT NEW.recordedLocalDate"
        )
        createSyncTrigger(
            database = database,
            table = "habit_metric_links",
            recordType = "link",
            uuidColumn = "uuid",
            newReferenceExpression = "NEW.habitUuid",
            updateCondition =
                "OLD.habitUuid IS NOT NEW.habitUuid OR OLD.metricUuid IS NOT NEW.metricUuid OR " +
                    "OLD.coefficient IS NOT NEW.coefficient OR " +
                    "OLD.showInHabitDetail IS NOT NEW.showInHabitDetail OR " +
                    "OLD.promptOnComplete IS NOT NEW.promptOnComplete OR " +
                    "OLD.isActive IS NOT NEW.isActive"
        )
        NextReplicaFenceSql.install(database, version)
    }

    private fun createSyncTrigger(
        database: SupportSQLiteDatabase,
        table: String,
        recordType: String,
        uuidColumn: String,
        newReferenceExpression: String?,
        updateCondition: String
    ) {
        val newReference = newReferenceExpression ?: "NULL"
        val oldReference = newReferenceExpression?.replace("NEW.", "OLD.") ?: "NULL"
        val outboxEnabled = "(SELECT suppressOutbox FROM sync_control WHERE id = 1) = 0"
        val createdAt = "CAST(strftime('%s','now') AS INTEGER) * 1000"

        database.execSQL(
            """
            CREATE TRIGGER IF NOT EXISTS sync_${table}_insert
            AFTER INSERT ON $table
            WHEN $outboxEnabled
            BEGIN
                INSERT INTO sync_outbox(
                    operationId, recordType, entityUuid, wireEntityUuid, action,
                    referenceUuid, payloadJson, baseRevision, attemptedAt,
                    attemptCount, lastError, createdAt
                ) VALUES(
                    ${uuidSql()}, '$recordType', NEW.$uuidColumn, NEW.$uuidColumn, 'upsert',
                    $newReference, NULL, NULL, NULL, 0, NULL, $createdAt
                );
            END
            """.trimIndent()
        )
        database.execSQL(
            """
            CREATE TRIGGER IF NOT EXISTS sync_${table}_update
            AFTER UPDATE ON $table
            WHEN $outboxEnabled AND ($updateCondition)
            BEGIN
                INSERT INTO sync_outbox(
                    operationId, recordType, entityUuid, wireEntityUuid, action,
                    referenceUuid, payloadJson, baseRevision, attemptedAt,
                    attemptCount, lastError, createdAt
                ) VALUES(
                    ${uuidSql()}, '$recordType', NEW.$uuidColumn, NEW.$uuidColumn, 'upsert',
                    $newReference, NULL, NULL, NULL, 0, NULL, $createdAt
                );
            END
            """.trimIndent()
        )
        database.execSQL(
            """
            CREATE TRIGGER IF NOT EXISTS sync_${table}_delete
            AFTER DELETE ON $table
            WHEN $outboxEnabled
            BEGIN
                INSERT INTO sync_outbox(
                    operationId, recordType, entityUuid, wireEntityUuid, action,
                    referenceUuid, payloadJson, baseRevision, attemptedAt,
                    attemptCount, lastError, createdAt
                ) VALUES(
                    ${uuidSql()}, '$recordType', OLD.$uuidColumn, OLD.$uuidColumn, 'delete',
                    $oldReference, NULL, NULL, NULL, 0, NULL, $createdAt
                );
            END
            """.trimIndent()
        )
    }

    private fun uuidSql(): String =
        "lower(hex(randomblob(4)) || '-' || hex(randomblob(2)) || '-4' || " +
            "substr(hex(randomblob(2)),2) || '-' || " +
            "substr('89ab',abs(random()) % 4 + 1,1) || substr(hex(randomblob(2)),2) || '-' || " +
            "hex(randomblob(6)))"
}
