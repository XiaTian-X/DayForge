package com.dayforge.ui.screens.settings.companion

import com.dayforge.R

/** Fixed sample identities. Two rounds of the same habit can have different targets. */
internal enum class AlbumRound(val title: Int, val number: Int, val target: Int) {
    READING(R.string.trial_reading, 1, 4),
    READING_AGAIN(R.string.trial_reading, 2, 3),
    WATER(R.string.trial_water, 1, 2),
    WATER_AGAIN(R.string.trial_water, 2, 4);

    val next get() = when (this) {
        READING -> READING_AGAIN
        WATER -> WATER_AGAIN
        else -> null
    }
}

internal enum class AlbumStatus { OPEN, FAILED, CONFIRMED, CORRECTED, MISSING }

internal data class AlbumRecord(val round: AlbumRound, val days: Int = 0, val confirmedAt: Int? = null,
    val failed: Boolean = false, val readable: Boolean = true) {
    val reached get() = days >= round.target
    val status get() = when {
        !readable -> AlbumStatus.MISSING
        failed -> AlbumStatus.FAILED
        confirmedAt == null -> AlbumStatus.OPEN
        reached -> AlbumStatus.CONFIRMED
        else -> AlbumStatus.CORRECTED
    }
    val canRestart get() = round.next != null && readable && (failed || confirmedAt != null)
}

/**
 * A single fictional settings preview, with one possible keepsake (the leaf) per round.
 * Confirmation freezes the original result. Later checks only change its current eligibility.
 * There are no account, storage or business callbacks.
 */
internal data class AlbumTrial(
    private val current: AlbumRound = AlbumRound.READING,
    private val records: Map<AlbumRound, AlbumRecord> = mapOf(
        AlbumRound.READING to AlbumRecord(AlbumRound.READING, days = 4),
        AlbumRound.WATER to AlbumRecord(AlbumRound.WATER)
    ),
    private val selected: Boolean = false
) {
    val active get() = records.getValue(current)
    val entries get() = records.values.filter { it.confirmedAt != null }
    val available get() = entries.any { it.status == AlbumStatus.CONFIRMED }
    val wearing get() = selected && available
    val other: AlbumRound get() {
        val first = when (current) {
            AlbumRound.READING, AlbumRound.READING_AGAIN -> AlbumRound.WATER
            AlbumRound.WATER, AlbumRound.WATER_AGAIN -> AlbumRound.READING
        }
        return first.next?.takeIf { it in records } ?: first
    }

    fun switchHabit() = copy(current = other)

    fun restart(): AlbumTrial {
        val next = current.next ?: return this
        if (!active.canRestart || next in records) return this
        return copy(current = next, records = records + (next to AlbumRecord(next)))
    }

    fun advance() = if (active.status != AlbumStatus.OPEN || active.days > current.target) this
        else replace(active.copy(days = active.days + 1))

    fun fail() = if (active.status != AlbumStatus.OPEN || active.reached) this
        else replace(active.copy(failed = true))

    fun confirm(round: AlbumRound = current) =
        if (round != current || active.status != AlbumStatus.OPEN || !active.reached) this
        else replace(active.copy(confirmedAt = active.days))

    fun undo(round: AlbumRound = current): AlbumTrial {
        val record = records[round] ?: return this
        if (!record.readable || record.failed || record.days <= 0) return this
        return replace(record.copy(days = record.days - 1))
    }

    fun restore(round: AlbumRound): AlbumTrial {
        val record = records[round] ?: return this
        val original = record.confirmedAt ?: return this
        if (!record.readable || record.days >= original) return this
        return replace(record.copy(days = record.days + 1))
    }

    fun setReadable(round: AlbumRound, readable: Boolean): AlbumTrial {
        val record = records[round]?.takeIf { it.confirmedAt != null } ?: return this
        return replace(record.copy(readable = readable))
    }

    fun tryOn() = if (available) copy(selected = true) else this
    fun remove() = copy(selected = false)

    private fun replace(record: AlbumRecord): AlbumTrial {
        val updated = records + (record.round to record)
        // A missing read hides the leaf but preserves the choice. A known loss of the last
        // qualifying round removes it until the user explicitly chooses the leaf again.
        return copy(records = updated, selected = selected && updated.values.any { it.confirmedAt != null && it.reached })
    }
}
