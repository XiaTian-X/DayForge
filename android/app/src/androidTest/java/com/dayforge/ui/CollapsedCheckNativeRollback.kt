package com.dayforge.ui

import android.database.sqlite.SQLiteException
import android.os.Looper
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.SupportSQLiteStatement
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import com.dayforge.data.repository.NEXT_OPERATION
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CompletableDeferred

/** One fixed fault below the controlled testbed database. After the real origin INSERT, its
 * fact and original queue row must be visible together on the writing connection. Suspend
 * only that writer, then throw before Room can mark the transaction successful. */
internal class CollapsedCheckNativeRollback : SupportSQLiteOpenHelper.Factory {
    data class Source(val account: String, val server: String, val epoch: String, val habitId: Long, val habitUuid: String)
    data class Attempt(val source: Source, val factUuid: String, val requestId: String)
    private val armed = AtomicReference<Source?>()
    private val release = CountDownLatch(1)
    private val writer = ThreadLocal<Attempt>()
    val entered = CompletableDeferred<Attempt>()
    val rolledBack = CompletableDeferred<Attempt>()

    fun arm(source: Source) { check(!entered.isCompleted && armed.compareAndSet(null, source)) }
    fun release() { release.countDown() }

    private fun originInsert(sql: String) = sql.trimStart().lowercase(Locale.ROOT).replace("`", "")
        .replace("\"", "").let { it.startsWith("insert") && it.substringBefore('(').trimEnd().endsWith(" into next_request_origins") }

    private fun afterOrigin(raw: SupportSQLiteDatabase) {
        val source = armed.get() ?: return
        check(raw.inTransaction() && Looper.myLooper() != Looper.getMainLooper())
        val attempt = raw.query("SELECT c.uuid,o.operationId FROM completions c " +
            "JOIN sync_outbox o ON o.entityUuid=c.uuid AND o.recordType='completion' " +
            "JOIN next_request_origins n ON n.kind=? AND n.requestId=o.operationId AND n.queueId=o.id " +
            "WHERE c.habitId=? AND c.habitUuid=? AND c.value=1 AND n.protocol=5 AND n.accountId=? AND n.serverInstanceId=? AND n.syncEpoch=?",
            arrayOf<Any>(NEXT_OPERATION, source.habitId, source.habitUuid, source.account, source.server, source.epoch)).use { cursor ->
            if (!cursor.moveToFirst()) return
            Attempt(source, cursor.getString(0), cursor.getString(1)).also { check(!cursor.moveToNext()) }
        }
        check(armed.compareAndSet(source, null))
        writer.set(attempt)
        check(entered.complete(attempt))
        check(release.await(45, TimeUnit.SECONDS)) { "CHECK_ROLLBACK_COLLAPSE_TIMEOUT" }
        throw SQLiteException("INJECTED_CHECK_ROLLBACK_BEFORE_COMMIT")
    }

    override fun create(configuration: SupportSQLiteOpenHelper.Configuration): SupportSQLiteOpenHelper {
        check(configuration.context.packageName == "com.dayforge.testbed")
        var source: SupportSQLiteDatabase? = null
        var wrapped: SupportSQLiteDatabase? = null
        fun wrap(raw: SupportSQLiteDatabase): SupportSQLiteDatabase = synchronized(this) {
            if (source !== raw) {
                source = raw
                wrapped = object : SupportSQLiteDatabase by raw {
                    override fun execSQL(sql: String, bindArgs: Array<out Any?>) {
                        raw.execSQL(sql, bindArgs)
                        if (armed.get() != null && originInsert(sql)) afterOrigin(raw)
                    }
                    override fun compileStatement(sql: String): SupportSQLiteStatement {
                        val original = raw.compileStatement(sql)
                        if (!originInsert(sql)) return original
                        return object : SupportSQLiteStatement by original {
                            override fun executeInsert(): Long = original.executeInsert().also { if (it >= 0) afterOrigin(raw) }
                            override fun execute() { original.execute(); afterOrigin(raw) }
                        }
                    }
                    override fun endTransaction() {
                        raw.endTransaction()
                        val attempt = writer.get()
                        if (attempt != null && !raw.inTransaction()) {
                            writer.remove()
                            val disappeared = raw.query("SELECT (SELECT COUNT(*) FROM completions WHERE uuid=?)," +
                                "(SELECT COUNT(*) FROM sync_outbox WHERE operationId=?)," +
                                "(SELECT COUNT(*) FROM next_request_origins WHERE kind=? AND requestId=?)",
                                arrayOf(attempt.factUuid, attempt.requestId, NEXT_OPERATION, attempt.requestId)).use {
                                it.moveToFirst() && it.getLong(0) == 0L && it.getLong(1) == 0L && it.getLong(2) == 0L
                            }
                            if (disappeared) rolledBack.complete(attempt)
                            else rolledBack.completeExceptionally(AssertionError("The failed CHECK escaped the outer rollback"))
                        }
                    }
                }
            }
            requireNotNull(wrapped)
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
