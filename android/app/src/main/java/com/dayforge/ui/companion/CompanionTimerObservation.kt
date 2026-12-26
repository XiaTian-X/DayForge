package com.dayforge.ui.companion

import androidx.compose.runtime.*
import androidx.compose.ui.res.stringResource
import com.dayforge.R
import com.dayforge.data.local.DatabaseEpochPublication
import com.dayforge.data.local.DatabaseEpochValue
import com.dayforge.data.local.DatabaseObjectSelection
import com.dayforge.data.repository.CompanionTimerProof
import com.dayforge.data.repository.TimerTerminalFeedback
import com.dayforge.domain.model.ActiveTimerState
import com.dayforge.domain.model.ChallengeRoundHead
import com.dayforge.domain.model.TimerActionAuthority
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch

/** Use the captured timer frame when the current filter does not include its card. */
internal fun DatabaseEpochValue<ActiveTimerState?>.timerSelection(): DatabaseObjectSelection? {
    val active = value ?: return null
    val uuid = active.authority?.habitUuid ?: active.legacyClaim?.identity?.habitUuid ?: return null
    return if (publication.isCurrentInMemory()) DatabaseObjectSelection.habit(active.habitId, uuid, publication) else null
}

private class WatchedTimer(val active: ActiveTimerState, val selection: DatabaseObjectSelection, val name: String,
    val inspect: () -> Unit, val growth: GrowthCapture?, val cardPublication: DatabaseEpochPublication?)

// Round rows and the active frame arrive independently. A lagging list cannot
// revoke a newer session, and removing a filter cannot revive a retired one.
private fun ChallengeRoundHead?.supersededBy(shown: ChallengeRoundHead?) =
    this != null && shown != null && shown.activityUuid == activityUuid && shown.generation > generation

