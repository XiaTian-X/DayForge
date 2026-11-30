package com.dayforge.data.repository

import android.database.sqlite.SQLiteConstraintException
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.SupportSQLiteStatement
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import com.dayforge.domain.model.isContractUuid
import java.util.concurrent.atomic.AtomicBoolean
import org.junit.Assert.*

/** Fixed diagnostic actors below the production controlled connection. Trigger effects and
 * deferred FK failures execute in the original writer, without changing the signed MAIN DDL. */
internal class StructuralCausalNativeFault : SupportSQLiteOpenHelper.Factory {
    enum class Actor(val table: String, val target: String) {
        DEPENDENCY("next_structural_dependencies", "NEW.operationId IN (SELECT operationId FROM sync_outbox WHERE entityUuid=(SELECT target FROM causal_fault_gate) AND recordType='metric')"),
        REPLACEMENT("next_structural_supersessions", "NEW.originalId=(SELECT target FROM causal_fault_gate)"),
        DELETE("sync_outbox", "OLD.operationId=(SELECT target FROM causal_fault_gate)"),
        JOURNAL("next_transmissions", "NEW.kind='$NEXT_OPERATION' AND NEW.requestId=(SELECT replacementId FROM next_structural_supersessions WHERE originalId=(SELECT target FROM causal_fault_gate))"),
        RECEIPT("next_acceptances", "NEW.kind='$NEXT_OPERATION' AND NEW.requestId=(SELECT target FROM causal_fault_gate)")
    }

    enum class Fault(val actor: Actor, val effect: String, val witness: String? = null) {
        CAPTURE_ABORT(Actor.DEPENDENCY, "SELECT RAISE(ABORT,'causal capture failed')"),
        CAPTURE_IGNORE(Actor.DEPENDENCY, "SELECT RAISE(IGNORE)"),
        CAPTURE_QUEUE(Actor.DEPENDENCY, "UPDATE sync_outbox SET lastError='rewritten'", "SELECT count(*) FROM sync_outbox WHERE lastError='rewritten'"),
        CAPTURE_ORIGIN(Actor.DEPENDENCY, "UPDATE next_request_origins SET sourceHash='rewritten'", "SELECT count(*) FROM next_request_origins WHERE sourceHash='rewritten'"),
        CAPTURE_DEPENDENCY(Actor.DEPENDENCY, "UPDATE next_structural_dependencies SET originHash='rewritten'", "SELECT count(*) FROM next_structural_dependencies WHERE originHash='rewritten'"),
        REPLACE_ABORT(Actor.REPLACEMENT, "SELECT RAISE(ABORT,'causal replacement failed')"),
        REPLACE_IGNORE(Actor.REPLACEMENT, "SELECT RAISE(IGNORE)"),
        REPLACE_SOURCE(Actor.REPLACEMENT, "UPDATE next_structural_supersessions SET originalSourceHash='rewritten'", "SELECT count(*) FROM next_structural_supersessions WHERE originalSourceHash='rewritten'"),
        REPLACE_RECEIPT(Actor.REPLACEMENT, "UPDATE next_acceptances SET resultHash='rewritten'", "SELECT count(*) FROM next_acceptances WHERE resultHash='rewritten'"),
        RETIRE_IGNORE(Actor.DELETE, "SELECT RAISE(IGNORE)"),
        JOURNAL_DEVICE(Actor.JOURNAL, "UPDATE next_structural_supersessions SET deviceId='rewritten'", "SELECT count(*) FROM next_structural_supersessions WHERE deviceId='rewritten'"),
        JOURNAL_B(Actor.JOURNAL, renameOrigin("B"), changedOrigin("B")),
        JOURNAL_A(Actor.JOURNAL, renameOrigin("A"), changedOrigin("A")),
        COMMIT(Actor.REPLACEMENT, "INSERT INTO causal_fault_child VALUES(1,99)", "SELECT count(*) FROM causal_fault_child WHERE id=1 AND parent=99"),
        RECEIPT_SOURCE(Actor.RECEIPT, "UPDATE next_structural_supersessions SET originalSourceHash='bad'", "SELECT count(*) FROM next_structural_supersessions WHERE originalSourceHash='bad'");

        val abort get() = this == CAPTURE_ABORT || this == REPLACE_ABORT
        val ignore get() = this == CAPTURE_IGNORE || this == REPLACE_IGNORE || this == RETIRE_IGNORE
    }

