package com.dayforge.data.model

/** Evidence from one top-level ordinary CHECK operation. Row ids are scoped to its original database. */
data class CheckFactChange(val kind: Kind, val factId: Long?, val reachedFirstWeek: Boolean = false) {
    enum class Kind { ADDED, REMOVED, NO_CHANGE }
    init { require(!reachedFirstWeek || kind == Kind.ADDED); require(if (kind == Kind.NO_CHANGE) factId == null else factId != null && factId > 0) }
}

/**
 * Result of a check-in operation.
 * Provides completion status, progress count, and goal detection.
 */
sealed class CheckInResult {
    /** Interaction was not admitted. No write, failure toast or success follow-up. */
    data object Ignored : CheckInResult()
    /**
     * Successful check-in operation.
     * @param completed Toggle result or today completion status
     * @param progress Distinct days with completions
     * @param goalReached true if targetCycles set and progress >= target
     */
    data class Success(
        val completed: Boolean,
        val progress: Int,
        val goalReached: Boolean,
        /** False when a queued countdown increment found that today's target was already met. */
        val recorded: Boolean = true,
        /** Same verified post-commit object, facts and scope; never a numeric-ID-only follow-up. */
        val followUp: com.dayforge.data.repository.WidgetFactSnapshot? = null,
        /** Historical actual-END receipt only; current numbers above retain their original read proof. */
        val command: com.dayforge.data.repository.CountCommandReceipt? = null,
        val checkChange: CheckFactChange? = null,
        /** Exact row returned by a count increment. The latest visible row may be a later input. */
        val recordedCountId: Long? = null
    ) : CheckInResult()

    /**
     * Check-in operation failed.
     * @param message Error message describing the failure
     */
    data class Error(val message: String, val rejectedBeforeWrite: Boolean = false) : CheckInResult()
}
