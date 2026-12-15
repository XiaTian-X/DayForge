package com.dayforge.data.repository

import android.os.SystemClock
import androidx.room.RoomDatabase
import java.util.Locale
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull

/** Synchronous production Room QueryCallback observations, not SQLite lock measurements.
 * Private native preflight/journal SQL bypasses this callback and is included only in wall time.
 * No SQL text or bind values leave this recorder. Each test has one measured foreground stage.
 */
internal class CountTrustProductionCostTrace : RoomDatabase.QueryCallback {
    private enum class Refresh { BEGIN, READ, RESET, SUCCESS, END }
    private class Tx(val begin: Long, first: String) {
        var depth = 1
        var ended: Long? = null
        var confirmed: Long? = null
        var pending: CompletableDeferred<Unit>? = null
        var sawRefreshSql = false
        var refresh = Refresh.BEGIN.takeIf { first == "BEGIN IMMEDIATE TRANSACTION" }
        // Room 2.8.5 notifyInvalidation. Any nested BEGIN, unrelated SQL or missing
        // success invalidates the entire classification, even if a later SELECT matches.
        fun observe(sql: String, noBinds: Boolean) {
            // Once identified, a broken refresh can never become foreground evidence,
            // even if both endpoints happened entirely inside this measurement window.
            val statement = sql.trimStart()
            if (statement.startsWith("SELECT * FROM room_table_modification_log", ignoreCase = true) ||
                statement.startsWith("UPDATE room_table_modification_log SET", ignoreCase = true))
                sawRefreshSql = true
            if (!noBinds) { refresh = null; return }
            refresh = when (refresh) {
                Refresh.BEGIN -> Refresh.READ.takeIf { sql == "SELECT * FROM room_table_modification_log WHERE invalidated = 1" }
                Refresh.READ -> when (sql) {
                    "UPDATE room_table_modification_log SET invalidated = 0 WHERE invalidated = 1" -> Refresh.RESET
                    "TRANSACTION SUCCESSFUL" -> Refresh.SUCCESS
                    else -> null
                }
                Refresh.RESET -> Refresh.SUCCESS.takeIf { sql == "TRANSACTION SUCCESSFUL" }
                Refresh.SUCCESS -> Refresh.END.takeIf { sql == "END TRANSACTION" }
                else -> null
            }
        }
    }
    data class Sample(val queries: Long, val writes: Long, val fullProofSentinels: Long,
        val allDetailScans: Long, val scopedLifetimeDetailScans: Long, val beginCount: Long,
        val endCount: Long, val callbackSpanMax: Long, val completionUpperBoundMax: Long,
        val unmatched: Int, val decryptions: Long, val decryptNanos: Long,
        val refreshes: Int, val carriedIn: Int, val carriedOut: Int, val orphanEnds: Int)
    private var active = false
    private var queries = 0L; private var writes = 0L; private var fullProofs = 0L
    private var allDetails = 0L; private var scopedDetails = 0L
    private var decryptions = 0L; private var decryptNanos = 0L
    private var orphanEnds = 0
    private var carriedIn = 0
    private val observed = mutableListOf<Tx>()
    private val transactions = mutableMapOf<Pair<Any, Thread>, Tx>()

    /** One identity per provider build, including a same-file reopen. The callback stays
     * connected between stages so a diagnostic refresh cannot donate an orphan END. */
    fun connection(): RoomDatabase.QueryCallback = object : RoomDatabase.QueryCallback {
        override fun onQuery(sqlQuery: String, bindArgs: List<Any?>) = record(this, sqlQuery, bindArgs.isEmpty())
    }

