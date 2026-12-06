package com.dayforge.data.repository

import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import com.dayforge.data.local.TimerMetricStopV21Schema
import com.dayforge.data.local.CountTrustOpenHelperFactory
import com.dayforge.data.local.entity.NextAcceptanceEntity
import com.dayforge.data.local.entity.NextRequestOriginEntity
import java.io.File
import java.util.UUID
import org.junit.Assert.*

private inline fun <T> File.readOnly(block: (SQLiteDatabase) -> T): T =
    SQLiteDatabase.openDatabase(path, null, SQLiteDatabase.OPEN_READONLY) {
        error("Corrupt G0 terminal image")
    }.use {
        check(it.isReadOnly)
        block(it)
    }

private fun G0InteractionFixture.closedFile(): File {
    check(!db.isOpen && app.packageName == "com.dayforge.testbed")
    return app.getDatabasePath("habit_database").also { check(it.isFile) }
}

internal fun G0InteractionFixture.terminalCount(table: String): Int {
    require(table in setOf("sync_outbox", "next_request_origins", "next_transmissions", "next_acceptances"))
    return closedFile().readOnly { raw ->
        raw.rawQuery("SELECT count(*) FROM `$table`", null).use { check(it.moveToFirst()); it.getInt(0) }
    }
}

internal fun G0InteractionFixture.terminalMetricName(id: Long): String = closedFile().readOnly { raw ->
    raw.rawQuery("SELECT name FROM metrics WHERE id=?", arrayOf(id.toString())).use {
        check(it.moveToFirst() && it.getType(0) == Cursor.FIELD_TYPE_STRING)
        val name = it.getString(0)
        check(!it.moveToNext())
        name
    }
}

internal fun G0InteractionFixture.terminalAcceptance(id: String): NextAcceptanceEntity? = closedFile().readOnly { raw ->
    raw.rawQuery("SELECT kind,requestId,originHash,transmissionHash,resultHash,resultJson FROM next_acceptances WHERE kind=? AND requestId=?",
        arrayOf(NEXT_OPERATION, id)).use { c ->
        if (!c.moveToFirst()) null else {
            check((0 until c.columnCount).all { c.getType(it) == Cursor.FIELD_TYPE_STRING })
            val row = NextAcceptanceEntity(c.getString(0), c.getString(1), c.getString(2), c.getString(3), c.getString(4), c.getString(5))
            check(!c.moveToNext())
            row
        }
    }
}

/** Compare the original SQLite types and all cells to the saved request and the actual HTTP body. */
internal fun G0InteractionFixture.assertRecoveredRequest(origin: NextRequestOriginEntity, sent: ByteArray, receipt: NextAcceptanceEntity) {
    assertEquals(origin.kind, receipt.kind)
    assertEquals(origin.requestId, receipt.requestId)
    closedFile().readOnly { raw ->
        val args = arrayOf(origin.kind, origin.requestId)
        raw.rawQuery("SELECT * FROM next_request_origins WHERE kind=? AND requestId=?", args).use { c ->
            check(c.moveToFirst())
            val hash = originalSqlRowHash("next_request_origins", c)
            assertEquals(NextRequestSql.immutableOriginHash(origin), hash)
            assertEquals(hash, receipt.originHash)
            check(!c.moveToNext())
        }
        raw.rawQuery("SELECT * FROM next_transmissions WHERE kind=? AND requestId=?", args).use { c ->
            check(c.moveToFirst())
            assertEquals(origin.queueId, c.getLong(c.getColumnIndexOrThrow("queueId")))
            assertEquals(origin.accountId, c.getString(c.getColumnIndexOrThrow("accountId")))
            assertArrayEquals(sent, c.getBlob(c.getColumnIndexOrThrow("wireBytes")))
            assertEquals(nextRequestHash(sent), c.getString(c.getColumnIndexOrThrow("wireHash")))
            assertEquals(originalSqlRowHash("next_transmissions", c), receipt.transmissionHash)
            check(!c.moveToNext())
        }
    }
}

private data class G0FileImage(val version: Int, val schema: List<List<String?>>, val rows: Map<String, List<String>>)
private fun File.image(): G0FileImage = readOnly { raw ->
    val schema = raw.rawQuery("SELECT type,name,tbl_name,sql FROM sqlite_master ORDER BY type,name", null).use { c ->
        buildList { while (c.moveToNext()) add((0..3).map { if (c.isNull(it)) null else c.getString(it) }) }
    }
    G0FileImage(raw.version, schema, raw.g0NativeTableRows())
}

/** A negative test only on a disposable byte copy. The original G0 file never enters production Room. */
internal fun G0InteractionFixture.assertG0CopyRejectedByProduction() {
    val source = closedFile()
    check(File(source.path + "-wal").length() == 0L)
    val original = source.image()
    val name = "g0-terminal-guard-${UUID.randomUUID()}"
    val copy = app.getDatabasePath(name)
    try {
        source.copyTo(copy)
        assertEquals(original, copy.image())
        var entered = false
        val callback = object : SupportSQLiteOpenHelper.Callback(TimerMetricStopV21Schema.VERSION) {
            override fun onConfigure(db: SupportSQLiteDatabase) { entered = true }
            override fun onCreate(db: SupportSQLiteDatabase) = error("Unexpected creation of a closed snapshot")
            override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = error("Unexpected upgrade")
        }
        val config = SupportSQLiteOpenHelper.Configuration.builder(app).name(name).callback(callback).build()
        val failure = runCatching { CountTrustOpenHelperFactory(app).create(config).use { it.writableDatabase } }.exceptionOrNull()
        assertNotNull("Production guard accepted the isolated G0 layout", failure)
        assertTrue("Unexpected rejection: $failure", generateSequence(failure) { it.cause }
            .any { it is IllegalStateException && it.message == "COUNT_TRUST_SCHEMA_INVALID" })
        assertFalse("The production guard must reject before invoking the inner callback", entered)
        assertEquals(original, copy.image())
        assertEquals(original, source.image())
    } finally { if (copy.exists()) check(app.deleteDatabase(name)) }
}
