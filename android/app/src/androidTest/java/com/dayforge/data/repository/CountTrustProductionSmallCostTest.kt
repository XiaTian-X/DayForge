package com.dayforge.data.repository

import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import org.junit.Test
import org.junit.runner.RunWith

/** Complete class; estimate 3–6 min plus build/install, case ceiling 20 min. */
@RunWith(AndroidJUnit4::class)
class CountTrustProductionSmallCostTest : CountTrustProductionCostFixture() {
    @Test(timeout = 1_200_000) fun eightHistoricalFactsAndOneTrustedProductionChain() = runBlocking<Unit> {
        checkRecorderBoundaries()
        journey(8)
    }

    /** Isolated recorder calibration. The journey uses its own provider and never
     * receives these synthetic callbacks as transaction or commit evidence. */
    private suspend fun checkRecorderBoundaries() = coroutineScope {
        val trace = CountTrustProductionCostTrace()
        val first = trace.connection()
        val reopened = trace.connection()
        fun emit(sql: String) = first.onQuery(sql, emptyList())
        val begin = "BEGIN IMMEDIATE TRANSACTION"
        val scan = "SELECT * FROM room_table_modification_log WHERE invalidated = 1"
        val success = "TRANSACTION SUCCESSFUL"
        val end = "END TRANSACTION"
        fun now() = SystemClock.elapsedRealtimeNanos()

        emit(begin)
        trace.begin()
        emit(scan)
        val pending = async(start = CoroutineStart.UNDISPATCHED) { trace.finish(now()) }
        check(!pending.isCompleted)
        emit("UPDATE room_table_modification_log SET invalidated = 0 WHERE invalidated = 1")
        emit(success); emit(end)
        val complete = pending.await()
        check(complete.beginCount == 1L && complete.endCount == 1L && complete.unmatched == 0 &&
            complete.refreshes == 1 && complete.carriedIn == 1 && complete.carriedOut == 1 &&
            complete.queries == 1L && complete.writes == 0L && complete.completionUpperBoundMax == 0L)

        for (extra in listOf<String?>(null, "SELECT * FROM completions")) {
            emit(begin); emit(scan)
            trace.begin()
            if (extra != null) { emit(extra); emit(success) }
            emit(end)
            val invalid = trace.finish(now())
            check(invalid.unmatched == 1 && invalid.refreshes == 0)
        }

        // Both endpoints are inside the sample. Neither a balanced count nor a
        // second valid foreground transaction may launder a malformed Room scan.
        for (defect in listOf("missing_scan", "missing_success", "business_sql", "bound_scan", "bound_end", "extra_success")) {
            trace.begin()
            emit(begin)
            when (defect) {
                "missing_scan" -> emit("UPDATE room_table_modification_log SET invalidated = 0 WHERE invalidated = 1")
                "bound_scan" -> first.onQuery(scan, listOf(1))
                else -> emit(scan)
            }
            if (defect == "business_sql") emit("SELECT * FROM completions")
            if (defect != "missing_success") emit(success)
            if (defect == "extra_success") emit(success)
            if (defect == "bound_end") first.onQuery(end, listOf(1)) else emit(end)
            emit(begin); emit("SELECT * FROM completions"); emit(success); emit(end)
            val invalid = trace.finish(now())
            check(invalid.beginCount == 2L && invalid.endCount == 2L && invalid.refreshes == 0 &&
                invalid.carriedIn == 0 && invalid.carriedOut == 0 && invalid.unmatched == 1) { defect }
        }

        trace.begin()
        emit(begin); emit(scan)
        reopened.onQuery(end, emptyList())
        emit(success); emit(end)
        reopened.onQuery(begin, emptyList()); reopened.onQuery(success, emptyList())
        reopened.onQuery(end, emptyList())
        val mixed = trace.finish(now())
        check(mixed.orphanEnds == 1 && mixed.unmatched == 1 && mixed.beginCount == 2L && mixed.endCount == 3L)
    }
}