    @Synchronized fun begin() {
        check(!active); active = true
        queries = 0; writes = 0; fullProofs = 0; allDetails = 0; scopedDetails = 0
        decryptions = 0; decryptNanos = 0; orphanEnds = 0
        observed.clear()
        // FormalTrace forwards only an active window. Never join its disjoint windows.
        transactions.entries.removeAll { it.key.first === this || it.value.ended != null }
        observed.addAll(transactions.values)
        carriedIn = observed.size
    }
    @Synchronized private fun freeze(ended: Long): List<CompletableDeferred<Unit>> {
        check(active); active = false
        return observed.mapNotNull { tx ->
            if (tx.ended == null) CompletableDeferred<Unit>().also { tx.pending = it }
            else {
                if (tx.confirmed == null) tx.confirmed = ended
                null
            }
        }
    }
    @Synchronized fun end(ended: Long): Sample {
        freeze(ended)
        return sample()
    }
    /** Stop wall-time and SQL counting at the original return. Only already-open
     * transactions may finish this sample. Never wait under the callback monitor. */
    suspend fun finish(ended: Long): Sample {
        val pending = freeze(ended)
        val complete = pending.isEmpty() || withTimeoutOrNull(5_000) {
            pending.forEach { it.await() }
            true
        } == true
        return sample(complete)
    }
    @Synchronized private fun sample(complete: Boolean = true): Sample {
        var ends = orphanEnds
        var unmatched = orphanEnds
        var refreshes = 0
        var spanMax = 0L
        var upperMax = 0L
        for ((index, tx) in observed.withIndex()) {
            val end = tx.ended
            if (end == null) { unmatched++; continue }
            ends++
            spanMax = maxOf(spanMax, end - tx.begin)
            if (tx.refresh == Refresh.END) {
                // An asynchronous refresh's END callback is not a native commit
                // receipt. Keep both endpoints but never credit it to a warm command.
                refreshes++
            } else {
                val confirmed = tx.confirmed
                if (tx.sawRefreshSql || index < carriedIn || tx.pending != null ||
                    confirmed == null || confirmed < end) unmatched++
                else upperMax = maxOf(upperMax, confirmed - tx.begin)
            }
        }
        if (!complete && unmatched == 0) unmatched++ // A late callback cannot repair a timeout.
        return Sample(queries, writes, fullProofs, allDetails, scopedDetails, observed.size.toLong(), ends.toLong(),
            spanMax, upperMax, unmatched, decryptions, decryptNanos, refreshes, carriedIn,
            observed.count { it.pending != null }, orphanEnds)
    }
    @Synchronized fun decrypted(nanos: Long) {
        if (active) { decryptions++; decryptNanos += nanos }
    }
    override fun onQuery(sqlQuery: String, bindArgs: List<Any?>) = record(this, sqlQuery, bindArgs.isEmpty())
    @Synchronized private fun record(owner: Any, sqlQuery: String, noBinds: Boolean) {
        if (!active && owner === this) return
        val key = owner to Thread.currentThread()
        val now = SystemClock.elapsedRealtimeNanos()
        val previous = transactions[key]
        val tx = previous?.takeIf { it.ended == null }
        if (previous != null && tx == null) {
            // A subsequent callback on this same connection and thread tightens the bound.
            if (previous.confirmed == null) previous.confirmed = now
            transactions.remove(key)
        }
        if (!active && tx == null && !sqlQuery.trimStart().startsWith("begin", ignoreCase = true)) return
        val text = if (!active) sqlQuery.trim().lowercase(Locale.ROOT) else
            sqlQuery.trim().replace('`', ' ').replace(Regex("\\s+"), " ").lowercase(Locale.ROOT)
        val candidate = if (noBinds) sqlQuery else ""
        tx?.observe(sqlQuery, noBinds)
        if (text.startsWith("begin")) {
            if (tx == null) {
                val started = Tx(now, candidate)
                transactions[key] = started
                if (active) observed += started
            } else tx.depth++
        } else if (text == "end transaction" || text == "end transaction;" || text.startsWith("commit")) {
            if (tx == null) {
                if (active) orphanEnds++
            } else if (--tx.depth == 0) {
                tx.ended = now
                tx.pending?.complete(Unit)
            }
        }
        if (!active) return
        if (text.startsWith("select") || text.startsWith("pragma") || text.startsWith("with ")) {
            queries++
            if (text.startsWith("select value,habituuid,onetimeaction,recordedlocaldate,") ||
                text.startsWith("select value, habituuid, onetimeaction, recordedlocaldate,")) fullProofs++
            if (text.startsWith("select * from completions ")) {
                if (!text.contains(" where ") || text.contains(" where 1 ")) allDetails++
                else if (text.contains("habitid") && !text.contains("recordedlocaldate >=") &&
                    !text.contains("recordedlocaldate>=") && !text.contains("recordedlocaldate =") &&
                    !text.contains("recordedlocaldate=") && !text.contains("id is")) scopedDetails++
            }
        } else if (text.startsWith("insert") || text.startsWith("update") || text.startsWith("delete")) writes++
    }
}
