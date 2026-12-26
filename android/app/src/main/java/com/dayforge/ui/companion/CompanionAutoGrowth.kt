package com.dayforge.ui.companion

import com.dayforge.data.local.DatabaseEpochPublication
import com.dayforge.data.local.entity.HabitEntity
import com.dayforge.data.model.HabitType
import com.dayforge.data.model.HabitWithStats
import com.dayforge.data.repository.TimerDayContribution
import com.dayforge.data.repository.TimerGrowthProof
import com.dayforge.data.repository.TimerTerminalFeedback
import com.dayforge.data.repository.WidgetFactSnapshot
import com.dayforge.domain.model.*
import com.dayforge.ui.screens.nested.ChildHabitWithStats
import com.dayforge.ui.screens.nested.ParentHabitWithChildren

/** Per-visit deduplication is independent of save/undo receipt identity. */
internal data class GrowthNode(val uuid: String, val scope: String, val stage: GrowthStage)

/** A read-only snapshot of the rendered card, never write authority. */
internal data class GrowthCard(
    val habit: HabitEntity,
    val source: DatabaseEpochPublication?,
    val challenge: ChallengeGrowth?,
    val parent: TodayGrowth?,
    val completed: Boolean,
    val quantity: Long,
    val latest: Long?,
    val check: CheckActionIdentity?,
    val count: CountActionIdentity?,
    val policy: CountDayPolicy?,
    val timer: TimerActionAuthority?
) {
    fun valid(): Boolean = source?.isCurrentInMemory() == true && habit.isActive &&
        habit.completionPolicy == "recurring" && habit.appearance != null &&
        (challenge?.let { !it.failed && it.current(habit) } ?: (parent != null && habit.targetCycles == null))

    fun sameSource(other: GrowthCard): Boolean = other.valid() && habit.sameGrowthPlan(other.habit) &&
        check == other.check && count == other.count && policy == other.policy &&
        challenge?.roundHead == other.challenge?.roundHead

    fun matches(snapshot: WidgetFactSnapshot): Boolean {
        val claim = snapshot.claim
        if (!habit.sameGrowthPlan(snapshot.habit) || claim.habitId != habit.id || claim.habitUuid != habit.uuid ||
            claim.completionUuid == null || snapshot.hasFailed || !snapshot.completed || completed ||
            claim.timezone != (challenge?.zoneId ?: parent?.zoneId) ||
            claim.date != (challenge?.today ?: parent?.today)?.toString()) return false
        return when (habit.habitType) {
            HabitType.CHECK_IN -> check != null && check.session == claim.session() && check.deviceId == claim.deviceId &&
                check.plan == claim.plan && check.roundHead == claim.roundHead && claim.countPolicy == null
            HabitType.COUNTING -> count != null && count.session == claim.session() && count.deviceId == claim.deviceId &&
                count.plan == claim.plan && count.roundHead == claim.roundHead && policy != null &&
                policy.toJson() == claim.countPolicy
            else -> false
        }
    }
}

internal fun HabitWithStats.growthCard() = GrowthCard(habit, sourceEpoch, challengeGrowth, null, completedToday,
    actualTodayCount, lastCompletionId, checkActionIdentity, countActionIdentity,
    countDisplay?.todayPolicy ?: countSummary?.todayPolicy, timerAuthority)

internal fun ChildHabitWithStats.growthCard(parent: ParentHabitWithChildren) = GrowthCard(
    habit, sourceEpoch, challengeGrowth,
    parent.todayGrowth?.takeIf { parent.sourceEpoch === sourceEpoch && it.current(parent.habit) },
    completedToday, actualTodayCount, lastCompletionId, checkActionIdentity, countActionIdentity,
    countHistory?.todayPolicy, timerAuthority)

/** Compute once in the same UI turn as the accepted result. Never wait for a later list refresh.
 * The accepted read can be ahead of the list, but only a fully published parent can turn a sheet. */
internal class GrowthCapture(val before: GrowthCard, private val latest: () -> GrowthCard?) {
    // Once the original row no longer agrees, a later refresh must not restore
    // a tab on a still-visible receipt. Rechecking never reads the database.
    private var currentNode: (() -> Boolean)? = null
    fun stillShown(): Boolean {
        if (currentNode?.invoke() == true) return true
        currentNode = null
        return false
    }

