package com.dayforge.data.repository

import android.database.Cursor
import android.database.sqlite.SQLiteConstraintException
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.SupportSQLiteStatement
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.*

/** Only the selected production write may install a fault, on its own SQLite writer.
 * The trigger or deferred FK lives in TEMP inside that transaction. Neither the signed
 * main schema nor the controlled owner's normal admission and END checks are replaced.
 */
internal class NextRecoveryAuditNativeFault : SupportSQLiteOpenHelper.Factory {
    enum class Actor(val prefix: String, val event: String) {
        MEMBER("INSERT INTO next_abandoned_requests VALUES(", "AFTER INSERT ON main.next_abandoned_requests"),
        ACK("INSERT OR ABORT INTO `next_acceptances` (", "AFTER INSERT ON main.next_acceptances"),
        CURSOR("UPDATE OR ABORT `next_sync_state` SET ", "AFTER UPDATE ON main.next_sync_state")
    }

    enum class Kind(val actor: Actor, val mutation: String, val observation: String) {
        TIMER(Actor.MEMBER, "UPDATE timer_segments SET startedAt=startedAt+1", "SELECT startedAt FROM main.timer_segments"),
        ONCE_VALUE(Actor.MEMBER, "UPDATE completions SET value=value+1", "SELECT value FROM main.completions"),
        ONCE_CREATED(Actor.MEMBER, "UPDATE completions SET createdAt=createdAt+1", "SELECT createdAt FROM main.completions"),
        CHECKPOINT(Actor.MEMBER, "UPDATE next_sync_state SET cursor=cursor+1", "SELECT cursor FROM main.next_sync_state"),
        ACK_HEADER(Actor.ACK, "UPDATE next_recovery_audits SET selectedCount=1", "SELECT selectedCount FROM main.next_recovery_audits"),
        CURSOR_HEADER(Actor.CURSOR, "UPDATE next_recovery_audits SET selectedCount=1", "SELECT selectedCount FROM main.next_recovery_audits"),
        CURSOR_HASH(Actor.CURSOR, "UPDATE next_abandoned_requests SET sourceHash='${"a".repeat(64)}'",
            "SELECT count(*) FROM main.next_abandoned_requests WHERE sourceHash<>'${"a".repeat(64)}'"),
        CURSOR_PAYLOAD(Actor.CURSOR, "UPDATE next_recovery_audit_payloads SET bytes=X'00' WHERE part=0",
            "SELECT count(*) FROM main.next_recovery_audit_payloads WHERE part=0 AND bytes<>X'00'"),
        DEFERRED_END(Actor.MEMBER, "", "")
    }

    private class Attempt(val kind: Kind) {
        @Volatile var writes = 0
        @Volatile var success = false
        @Volatile var ended = false
        @Volatile var engineFailure: SQLiteConstraintException? = null
    }

    private val selected = AtomicReference<Attempt?>()
    private val writer = ThreadLocal<Attempt>()

    fun arm(kind: Kind) = assertTrue(selected.compareAndSet(null, Attempt(kind)))

    fun requireRejected(failure: Throwable) {
        val attempt = requireNotNull(selected.getAndSet(null))
        assertTrue("No SQLite effect for ${attempt.kind} before failure: $failure", attempt.writes > 0)
        if (attempt.kind == Kind.DEFERRED_END) {
            assertTrue("The actual writer must reach setTransactionSuccessful", attempt.success)
            val original = requireNotNull(attempt.engineFailure)
            assertTrue("The original SQLite COMMIT error must reach the caller",
                generateSequence(failure) { it.cause }.any { it === original })
            assertTrue(original.message.orEmpty().contains("FOREIGN KEY constraint failed"))
        } else {
            assertTrue("The failed write must leave its transaction", attempt.ended)
            assertNull(attempt.engineFailure)
        }
    }

    private fun number(raw: SupportSQLiteDatabase, sql: String): Long = raw.query(sql).use {
        assertTrue(it.moveToFirst() && it.getType(0) == Cursor.FIELD_TYPE_INTEGER)
        it.getLong(0).also { _ -> assertTrue(!it.moveToNext()) }
    }

    private fun install(raw: SupportSQLiteDatabase, kind: Kind) {
        if (kind == Kind.DEFERRED_END) {
            assertTrue(number(raw, "PRAGMA foreign_keys") == 1L)
            raw.execSQL("CREATE TEMP TABLE recovery_commit_parent(id INTEGER PRIMARY KEY)")
            raw.execSQL("CREATE TEMP TABLE recovery_commit_guard(id INTEGER PRIMARY KEY,parent INTEGER," +
                "FOREIGN KEY(parent) REFERENCES recovery_commit_parent(id) DEFERRABLE INITIALLY DEFERRED)")
            raw.execSQL("INSERT INTO temp.recovery_commit_guard VALUES(1,99)")
            raw.query("PRAGMA temp.foreign_key_check(recovery_commit_guard)").use {
                assertTrue(it.moveToFirst() && it.getString(0) == "recovery_commit_guard" && it.getLong(1) == 1L &&
                    it.getString(2) == "recovery_commit_parent" && !it.moveToNext())
            }
        } else {
            raw.execSQL("CREATE TEMP TRIGGER recovery_audit_fault ${kind.actor.event} BEGIN ${kind.mutation}; END")
        }
    }

