package com.dayforge.data.repository

import android.database.sqlite.SQLiteConstraintException
import android.database.sqlite.SQLiteTransactionListener
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.SupportSQLiteStatement
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import com.dayforge.domain.model.isContractUuid
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.*

/** Inject only inside the original transaction, after preview and schema checks. No test DDL
 * survives a rollback or changes the signed schema that the independent cold owner must open.
 */
internal class ConfigImportSqlFault : SupportSQLiteOpenHelper.Factory {
    enum class Point { LINK, ORIGIN, RECEIPT, PREVIOUS_ACK, TERMINAL }
    private class Attempt(val point: Point, val id: String, val operations: Set<String>,
        val previous: String?, val next: String?) {
        @Volatile var reached = false
        @Volatile var changed = false
        @Volatile var endFailure: SQLiteConstraintException? = null
    }
    private val armed = AtomicReference<Attempt?>()
    private val receipt = ThreadLocal<Attempt?>()

    suspend fun expect(point: Point, id: String, operations: Set<String> = emptySet(),
        previous: String? = null, next: String? = null, block: suspend () -> Unit) {
        val attempt = Attempt(point, id, operations, previous, next)
        check(armed.compareAndSet(null, attempt))
        val failure = try { runCatching { block() }.exceptionOrNull() }
            finally { check(armed.compareAndSet(attempt, null)) }
        assertTrue("Expected rejection at $point", failure is Exception && failure !is kotlinx.coroutines.CancellationException)
        assertTrue("Did not reach the actual $point statement ($failure)", attempt.reached)
        when (point) {
            Point.PREVIOUS_ACK -> assertTrue("The trigger must damage the earlier ACK inside the new ACK transaction", attempt.changed)
            Point.RECEIPT -> {
                assertTrue("SQLite must reject the actual final COMMIT ($failure)", failure is SQLiteConstraintException)
                val original = requireNotNull(attempt.endFailure)
                assertTrue("Propagate the original SQLite END failure", generateSequence(failure) { it.cause }.any { it === original })
                assertTrue(failure?.message.orEmpty().contains("FOREIGN KEY constraint failed"))
            }
            else -> assertTrue("The real $point trigger must abort its statement ($failure)",
                failure is SQLiteConstraintException && failure.message.orEmpty().contains("CONFIG_TEST_${point.name}"))
        }
    }

    private fun target(sql: String): Point? {
        val text = sql.replace("`", "").lowercase()
        return when {
            text.startsWith("insert or replace into habit_metric_links (") -> Point.LINK
            text.startsWith("insert or abort into next_request_origins (") -> Point.ORIGIN
            text.startsWith("insert or abort into next_acceptances (") -> Point.PREVIOUS_ACK
            text.startsWith("update next_config_imports set state='local_committed',receipthash=? where importid=?") -> Point.RECEIPT
            text.startsWith("update next_config_imports set state='operations_accepted',receipthash=? where importid=?") -> Point.TERMINAL
            else -> null
        }
    }

    private fun <T> runStatement(raw: SupportSQLiteDatabase, point: Point, second: String?, execute: () -> T): T {
        val a = armed.get()?.takeIf { it.point == point && !it.reached } ?: return execute()
        check(raw.inTransaction())
        if (point == Point.RECEIPT || point == Point.TERMINAL) check(second == a.id)
        val phase = if (point == Point.LINK || point == Point.RECEIPT) "prepared" else "local_committed"
        raw.query("SELECT state FROM next_config_imports WHERE importId=?", arrayOf(a.id)).use {
            check(it.moveToFirst() && it.getString(0) == phase && !it.moveToNext())
        }
        if (point == Point.RECEIPT) {
            val result = execute()
            check(receipt.get() == null && a.operations.isNotEmpty())
            receipt.set(a)
            a.reached = true
            return result
        }
        val actor = when (point) {
            Point.LINK -> "BEFORE INSERT ON main.habit_metric_links"
            Point.ORIGIN -> "BEFORE INSERT ON main.next_request_origins"
            Point.TERMINAL -> "BEFORE UPDATE ON main.next_config_imports WHEN NEW.state='operations_accepted'"
            Point.PREVIOUS_ACK -> {
                check(second == a.next && isContractUuid(requireNotNull(a.next)) && isContractUuid(requireNotNull(a.previous)))
                "AFTER INSERT ON main.next_acceptances WHEN NEW.requestId='${a.next}'"
            }
            Point.RECEIPT -> error("Receipt handled above")
        }
        val damaged = "f".repeat(64)
        val body = if (point == Point.PREVIOUS_ACK)
            "UPDATE next_acceptances SET resultHash='$damaged' WHERE requestId='${a.previous}'"
        else "SELECT RAISE(ABORT,'CONFIG_TEST_${point.name}')"
        raw.execSQL("CREATE TEMP TRIGGER config_fault $actor BEGIN $body; END")
        a.reached = true
        // A failed statement leaves this transaction to roll back the trigger. For a successful
        // ACK INSERT, prove the actual side effect and remove the trigger before the final audit.
        val result = execute()
        if (point == Point.PREVIOUS_ACK) {
            raw.query("SELECT resultHash FROM next_acceptances WHERE requestId=?", arrayOf(requireNotNull(a.previous))).use {
                check(it.moveToFirst() && it.getString(0) == damaged && !it.moveToNext())
            }
            raw.execSQL("DROP TRIGGER temp.config_fault")
            a.changed = true
        }
        return result
    }

