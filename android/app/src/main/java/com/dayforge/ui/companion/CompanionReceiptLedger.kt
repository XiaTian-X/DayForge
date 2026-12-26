package com.dayforge.ui.companion

import androidx.compose.runtime.mutableStateMapOf

/** The current page only. Hold the original source reference, never a copy of
 * a personal label, a business ticket or an action to perform after delivery. */
internal class CompanionReceiptLedger {
    private val latest = mutableStateMapOf<String, CompanionAttempt>()

    operator fun get(uuid: String): CompanionAttempt? = latest[uuid]

    fun visible(): List<CompanionAttempt> = latest.values.filter { it.hasDirectReceipt && it.visible() }

    private val CompanionAttempt.unreadHeader: Boolean
        get() = if (summary > 1) summaryHeaderClaimed && summaryDeliveredAt == null
            else headerClaimed && deliveredAt == null

    // A real new admission may replace a transient card, but not an unopened
    // result in the header. That result survives until a new fact is known.
    fun admitted(attempt: CompanionAttempt) {
        val old = latest[attempt.selection.uuid] ?: return
        if (!old.unreadHeader || !old.sourceCurrent() || old.activity != attempt.activity ||
            old.selection.id != attempt.selection.id || old.round != attempt.round) remove(old)
    }

    fun supersede(attempt: CompanionAttempt) {
        val old = latest[attempt.selection.uuid] ?: return
        if (old.order < attempt.order) remove(old)
    }

    fun cover() {
        latest.values.filterNot { it.unreadHeader && it.sourceCurrent() }.forEach(::remove)
    }

    /** A foreground timer can hand off an unread result to the header. Losing
     * the stage before a handoff must not enqueue a new background result. */
    fun releaseTimerStage(attempt: CompanionAttempt?) {
        if (attempt?.activity == CompanionActivity.TIMER && !attempt.headerClaimed && attempt.deliveredAt == null)
            remove(attempt)
    }

    fun retain(attempt: CompanionAttempt) {
        val uuid = attempt.selection.uuid
        val previous = latest[uuid]
        if (previous === attempt || previous != null && previous.order > attempt.order) return
        if (previous == null && latest.size >= MAX_SOURCES) {
            discardExpired()
            if (latest.size >= MAX_SOURCES) {
                // Prefer retiring an already delivered row over an unread one.
                // This cap never applies to in-flight requests, questions or problems.
                val oldest = latest.values.minWith(compareBy<CompanionAttempt> { it.unreadHeader }.thenBy {
                    when {
                        it.summary > 1 -> it.summaryDeliveredAt == null
                        it.phase == CompanionPhase.COUNT_SAVED && it.summary == 0 -> true
                        else -> it.deliveredAt == null
                    }
                }.thenBy { it.order })
                remove(oldest)
            }
        }
        latest[uuid] = attempt
    }

    fun remove(attempt: CompanionAttempt) {
        val uuid = attempt.selection.uuid
        if (latest[uuid] === attempt) latest.remove(uuid)
    }

    fun discardExpired() {
        latest.values.filterNot { it.sourceCurrent() }.forEach(::remove)
    }

    fun clear() = latest.clear()

    companion object {
        const val MAX_SOURCES = 128
    }
}