/** Keep the old session across the active-card removal/switch. A terminal notification has no replay. */
@Composable
internal fun ObserveTimerCompanion(visit: CompanionVisit?, active: ActiveTimerState?, selection: DatabaseObjectSelection?,
    name: String?, results: Flow<DatabaseEpochValue<TimerTerminalFeedback>>,
    publication: DatabaseEpochPublication? = selection?.publication, growth: GrowthCapture? = null,
    card: DatabaseObjectSelection? = null, rounds: Map<Long, ChallengeRoundHead> = emptyMap(),
    remoteEnd: ((DatabaseObjectSelection, TimerActionAuthority) -> Flow<CompanionTimerProof>)? = null,
    inspect: () -> Unit) {
    val watched = remember(visit) { linkedMapOf<String, WatchedTimer>() }
    val displayedRounds by rememberUpdatedState(rounds)
    val session = active?.authority?.sessionUuid ?: active?.legacyClaim?.sessionUuid
    val sequence = active?.authority?.nextSequence ?: active?.legacyClaim?.nextSequence
    val uuid = active?.authority?.habitUuid ?: active?.legacyClaim?.identity?.habitUuid
    val visibleName = name?.takeIf { selection != null && selection.uuid == uuid &&
        selection.id == active?.habitId && selection.publication.isCurrentInMemory() }
    // A filtered-out habit can still have an authoritative timer. Never infer a stop
    // from a missing row, and never key this effect on the elapsed seconds.
    val timer = if (active != null && publication != null && uuid != null && session != null && sequence != null)
        CompanionTimer(uuid, session, visibleName, active.isPaused, publication) else null
    // Install the session slot before the terminal observer can see a newly watched
    // timer. A same-sequence Unknown must not land in two different deduplication sets.
    val activeHead = active?.authority?.challengeHead
    val retired = active != null && publication?.isCurrentInMemory() == true &&
        activeHead.supersededBy(rounds[active.habitId])
    DisposableEffect(visit, timer, retired) {
        if (retired && timer != null) visit?.retireTimer(timer.session, timer.uuid)
        visit?.updateTimer(timer.takeUnless { retired })
        onDispose { }
    }
    // The active frame may already have vanished before the round is displayed.
    // Close its late notification slot even when no answer is open.
    DisposableEffect(visit, rounds) {
        watched.forEach { (key, old) ->
            if (old.selection.publication.isCurrentInMemory() &&
                old.active.authority?.challengeHead.supersededBy(rounds[old.selection.id])) {
                visit?.retireTimer(key, old.selection.uuid)
            }
        }
        onDispose { }
    }
    val originalInspect by rememberUpdatedState(inspect)
    if (visit != null && active != null && selection != null && timer != null && selection.uuid == timer.uuid &&
        selection.id == active.habitId && selection.publication.isCurrentInMemory()) {
        val label = visibleName ?: stringResource(R.string.companion_current_timer)
        val displayed = growth?.takeIf { active.authority != null && it.before.timer == active.authority }
        val cardPublication = card?.takeIf {
            (activeHead == null || rounds[active.habitId] == activeHead) && it.kind == DatabaseObjectSelection.Kind.HABIT && it.id == selection.id && it.uuid == selection.uuid &&
                it.publication.isCurrentInMemory()
        }?.publication
        DisposableEffect(visit, timer.session, sequence, active.authority, selection.uuid, selection.publication,
            label, displayed?.before, cardPublication) {
            val callback = originalInspect
            if (!visit.hasEnded(timer.session)) {
                // A completed card can be published before its terminal notification. Never
                // replace the matching active control's before-reading with this after-reading.
                val previous = watched[timer.session]?.takeIf { it.active.authority == active.authority }
                val receiptSource = cardPublication ?: previous?.takeIf {
                    it.selection.id == selection.id && it.selection.uuid == selection.uuid &&
                        it.active.legacyClaim == active.legacyClaim && it.selection.publication.isCurrentInMemory()
                }?.cardPublication?.takeIf { it.isCurrentInMemory() }
                watched[timer.session] = WatchedTimer(active, selection, label, callback, displayed ?: previous?.growth,
                    receiptSource)
            }
            if (watched.size > 2) watched.remove(watched.keys.first())
            onDispose { }
        }
    }
    // A peer completion is not a local Stop. Only an already open timer answer needs its
    // audited state. A CHECK/COUNT answer keeps its owner and the normal frame goes idle.
    val open = visit?.question
    if (visit != null && open != null && open.subject.attempt == null) {
        val asked = open.subject
        val key = asked.key as? String
        val tracked = key?.let(watched::get)
        val source = tracked?.active?.authority
        if (key != null && tracked != null && source?.challengeHead != null &&
            asked.uuid == tracked.selection.uuid && source.sessionUuid == key && source.habitUuid == asked.uuid) {
            val currentRound = rounds[tracked.selection.id]
            val changed = source.challengeHead.supersededBy(currentRound)
            val proof = if (changed) CompanionTimerProof.RETIRED else if (timer == null && remoteEnd != null &&
                tracked.selection.publication.isCurrentInMemory()) {
                // Filtering a card or repeating an inquiry must not restart the audit.
                val state = remember(visit, key, tracked) { mutableStateOf(CompanionTimerProof.PENDING) }
                LaunchedEffect(visit, key, tracked) {
                    remoteEnd(tracked.selection, source).catch { error ->
                        if (error !is Exception || error is kotlinx.coroutines.CancellationException) throw error
                        android.util.Log.w("CompanionTimer", "History unavailable: " + error.javaClass.simpleName)
                        emit(CompanionTimerProof.PENDING)
                    }.collect { state.value = it }
                }
                state.value
            } else CompanionTimerProof.PENDING
            // A published new round retires this exact question, including a pending
            // verification. Never close a later question sharing the same panel.
            DisposableEffect(visit, open, tracked, proof) {
                if (visit.question === open && visit.inquiryPanel === asked.window &&
                    watched[key]?.active?.authority == source && tracked.selection.publication.isCurrentInMemory() &&
                    asked.timerPublication?.isCurrentInMemory() == true) {
                    if (proof == CompanionTimerProof.RETIRED) visit.retireTimer(key, asked.uuid)
                    else visit.remoteTimerAnswer(asked, proof == CompanionTimerProof.ENDED_ELSEWHERE)
                }
                onDispose { }
            }
        }
    }
    LaunchedEffect(visit, results) {
        if (visit != null) results.collect { frame ->
            val value = frame.value
            val tracked = watched[value.sessionUuid]
            if (tracked != null && !visit.hasEnded(value.sessionUuid) && value.matches(tracked.active) &&
                tracked.selection.publication.isCurrentInMemory() &&
                frame.publication.isCurrentInMemory()) {
                if (value.outcome != TimerTerminalFeedback.Unknown) watched.remove(value.sessionUuid)
                // request checks this visit's current window focus, lifecycle and publication now.
                val head = value.source?.challengeHead
                val habitId = tracked.selection.id
                visit.request(tracked.selection, tracked.name, CompanionActivity.TIMER, round = head?.roundUuid,
                    inspect = tracked.inspect)?.let {
                    if (head != null) {
                        // Stop replaces the active command with a start control. Only a
                        // published different round retires this receipt, never a filter.
                        val matches = derivedStateOf {
                            displayedRounds[habitId]?.let { shown -> shown == head ||
                                shown.activityUuid == head.activityUuid && shown.generation < head.generation } != false
                        }
                        var current = true
                        it.bindCheck {
                            if (current) current = matches.value
                            current
                        }
                    }
                    // Only a terminal already matched to the original timer and command
                    // may use this board's publication to choose one of its copies.
                    it.timerCardEligible = head == null || displayedRounds[habitId]?.let { shown -> shown == head } != false
                    if (it.timerCardEligible) it.timerCardPublication = tracked.cardPublication
                    it.watchGrowth(tracked.growth, value.sessionUuid)
                    it.terminal(value)
                }
            }
        }
    }
}