    private fun deferCommit(raw: SupportSQLiteDatabase, a: Attempt) {
        check(!a.changed)
        check(raw.inTransaction())
        raw.query("SELECT state FROM next_config_imports WHERE importId=?", arrayOf(a.id)).use {
            check(it.moveToFirst() && it.getString(0) == "local_committed")
        }
        // The real producer must have finished every original intent before this fault.
        val origins = raw.query("SELECT requestId FROM next_request_origins").use { c ->
            buildSet { while (c.moveToNext()) add(c.getString(0)) }
        }
        check(origins.containsAll(a.operations))
        raw.execSQL("CREATE TEMP TABLE config_parent(id INTEGER PRIMARY KEY)")
        raw.execSQL("CREATE TEMP TABLE config_deferred(id INTEGER REFERENCES config_parent(id) DEFERRABLE INITIALLY DEFERRED)")
        raw.execSQL("INSERT INTO config_deferred VALUES(99)")
        raw.query("PRAGMA temp.foreign_key_check(config_deferred)").use {
            check(it.moveToFirst() && it.getString(0) == "config_deferred" && it.getString(2) == "config_parent" && !it.moveToNext())
        }
        a.changed = true
    }

    override fun create(configuration: SupportSQLiteOpenHelper.Configuration): SupportSQLiteOpenHelper {
        check(configuration.context.packageName == "com.dayforge.testbed")
        val wrappers = java.util.IdentityHashMap<SupportSQLiteDatabase, SupportSQLiteDatabase>()
        fun wrap(raw: SupportSQLiteDatabase): SupportSQLiteDatabase = synchronized(wrappers) {
            wrappers.getOrPut(raw) {
                object : SupportSQLiteDatabase by raw {
                    override fun compileStatement(sql: String): SupportSQLiteStatement {
                        val statement = raw.compileStatement(sql)
                        val point = target(sql) ?: return statement
                        return object : SupportSQLiteStatement by statement {
                            private var second: String? = null
                            override fun bindString(index: Int, value: String) {
                                if (index == 2) second = value
                                statement.bindString(index, value)
                            }
                            override fun clearBindings() { second = null; statement.clearBindings() }
                            override fun execute() = runStatement(raw, point, second) { statement.execute() }
                            override fun executeInsert() = runStatement(raw, point, second) { statement.executeInsert() }
                            override fun executeUpdateDelete() = runStatement(raw, point, second) { statement.executeUpdateDelete() }
                        }
                    }
                    // Room can mark nested DAO writes successful before the producer's final audit.
                    // Count native frames on their owning thread and fault only the outer success.
                    private val depth = ThreadLocal<Int>()
                    private fun begin(open: () -> Unit) {
                        open()
                        depth.set((depth.get() ?: 0) + 1)
                    }
                    override fun beginTransaction() = begin { raw.beginTransaction() }
                    override fun beginTransactionNonExclusive() = begin { raw.beginTransactionNonExclusive() }
                    override fun beginTransactionReadOnly() = begin { raw.beginTransactionReadOnly() }
                    override fun beginTransactionWithListener(transactionListener: SQLiteTransactionListener) =
                        begin { raw.beginTransactionWithListener(transactionListener) }
                    override fun beginTransactionWithListenerNonExclusive(transactionListener: SQLiteTransactionListener) =
                        begin { raw.beginTransactionWithListenerNonExclusive(transactionListener) }
                    override fun beginTransactionWithListenerReadOnly(transactionListener: SQLiteTransactionListener) =
                        begin { raw.beginTransactionWithListenerReadOnly(transactionListener) }
                    override fun setTransactionSuccessful() {
                        if (depth.get() == 1) receipt.get()?.let { deferCommit(raw, it) }
                        raw.setTransactionSuccessful()
                    }
                    override fun endTransaction() {
                        val frames = depth.get() ?: return raw.endTransaction()
                        val pending = receipt.get()
                        try { raw.endTransaction() }
                        catch (failure: SQLiteConstraintException) {
                            if (frames == 1 && pending?.changed == true) pending.endFailure = failure
                            throw failure
                        } finally {
                            if (frames == 1) { depth.remove(); receipt.remove() }
                            else depth.set(frames - 1)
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