    fun addition(snapshot: WidgetFactSnapshot, id: Long, countUuid: String?): GrowthNode? {
        if (id <= 0L || !before.valid() || !before.matches(snapshot)) return null
        val claim = snapshot.claim
        val check = snapshot.checkDisplay
        val count = snapshot.countDisplay
        val quantity = when (before.habit.habitType) {
            HabitType.CHECK_IN -> {
                // Only this new CHECK qualifies today. Another already-present entry cannot cross it.
                if (check == null || before.quantity != 0L || check.todayQuantity != 1L ||
                    check.todayLatestCompletionId != id || check.roundHead != claim.roundHead ||
                    check.today.toString() != claim.date || check.zoneId != claim.timezone ||
                    check.qualifiedDayCount != snapshot.targetProgress || check.hasFailed) return null
                check.todayQuantity
            }
            HabitType.COUNTING -> {
                // This path is only called by incrementCount (+1), never an arbitrary quantity.
                // Even if other days changed, removing this very fact must lose this day.
                val threshold = before.policy?.targetValue?.toLong() ?: return null
                if (claim.completionUuid != countUuid || before.quantity != threshold - 1L) return null
                if (count != null) {
                    if (count.todayQuantity != threshold || count.todayPolicy != before.policy ||
                        count.todayLatestCompletionId != id || count.roundHead != claim.roundHead ||
                        count.today.toString() != claim.date || count.zoneId != claim.timezone ||
                        count.qualifiedDayCount != snapshot.targetProgress || count.hasFailed) return null
                } else {
                    val summary = snapshot.count ?: return null
                    if (summary.todayQuantity != threshold || summary.todayPolicy != before.policy ||
                        summary.todayLatestCompletionId != id || summary.roundHead != claim.roundHead ||
                        summary.today.toString() != claim.date || summary.qualifiedDates.size != snapshot.targetProgress) return null
                }
                threshold
            }
            else -> return null
        }
        val current = latest()?.takeIf { before.sameSource(it) } ?: return null
        val nowShown = current.completed && current.quantity == quantity && current.latest == id
        if (!nowShown && (current.completed || current.quantity != before.quantity || current.latest != before.latest ||
                current.habit != before.habit || current.challenge?.days != before.challenge?.days)) return null
        val result = crossing(current, claim.roundHead, snapshot.targetProgress, 1, nowShown) ?: return null
        var seenAddition = nowShown
        currentNode = {
            val row = latest()
            if (row == null || !before.sameSource(row)) false
            else if (result.uuid != before.habit.uuid && row.parent != current.parent) false
            else if (row.completed && row.latest == id && row.quantity == quantity &&
                (row.challenge == null || row.challenge.days == snapshot.targetProgress)) {
                seenAddition = true
                true
            } else !seenAddition && row.habit == before.habit && row.quantity == before.quantity &&
                row.latest == before.latest && !row.completed && row.challenge == before.challenge
        }
        return result
    }

    fun settlement(receipt: TimerTerminalFeedback): GrowthNode? {
        val event = receipt.growth ?: return null
        val source = receipt.source ?: return null
        if (!before.valid() || before.habit.habitType != HabitType.TIMER || before.timer != source ||
            source.sessionUuid != receipt.sessionUuid || source.nextSequence != receipt.sequence ||
            receipt.outcome !is TimerTerminalFeedback.Saved) return null
        val current = latest()?.takeIf { before.sameSource(it) } ?: return null
        if (current.timer?.sessionUuid != null && current.timer != source) return null
        if (event is TimerDayContribution) {
            val page = before.parent ?: return null
            if (before.challenge != null || before.completed || !current.completed ||
                !event.habit.sameGrowthPlan(before.habit) || page.today != event.today ||
                page.zoneId != event.zone.id) return null
            val node = parentNode(current, source.challengeHead, event.millis) ?: return null
            currentNode = {
                val row = latest()
                row != null && before.sameSource(row) && row.completed && row.parent == current.parent &&
                    (row.timer?.sessionUuid == null || row.timer == source)
            }
            return node
        }
        if (event !is TimerGrowthProof) return null
        val after = event.after
        if (source.challengeHead != after.roundHead || !after.current(before.habit) ||
            after.failed || event.contributedDays <= 0) return null
        val node = crossing(current, after.roundHead, after.days, event.contributedDays,
            event.qualifiedToday && !before.completed && current.completed, event.todayContribution) ?: return null
        var settled = current.challenge?.days == after.days
        currentNode = {
            val row = latest()
            if (row == null || !before.sameSource(row) ||
                row.timer?.sessionUuid != null && row.timer != source ||
                node.uuid != before.habit.uuid && current.parent != row.parent) false
            else if (row.challenge?.days == after.days) {
                settled = true
                true
            } else !settled && row.challenge == before.challenge
        }
        return node
    }

    private fun crossing(current: GrowthCard, head: ChallengeRoundHead?, days: Int, contribution: Int,
        turnedToday: Boolean, timerMillis: Long? = null): GrowthNode? {
        val book = before.challenge
        if (book != null) {
            if (head != book.roundHead || days <= book.days || days - book.days != contribution ||
                current.challenge?.days != book.days && current.challenge?.days != days) return null
            val stage = challengeStage(days, book.target)
            if (stage != challengeStage(book.days, book.target)) return GrowthNode(book.uuid, book.roundHead.roundUuid, stage)
        }
        return if (turnedToday) parentNode(current, head, timerMillis) else null
    }

    private fun parentNode(current: GrowthCard, head: ChallengeRoundHead?, timerMillis: Long?): GrowthNode? {
        val page = before.parent ?: return null
        val after = current.parent ?: return null
        if (!page.turnedPage(after, before.habit, head, timerMillis)) return null
        val stage = when {
            after.done == after.total -> GrowthStage.TODAY_ALL
            page.done == 0 -> GrowthStage.TODAY_PART
            else -> return null
        }
        return GrowthNode(page.uuid, page.today.toString(), stage)
    }
}
