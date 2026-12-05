package com.dayforge.ui.companion

import android.os.SystemClock
import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.dayforge.data.model.CheckFactChange
import com.dayforge.data.local.DatabaseObjectSelection
import com.dayforge.domain.service.CommittedActionRefreshFailed
import com.dayforge.domain.service.CountActionGate
import com.dayforge.domain.service.CountLocalFact
import com.dayforge.domain.model.CountActionIdentity
import com.dayforge.ui.CountButtonModel
import com.dayforge.ui.ProgressReadRequest

internal enum class CompanionActivity(val savedLine: String) {
    CHECK("check_saved"), COUNT("count_saved"), TIMER("timer_saved"), METRIC("saved")
}

internal enum class CompanionPhase(val pose: String) {
    WRITING("writing"), SAVED("celebrate"), COUNT_SAVED("count_mark"), UNDONE("idle"),
    NO_CHANGE("idle"), NOT_RECORDED("concerned"), UNKNOWN("concerned"), REFRESH_FAILED("concerned"), UNDO_REFRESH_FAILED("concerned"),
    FOCUS("timer_focus"), PAUSED("timer_pause"), ABANDONED("idle"),
    ALREADY_RECORDED("idle"), REMOVING("writing"), CHECK_ADD_READING("writing"), CHECK_UNDO_READING("idle"), CHECK_UNCHANGED_READING("idle"),
    UNCHANGED_REFRESH_FAILED("concerned"), COUNT_ADD_READING("writing"), COUNT_UNDO_READING("idle");

    val readingCheck get() = this == CHECK_ADD_READING || this == CHECK_UNDO_READING || this == CHECK_UNCHANGED_READING
    val pending get() = this == WRITING || this == REMOVING || readingCount || readingCheck
    val refreshFailed get() = this == REFRESH_FAILED || this == UNDO_REFRESH_FAILED || this == UNCHANGED_REFRESH_FAILED
    val readingCount get() = this == COUNT_ADD_READING || this == COUNT_UNDO_READING
}

internal val CheckFactChange.refreshFailure get() = when (kind) {
    CheckFactChange.Kind.ADDED -> CompanionPhase.REFRESH_FAILED
    CheckFactChange.Kind.REMOVED -> CompanionPhase.UNDO_REFRESH_FAILED
    CheckFactChange.Kind.NO_CHANGE -> CompanionPhase.UNCHANGED_REFRESH_FAILED
}

internal val LocalCompanionInput = compositionLocalOf<CompanionVisit?> { null }
internal val LocalCompanionRouting = compositionLocalOf<com.dayforge.ui.metrics.PageMetricRouting?> { null }
internal val LocalCompanionPresentation = compositionLocalOf<CompanionVisit?> { null }
internal val LocalCompanionEntry = compositionLocalOf<androidx.navigation.NavBackStackEntry?> { null }

@Composable
internal fun isCompanionEntry(): Boolean {
    val expected = LocalCompanionEntry.current ?: return true
    return androidx.lifecycle.compose.LocalLifecycleOwner.current === expected
}

@Composable
internal fun currentCompanionVisit(): CompanionVisit? =
    if (isCompanionEntry()) LocalCompanionPresentation.current else null

/** A pending selection may collect the original button receipt, but cannot render a companion. */
@Composable
internal fun currentCompanionInput(): CompanionVisit? = if (isCompanionEntry())
    LocalCompanionInput.current ?: LocalCompanionPresentation.current else null

@Composable
internal fun currentMetricRouting(): com.dayforge.ui.metrics.PageMetricRouting {
    if (!isCompanionEntry()) return com.dayforge.ui.metrics.PageMetricRouting.Unavailable
    return LocalCompanionRouting.current ?: if (LocalCompanionPresentation.current?.enabled == true)
        com.dayforge.ui.metrics.PageMetricRouting.Invitation else com.dayforge.ui.metrics.PageMetricRouting.Direct
}

