package com.dayforge.domain.model

import java.time.LocalDate

/** Complete ordinary CHECK display/action input, not detail history or a credential.
 * Presence and maximum local ID preserve same-day multiple facts without borrowing COUNT targets.
 */
@ConsistentCopyVisibility
data class CheckDisplayProjection internal constructor(
    val today: LocalDate,
    val zoneId: String,
    val todayQuantity: Long,
    val todayLatestCompletionId: Long?,
    val qualifiedDayCount: Int,
    val hasFailed: Boolean,
    val roundHead: ChallengeRoundHead?,
    val actionIdentity: CheckActionIdentity?,
    val card: Card? = null,
    val sixDaysBeforeToday: Boolean = false
) {
    val completedToday: Boolean get() = todayLatestCompletionId != null
    data class Card(val currentStreak: Int, val bestStreak: Int, val activityRate: Int)
}

/** A possible seventh calendar day requires all six predecessors and a gap before them. */
internal fun hasSixPriorDays(today: LocalDate, qualified: (LocalDate) -> Boolean): Boolean =
    today.toEpochDay() >= LocalDate.MIN.toEpochDay() + 7L &&
        (1L..6L).all { qualified(today.minusDays(it)) } && !qualified(today.minusDays(7))