    private class Attempt(val fault: Fault, val target: String) {
        val armed = AtomicBoolean(true)
        @Volatile var witnessed = false
        @Volatile var marked = false
        @Volatile var ended = false
        @Volatile var constraint: SQLiteConstraintException? = null
    }

    private val installOnce = AtomicBoolean(true)
    @Volatile private var selected: Attempt? = null
    private val writing = ThreadLocal<Attempt>()

    fun arm(fault: Fault, target: String) {
        check(!installOnce.get() && isContractUuid(target))
        check(selected == null)
        selected = Attempt(fault, target)
    }

    fun requireReached(failure: Throwable) {
        val a = requireNotNull(selected)
        assertFalse(a.armed.get())
        assertTrue("Original native ${a.fault} effect", a.witnessed)
        assertTrue("Original transaction ended", a.ended)
        if (a.fault.abort || a.fault == Fault.COMMIT) {
            assertTrue(generateSequence(failure) { it.cause }.any { it === requireNotNull(a.constraint) })
            if (a.fault == Fault.COMMIT) assertTrue("Writer marked successful before failed COMMIT", a.marked)
        } else {
            assertFalse("The original business audit must reject the effect",
                generateSequence(failure) { it.cause }.any { it.message in setOf(
                    "COMMAND_OLD_COUNT_SCHEMA_INVALID", "COMMAND_PRIMARY_BINDING_CHANGED", "COUNT_TRUST_SCHEMA_CHANGED") })
        }
        selected = null
    }

    private fun scalar(raw: SupportSQLiteDatabase, sql: String): Long = raw.query(sql).use {
        check(it.moveToFirst() && it.getType(0) == android.database.Cursor.FIELD_TYPE_INTEGER)
        it.getLong(0).also { _ -> check(!it.moveToNext()) }
    }

    private fun install(raw: SupportSQLiteDatabase) {
        check(!raw.inTransaction())
        val version = scalar(raw, "PRAGMA main.schema_version")
        raw.execSQL("CREATE TEMP TABLE causal_fault_gate(mode TEXT,target TEXT)")
        raw.execSQL("INSERT INTO temp.causal_fault_gate VALUES(NULL,NULL)")
        raw.execSQL("CREATE TEMP TABLE causal_fault_hit(mode TEXT PRIMARY KEY)")
        raw.execSQL("CREATE TEMP TABLE causal_fault_parent(id INTEGER PRIMARY KEY)")
        raw.execSQL("CREATE TEMP TABLE causal_fault_child(id INTEGER PRIMARY KEY,parent INTEGER REFERENCES causal_fault_parent(id) DEFERRABLE INITIALLY DEFERRED)")
        for (fault in Fault.entries) {
            val event = if (fault.actor == Actor.DELETE) "DELETE" else "INSERT"
            val timing = if (fault.abort || fault.ignore) "BEFORE" else "AFTER"
            raw.execSQL("CREATE TEMP TRIGGER causal_fault_${fault.name} $timing $event ON main.${fault.actor.table} " +
                "WHEN (SELECT mode FROM causal_fault_gate)='${fault.name}' AND ${fault.actor.target} " +
                "BEGIN INSERT INTO causal_fault_hit VALUES('${fault.name}'); ${fault.effect}; END")
        }
        check(version == scalar(raw, "PRAGMA main.schema_version"))
    }

    private fun <T> execute(raw: SupportSQLiteDatabase, actor: Actor, action: () -> T): T {
        val a = selected
        if (a == null || a.fault.actor != actor || !a.armed.compareAndSet(true, false)) return action()
        check(writing.get() == null && raw.inTransaction())
        check(scalar(raw, "SELECT count(*) FROM temp.causal_fault_gate WHERE mode IS NULL") == 1L)
        check(scalar(raw, "SELECT count(*) FROM temp.causal_fault_hit") == 0L)
        raw.execSQL("UPDATE temp.causal_fault_gate SET mode=?,target=?", arrayOf(a.fault.name, a.target))
        writing.set(a)
        val returned = try { action() } catch (error: SQLiteConstraintException) {
            check(a.fault.abort && error.message?.contains(if (a.fault == Fault.CAPTURE_ABORT)
                "causal capture failed" else "causal replacement failed") == true)
            a.witnessed = true
            a.constraint = error
            throw error
        }
        check(scalar(raw, "SELECT count(*) FROM temp.causal_fault_hit WHERE mode='${a.fault.name}'") == 1L)
        if (a.fault.ignore) check(scalar(raw, "SELECT changes()") == 0L)
        a.fault.witness?.let { check(scalar(raw, it) > 0L) }
        if (a.fault == Fault.COMMIT) check(raw.query("PRAGMA temp.foreign_key_check(causal_fault_child)").use { it.moveToFirst() })
        a.witnessed = true
        return returned
    }

