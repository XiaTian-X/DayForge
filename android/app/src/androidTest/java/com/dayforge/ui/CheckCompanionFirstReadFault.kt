package com.dayforge.ui

import android.database.Cursor
import android.database.sqlite.SQLiteException
import android.os.CancellationSignal
import android.os.Looper
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.SupportSQLiteQuery
import androidx.sqlite.db.SupportSQLiteStatement
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred

/** Only the initiating CHECK's post-write read fails. A simultaneous dashboard projection,
 * a preflight read and the user's later refresh must all keep using the original database. */
internal class CheckCompanionFirstReadFault(private val habit: String) : SupportSQLiteOpenHelper.Factory {
    data class Saved(val fact: String, val request: String)
    val reading = CompletableDeferred<Saved>()
    val removing = CompletableDeferred<Unit>()
    val releaseRead = CountDownLatch(1)
    val releaseUndo = CountDownLatch(1)
    @Volatile var rejected = false
        private set
    @Volatile var armed = false
    @Volatile var watchUndo = false
    @Volatile var pressureTrace: com.dayforge.data.repository.CheckHouseholdNativeTrace? = null
    private val afterWrite = ThreadLocal<Boolean>()

    // NextObjectEditor checks Room's current transaction synchronously on entry, before
    // the suspending DAO can lose the caller stack. Its target SELECT runs in that transaction.
    private fun observeCaller(inTransaction: Boolean) {
        if (!armed || !inTransaction || afterWrite.get() == true) return
        val frames = Thread.currentThread().stackTrace
        if (frames.any { it.className == "com.dayforge.data.repository.NextObjectEditor" &&
                it.methodName.startsWith("habitInTransaction") } &&
            frames.any { it.className.startsWith("com.dayforge.data.repository.RecurringHabitReader\$readCompletionAfter\$") })
            afterWrite.set(true)
    }

    private fun observeRow(raw: SupportSQLiteDatabase, sql: String, result: Cursor): Cursor {
        if (afterWrite.get() != true || !sql.startsWith("SELECT * FROM habits WHERE id=?", ignoreCase = true)) return result
        afterWrite.remove()
        result.use {
            check(it.moveToFirst() && it.getString(it.getColumnIndexOrThrow("uuid")) == habit && !it.moveToNext())
        }
        check(raw.inTransaction() && Looper.myLooper() != Looper.getMainLooper())
        val original = raw.query("""
            SELECT c.uuid,q.operationId FROM completions c
            JOIN sync_outbox q ON q.recordType='completion' AND q.action='upsert' AND q.entityUuid=c.uuid
            JOIN next_request_origins n ON n.requestId=q.operationId AND n.queueId=q.id
            WHERE c.habitUuid=? AND c.value=1
        """.trimIndent(), arrayOf(habit)).use {
            check(it.moveToFirst())
            Saved(it.getString(0), it.getString(1)).also { _ -> check(!it.moveToNext()) }
        }
        armed = false
        check(reading.complete(original))
        check(releaseRead.await(30, TimeUnit.SECONDS)) { "Timed out waiting for the saved CHECK status" }
        rejected = true
        throw SQLiteException("Injected failure returning the original CHECK progress row")
    }

    override fun create(configuration: SupportSQLiteOpenHelper.Configuration): SupportSQLiteOpenHelper {
        check(configuration.context.packageName == "com.dayforge.testbed")
        // The repeated-count journey uses the original passive native observer instead of a read fault.
        pressureTrace?.let { return it.create(configuration) }
        var source: SupportSQLiteDatabase? = null
        var wrapped: SupportSQLiteDatabase? = null
        fun wrap(raw: SupportSQLiteDatabase): SupportSQLiteDatabase = synchronized(this) {
            if (source !== raw) {
                source = raw
                wrapped = object : SupportSQLiteDatabase by raw {
                    override fun inTransaction() = raw.inTransaction().also(::observeCaller)
                    override fun query(query: SupportSQLiteQuery) = observeRow(raw, query.sql, raw.query(query))
                    override fun query(query: SupportSQLiteQuery, cancellationSignal: CancellationSignal?) =
                        observeRow(raw, query.sql, raw.query(query, cancellationSignal))
                    // Hold the original exact-id undo before it can delete anything.
                    override fun compileStatement(sql: String): SupportSQLiteStatement {
                        if (watchUndo && sql.replace("`", "").trim().equals("DELETE FROM completions WHERE id = ?", true)) {
                            check(raw.inTransaction() && Looper.myLooper() != Looper.getMainLooper())
                            watchUndo = false
                            check(removing.complete(Unit))
                            check(releaseUndo.await(30, TimeUnit.SECONDS)) { "Timed out waiting for the undo status" }
                        }
                        return raw.compileStatement(sql)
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
