package com.dayforge.data.local

import android.database.Cursor
import com.dayforge.data.local.entity.RemoteTimerTerminalEntity
import com.dayforge.domain.model.isContractUuid
import java.io.ByteArrayOutputStream
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.Json

/** Caller holds the authenticated account lock and the business/page Room transaction. */
internal class RemoteTimerTerminalStorage(private val db: HabitDatabase,
    private val authenticator: RemoteTimerTerminalHmac = RemoteTimerTerminalHmac()) {
    private val sql get() = db.openHelper.writableDatabase

    suspend fun idsForHabit(habitUuid: String): Set<String> {
        check(db.inTransaction()); require(isContractUuid(habitUuid))
        val caller = currentCoroutineContext()
        return sql.query("SELECT DISTINCT sessionUuid,typeof(habitUuid) FROM remote_timer_terminals WHERE habitUuid=?", arrayOf(habitUuid)).use { c ->
            buildSet {
                while (c.moveToNext()) {
                    caller.ensureActive()
                    require(c.getType(0) == Cursor.FIELD_TYPE_STRING && c.getString(1) == "text")
                    val key = c.getString(0)
                    require(isContractUuid(key) && add(key))
                }
            }
        }
    }

    suspend fun read(sessionUuid: String): RemoteTimerTerminalEntity? {
        check(db.inTransaction()); require(isContractUuid(sessionUuid))
        val caller = currentCoroutineContext()
        return sql.query("SELECT sessionUuid,part,habitUuid,parts,totalBytes,evidenceHash," +
            "CASE WHEN typeof(payload)='blob' AND length(payload) BETWEEN 1 AND $CHUNK THEN payload END " +
            "FROM remote_timer_terminals WHERE sessionUuid=? ORDER BY part", arrayOf(sessionUuid)).use { c ->
            if (!c.moveToFirst()) return@use null
            var part = 0
            val habit = c.getString(2)
            val parts = c.getLong(3)
            val length = c.getLong(4)
            val hash = c.getString(5)
            require(isContractUuid(habit) && length in 1..ReplicaArchiveLimits.BUSINESS_BYTES &&
                parts == (length - 1) / CHUNK + 1 && validHash(hash))
            val bytes = ByteArrayOutputStream()
            do {
                caller.ensureActive()
                require(c.getType(0) == Cursor.FIELD_TYPE_STRING && c.getString(0) == sessionUuid &&
                    c.getType(1) == Cursor.FIELD_TYPE_INTEGER && c.getLong(1) == part.toLong() && part < parts &&
                    c.getType(2) == Cursor.FIELD_TYPE_STRING && c.getString(2) == habit &&
                    c.getType(3) == Cursor.FIELD_TYPE_INTEGER && c.getLong(3) == parts &&
                    c.getType(4) == Cursor.FIELD_TYPE_INTEGER && c.getLong(4) == length &&
                    c.getType(5) == Cursor.FIELD_TYPE_STRING && c.getString(5) == hash &&
                    c.getType(6) == Cursor.FIELD_TYPE_BLOB) { "REMOTE_TIMER_EVIDENCE_CHANGED" }
                val chunk = c.getBlob(6)
                require(chunk.size.toLong() == minOf(CHUNK.toLong(), length - bytes.size()))
                bytes.write(chunk)
                part++
            } while (c.moveToNext())
            require(part.toLong() == parts && bytes.size().toLong() == length)
            val raw = bytes.toByteArray()
            authenticator.verify(raw, hash)
            val row = Json.decodeFromString<RemoteTimerTerminalEntity>(raw.decodeToString(throwOnInvalidSequence = true))
            require(row.sessionUuid == sessionUuid && row.habitUuid == habit && row.evidenceHash.isEmpty())
            require(raw.contentEquals(encode(row)))
            row.copy(evidenceHash = hash)
        }
    }

    suspend fun insert(row: RemoteTimerTerminalEntity) {
        check(db.inTransaction())
        val caller = currentCoroutineContext()
        val original = row.copy(evidenceHash = "")
        val raw = encode(original)
        read(row.sessionUuid)?.let { stored ->
            require(stored.copy(evidenceHash = "") == original &&
                (row.evidenceHash.isEmpty() || row.evidenceHash == stored.evidenceHash)) { "REMOTE_TIMER_EVIDENCE_CHANGED" }
            return
        }
        // A restored/supplied tag must authenticate with an existing key. Only a new, freshly
        // admitted row can be signed. A missing key alongside any retained evidence fails closed.
        val hash = if (row.evidenceHash.isNotEmpty()) {
            authenticator.verify(raw, row.evidenceHash)
            row.evidenceHash
        } else {
            val empty = sql.query("SELECT 1 FROM main.remote_timer_terminals LIMIT 1").use { !it.moveToFirst() }
            caller.ensureActive()
            authenticator.signFirstInsert(raw, empty)
        }
        val sealed = row.copy(evidenceHash = hash)
        val parts = (raw.size - 1) / CHUNK + 1
        for (part in 0 until parts) {
            caller.ensureActive()
            val offset = part * CHUNK
            val end = offset + minOf(CHUNK, raw.size - offset)
            sql.execSQL("INSERT INTO remote_timer_terminals(sessionUuid,part,habitUuid,parts,totalBytes,evidenceHash,payload) " +
                "VALUES(?,?,?,?,?,?,?)", arrayOf(row.sessionUuid, part, row.habitUuid, parts, raw.size, hash, raw.copyOfRange(offset, end)))
        }
        require(read(row.sessionUuid) == sealed) { "REMOTE_TIMER_EVIDENCE_CHANGED" }
    }

    private fun encode(row: RemoteTimerTerminalEntity): ByteArray {
        require(listOf(row.sessionUuid, row.accountId, row.serverInstanceId, row.syncEpoch, row.deviceId, row.habitUuid, row.roundUuid)
            .all(::isContractUuid) && row.installationId.isNotBlank())
        return Json.encodeToString(RemoteTimerTerminalEntity.serializer(), row).encodeToByteArray().also {
            require(it.size.toLong() <= ReplicaArchiveLimits.BUSINESS_BYTES) { "REMOTE_TIMER_EVIDENCE_TOO_LARGE" }
        }
    }

    private companion object {
        const val CHUNK = 32 * 1024
        fun validHash(hash: String) = hash.length == 64 && hash.all { it in '0'..'9' || it in 'a'..'f' }
    }
}
