package com.dayforge.data.repository

import android.database.sqlite.SQLiteConstraintException
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import org.junit.Assert.*

/** The production controlled helper remains outside this native test connection. Only the
 * selected row/operation fails. The connection-local trigger is removed on cold reopen or
 * explicitly before repeating the exact configuration construction on the original writer. */
internal class SyncConflictNativeFault : SupportSQLiteOpenHelper.Factory {
    enum class Operation(val event: String, val table: String, val rowKey: String, private val originalError: String? = null) {
        CONFLICT_INSERT("INSERT", "sync_conflicts", "NEW.localEntityUuid"),
        OUTBOX_INSERT("INSERT", "sync_outbox", "NEW.entityUuid"),
        RESOLUTION_UPDATE("UPDATE OF status", "sync_conflicts", "OLD.id"),
        DEAD_LETTER_DELETE("DELETE", "sync_outbox", "OLD.id"),
        BUSINESS_OUTBOX_INSERT("INSERT", "sync_outbox", "NEW.entityUuid", "test outbox failure"),
        LATE_RATE_UPDATE("UPDATE OF activityRate", "habits", "NEW.id", "late activity failure"),
        IMPORT_LINK_INSERT("INSERT", "habit_metric_links", "NEW.uuid", "business construction fault");

        val errorMessage: String get() = originalError ?: "injected failure: $name"
    }

    private data class Armed(val raw: SupportSQLiteDatabase, val operation: Operation, val mainVersion: Long)
    private lateinit var helper: SupportSQLiteOpenHelper
    private var armed: Armed? = null

    override fun create(configuration: SupportSQLiteOpenHelper.Configuration): SupportSQLiteOpenHelper {
        check(configuration.context.packageName == "com.dayforge.testbed")
        return FrameworkSQLiteOpenHelperFactory().create(configuration).also { helper = it }
    }

    // Android's WAL reader connections have separate TEMP schemas. Install and inspect on the writer.
    private fun <T> onWriter(raw: SupportSQLiteDatabase, action: () -> T): T {
        check(!raw.inTransaction())
        raw.beginTransaction()
        try {
            val value = action()
            raw.setTransactionSuccessful()
            return value
        } finally { raw.endTransaction() }
    }

    private fun scalar(raw: SupportSQLiteDatabase, query: String) = raw.query(query).use {
        check(it.moveToFirst())
        it.getLong(0)
    }

    fun arm(operation: Operation, rowKey: Any, earlierHabitId: Long? = null) {
        check(armed == null && (rowKey is String || rowKey is Long))
        require((operation == Operation.LATE_RATE_UPDATE) == (earlierHabitId != null))
        val prerequisite = when (operation) {
            Operation.LATE_RATE_UPDATE -> {
                val earlier = requireNotNull(earlierHabitId)
                require(earlier > 0 && rowKey is Long && rowKey != earlier)
                // The second UPDATE must see the first cache write in this same transaction.
                " AND EXISTS(SELECT 1 FROM main.habits WHERE id=$earlier AND activityRateUpdatedAt>1)"
            }
            Operation.IMPORT_LINK_INSERT -> {
                require(rowKey is String && com.dayforge.domain.model.isContractUuid(rowKey))
                // The plan's two endpoints and both trigger-produced work items already exist.
                " AND EXISTS(SELECT 1 FROM main.habits WHERE id=NEW.habitId AND uuid=NEW.habitUuid)" +
                    " AND EXISTS(SELECT 1 FROM main.metrics WHERE id=NEW.metricId AND uuid=NEW.metricUuid)" +
                    " AND EXISTS(SELECT 1 FROM main.sync_outbox WHERE recordType='habit' AND entityUuid=NEW.habitUuid)" +
                    " AND EXISTS(SELECT 1 FROM main.sync_outbox WHERE recordType='metric' AND entityUuid=NEW.metricUuid)"
            }
            else -> ""
        }
        val raw = helper.writableDatabase
        val version = onWriter(raw) {
            val before = scalar(raw, "PRAGMA main.schema_version")
            val literal = raw.query("SELECT quote(?)", arrayOf<Any?>(rowKey)).use {
                check(it.moveToFirst())
                it.getString(0)
            }
            raw.execSQL("CREATE TEMP TRIGGER sync_conflict_native_fault BEFORE ${operation.event} " +
                "ON main.${operation.table} WHEN ${operation.rowKey} = $literal$prerequisite " +
                "BEGIN SELECT RAISE(ABORT, '${operation.errorMessage}'); END")
            assertEquals(1L, scalar(raw, "SELECT COUNT(*) FROM temp.sqlite_master WHERE name='sync_conflict_native_fault'"))
            assertEquals(before, scalar(raw, "PRAGMA main.schema_version"))
            before
        }
        armed = Armed(raw, operation, version)
    }

    fun requireRejected(failure: Throwable?) {
        val attempt = requireNotNull(armed)
        assertTrue("Expected native ${attempt.operation} rejection, got $failure", generateSequence(failure) { it.cause }
            .any { it is SQLiteConstraintException && it.message.orEmpty().contains(attempt.operation.errorMessage) })
        onWriter(attempt.raw) { assertEquals(attempt.mainVersion, scalar(attempt.raw, "PRAGMA main.schema_version")) }
    }

    fun releaseForImportRetry() {
        val previous = requireNotNull(armed)
        check(previous.operation == Operation.IMPORT_LINK_INSERT && helper.writableDatabase === previous.raw)
        onWriter(previous.raw) {
            previous.raw.execSQL("DROP TRIGGER temp.sync_conflict_native_fault")
            assertEquals(0L, scalar(previous.raw, "SELECT COUNT(*) FROM temp.sqlite_master WHERE name='sync_conflict_native_fault'"))
            assertEquals(previous.mainVersion, scalar(previous.raw, "PRAGMA main.schema_version"))
        }
        armed = null
    }

    fun requireReleasedByReopen() {
        val previous = requireNotNull(armed)
        assertFalse("The failed operation's native connection must have closed", previous.raw.isOpen)
        val current = helper.writableDatabase
        assertNotSame(previous.raw, current)
        onWriter(current) {
            assertEquals(0L, scalar(current, "SELECT COUNT(*) FROM temp.sqlite_master WHERE name='sync_conflict_native_fault'"))
            assertEquals(0L, scalar(current, "SELECT COUNT(*) FROM main.sqlite_master WHERE name='sync_conflict_native_fault'"))
        }
        armed = null
    }
}
