package com.dayforge.data.repository

import android.util.Log

/** Only for measured performance targets. Callers assert the operation and its evidence separately. */
internal fun recordLatencyBaseline(message: String, withinTarget: Boolean) {
    if (!withinTarget) recordLatencyMiss(message)
}

internal fun recordLatencyMiss(message: String) {
    // Large parameter sweeps can exceed a single logcat entry.
    message.chunked(1_000).forEach { Log.w("DayForgeLatency", it) }
}
