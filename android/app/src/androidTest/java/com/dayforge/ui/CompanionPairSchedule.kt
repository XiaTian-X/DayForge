package com.dayforge.ui

import com.dayforge.R
import com.dayforge.data.companion.CompanionActor
import com.dayforge.data.companion.CompanionCast
import com.dayforge.data.companion.CompanionTemperament
import com.dayforge.data.model.HabitType
import com.dayforge.ui.CompletionDeliveryTiming.Stage
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withTimeout

/**
 * A and B denote the first and second physical gestures. The letters select which gesture
 * goes first at source admission, local commit and final publication respectively.
 * Every pair of columns contains AA, AB, BA and BB. This is not the full eight-way product.
 */
internal enum class PairOrder(val admitB: Boolean, val commitB: Boolean, val publishB: Boolean) {
    AAA(false, false, false), ABB(false, true, true), BAB(true, false, true), BBA(true, true, false);

    // Exercise both actors on each page. Each mixed-type pair gives each style a question
    // about writing and one about counting, with a separate check for silent responses.
    fun speaker(child: Boolean, first: HabitType): PairSpeaker {
        val cat = child == commitB
        val check = first == HabitType.CHECK_IN
        return when (this) {
            AAA, BBA -> if (check) PairSpeaker(cat, CompanionTemperament.HURRIED,
                if (cat) R.string.cast_ask_write_hurried_cat else R.string.cast_ask_write_hurried_panda,
                if (cat) R.string.cast_ask_count_hurried_cat else R.string.cast_ask_count_hurried_panda,
                if (cat) R.string.cast_waiting_hurried_cat else R.string.cast_waiting_hurried_panda)
            else PairSpeaker(cat, CompanionTemperament.CALM,
                if (cat) R.string.cast_ask_write_calm_cat else R.string.cast_ask_write_calm_panda,
                if (cat) R.string.cast_ask_count_calm_cat else R.string.cast_ask_count_calm_panda,
                if (cat) R.string.cast_waiting_calm_cat else R.string.cast_waiting_calm_panda)
            ABB -> if (check) PairSpeaker(cat, CompanionTemperament.PLAYFUL,
                if (cat) R.string.cast_ask_write_playful_cat else R.string.cast_ask_write_playful_panda,
                if (cat) R.string.cast_ask_count_playful_cat else R.string.cast_ask_count_playful_panda,
                if (cat) R.string.cast_waiting_playful_cat else R.string.cast_waiting_playful_panda)
            else PairSpeaker(cat, CompanionTemperament.GENTLE,
                if (cat) R.string.cast_ask_write_gentle_cat else R.string.cast_ask_write_gentle_panda,
                if (cat) R.string.cast_ask_count_gentle_cat else R.string.cast_ask_count_gentle_panda,
                if (cat) R.string.cast_waiting_gentle_cat else R.string.cast_waiting_gentle_panda)
            BAB -> if (check) PairSpeaker(cat, CompanionTemperament.TACITURN, null, null, null)
            else PairSpeaker(cat, CompanionTemperament.SHY,
                if (cat) R.string.cast_ask_write_shy_cat else R.string.cast_ask_write_shy_panda,
                if (cat) R.string.cast_ask_count_shy_cat else R.string.cast_ask_count_shy_panda, null)
        }
    }
}

internal class PairSpeaker(cat: Boolean, style: CompanionTemperament,
    private val write: Int?, private val count: Int?, val waiting: Int?) {
    val cast = CompanionCast().withActor(if (cat) CompanionActor.CAT else CompanionActor.PANDA).withTemperament(style)
    fun reply(kind: HabitType) = if (kind == HabitType.CHECK_IN) write else count
}

/** The only binding is a test instance. A release never supplies the result, authority or a replacement operation. */
internal class CompanionPairSchedule : CompletionDeliveryTiming {
    private val tickets = Job()
    private val arrivals = Channel<Stop>(2)

    internal class Stop(val order: Long, val stage: Stage, val permit: CompletableDeferred<Unit>,
        val read: ((String) -> CompletionDeliveryTiming.Admission)?) {
        fun release() = check(permit.complete(Unit))
    }

    override suspend fun await(order: Long, stage: Stage, read: ((String) -> CompletionDeliveryTiming.Admission)?) {
        check((stage == Stage.ADMITTED) == (read != null))
        val permit = CompletableDeferred<Unit>(tickets)
        check(arrivals.trySend(Stop(order, stage, permit, read)).isSuccess)
        withTimeout(90_000) { permit.await() }
    }

    suspend fun next(stage: Stage, previous: Stop? = null): Stop {
        previous?.release()
        val stop = withTimeout(if (stage == Stage.BEFORE_PUBLICATION) 45_000L else 15_000L) { arrivals.receive() }
        check(stop.stage == stage && (previous == null || stop.order == previous.order)) {
            "Unexpected delivery order: ${stop.order}/${stop.stage}, expected ${previous?.order}/$stage"
        }
        return stop
    }

    fun verifyDrained() {
        check(arrivals.tryReceive().isFailure && tickets.children.none())
    }

    fun cancel() {
        tickets.cancel()
        arrivals.close()
    }
}