    override fun create(configuration: SupportSQLiteOpenHelper.Configuration): SupportSQLiteOpenHelper {
        check(configuration.context.packageName == "com.dayforge.testbed")
        var native: SupportSQLiteDatabase? = null
        var database: SupportSQLiteDatabase? = null
        fun wrap(raw: SupportSQLiteDatabase): SupportSQLiteDatabase = synchronized(this) {
            if (native !== raw) {
                native = raw
                database = object : SupportSQLiteDatabase by raw {
                    override fun compileStatement(sql: String): SupportSQLiteStatement {
                        val statement = raw.compileStatement(sql)
                        val actor = actor(sql) ?: return statement
                        return object : SupportSQLiteStatement by statement {
                            override fun execute() = execute(raw, actor) { statement.execute() }
                            override fun executeInsert() = execute(raw, actor) { statement.executeInsert() }
                            override fun executeUpdateDelete() = execute(raw, actor) { statement.executeUpdateDelete() }
                        }
                    }
                    override fun execSQL(sql: String, bindArgs: Array<out Any?>) {
                        val actor = actor(sql)
                        if (actor == null) raw.execSQL(sql, bindArgs) else execute(raw, actor) { raw.execSQL(sql, bindArgs) }
                    }
                    override fun setTransactionSuccessful() {
                        raw.setTransactionSuccessful()
                        writing.get()?.marked = true
                    }
                    override fun endTransaction() {
                        val a = writing.get()
                        try { raw.endTransaction() } catch (error: SQLiteConstraintException) {
                            if (a != null && a.fault == Fault.COMMIT && a.marked &&
                                error.message?.contains("FOREIGN KEY constraint failed") == true) a.constraint = error
                            throw error
                        } finally {
                            if (a != null && !raw.inTransaction()) { a.ended = true; writing.remove() }
                        }
                    }
                }
            }
            requireNotNull(database)
        }
        val parent = configuration.callback
        val callback = object : SupportSQLiteOpenHelper.Callback(parent.version) {
            override fun onConfigure(db: SupportSQLiteDatabase) = parent.onConfigure(wrap(db))
            override fun onCreate(db: SupportSQLiteDatabase) = parent.onCreate(wrap(db))
            override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = parent.onUpgrade(wrap(db), oldVersion, newVersion)
            override fun onDowngrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = parent.onDowngrade(wrap(db), oldVersion, newVersion)
            override fun onOpen(db: SupportSQLiteDatabase) {
                parent.onOpen(wrap(db))
                if (installOnce.compareAndSet(true, false)) install(db)
            }
            override fun onCorruption(db: SupportSQLiteDatabase) = parent.onCorruption(wrap(db))
        }
        val helper = FrameworkSQLiteOpenHelperFactory().create(SupportSQLiteOpenHelper.Configuration.builder(configuration.context)
            .name(configuration.name).callback(callback).noBackupDirectory(configuration.useNoBackupDirectory).build())
        return object : SupportSQLiteOpenHelper by helper {
            override val writableDatabase get() = wrap(helper.writableDatabase)
            override val readableDatabase get() = wrap(helper.readableDatabase)
        }
    }

    private fun actor(sql: String): Actor? = if (sql == "DELETE FROM sync_outbox WHERE id = ?") Actor.DELETE
        else Actor.entries.firstOrNull { it != Actor.DELETE && sql.startsWith("INSERT OR ABORT INTO `" + it.table + "` (") }
}

private fun renameOrigin(name: String) =
    "UPDATE next_request_origins SET intentJson=replace(intentJson,'\"name\":\"$name\"','\"name\":\"Changed\"')"
private fun changedOrigin(name: String) =
    "SELECT count(*) FROM next_request_origins WHERE requestId=(SELECT " +
        (if (name == "B") "originalId" else "predecessorAcceptedRequestId") +
        " FROM next_structural_supersessions) AND instr(intentJson,'\"name\":\"Changed\"')>0"
