package com.dayforge.ui

import com.dayforge.data.local.DatabaseObjectSelection
import com.dayforge.data.local.LocalDataSession
import com.dayforge.data.local.entity.HabitEntity
import com.dayforge.data.model.HabitType
import com.dayforge.data.model.HabitWithStats
import com.dayforge.domain.model.ChallengeRoundHead
import com.dayforge.domain.model.CheckActionIdentity
import com.dayforge.domain.model.CountActionIdentity
import com.dayforge.domain.service.isLegacyTemporaryTask
import com.dayforge.ui.screens.nested.ChildHabitWithStats

/** The source of an explicit progress read. Nothing here authorizes a business action. */
internal class ProgressReadSource private constructor(
    val selection: DatabaseObjectSelection,
    val identity: Identity
) {
    data class Identity(
        val uuid: String, val type: HabitType, val legacy: Boolean, val session: LocalDataSession?,
        val device: String?, val round: ChallengeRoundHead?
    )

    fun belongsTo(owner: Any) = selection.publication.belongsTo(owner) && selection.publication.isCurrentInMemory()

    fun matches(habit: HabitEntity, count: CountActionIdentity?, check: CheckActionIdentity?) =
        habit.id == selection.id && habit.uuid == selection.uuid && identityOf(habit, count, check) == identity

    companion object {
        fun from(selection: DatabaseObjectSelection?, habit: HabitEntity, count: CountActionIdentity?,
            check: CheckActionIdentity?): ProgressReadSource? {
            if (selection?.kind != DatabaseObjectSelection.Kind.HABIT || selection.id != habit.id || selection.uuid != habit.uuid) return null
            return identityOf(habit, count, check)?.let { ProgressReadSource(selection, it) }
        }

        fun identityOf(habit: HabitEntity, count: CountActionIdentity?, check: CheckActionIdentity?): Identity? {
            if (habit.completionPolicy == "one_and_done" || habit.isLegacyTemporaryTask()) return null
            val legacy = habit.appearance == null
            return when (habit.habitType) {
                HabitType.COUNTING -> count?.takeIf { it.habitId == habit.id && it.habitUuid == habit.uuid }
                    ?.let { Identity(habit.uuid, habit.habitType, legacy, it.session, it.deviceId, it.roundHead) }
                HabitType.CHECK_IN -> if (legacy && check == null) Identity(habit.uuid, habit.habitType, true, null, null, null)
                    else check?.takeIf { it.habitId == habit.id && it.habitUuid == habit.uuid }
                        ?.let { Identity(habit.uuid, habit.habitType, legacy, it.session, it.deviceId, it.roundHead) }
                else -> null
            }
        }
    }
}

internal fun HabitWithStats.progressReadSource() =
    ProgressReadSource.from(renderedSelection(), habit, countActionIdentity, checkActionIdentity)
internal fun ChildHabitWithStats.progressReadSource() =
    ProgressReadSource.from(renderedSelection(), habit, countActionIdentity, checkActionIdentity)

internal class ProgressReadRequest(private val source: ProgressReadSource, private val owner: Any,
    val generation: Long, private val isLatest: () -> Boolean) {
    @Volatile private var closed = false
    val outstanding get() = !closed && isLatest()

    fun close() { closed = true }

    fun matches(habit: HabitEntity, count: CountActionIdentity?, check: CheckActionIdentity?) =
        source.matches(habit, count, check)

    fun publish(observedGeneration: Long, row: DatabaseObjectSelection, resolved: () -> Unit) {
        val original = source.selection
        if (generation != observedGeneration || row.kind != original.kind || row.id != original.id ||
            row.uuid != original.uuid || !row.publication.belongsTo(owner)) return
        original.publication.publish {
            if (row.publication.isCurrentInMemory() && outstanding) {
                close()
                resolved()
            }
        }
    }
}
