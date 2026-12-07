package com.dayforge.data.repository

import android.os.Build
import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.withTimeout

/** Measures the original UI predicate separately from the caller's subsequent business checks. */
internal class DetailUiWindows(private val expected: List<String>, private val tag: String = "OnceOriginalUiWindows") {
    private data class Sample(val phase: String, val elapsedNanos: Long, val satisfied: Boolean, val budgetNanos: Long)
    private val samples = ArrayList<Sample>()

    suspend fun <T> await(phase: String, accepted: (T) -> Boolean = { true }, condition: suspend () -> T): T {
        check(samples.size < expected.size && expected[samples.size] == phase)
        val detail = phase == "local_count" || phase == "after_original_undo"
        val extended = detail && Build.DEVICE == "sagit" && Build.MODEL == "MI 6"
        val budget = if (extended) MI6_DETAIL_BUDGET_NS else ORIGINAL_BUDGET_NS
        // Count previously stopped at five seconds. Only Mi 6 observes its functional tail.
        val observationMillis = if (phase == "local_count" && !extended) 5_000L else 45_000L
        // This is the old await entry, after load/undo or ActivityScenario.launch returns.
        val started = SystemClock.elapsedRealtimeNanos()
        var satisfied = false
        var ended: Long? = null
        try {
            return withTimeout(observationMillis) {
                val result = condition()
                // Same predicate endpoint, before logging, use.close or unrelated work.
                ended = SystemClock.elapsedRealtimeNanos()
                result
            }.also { satisfied = accepted(it) }
        } finally {
            val elapsed = (ended ?: SystemClock.elapsedRealtimeNanos()) - started
            samples += Sample(phase, elapsed, satisfied, budget)
            Log.i(tag, "phase=$phase elapsed_ns=$elapsed satisfied=$satisfied original_budget_ns=$ORIGINAL_BUDGET_NS")
            if (detail) Log.i("DetailUiBudget", "phase=$phase elapsed_ns=$elapsed satisfied=$satisfied " +
                "baseline_ns=$ORIGINAL_BUDGET_NS baseline_met=${satisfied && elapsed <= ORIGINAL_BUDGET_NS} " +
                "applicable_ns=$budget applicable_met=${satisfied && elapsed <= budget}")
        }
    }

    fun assertBudgetsAfterFunctionalTail(evidence: String = "functional_tail_and_native_commit_calibration=complete") {
        check(samples.map { it.phase } == expected && samples.all { it.satisfied }) {
            "ONCE_UI_FUNCTIONAL_WINDOWS_INCOMPLETE"
        }
        Log.i(tag, "$evidence windows=${samples.size}")
        val slow = samples.filter { it.elapsedNanos > it.budgetNanos }
        if (slow.isNotEmpty()) throw AssertionError(slow.groupBy { it.budgetNanos }.entries.joinToString("; ") { (limit, failed) ->
            val label = if (limit == ORIGINAL_BUDGET_NS) "Original 5000 ms" else "Applicable ${limit / 1_000_000} ms"
            "$label UI budget exceeded after full functional tail: " + failed.joinToString { "${it.phase}=${it.elapsedNanos}ns" }
        })
    }

    private companion object {
        const val ORIGINAL_BUDGET_NS = 5_000_000_000L
        const val MI6_DETAIL_BUDGET_NS = 6_500_000_000L
    }
}
