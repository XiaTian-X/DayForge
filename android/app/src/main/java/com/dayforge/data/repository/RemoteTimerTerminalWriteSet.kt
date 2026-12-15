package com.dayforge.data.repository

import android.database.Cursor
import com.dayforge.data.local.HabitDatabase
import com.dayforge.data.local.RemoteTimerTerminalMigration
import com.dayforge.data.local.RemoteTimerTerminalStorage
import com.dayforge.data.local.entity.RemoteTimerTerminalEntity
import com.dayforge.data.local.entity.TimerSegmentEntity
import java.nio.ByteBuffer
import java.security.MessageDigest
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** Only the remote-stop handoff pays for this complete comparison. No HTTP or business write lease escapes. */
internal class RemoteTimerTerminalWriteSet private constructor(private val db: HabitDatabase,
    private val row: RemoteTimerTerminalEntity, private val segments: List<TimerSegmentEntity>,
    private val caller: Job, private val before: Snapshot) {
    private data class Counters(val total: Long, val temp: Map<String, Long>)
    private data class Snapshot(val control: CountTrustRecoveryControl?, val other: String, val counters: Counters)

    suspend fun apply() {
        check(db.inTransaction() && currentCoroutineContext()[Job] === caller)
        caller.ensureActive()
        val storage = RemoteTimerTerminalStorage(db)
        val timers = db.timeLogDao()
        storage.insert(row)
        val saved = requireNotNull(storage.read(row.sessionUuid))
        check(saved.copy(evidenceHash = "") == row && timers.getTimerSegments(row.sessionUuid) == segments)
        timers.deleteTimerSegments(row.sessionUuid)
        check(timers.getTimerSegments(row.sessionUuid).isEmpty())
        // A trigger on segment deletion must not replace or remove a chunk just read back.
        check(storage.read(row.sessionUuid) == saved)
        val chunks = scalar(db, "SELECT count(*) FROM main.remote_timer_terminals WHERE sessionUuid=?", arrayOf(row.sessionUuid))
        check(chunks > 0)
        val expected = Math.addExact(chunks, segments.size.toLong())
        val after = snapshot(db, row.sessionUuid)
        check(after.other == before.other) { CHANGED }
        val control = before.control
        if (control == null) check(after.control == null) { CHANGED }
        else check(after.control == control.copy(generation = Math.addExact(control.generation, expected), dirty = 1L)) { CHANGED }
        check(before.counters.temp.keys == after.counters.temp.keys) { CHANGED }
        var nativeWrites = if (control == null) expected else Math.multiplyExact(expected, 2L)
        for ((table, previous) in before.counters.temp) {
            val delta = Math.subtractExact(after.counters.temp.getValue(table), previous)
            if (table == INVALIDATIONS) check(delta >= 0) { CHANGED }
            else check(delta == expected) { CHANGED } // one header and one OLD/NEW side per INSERT or DELETE
            nativeWrites = Math.addExact(nativeWrites, delta)
        }
        check(Math.subtractExact(after.counters.total, before.counters.total) == nativeWrites) { CHANGED }
        check(CountTrustRecoveryControl.read(db) == after.control && counters(db) == after.counters) { CHANGED }
        caller.ensureActive()
    }

    companion object {
        private const val CHANGED = "TIMER_REMOTE_WRITE_SET_CHANGED"
        private const val CHUNKS = RemoteTimerTerminalMigration.TABLE
        private const val SEGMENTS = "timer_segments"
        private const val INVALIDATIONS = "room_table_modification_log"

        suspend fun capture(db: HabitDatabase, row: RemoteTimerTerminalEntity,
            segments: List<TimerSegmentEntity>): RemoteTimerTerminalWriteSet {
            check(db.inTransaction() && row.evidenceHash.isEmpty() && segments.isNotEmpty() &&
                segments.all { it.sessionUuid == row.sessionUuid } && segments.map { it.id }.distinct().size == segments.size)
            val job = requireNotNull(currentCoroutineContext()[Job])
            val before = snapshot(db, row.sessionUuid)
            check(RemoteTimerTerminalStorage(db).read(row.sessionUuid) == null && db.timeLogDao().getTimerSegments(row.sessionUuid) == segments)
            check(counters(db) == before.counters) { CHANGED }
            return RemoteTimerTerminalWriteSet(db, row, segments.toList(), job, before)
        }

        private fun scalar(db: HabitDatabase, query: String, args: Array<Any> = emptyArray()): Long =
            db.openHelper.writableDatabase.query(query, args).use {
                check(it.moveToFirst() && it.getType(0) == Cursor.FIELD_TYPE_INTEGER)
                it.getLong(0).also { _ -> check(!it.moveToNext()) }
            }

        private fun counters(db: HabitDatabase): Counters {
            val sql = db.openHelper.writableDatabase
            val names = sql.query("SELECT name FROM temp.sqlite_master WHERE type='table' AND name IN " +
                "('count_trust_journal_events','count_trust_journal_cells','room_table_modification_log')").use { c ->
                buildList { while (c.moveToNext()) add(c.getString(0)) }
            }
            val counts = names.associateWith { name ->
                val condition = if (name == INVALIDATIONS) " WHERE invalidated=1" else ""
                scalar(db, "SELECT count(*) FROM temp.`$name`$condition")
            }
            return Counters(scalar(db, "SELECT total_changes()"), counts)
        }

        private suspend fun snapshot(db: HabitDatabase, id: String): Snapshot {
            val start = counters(db)
            val control = CountTrustRecoveryControl.read(db)
            val sql = db.openHelper.writableDatabase
            val digests = NativeRows(sql, currentCoroutineContext())
            digests.table("main", "sqlite_master")
            digests.table("temp", "sqlite_master")
            val tables = sql.query("SELECT name FROM main.sqlite_master WHERE type='table' ORDER BY name").use { c ->
                buildList { while (c.moveToNext()) add(c.getString(0)) }
            }
            for (name in tables) {
                val omitControl = name == "count_trust_control" && control != null
                val excludeSession = if (name == CHUNKS || name == SEGMENTS) id else null
                digests.table("main", name, excludeSession, omitControl)
            }
            check(CountTrustRecoveryControl.read(db) == control && counters(db) == start) { CHANGED }
            return Snapshot(control, digests.finish(), start)
        }
    }

    /** The original native fingerprint framing includes rowid, type and exact bytes. Keep ordinary
     * rows on a single cursor; oversized rows use SQLite's byte slices like CountCommandMigrationRows. */
    private class NativeRows(private val sql: androidx.sqlite.db.SupportSQLiteDatabase,
        private val caller: kotlin.coroutines.CoroutineContext) {
        private val digest = MessageDigest.getInstance("SHA-256")
        private val framing = ByteBuffer.allocate(8)
        private fun q(name: String) = "\"" + name.replace("\"", "\"\"") + "\""
        private fun number(n: Long) { framing.clear(); framing.putLong(n); digest.update(framing.array()) }
        private fun bytes(v: ByteArray) { number(v.size.toLong()); digest.update(v) }
        fun finish() = nextRequestHash(digest.digest())

        fun table(schema: String, table: String, exclude: String? = null, omitControl: Boolean = false) {
            caller.ensureActive()
            val from = "$schema.${q(table)}"
            val cols = sql.query("PRAGMA $schema.table_info(${q(table)})").use { c ->
                buildList { while (c.moveToNext()) add(c.getString(1)) }
            }.filterNot { omitControl && it in setOf("generation", "dirty") }.map(::q)
            check(cols.isNotEmpty())
            bytes(from.toByteArray(Charsets.UTF_8)); number(cols.size.toLong())
            cols.forEach { bytes(it.toByteArray(Charsets.UTF_8)) }
            val args = if (exclude != null) arrayOf<Any>(exclude) else emptyArray()
            val scoped = if (exclude != null) "sessionUuid IS NOT ? AND " else ""
            val size = cols.joinToString("+") { "coalesce(length(CAST($it AS BLOB)),0)" }
            val smallFields = cols.joinToString(",") { "typeof($it),CASE typeof($it) WHEN 'text' THEN CAST($it AS BLOB) ELSE $it END" }
            sql.query("SELECT rowid,$smallFields FROM $from WHERE $scoped($size)<=65536 ORDER BY rowid", args).use { c ->
                while (c.moveToNext()) {
                    caller.ensureActive(); number(c.getLong(0))
                    for (i in cols.indices) {
                        val type = c.getString(1 + i * 2)
                        bytes(type.toByteArray(Charsets.US_ASCII))
                        val ord = 2 + i * 2
                        when (type) {
                            "null" -> check(c.isNull(ord))
                            "integer" -> number(c.getLong(ord))
                            "real" -> number(c.getDouble(ord).toRawBits())
                            "text", "blob" -> bytes(c.getBlob(ord))
                            else -> error(CHANGED)
                        }
                    }
                }
            }
            // Separate the two ordered streams unambiguously even when a row changes size.
            bytes("large".toByteArray(Charsets.US_ASCII))
            val lengths = cols.joinToString(",") { "typeof($it),length(CAST($it AS BLOB))," +
                "CASE WHEN typeof($it) IN ('integer','real') THEN $it END" }
            sql.query("SELECT rowid,$lengths FROM $from WHERE $scoped($size)>65536 ORDER BY rowid", args).use { c ->
                while (c.moveToNext()) {
                    caller.ensureActive()
                    val row = c.getLong(0); number(row)
                    for ((index, column) in cols.withIndex()) {
                        val ord = 1 + 3 * index
                        val type = c.getString(ord); bytes(type.toByteArray(Charsets.US_ASCII))
                        when (type) {
                            "null" -> check(c.isNull(ord + 1))
                            "integer" -> number(c.getLong(ord + 2))
                            "real" -> number(c.getDouble(ord + 2).toRawBits())
                            "text", "blob" -> {
                                val length = c.getLong(ord + 1)
                                check(length >= 0); number(length)
                                var offset = 0L
                                while (offset < length) {
                                    caller.ensureActive()
                                    val count = minOf(65_536L, length - offset)
                                    sql.query("SELECT substr(CAST($column AS BLOB),?,?) FROM $from WHERE rowid=?",
                                        arrayOf<Any>(offset + 1, count, row)).use { part ->
                                        check(part.moveToFirst() && part.getType(0) == Cursor.FIELD_TYPE_BLOB)
                                        val payload = part.getBlob(0)
                                        check(payload.size.toLong() == count && !part.moveToNext())
                                        digest.update(payload)
                                    }
                                    offset += count
                                }
                            }
                            else -> error(CHANGED)
                        }
                    }
                }
            }
        }
    }
}