    private fun <T> execute(raw: SupportSQLiteDatabase, sql: String, statement: () -> T): T {
        val attempt = selected.get()?.takeIf { sql.startsWith(it.kind.actor.prefix) } ?: return statement()
        assertTrue(raw.inTransaction() && !attempt.ended)
        val kind = attempt.kind
        if (writer.get() == null) {
            assertTrue(attempt.writes == 0)
            install(raw, kind)
            writer.set(attempt)
        }
        assertTrue(writer.get() === attempt)
        val before = if (kind == Kind.DEFERRED_END) null else number(raw, kind.observation)
        val result = statement()
        assertTrue(raw.inTransaction() && number(raw, "SELECT changes()") == 1L)
        if (before != null) {
            val after = number(raw, kind.observation)
            when (kind) {
                Kind.ACK_HEADER, Kind.CURSOR_HEADER -> assertTrue(before > 1L && after == 1L)
                Kind.CURSOR_HASH, Kind.CURSOR_PAYLOAD -> assertTrue(before > 0L && after == 0L)
                else -> assertTrue(after == before + 1L)
            }
        }
        attempt.writes++
        return result
    }

    override fun create(configuration: SupportSQLiteOpenHelper.Configuration): SupportSQLiteOpenHelper {
        assertTrue(configuration.context.packageName == "com.dayforge.testbed")
        val wrappers = java.util.IdentityHashMap<SupportSQLiteDatabase, SupportSQLiteDatabase>()
        fun wrap(raw: SupportSQLiteDatabase): SupportSQLiteDatabase = synchronized(wrappers) {
            wrappers.getOrPut(raw) {
                object : SupportSQLiteDatabase by raw {
                    override fun execSQL(sql: String) = execute(raw, sql) { raw.execSQL(sql) }
                    override fun execSQL(sql: String, bindArgs: Array<out Any?>) = execute(raw, sql) { raw.execSQL(sql, bindArgs) }
                    override fun compileStatement(sql: String): SupportSQLiteStatement {
                        val statement = raw.compileStatement(sql)
                        // Room may cache the statement before the test arms its fault.
                        if (Actor.entries.none { sql.startsWith(it.prefix) }) return statement
                        return object : SupportSQLiteStatement by statement {
                            override fun execute() = execute(raw, sql) { statement.execute() }
                            override fun executeInsert() = execute(raw, sql) { statement.executeInsert() }
                            override fun executeUpdateDelete() = execute(raw, sql) { statement.executeUpdateDelete() }
                        }
                    }
                    override fun setTransactionSuccessful() {
                        raw.setTransactionSuccessful()
                        writer.get()?.success = true
                    }
                    override fun endTransaction() {
                        val attempt = writer.get() ?: return raw.endTransaction()
                        try {
                            raw.endTransaction()
                            if (!raw.inTransaction()) attempt.ended = true
                        } catch (failure: SQLiteConstraintException) {
                            attempt.engineFailure = failure
                            throw failure
                        } finally {
                            if (attempt.ended || attempt.engineFailure != null) writer.remove()
                        }
                    }
                }
            }
        }
        val parent = configuration.callback
        val callback = object : SupportSQLiteOpenHelper.Callback(parent.version) {
            override fun onConfigure(db: SupportSQLiteDatabase) = parent.onConfigure(wrap(db))
            override fun onCreate(db: SupportSQLiteDatabase) = parent.onCreate(wrap(db))
            override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) =
                parent.onUpgrade(wrap(db), oldVersion, newVersion)
            override fun onDowngrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) =
                parent.onDowngrade(wrap(db), oldVersion, newVersion)
            override fun onOpen(db: SupportSQLiteDatabase) = parent.onOpen(wrap(db))
            override fun onCorruption(db: SupportSQLiteDatabase) = parent.onCorruption(wrap(db))
        }
        val helper = FrameworkSQLiteOpenHelperFactory().create(SupportSQLiteOpenHelper.Configuration.builder(configuration.context)
            .name(configuration.name).callback(callback).noBackupDirectory(configuration.useNoBackupDirectory).build())
        return object : SupportSQLiteOpenHelper by helper {
            override val readableDatabase get() = wrap(helper.readableDatabase)
            override val writableDatabase get() = wrap(helper.writableDatabase)
        }
    }
}
