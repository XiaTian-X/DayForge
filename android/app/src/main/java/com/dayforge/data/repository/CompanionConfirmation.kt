@file:kotlinx.serialization.UseSerializers(com.dayforge.domain.model.ContractStringSerializer::class)

package com.dayforge.data.repository

import com.dayforge.data.local.entity.HabitEntity
import com.dayforge.data.model.validPlanDate
import com.dayforge.domain.model.ChallengeRoundHead
import com.dayforge.domain.model.ContractIntegerSerializer
import com.dayforge.domain.model.TimerHistory
import com.dayforge.domain.service.FailureCheckerUtils
import com.dayforge.domain.service.StrictFailureState
import java.time.ZoneId
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** Private evidence attached to a single new structural origin, never to a wire request. */
@Serializable
internal data class CompanionConfirmation(
    @Serializable(with = ContractIntegerSerializer::class) val days: Int,
    val date: String,
    @SerialName("zone_id") val zoneId: String
) {
    init {
        require(days > 0 && validPlanDate(date) && zoneId.length <= 64 && zoneId in ZoneId.getAvailableZoneIds())
    }
}

/** One confirmation transaction only. No receipt is inferred from a plan edit,
 * a stopped timer, or the state of a previously displayed dialog. */
internal class CompanionGoalCapture private constructor(
    private val active: HabitEntity,
    private val head: ChallengeRoundHead
) {
    private var reviewed = false
    private var proof: CompanionConfirmation? = null
    private var operationId: String? = null

    fun review(view: WidgetFactSnapshot) {
        check(view.claim.roundHead == head && view.claim.plan == NextStructureMapper.writePlan(active))
        // Original completion prompts may refer to yesterday. Use the exact business
        // date of this read and the zone used for its strict schedule evaluation.
        review(view.targetProgress, view.claim.date, !view.hasFailed, view.failureZone)
    }

    fun reviewTimer(habit: HabitEntity, history: TimerHistory) {
        check(history.roundHead == head && NextStructureMapper.writePlan(habit) == NextStructureMapper.writePlan(active))
        val zone = ZoneId.systemDefault()
        review(history.qualifiedDates.size, history.today.toString(),
            FailureCheckerUtils.timerFailure(habit, history, zone) == StrictFailureState.NOT_FAILED, zone)
    }

    private fun review(days: Int, date: String, qualified: Boolean, zone: ZoneId) {
        check(!reviewed && days >= requireNotNull(active.targetCycles))
        reviewed = true
        if (qualified && validPlanDate(date) && zone.id in ZoneId.getAvailableZoneIds())
            proof = CompanionConfirmation(days, date, zone.id)
    }

    fun bind(source: NextRoundOperationIntent): NextRoundOperationIntent {
        val operation = source.operation
        if (operation.entityType != "plan_node" || operation.entityUuid != active.uuid) return source
        check(reviewed && operationId == null && operation.action == "upsert" && source.context.head == head &&
            operation.payload == NextStructureMapper.writePlan(active.copy(isActive = false)))
        operationId = operation.operationId
        return source.copy(confirmation = proof)
    }

    fun verify(dependencies: Set<String>) {
        check(reviewed && requireNotNull(operationId) in dependencies) { "GOAL_CONFIRMATION_SOURCE_REQUIRED" }
    }

    companion object {
        fun begin(habit: HabitEntity, head: ChallengeRoundHead?, complete: Boolean): CompanionGoalCapture? =
            if (complete && habit.isActive && head != null && head.activityUuid == habit.uuid)
                CompanionGoalCapture(habit, head) else null
    }
}
