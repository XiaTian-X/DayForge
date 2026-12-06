package com.dayforge.ui

import android.database.Cursor
import android.database.sqlite.SQLiteException
import android.os.CancellationSignal
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.SupportSQLiteQuery
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CompletableDeferred

/** Reject one specific read of an already applied count. Writes, delivery and recovery use real SQLite. */
internal class CountCompanionReadFault : SupportSQLiteOpenHelper.Factory {
    enum class At { PROGRESS, PROMPT_PREFERENCE }

    private val armed = AtomicReference<At?>(null)
    val failedCommand = CompletableDeferred<String>()

    fun arm(at: At) {
        check(!failedCommand.isCompleted && armed.compareAndSet(null, at))
    }

    private fun beforeRead(db: SupportSQLiteDatabase, sql: String) {
        val at = armed.get() ?: return
        val matches = when (at) {
            At.PROGRESS -> sql.contains("HAVING SUM(value) >=", ignoreCase = true)
            At.PROMPT_PREFERENCE -> sql.trimStart().startsWith("SELECT * FROM habits WHERE id=", ignoreCase = true) &&
                Thread.currentThread().stackTrace.any {
                    it.className.startsWith("com.dayforge.data.repository.HabitPreferenceRepository\$requireRow\$")
                }
        }
        if (!matches) return
        val command = db.query("SELECT commandId FROM count_command_status WHERE execution='APPLIED' AND delivery='FOLLOW_UP_PENDING'").use {
            if (!it.moveToFirst()) return
            it.getString(0).also { _ -> check(!it.moveToNext()) }
        }
        if (armed.compareAndSet(at, null)) {
            check(failedCommand.complete(command))
            throw SQLiteException("Injected count read failure at ${at.name}")
        }
    }

    override fun create(configuration: SupportSQLiteOpenHelper.Configuration): SupportSQLiteOpenHelper {
        check(configuration.context.packageName == "com.dayforge.testbed")
        var source: SupportSQLiteDatabase? = null
        var wrapped: SupportSQLiteDatabase? = null
        val lock = Any()
        fun wrap(raw: SupportSQLiteDatabase): SupportSQLiteDatabase = synchronized(lock) {
            if (raw !== source) {
                source = raw
                wrapped = object : SupportSQLiteDatabase by raw {
                    override fun query(query: String): Cursor {
                        beforeRead(raw, query)
                        return raw.query(query)
                    }
                    override fun query(query: String, bindArgs: Array<out Any?>): Cursor {
                        beforeRead(raw, query)
                        return raw.query(query, bindArgs)
                    }
                    override fun query(query: SupportSQLiteQuery): Cursor {
                        beforeRead(raw, query.sql)
                        return raw.query(query)
                    }
                    override fun query(query: SupportSQLiteQuery, cancellationSignal: CancellationSignal?): Cursor {
                        beforeRead(raw, query.sql)
                        return raw.query(query, cancellationSignal)
                    }
                }
            }
            requireNotNull(wrapped)
        }
        val parent = configuration.callback
        val callbacks = object : SupportSQLiteOpenHelper.Callback(parent.version) {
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
            .name(configuration.name).callback(callbacks).noBackupDirectory(configuration.useNoBackupDirectory).build())
        return object : SupportSQLiteOpenHelper by helper {
            override val writableDatabase get() = wrap(helper.writableDatabase)
            override val readableDatabase get() = wrap(helper.readableDatabase)
        }
    }
}
