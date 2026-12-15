package com.dayforge.data.repository

import android.database.sqlite.SQLiteConstraintException
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.SupportSQLiteStatement
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import com.dayforge.domain.model.isContractUuid
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import org.junit.Assert.*

/** Fixed TEMP faults at the original Room statement. Editing signed main DDL before the
 * workflow would reject the schema before the write and never test the rollback. */
internal class RoundWorkflowNativeFault : SupportSQLiteOpenHelper.Factory {
    enum class Point(val table: String = "next_request_origins") {
        PROMPT_ABORT, TIMER_METADATA, FIRST_ORIGIN, FIRST_VALUE, FIRST_SUBMISSION,
        SAVED_PROMPT("completion_metric_prompts"), CHILD_ORIGINS,
        CHILD_ACK("next_acceptances"), CHILD_REJECTION("next_rejections")
    }

    private class Attempt(val point: Point, val target: String, val related: String?) {
        @Volatile var reached = false
        @Volatile var abort: SQLiteConstraintException? = null
    }
    private val armed = AtomicReference<Attempt?>()

    suspend fun expect(point: Point, target: String, related: String? = null, block: suspend () -> Unit) {
        require(isContractUuid(target) && (related == null || isContractUuid(related)))
        val attempt = Attempt(point, target, related)
        check(armed.compareAndSet(null, attempt))
        val error = try {
            block()
            throw AssertionError("Expected rollback at $point")
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            failure
        } finally {
            check(armed.compareAndSet(attempt, null))
        }
        assertTrue("The real $point fault must execute before refusal ($error)", attempt.reached)
        if (point == Point.PROMPT_ABORT) {
            val constraint = requireNotNull(attempt.abort)
            assertTrue(generateSequence<Throwable>(error) { it.cause }.any { it === constraint })
        } else {
            assertFalse(generateSequence<Throwable>(error) { it.cause }.any { it.message in setOf(
                "COMMAND_OLD_COUNT_SCHEMA_INVALID", "COMMAND_PRIMARY_BINDING_CHANGED", "COUNT_TRUST_SCHEMA_CHANGED") })
        }
    }

    private fun <T> runStatement(raw: SupportSQLiteDatabase, table: String, values: Map<Int, String>, execute: () -> T): T {
        val a = armed.get()?.takeIf { !it.reached && it.point.table == table } ?: return execute()
        val selected = when (a.point) {
            Point.SAVED_PROMPT -> values[1] == a.target && values[3] == "saved"
            Point.CHILD_ORIGINS -> values[9]?.let { it.contains("\"child_policy\"") && it.contains(a.target) } == true
            else -> values[2] == a.target
        }
        if (!selected) return execute()
        check(raw.inTransaction())
        val id = a.target
        val related = a.related
        val (effect, witness) = when (a.point) {
            Point.PROMPT_ABORT -> {
                check(requireNotNull(values[9]).contains("metric_observation"))
                "SELECT RAISE(ABORT,'prompt source')" to null
            }
            Point.TIMER_METADATA -> "UPDATE next_challenge_state SET metadataHash='bad'" to
                "next_challenge_state WHERE metadataHash='bad'"
            Point.FIRST_ORIGIN -> "UPDATE next_request_origins SET accountId='$related' " +
                "WHERE intentJson LIKE '%metric_observation%' AND requestId!=NEW.requestId" to
                "next_request_origins WHERE accountId='$related' AND requestId!='$id' AND intentJson LIKE '%metric_observation%'"
            Point.FIRST_VALUE -> "UPDATE metric_logs SET value=11 WHERE uuid='$related'" to
                "metric_logs WHERE uuid='$related' AND value=11"
            Point.FIRST_SUBMISSION -> "UPDATE local_fact_submissions SET payloadJson='{}' WHERE operationId='$related'" to
                "local_fact_submissions WHERE operationId='$related' AND payloadJson='{}'"
            Point.SAVED_PROMPT -> "UPDATE completion_metric_prompts SET state='pending' WHERE eventUuid='$id'" to
                "completion_metric_prompts WHERE eventUuid='$id' AND state='pending'"
            Point.CHILD_ORIGINS -> "UPDATE next_request_origins SET accountId='$related' WHERE requestId!=NEW.requestId" to
                "next_request_origins WHERE accountId='$related'"
            Point.CHILD_ACK, Point.CHILD_REJECTION -> "UPDATE next_acceptances SET resultHash='bad' WHERE requestId='$related'" to
                "next_acceptances WHERE resultHash='bad' AND requestId='$related'"
        }
        val event = when (a.point) {
            Point.PROMPT_ABORT -> "BEFORE INSERT"
            Point.SAVED_PROMPT -> "AFTER UPDATE"
            else -> "AFTER INSERT"
        }
        val guard = if (a.point == Point.SAVED_PROMPT) "NEW.state='saved' AND NEW.eventUuid='$id'"
            else "NEW.requestId='${requireNotNull(values[2]).also { require(isContractUuid(it)) }}'"
        raw.execSQL("CREATE TEMP TRIGGER round_workflow_fault $event ON main.$table WHEN $guard BEGIN $effect; END")
        val result = try { execute() } catch (error: SQLiteConstraintException) {
            if (a.point == Point.PROMPT_ABORT && error.message.orEmpty().contains("prompt source")) {
                a.abort = error
                a.reached = true
            }
            throw error
        }
        raw.query("SELECT COUNT(*) FROM main.${requireNotNull(witness)}").use {
            check(it.moveToFirst() && it.getLong(0) == (if (a.point == Point.CHILD_ORIGINS) 2L else 1L) && !it.moveToNext())
        }
        raw.execSQL("DROP TRIGGER temp.round_workflow_fault")
        a.reached = true
        return result
    }

    override fun create(configuration: SupportSQLiteOpenHelper.Configuration): SupportSQLiteOpenHelper {
        check(configuration.context.packageName == "com.dayforge.testbed")
        val wrappers = java.util.IdentityHashMap<SupportSQLiteDatabase, SupportSQLiteDatabase>()
        fun wrap(raw: SupportSQLiteDatabase): SupportSQLiteDatabase = synchronized(wrappers) {
            wrappers.getOrPut(raw) {
                object : SupportSQLiteDatabase by raw {
                    override fun compileStatement(sql: String): SupportSQLiteStatement {
                        val statement = raw.compileStatement(sql)
                        val text = sql.replace("`", "")
                        val table = when {
                            text.startsWith("INSERT OR ABORT INTO ") -> text.removePrefix("INSERT OR ABORT INTO ").substringBefore(' ')
                            text.startsWith("UPDATE OR ABORT completion_metric_prompts SET ") -> "completion_metric_prompts"
                            else -> return statement
                        }
                        if (Point.entries.none { it.table == table }) return statement
                        return object : SupportSQLiteStatement by statement {
                            private val values = mutableMapOf<Int, String>()
                            override fun bindString(index: Int, value: String) {
                                statement.bindString(index, value)
                                values[index] = value
                            }
                            override fun clearBindings() { values.clear(); statement.clearBindings() }
                            override fun execute() = runStatement(raw, table, values) { statement.execute() }
                            override fun executeInsert() = runStatement(raw, table, values) { statement.executeInsert() }
                            override fun executeUpdateDelete() = runStatement(raw, table, values) { statement.executeUpdateDelete() }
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
