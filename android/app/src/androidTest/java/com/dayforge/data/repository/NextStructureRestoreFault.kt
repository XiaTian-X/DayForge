package com.dayforge.data.repository

import android.database.sqlite.SQLiteConstraintException
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.SupportSQLiteStatement
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import com.dayforge.domain.model.isContractUuid
import java.util.concurrent.atomic.AtomicReference

/** Inject only on the real restore writer, below the controlled helper.
 * SQLite rolls the TEMP objects back with the failed restore. */
internal class NextStructureRestoreFault(
    private val taskId: String, private val metricId: String, private val eventId: String
) : SupportSQLiteOpenHelper.Factory {
    init { require(listOf(taskId, metricId, eventId).all(::isContractUuid)) }

    enum class Write(val prefix: String) {
        METRIC("INSERT OR ABORT INTO `metrics` ("),
        EVENT_SHADOW("INSERT OR REPLACE INTO `sync_entity_state` (")
    }

    private class Attempt(val write: Write) {
        @Volatile var ignored = false
        @Volatile var abort: SQLiteConstraintException? = null
        @Volatile var ended = false
    }
    private val armed = AtomicReference<Attempt?>()
    private val writer = ThreadLocal<Attempt>()

    fun arm(write: Write) = check(armed.compareAndSet(null, Attempt(write)))

    fun requireRollback(failure: Throwable) {
        val attempt = requireNotNull(armed.getAndSet(null))
        val witnessed = when (attempt.write) {
            Write.METRIC -> attempt.ignored && failure is IllegalStateException &&
                failure.stackTrace.any { it.className == NextStructureStore::class.java.name }
            Write.EVENT_SHADOW -> generateSequence(failure) { it.cause }.any { it === attempt.abort }
        }
        if (!witnessed || !attempt.ended) throw AssertionError("Missing native rollback evidence for ${attempt.write}", failure)
    }

    private fun install(raw: SupportSQLiteDatabase, write: Write) {
        when (write) {
            Write.METRIC -> {
                raw.execSQL("CREATE TEMP TABLE structure_hits(uuid TEXT PRIMARY KEY NOT NULL)")
                raw.execSQL("CREATE TEMP TRIGGER structure_fault BEFORE INSERT ON main.metrics " +
                    "WHEN NEW.uuid='$metricId' AND EXISTS(SELECT 1 FROM main.habits WHERE uuid='$taskId') " +
                    "BEGIN INSERT INTO structure_hits VALUES(NEW.uuid); SELECT RAISE(IGNORE); END")
            }
            Write.EVENT_SHADOW -> raw.execSQL("CREATE TEMP TRIGGER structure_fault BEFORE INSERT ON main.sync_entity_state " +
                "WHEN NEW.entityType='activity_event' AND NEW.entityUuid='$eventId' " +
                "AND EXISTS(SELECT 1 FROM main.habits WHERE uuid='$taskId' AND name='renamed') " +
                "AND EXISTS(SELECT 1 FROM main.completions WHERE uuid='$eventId') " +
                "BEGIN SELECT RAISE(ABORT,'synthetic structure event shadow'); END")
        }
    }

    private fun <T> intercept(raw: SupportSQLiteDatabase, write: Write, action: () -> T): T {
        val attempt = armed.get()?.takeIf { it.write == write } ?: return action()
        check(raw.inTransaction() && !attempt.ended)
        if (writer.get() == null) {
            install(raw, write)
            writer.set(attempt)
        }
        check(writer.get() === attempt)
        val result = try {
            action()
        } catch (error: SQLiteConstraintException) {
            if (error.message.orEmpty().contains("synthetic structure event shadow")) attempt.abort = error
            throw error
        }
        if (write == Write.METRIC) {
            raw.query("SELECT changes(), uuid FROM temp.structure_hits").use {
                check(it.moveToFirst() && it.getLong(0) == 0L && it.getString(1) == metricId && !it.moveToNext())
            }
            attempt.ignored = true
        }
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
                        val write = Write.entries.singleOrNull { sql.startsWith(it.prefix) } ?: return statement
                        // Room can cache the shadow statement while restoring the original name.
                        return object : SupportSQLiteStatement by statement {
                            override fun execute() = intercept(raw, write) { statement.execute() }
                            override fun executeInsert() = intercept(raw, write) { statement.executeInsert() }
                            override fun executeUpdateDelete() = intercept(raw, write) { statement.executeUpdateDelete() }
                        }
                    }
                    override fun endTransaction() {
                        val attempt = writer.get()
                        raw.endTransaction()
                        if (attempt != null && !raw.inTransaction()) {
                            writer.remove()
                            attempt.ended = true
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
            override val writableDatabase get() = wrap(helper.writableDatabase)
            override val readableDatabase get() = wrap(helper.readableDatabase)
        }
    }
}
