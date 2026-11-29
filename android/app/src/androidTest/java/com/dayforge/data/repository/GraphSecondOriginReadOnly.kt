package com.dayforge.data.repository

import android.database.sqlite.SQLiteReadOnlyDatabaseException
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.SupportSQLiteStatement
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory

/** Test-only native write restriction for the graph fixture's second bound Room origin INSERT. */
internal class GraphSecondOriginReadOnly : SupportSQLiteOpenHelper.Factory {
    private var firstWriter: Thread? = null
    private var firstRequest: String? = null
    private var firstTransactionEnded = false
    @Volatile private var armed = false
    @Volatile var nativeFailure: SQLiteReadOnlyDatabaseException? = null
        private set

    fun arm() {
        check(!armed && firstRequest == null && nativeFailure == null)
        armed = true
    }

    private fun <T> executeOrigin(raw: SupportSQLiteDatabase, requestId: String?, queueId: Long?,
        execute: () -> T): T {
        if (!armed) return execute()
        val original = requireNotNull(requestId)
        val queue = requireNotNull(queueId)
        check(raw.inTransaction())
        val first = firstRequest
        if (first == null) {
            val result = execute()
            firstWriter = Thread.currentThread()
            firstRequest = original
            return result
        }
        check(!firstTransactionEnded && Thread.currentThread() === firstWriter && first != original)
        // Inspect the uncommitted graph on the transaction thread. The first native INSERT
        // returned, its row matches its real outbox, and the second bound request is distinct.
        raw.query("""SELECT
            (SELECT COUNT(*) FROM habits), (SELECT COUNT(*) FROM habit_metric_links),
            (SELECT COUNT(*) FROM sync_outbox), (SELECT COUNT(*) FROM next_request_origins),
            EXISTS(SELECT 1 FROM next_request_origins o JOIN sync_outbox q
                   ON q.id=o.queueId AND q.operationId=o.requestId WHERE o.requestId=?),
            EXISTS(SELECT 1 FROM sync_outbox WHERE operationId=? AND id=?)""",
            arrayOf<Any>(first, original, queue)).use { cursor ->
            check(cursor.moveToFirst())
            val staged = (0..5).map(cursor::getInt)
            check(staged == listOf(5, 1, 4, 1, 1, 1)) { "Unexpected graph, outbox or origin state before second INSERT: $staged" }
        }
        armed = false
        check(raw.query("PRAGMA query_only").use { it.moveToFirst() && it.getInt(0) == 0 })
        raw.execSQL("PRAGMA query_only=ON")
        try {
            check(raw.query("PRAGMA query_only").use { it.moveToFirst() && it.getInt(0) == 1 })
            try {
                execute()
            } catch (error: SQLiteReadOnlyDatabaseException) {
                nativeFailure = error
                throw error
            }
            throw AssertionError("SQLite accepted the second origin INSERT on a query-only connection")
        } finally {
            raw.execSQL("PRAGMA query_only=OFF")
        }
    }

    override fun create(configuration: SupportSQLiteOpenHelper.Configuration): SupportSQLiteOpenHelper {
        check(configuration.context.packageName == "com.dayforge.testbed")
        var previous: SupportSQLiteDatabase? = null
        var wrapped: SupportSQLiteDatabase? = null
        val lock = Any()
        fun wrap(raw: SupportSQLiteDatabase): SupportSQLiteDatabase = synchronized(lock) {
            if (previous !== raw) {
                previous = raw
                wrapped = object : SupportSQLiteDatabase by raw {
                    override fun compileStatement(sql: String): SupportSQLiteStatement {
                        val statement = raw.compileStatement(sql)
                        if (sql != NextCoreRequestNativeFault.Actor.ORIGIN.statement) return statement
                        return object : SupportSQLiteStatement by statement {
                            private var requestId: String? = null
                            private var queueId: Long? = null
                            override fun bindString(index: Int, value: String) {
                                statement.bindString(index, value)
                                if (index == 2) requestId = value
                            }
                            override fun bindLong(index: Int, value: Long) {
                                statement.bindLong(index, value)
                                if (index == 3) queueId = value
                            }
                            override fun clearBindings() {
                                statement.clearBindings()
                                requestId = null
                                queueId = null
                            }
                            override fun execute() = executeOrigin(raw, requestId, queueId) { statement.execute() }
                            override fun executeInsert() = executeOrigin(raw, requestId, queueId) { statement.executeInsert() }
                            override fun executeUpdateDelete() = executeOrigin(raw, requestId, queueId) { statement.executeUpdateDelete() }
                        }
                    }

                    override fun endTransaction() {
                        raw.endTransaction()
                        if (armed && Thread.currentThread() === firstWriter && !raw.inTransaction()) {
                            firstTransactionEnded = true
                        }
                    }
                }
            }
            requireNotNull(wrapped)
        }
        // Room callbacks and the opened helper must see the same database handle.
        val original = configuration.callback
        val callback = object : SupportSQLiteOpenHelper.Callback(original.version) {
            override fun onConfigure(db: SupportSQLiteDatabase) = original.onConfigure(wrap(db))
            override fun onCreate(db: SupportSQLiteDatabase) = original.onCreate(wrap(db))
            override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) =
                original.onUpgrade(wrap(db), oldVersion, newVersion)
            override fun onDowngrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) =
                original.onDowngrade(wrap(db), oldVersion, newVersion)
            override fun onOpen(db: SupportSQLiteDatabase) = original.onOpen(wrap(db))
            override fun onCorruption(db: SupportSQLiteDatabase) = original.onCorruption(wrap(db))
        }
        val helper = FrameworkSQLiteOpenHelperFactory().create(
            SupportSQLiteOpenHelper.Configuration.builder(configuration.context).name(configuration.name)
                .callback(callback).noBackupDirectory(configuration.useNoBackupDirectory).build())
        return object : SupportSQLiteOpenHelper by helper {
            override val writableDatabase get() = wrap(helper.writableDatabase)
            override val readableDatabase get() = wrap(helper.readableDatabase)
        }
    }
}
