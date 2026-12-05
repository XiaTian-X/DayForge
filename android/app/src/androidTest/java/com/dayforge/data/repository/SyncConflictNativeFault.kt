package com.dayforge.data.repository

import android.database.sqlite.SQLiteConstraintException
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import org.junit.Assert.*

/** The production controlled helper remains outside this native test connection. Only the
 * selected row/operation fails; the connection-local trigger disappears on the original reopen. */
internal class SyncConflictNativeFault : SupportSQLiteOpenHelper.Factory {
    enum class Operation(val event: String, val table: String, val rowKey: String, private val originalError: String? = null) {
        CONFLICT_INSERT("INSERT", "sync_conflicts", "NEW.localEntityUuid"),
        OUTBOX_INSERT("INSERT", "sync_outbox", "NEW.entityUuid"),
        RESOLUTION_UPDATE("UPDATE OF status", "sync_conflicts", "OLD.id"),
        DEAD_LETTER_DELETE("DELETE", "sync_outbox", "OLD.id"),
        BUSINESS_OUTBOX_INSERT("INSERT", "sync_outbox", "NEW.entityUuid", "test outbox failure");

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

    fun arm(operation: Operation, rowKey: Any) {
        check(armed == null && (rowKey is String || rowKey is Long))
        val raw = helper.writableDatabase
        val version = onWriter(raw) {
            val before = scalar(raw, "PRAGMA main.schema_version")
            val literal = raw.query("SELECT quote(?)", arrayOf<Any?>(rowKey)).use {
                check(it.moveToFirst())
                it.getString(0)
            }
            raw.execSQL("CREATE TEMP TRIGGER sync_conflict_native_fault BEFORE ${operation.event} " +
                "ON main.${operation.table} WHEN ${operation.rowKey} = $literal " +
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