/** Only an accepted addition contributes. The 700 ms starts at admission, even if its save takes longer. */
internal class CompanionCountGroup(val uuid: String, val round: String?, private val clock: () -> Long) {
    var lastAdmission by mutableLongStateOf(0L)
    var pending by mutableIntStateOf(0)
    var additions by mutableIntStateOf(0)
    var announced by mutableStateOf(false)

    fun remainingQuietMillis(): Long = (700L - (clock() - lastAdmission)).coerceAtLeast(0L)
}

/** A page visit owns ephemeral feedback. It never owns a write, acknowledgement or a retry. */
internal class CompanionVisit(private val clock: () -> Long = SystemClock::uptimeMillis,
    private val belongsHere: () -> Boolean = { true },
    editorSession: com.dayforge.data.local.LocalDataSession? = null,
    private val currentEditorSession: () -> com.dayforge.data.local.LocalDataSession? = { editorSession },
    private val handlesProblems: () -> Boolean = { true },
    private val live: () -> Boolean) {
    internal val editorSession get() = currentEditorSession()
    var enabled by mutableStateOf(true)
        private set
    var current by mutableStateOf<CompanionAttempt?>(null)
        private set
    val problems = mutableStateListOf<CompanionAttempt>()
    private val seen = mutableSetOf<String>()
    private val pendingCards = mutableStateMapOf<String, CompanionAttempt>()
    var timerPose by mutableStateOf<String?>(null)
        internal set
    private var generation = 0L
    private var countGroup: CompanionCountGroup? = null
    private var progressRead: Pair<CompanionAttempt, ProgressReadRequest>? = null

    fun request(selection: DatabaseObjectSelection?, name: String, activity: CompanionActivity,
        round: String? = null, refresh: (() -> ProgressReadRequest?)? = null, inspect: () -> Unit): CompanionAttempt? {
        if (!enabled || !live() || selection?.publication?.isCurrentInMemory() != true) return null
        return CompanionAttempt(this, generation, selection, name, activity, inspect, round, refresh)
    }

    fun mayDraw(): Boolean = enabled && belongsHere() && live()
    fun ownsEditor(): Boolean = enabled && belongsHere()

    fun accepts(attempt: CompanionAttempt): Boolean =
        enabled && attempt.generation == generation && live() && attempt.sourceCurrent()

    fun admitted(attempt: CompanionAttempt) {
        if (!accepts(attempt)) return
        if (attempt.activity == CompanionActivity.COUNT || attempt.activity == CompanionActivity.CHECK)
            pendingCards[attempt.selection.uuid] = attempt
        if (attempt.activity == CompanionActivity.COUNT) {
            val group = countGroup?.takeIf { it.uuid == attempt.selection.uuid && it.round == attempt.round &&
                !it.announced && (it.pending > 0 || it.remainingQuietMillis() > 0) }
                ?: CompanionCountGroup(attempt.selection.uuid, attempt.round, clock)
            group.lastAdmission = clock()
            group.pending++
            attempt.group = group
            countGroup = group
        } else countGroup = null
        current = attempt
    }

    fun ownsSource(attempt: CompanionAttempt): Boolean =
        enabled && belongsHere() && attempt.sourceCurrent()

    fun retainsProblems(attempt: CompanionAttempt): Boolean = ownsSource(attempt) && handlesProblems()

    fun canInspect(attempt: CompanionAttempt): Boolean = attempt in problems && ownsSource(attempt)

    fun firstResult(key: String): Boolean = seen.add(key)

    fun cardStatus(habitUuid: String): CompanionAttempt? =
        pendingCards[habitUuid]?.takeIf { it.phase.pending && it.visible() }
            ?: current?.takeIf { it.selection.uuid == habitUuid && it.visible() }

    fun canShowLocalCheck(attempt: CompanionAttempt, change: CheckFactChange): Boolean =
        pendingCards[attempt.selection.uuid] === attempt && attempt.checkKey(change)?.let { it in seen } != true

    fun canShowLocalCount(attempt: CompanionAttempt, commandId: String): Boolean =
        pendingCards[attempt.selection.uuid] === attempt && "count/$commandId" !in seen &&
            pendingCards.values.none { it.localCommandId == commandId }

    fun finishCard(attempt: CompanionAttempt) {
        if (pendingCards[attempt.selection.uuid] === attempt) pendingCards.remove(attempt.selection.uuid)
    }

    fun endGroup(attempt: CompanionAttempt) {
        if (countGroup === attempt.group) countGroup = null
        attempt.group?.announced = true
    }

    fun announceCount(attempt: CompanionAttempt) {
        val group = countGroup ?: return
        if (accepts(attempt) && current === attempt && group === attempt.group && !group.announced &&
            group.pending == 0 && group.remainingQuietMillis() == 0L && group.additions > 0 && attempt.phase == CompanionPhase.COUNT_SAVED) {
            group.announced = true
            attempt.summary = group.additions
        }
    }

    fun problem(attempt: CompanionAttempt) {
        if (accepts(attempt) && attempt !in problems) problems.add(attempt)
    }

    /** Dialog focus and temporary occlusion expire animations, but the same visit can
     * still offer its source-bound failure from the review menu when it becomes visible. */
    fun retainProblem(attempt: CompanionAttempt) {
        if (attempt !in problems) problems.add(attempt)
    }

    fun dismiss(attempt: CompanionAttempt) {
        if (current === attempt) current = null
    }

    fun refresh(attempt: CompanionAttempt, retry: () -> ProgressReadRequest?) {
        if (!canInspect(attempt)) return
        progressRead?.second?.close()
        progressRead = retry()?.let { attempt to it }
    }

    fun discardExpiredChecks() {
        fun expired(item: CompanionAttempt) = item.activity == CompanionActivity.CHECK && !item.sourceCurrent()
        progressRead?.takeIf { expired(it.first) }?.let {
            it.second.close()
            progressRead = null
        }
        current?.takeIf(::expired)?.let(::dismiss)
        pendingCards.values.filter(::expired).forEach(::finishCard)
        problems.removeAll(::expired)
    }

    fun progressObserved(generation: Long, row: DatabaseObjectSelection?) {
        val (attempt, request) = progressRead ?: return
        if (row == null || !mayDraw() || !canInspect(attempt)) return
        request.publish(generation, row) {
            problems.remove(attempt)
            dismiss(attempt)
            progressRead = null
        }
    }

    fun obscure() {
        progressRead?.second?.close()
        progressRead = null
        generation++
        current = null
        seen.clear()
        pendingCards.clear()
        countGroup = null
    }

    fun leave() {
        enabled = false
        problems.clear()
        obscure()
    }
}

class CompanionAttempt internal constructor(private val visit: CompanionVisit, internal val generation: Long,
    internal val selection: DatabaseObjectSelection, internal val name: String,
    internal val activity: CompanionActivity, private val inspectSource: () -> Unit, internal val round: String?,
    private val refreshSource: (() -> ProgressReadRequest?)? = null) {
    internal var phase by mutableStateOf(CompanionPhase.WRITING)
        private set
    internal var receiptPlace by mutableStateOf<CompanionReceiptPlace?>(null)
        private set
    private var confirmedAddition = false
    private var acceptedCount: CountButtonModel? = null
    private var drawnCount: CountButtonModel? = null

    internal val awaitingCheckRow get() = activity == CompanionActivity.CHECK && (
        phase == CompanionPhase.CHECK_ADD_READING || phase == CompanionPhase.ALREADY_RECORDED ||
            confirmedAddition && (phase == CompanionPhase.SAVED || phase == CompanionPhase.REFRESH_FAILED))

    internal val hasSavedReceipt get() = confirmedAddition && (phase == CompanionPhase.SAVED || phase == CompanionPhase.COUNT_SAVED)

    internal fun markReceiptDrawn(place: CompanionReceiptPlace) {
        if (receiptPlace == null && hasSavedReceipt && visible()) receiptPlace = place
    }

    internal fun countButtonDrawn(model: CountButtonModel) {
        if (!visible()) return
        drawnCount = model
        if (model === acceptedCount) markReceiptDrawn(CompanionReceiptPlace.CARD)
    }

    internal var targetProgress by mutableStateOf<Int?>(null)
        private set
    internal var remainingDays by mutableStateOf<Int?>(null)
        private set
    internal var weekCandidate by mutableStateOf<com.dayforge.data.repository.WidgetFactClaim?>(null)
        private set
    internal var weekShown by mutableStateOf<Boolean?>(null)
        private set
    internal var durationSeconds by mutableStateOf<Int?>(null)
        private set
    internal var group: CompanionCountGroup? = null
    internal var summary by mutableIntStateOf(0)
    private var admitted = false
    private var finished = false
    private var terminalKey: String? = null

    internal fun terminal(evidence: com.dayforge.data.repository.TimerTerminalFeedback) {
        if (!visit.accepts(this)) return
        val key = "timer/${evidence.sessionUuid}/${evidence.sequence}"
        val unknown = evidence.outcome == com.dayforge.data.repository.TimerTerminalFeedback.Unknown
        if (!visit.firstResult(if (unknown) "$key/unknown" else key)) return
        terminalKey = key
        if (!unknown) visit.problems.removeAll { it.terminalKey == key }
        admitted()
        when (val outcome = evidence.outcome) {
            is com.dayforge.data.repository.TimerTerminalFeedback.Saved -> {
                confirmedAddition = true
                durationSeconds = outcome.seconds
                result(CompanionPhase.SAVED)
            }
            com.dayforge.data.repository.TimerTerminalFeedback.Abandoned -> result(CompanionPhase.ABANDONED)
            com.dayforge.data.repository.TimerTerminalFeedback.Unknown -> { result(CompanionPhase.UNKNOWN); visit.problem(this) }
        }
    }

    internal fun metricSaved(factUuid: String) {
        if (!visit.accepts(this) || !visit.firstResult("metric/${selection.uuid}/$factUuid")) return
        admitted()
        result(CompanionPhase.SAVED)
    }

    internal fun admitted() {
        if (admitted || !visit.ownsSource(this)) return
        admitted = true
        if (visit.accepts(this)) visit.admitted(this)
    }

    internal var localCommandId: String? = null
        private set
    private var localSourceCurrent: (() -> Boolean)? = null
    private var conflictingReceipt = false
    private var checkSource: (() -> Boolean)? = null

    internal fun bindCheck(current: () -> Boolean) {
        check(!admitted && checkSource == null)
        checkSource = current
    }

    internal fun sourceCurrent() = selection.publication.isCurrentInMemory() && checkSource?.invoke() != false

    internal fun visible(): Boolean = visit.accepts(this) &&
        (!phase.readingCount || localSourceCurrent?.invoke() == true)

    internal fun removing() {
        if (admitted && !finished && activity == CompanionActivity.CHECK && visit.accepts(this)) phase = CompanionPhase.REMOVING
    }

    /** The original write has returned. Progress, celebrations and deduplication still belong
     * to the final projection. A late result must never replace another habit's current turn. */
    @androidx.annotation.MainThread
    internal fun localCheck(change: CheckFactChange) {
        if (!admitted || finished || activity != CompanionActivity.CHECK || phase != CompanionPhase.WRITING ||
            !visit.canShowLocalCheck(this, change) || !visit.accepts(this)) return
        selection.publication.publish {
            confirmedAddition = change.kind == CheckFactChange.Kind.ADDED
            phase = when (change.kind) {
                CheckFactChange.Kind.ADDED -> CompanionPhase.CHECK_ADD_READING
                CheckFactChange.Kind.REMOVED -> CompanionPhase.CHECK_UNDO_READING
                CheckFactChange.Kind.NO_CHANGE -> CompanionPhase.CHECK_UNCHANGED_READING
            }
        }
    }

    /** The screen's original Main coroutine resumes here after the repository call. No frame wait or queued callback. */
    @androidx.annotation.MainThread
    internal fun countObserver(identity: CountActionIdentity?, gate: CountActionGate?,
        displayed: () -> CountActionIdentity?): ((CountLocalFact) -> Unit)? {
        if (!admitted || finished || identity == null || gate == null || activity != CompanionActivity.COUNT ||
            identity.habitUuid != selection.uuid || identity.habitId != selection.id || identity.roundHead?.roundUuid != round) return null
        val current = {
            val row = displayed()
            gate.isCurrent(identity) && row != null && row.habitUuid == identity.habitUuid && row.habitId == identity.habitId &&
                row.session == identity.session && row.deviceId == identity.deviceId && row.roundHead == identity.roundHead
        }
        return { fact ->
            if (!finished && phase == CompanionPhase.WRITING && fact.habitUuid == selection.uuid &&
                visit.accepts(this) && current()) {
                selection.publication.publish {
                    if (visit.canShowLocalCount(this, fact.commandId)) {
                        localCommandId = fact.commandId
                        localSourceCurrent = current
                        phase = if (fact.undone) CompanionPhase.COUNT_UNDO_READING else CompanionPhase.COUNT_ADD_READING
                    }
                }
            }
        }
    }

    internal fun count(result: CountButtonModel) {
        if (!admitted || !visit.accepts(this)) return
        if (localCommandId != null && localCommandId != result.commandId) {
            // A failure from delivering the other model cannot qualify the original command.
            conflictingReceipt = true
            visit.finishCard(this)
            visit.endGroup(this)
            visit.dismiss(this)
            return
        }
        conflictingReceipt = false
        if (!visit.firstResult("count/${result.commandId}")) {
            if (phase == CompanionPhase.WRITING || phase.readingCount) {
                visit.finishCard(this)
                visit.dismiss(this)
            }
            return
        }
        if (result.kind == CountButtonModel.Kind.SAVED_ADD) {
            confirmedAddition = true
            acceptedCount = result
            group?.let { it.additions++ }
        } else visit.endGroup(this)
        phase = when (result.kind) {
            CountButtonModel.Kind.SAVED_ADD -> CompanionPhase.COUNT_SAVED
            CountButtonModel.Kind.SAVED_UNDO -> CompanionPhase.UNDONE
            CountButtonModel.Kind.NO_EFFECT -> CompanionPhase.NO_CHANGE
        }
        if (result === drawnCount) markReceiptDrawn(CompanionReceiptPlace.CARD)
    }

    internal fun result(value: CompanionPhase, key: String? = null, progress: Int? = null) {
        if (!admitted || !visit.accepts(this)) return
        if (key != null && !visit.firstResult(key)) { visit.dismiss(this); return }
        phase = value
        targetProgress = progress
    }

    internal fun progress(snapshot: com.dayforge.data.repository.WidgetFactSnapshot?) {
        if (!visit.accepts(this) || phase !in setOf(CompanionPhase.SAVED, CompanionPhase.COUNT_SAVED)) return
        if (snapshot == null) return
        if (snapshot.habit.id != selection.id || snapshot.habit.uuid != selection.uuid ||
            snapshot.claim.habitUuid != selection.uuid || snapshot.claim.roundHead?.roundUuid != round) return
        val target = snapshot.habit.targetCycles ?: return
        remainingDays = (target - snapshot.targetProgress).takeIf { snapshot.targetProgress >= 0 && target > 0 && it > 0 }
    }

    internal fun checkKey(change: CheckFactChange) = change.factId?.let { "check/${selection.uuid}/${change.kind}/$it" }

    internal fun check(outcome: com.dayforge.domain.service.HabitCompletionOutcome) {
        if (outcome.rejectedBeforeWrite) {
            rejectBeforeWrite()
            return
        }
        val change = outcome.checkChange ?: return
        val phase = when (change.kind) {
            CheckFactChange.Kind.ADDED -> CompanionPhase.SAVED
            CheckFactChange.Kind.REMOVED -> CompanionPhase.UNDONE
            CheckFactChange.Kind.NO_CHANGE -> CompanionPhase.NO_CHANGE
        }
        confirmedAddition = change.kind == CheckFactChange.Kind.ADDED && change.factId != null
        result(phase, checkKey(change), outcome.goalProgress)
        progress(outcome.followUp)
        val claim = outcome.followUp?.claim
        if (change.reachedFirstWeek && visit.current === this && visit.accepts(this) && phase == CompanionPhase.SAVED &&
            claim != null && claim.habitId == selection.id && claim.habitUuid == selection.uuid &&
            claim.roundHead?.roundUuid == round && claim.completionUuid != null) weekCandidate = claim
    }

    internal fun weekReviewed(claim: com.dayforge.data.repository.WidgetFactClaim, show: Boolean) {
        if (visit.current === this && visit.accepts(this) && phase == CompanionPhase.SAVED &&
            weekCandidate === claim && weekShown == null) weekShown = show
    }

    internal fun failurePhase(error: Exception): CompanionPhase = when {
        conflictingReceipt -> CompanionPhase.UNKNOWN
        activity == CompanionActivity.CHECK && error is CommittedActionRefreshFailed && error.checkChange != null ->
            error.checkChange.refreshFailure
        phase == CompanionPhase.CHECK_UNCHANGED_READING -> CompanionPhase.UNCHANGED_REFRESH_FAILED
        phase == CompanionPhase.CHECK_UNDO_READING -> CompanionPhase.UNDO_REFRESH_FAILED
        phase == CompanionPhase.CHECK_ADD_READING -> CompanionPhase.REFRESH_FAILED
        phase == CompanionPhase.COUNT_UNDO_READING || phase == CompanionPhase.UNDONE -> CompanionPhase.UNDO_REFRESH_FAILED
        phase == CompanionPhase.NO_CHANGE -> CompanionPhase.NO_CHANGE
        phase == CompanionPhase.COUNT_ADD_READING || phase == CompanionPhase.COUNT_SAVED ||
            phase == CompanionPhase.SAVED || error is CommittedActionRefreshFailed -> CompanionPhase.REFRESH_FAILED
        else -> CompanionPhase.UNKNOWN
    }

    internal fun failed(error: Exception, check: CheckFactChange? = null): Boolean =
        retainFailure(check?.refreshFailure ?: failurePhase(error))

    internal fun alreadyRecorded(): Boolean {
        if (!admitted || finished || !visit.accepts(this) || visit.current !== this) return false
        result(CompanionPhase.ALREADY_RECORDED)
        return true
    }

    internal fun rejectBeforeWrite(): Boolean = retainFailure(CompanionPhase.NOT_RECORDED)

    private fun retainFailure(fact: CompanionPhase): Boolean {
        if (!admitted || !visit.retainsProblems(this)) return false
        visit.endGroup(this)
        phase = fact
        visit.retainProblem(this)
        return true
    }

    internal fun finish() {
        if (finished) return
        finished = true
        group?.let { it.pending-- }
        visit.finishCard(this)
        localSourceCurrent = null
        localCommandId = null
        if (phase.pending) visit.dismiss(this)
    }

    internal val canRefresh get() = (phase.refreshFailed || phase == CompanionPhase.NOT_RECORDED) && refreshSource != null
    internal fun refresh() { if (canRefresh && refreshSource != null) visit.refresh(this, refreshSource) }
    internal fun inspect() { if (visit.canInspect(this)) inspectSource() }
}
