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
import com.dayforge.data.local.DatabaseEpochPublication
import com.dayforge.data.local.DatabaseObjectSelection
import com.dayforge.domain.service.CommittedActionRefreshFailed
import com.dayforge.domain.service.CountActionGate
import com.dayforge.domain.service.CountLocalFact
import com.dayforge.domain.model.CountActionIdentity
import com.dayforge.ui.CountButtonModel
import com.dayforge.ui.ProgressReadRequest

/** Routed action only. It never certifies a change, a local commit or a completed goal. */
internal enum class CompanionIntent { ADD, REMOVE, UNKNOWN }

internal enum class CompanionActivity(val savedLine: String) {
    CHECK("check_saved"), COUNT("count_saved"), TIMER("timer_saved"), METRIC("saved")
}

internal enum class CompanionPhase(val pose: String) {
    WRITING("writing"), SAVED("celebrate"), COUNT_SAVED("count_mark"), UNDONE("idle"),
    NO_CHANGE("idle"), NOT_RECORDED("concerned"), UNKNOWN("concerned"), REFRESH_FAILED("concerned"), UNDO_REFRESH_FAILED("concerned"),
    FOCUS("timer_focus"), PAUSED("timer_pause"), ABANDONED("idle"),
    ALREADY_RECORDED("idle"), REMOVING("writing"), CHECK_ADD_READING("idle"), CHECK_UNDO_READING("idle"), CHECK_UNCHANGED_READING("idle"),
    UNCHANGED_REFRESH_FAILED("concerned"), COUNT_ADD_READING("idle"), COUNT_UNDO_READING("idle");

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
    // Closing the group only establishes the quantity. Delivery is a separate draw.
    var closed by mutableStateOf(false)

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
    var buttonGuard by mutableStateOf<CompanionAttempt?>(null)
        private set
    val problems = mutableStateListOf<CompanionAttempt>()
    // Direct calls have an invocation-scoped origin. Only standalone callbacks
    // without one use the bounded, non-evicting compatibility guard.
    private val unbound = CompanionReplayGuard()
    internal val unboundKeys get() = unbound.size
    // Unlike transient receipts, played nodes survive a temporary window or IME interruption.
    private val playedGrowth = mutableMapOf<Pair<String, String>, Set<GrowthStage>>()
    internal val growthScopes get() = playedGrowth.size
    private val pendingCards = mutableStateMapOf<String, CompanionAttempt>()
    private val saved = CompanionReceiptLedger()
    internal var inputCard: CompanionCardInstance? = null
    private var timer by mutableStateOf<CompanionTimer?>(null)
    // Match ObserveTimerCompanion's two-session window. A missing active row
    // does not invalidate the Stop for it. A replacement on the same habit does.
    private class TimerSource(val uuid: String, val publication: DatabaseEpochPublication,
        var unknownSequence: Int? = null)
    private val timerSources = linkedMapOf<String, TimerSource?>()
    // Match the observation window for a switch followed by a late terminal.
    private val endedSessions = linkedSetOf<String>()
    fun hasEnded(session: String): Boolean = session in endedSessions
    var question by mutableStateOf<CompanionQuestion?>(null)
        private set
    // A card reading never becomes a pending operation or a timer subject.
    var growth by mutableStateOf<GrowthReading?>(null)
        private set

    fun readGrowth(owner: Any, stage: GrowthStage, currentSource: () -> Boolean) {
        if (!mayDraw() || !currentSource()) return
        if (growth?.owner === owner && growth?.currentSource?.invoke() == true) {
            closeGrowth(owner)
            return
        }
        interruptPerformance()
        questionSequence = ++inputSequence
        growth = GrowthReading(owner, stage, currentSource,
            timerPose == null && waitingAttempt() == null && current?.visible() != true)
    }

    fun closeGrowth(owner: Any) {
        if (growth?.owner === owner) growth = null
    }

    private var inputSequence = 0L
    // Only a layout hint for an answer opened during source verification.
    // No business admission, source object or pending count is derived from it.
    private var checkingSources = 0
    val awaitingSource get() = checkingSources > 0

    fun sourceCheckEnded(attempt: CompanionAttempt) {
        if (generation == attempt.generation &&
            (attempt.activity == CompanionActivity.CHECK || attempt.activity == CompanionActivity.COUNT)) {
            checkingSources = (checkingSources - 1).coerceAtLeast(0)
        }
    }
    private var motionRevision by mutableLongStateOf(0L)
    val stageRevision get() = motionRevision

    // A DOWN and its UP, or admission and a receipt, can land in the same frame.
    // A distinct revision makes the quiet interval start over even in that case.
    fun restartQuietInterval(input: CompanionAttempt? = null) {
        if (input == null || input.generation == generation) motionRevision++
    }

    fun quietTarget(pose: String): QuietTarget? {
        if (!mayDraw() || touching || inquiryPanel.expanded || activeAnswer() != null || relief != null) return null
        val input = waitingAttempt()
        if (input != null) {
            val expected = input.operationPose ?: return null
            if (expected == "removing") return null
            if (input.phase != CompanionPhase.WRITING || pose != expected) return null
            return QuietTarget(input, pose, motionRevision)
        }
        val active = visibleTimer ?: return null
        if (pose != timerPose) return null
        return QuietTarget(active.session, pose, motionRevision)
    }

    private var latestAdmission = 0L
    private var questionSequence = 0L
    private val visibleTimer get() = timer?.takeIf { it.publication.isCurrentInMemory() }
    val timerSession get() = visibleTimer?.session
    val timerPose get() = visibleTimer?.let { if (it.paused) "timer_pause" else "timer_focus" }
    private var generation = 0L
    var inquiryPanel by mutableStateOf(InquiryPanel())
        private set
    var touching by mutableStateOf(false)
        private set
    private var openAfterRelease = false

    fun touch(pressed: Boolean) {
        if (pressed) {
            restartQuietInterval()
            relief = null
        }
        touching = pressed
        if (!pressed && openAfterRelease) {
            openAfterRelease = false
            if (answerFor(inquiryPanel) != null) inquiryPanel.expanded = true
        }
    }
    var interruptedThrough by mutableLongStateOf(0L)
        private set

    // A group never queues individual animations. If many inputs keep overlapping,
    // drop the optional gesture, keeping every business result independently.
    private val overlap = mutableStateListOf<CompanionAttempt>()
    private var interruptedGroup by mutableStateOf(false)

    /** Never infer the set from the number of visible cards or a shared pose. */
    fun pendingTurns(): List<CompanionAttempt> = pendingCards.values
        .filter { it.phase.pending && it.visible() }.sortedBy { it.order }

    fun writingPair(): List<CompanionAttempt> {
        if (interruptedGroup || overlap.size != 2 || pendingCards.size != 2) return emptyList()
        return overlap.filter {
            holds(it) && it.visible() && it.order > interruptedThrough &&
                it.intent == CompanionIntent.ADD && it.phase == CompanionPhase.WRITING
        }.takeIf { it.size == 2 }?.sortedBy { it.order }.orEmpty()
    }
    // A question cancels the optional ending, but the character can still be busy.
    // This tracks only overlapping direct entries, never the background timer.
    private var sharedTurn by mutableStateOf(false)
    val busy get() = sharedTurn && pendingCards.values.any { it.phase.pending && it.visible() }

    var relief by mutableStateOf<List<CompanionAttempt>?>(null)
        private set

    fun cancelRelief() {
        relief = null
        overlap.clear()
        interruptedGroup = pendingCards.isNotEmpty()
    }

    fun interruptPerformance() {
        restartQuietInterval()
        interruptedThrough = inputSequence
        current?.skipGrowth()
        question = null
        growth = null
        inquiryPanel.expanded = false
        openAfterRelease = false
        cancelRelief()
    }
    private var progressRead: Pair<CompanionAttempt, ProgressReadRequest>? = null

    fun request(selection: DatabaseObjectSelection?, name: String, activity: CompanionActivity,
        round: String? = null, refresh: (() -> ProgressReadRequest?)? = null,
        intent: CompanionIntent = CompanionIntent.UNKNOWN, inspect: () -> Unit): CompanionAttempt? {
        if (!enabled || !live() || selection?.publication?.isCurrentInMemory() != true) return null
        restartQuietInterval()
        if (activity == CompanionActivity.CHECK || activity == CompanionActivity.COUNT) {
            checkingSources++
            relief = null
        }
        // Capture the gesture order before the original asynchronous source checks.
        return CompanionAttempt(this, generation, selection, name, activity, inspect, round, refresh, ++inputSequence, intent)
    }

    fun mayDraw(): Boolean = enabled && belongsHere() && live()

    fun aloneForGrowth(activity: CompanionActivity, session: String? = null): Boolean =
        question == null && growth == null && !inquiryPanel.expanded && !busy &&
            (visibleTimer == null || activity == CompanionActivity.TIMER && visibleTimer?.session == session)

    fun claimNode(attempt: CompanionAttempt, node: GrowthNode, terminal: com.dayforge.data.repository.TimerTerminalFeedback?): Boolean {
        if (current !== attempt || attempt.order != inputSequence || attempt.order <= interruptedThrough ||
            !mayDraw() || !accepts(attempt) || !aloneForGrowth(attempt.activity, terminal?.sessionUuid) ||
            overlappingGrowthInput(attempt)) return false
        val key = node.uuid to node.scope
        val previous = playedGrowth[key]
        if (previous == null && playedGrowth.size >= CompanionReceiptLedger.MAX_SOURCES ||
            previous?.contains(node.stage) == true) return false
        if (terminal != null && !terminal.claimGrowth()) return false
        playedGrowth[key] = previous.orEmpty() + node.stage
        return true
    }

    private fun overlappingGrowthInput(attempt: CompanionAttempt) =
        pendingCards.values.any { it !== attempt } || overlap.isNotEmpty() || relief != null
    fun ownsEditor(): Boolean = enabled && belongsHere()

    fun accepts(attempt: CompanionAttempt): Boolean =
        enabled && attempt.generation == generation && live() && attempt.sourceCurrent()

    // A temporary window can hide the page while the original write keeps running.
    // Only its pending facts may advance here. Successful gestures still require accepts().
    fun tracks(attempt: CompanionAttempt): Boolean =
        attempt.generation == generation && ownsSource(attempt) &&
            (attempt.activity == CompanionActivity.COUNT || attempt.activity == CompanionActivity.CHECK)

    fun admitted(attempt: CompanionAttempt) {
        val direct = attempt.activity == CompanionActivity.COUNT || attempt.activity == CompanionActivity.CHECK
        val uuid = attempt.selection.uuid
        val previous = if (direct) pendingCards[uuid] ?: saved[uuid] ?:
            buttonGuard?.takeIf { it.selection.uuid == uuid } else null
        // Admission can finish out of input order. A late approval for another
        // source still gets its own receipt, but not the newer source's turn.
        if (previous != null && previous.order > attempt.order) return
        if (!accepts(attempt)) {
            if (direct && tracks(attempt)) {
                saved.admitted(attempt)
                cancelRelief()
                attempt.skipGrowth()
                pendingCards[attempt.selection.uuid] = attempt
                interruptedGroup = true
                latestAdmission = maxOf(latestAdmission, attempt.order)
            }
            return
        }
        restartQuietInterval()
        if (direct) {
            saved.admitted(attempt)
            if (attempt.activity == CompanionActivity.COUNT) {
                val group = previous?.takeIf {
                    it.selection.id == attempt.selection.id && it.round == attempt.round && it.visible()
                }?.group?.takeIf { !it.closed && (it.pending > 0 || it.remainingQuietMillis() > 0) }
                    ?: CompanionCountGroup(uuid, attempt.round, clock)
                group.lastAdmission = clock()
                group.pending++
                attempt.group = group
            }
            if (pendingCards.isNotEmpty()) {
                attempt.skipGrowth()
                pendingCards.values.forEach { it.skipGrowth() }
            }
            if (attempt.order > questionSequence) growth = null else growth?.stopActing()
            relief = null
            if (pendingCards.isEmpty()) interruptedGroup = false
            for (row in pendingCards.values) {
                if (row.selection.uuid != uuid && row.phase.pending && row.visible()) {
                    row.overlapped = true
                    attempt.overlapped = true
                    sharedTurn = true
                }
            }
            if (pendingCards.isNotEmpty() && !interruptedGroup) {
                if (overlap.isEmpty()) overlap.addAll(pendingCards.values)
                if (overlap.size >= 16 || overlap.any { it.selection.uuid == attempt.selection.uuid } ||
                    pendingCards.values.none { it.phase.pending }) cancelRelief()
                else overlap.add(attempt)
            }
            pendingCards[attempt.selection.uuid] = attempt
            if (attempt.order > questionSequence) question = null
            if (attempt.order < latestAdmission) return
            latestAdmission = attempt.order
        } else if (waitingAttempt() != null || activeAnswer() != null || growth?.currentSource?.invoke() == true) {
            // An automatic terminal or metric delivery cannot take over a direct interaction.
            return
        }
        // A newly accepted terminal must not inherit the previous cards' ending.
        if (!direct) cancelRelief()
        saved.releaseTimerStage(current)
        buttonGuard = null
        current = attempt
    }

    fun updateTimer(value: CompanionTimer?) {
        if (value != null && hasEnded(value.session)) return
        val next = value?.takeIf { enabled && it.publication.isCurrentInMemory() }
        if (value != null && next == null && enabled) {
            // A revoked first frame must not look like an as-yet unobserved one.
            timerSources[value.session] = null
        }
        if (next != null) {
            if (next.session in timerSources && timerSources[next.session]?.uuid != next.uuid) return
            for (entry in timerSources.entries) {
                if (entry.value?.uuid == next.uuid && entry.key != next.session) entry.setValue(null)
            }
            timerSources[next.session] = TimerSource(next.uuid, next.publication, timerSources[next.session]?.unknownSequence)
            // A frame for an ended session was rejected above. This is a new
            // session, so neither the old header nor the old gesture can follow it.
            saved[next.uuid]?.takeIf { it.activity == CompanionActivity.TIMER }?.let(::expireReceipt)
        }
        if (timerSources.size > 2) timerSources.remove(timerSources.keys.first())
        if (timer?.session != next?.session || timer?.uuid != next?.uuid || timer?.paused != next?.paused) {
            restartQuietInterval()
            growth?.stopActing()
            if (next != null) current?.skipGrowth()
        }
        timer = next
        val open = question ?: return
        val asked = open.subject
        if (asked.key !is String || next == null) return
        if (asked.key != next.session || asked.uuid != next.uuid) {
            question = null
        } else if (asked.attempt?.phase == CompanionPhase.UNKNOWN) {
            question = open.copy(subject = next.subject(inquiryPanel))
        }
    }

    fun timerSource(session: String, selection: DatabaseObjectSelection): DatabaseEpochPublication? {
        if (!mayDraw() || covered) return null
        // The observer registers before it can deliver. A receipt is never
        // sufficient to recreate an expired observation slot.
        val observed = timerSources[session] ?: return null
        return observed.publication.takeIf { observed.uuid == selection.uuid && it.isCurrentInMemory() }
    }

    /** A later round can be published before the old running frame disappears.
     * Retire only this projection, without issuing Stop or announcing completion. */
    fun retireTimer(session: String, uuid: String) {
        rememberEnded(session)
        if (timer?.session == session && timer?.uuid == uuid) updateTimer(null)
        fun matches(item: CompanionAttempt) = item.belongsToTimer(session, uuid)
        problems.removeAll(::matches)
        current?.takeIf(::matches)?.let(::dismiss)
        saved[uuid]?.takeIf(::matches)?.let(::expireReceipt)
        if (question?.subject?.let { it.key == session && it.uuid == uuid } == true) question = null
    }

    fun rememberEnded(session: String) {
        endedSessions.add(session)
        if (endedSessions.size > 2) endedSessions.remove(endedSessions.first())
    }

    // A failed Stop can be followed by its verified terminal at the very same
    // sequence. Pause/resume does not make an old unknown notification new.
    fun firstTimerResult(session: String, sequence: Int, unknown: Boolean): Boolean {
        if (hasEnded(session)) return false
        val source = timerSources[session] ?: return false
        val last = source.unknownSequence
        if (last != null && (sequence < last || unknown && sequence == last)) return false
        if (unknown) source.unknownSequence = sequence
        return true
    }

    fun timerResult(session: String, attempt: CompanionAttempt) {
        if (!accepts(attempt)) return
        // The local problem has its own inspection entry. Keep the original timer
        // question bound to its publication, even in the gap before a peer result.
        if (attempt.phase == CompanionPhase.UNKNOWN) return
        rememberEnded(session)
        if (timer?.session == session) timer = null
        if (current === attempt && attempt.hasSavedReceipt) saved.retain(attempt)
        val asked = question ?: return
        if (asked.subject.key == session && asked.subject.uuid == attempt.selection.uuid &&
            asked.subject.timerPublication?.isCurrentInMemory() != false) {
            question = asked.copy(subject = attempt.subject(inquiryPanel, session))
        }
    }

    private fun waiting(uuid: String) = pendingCards[uuid]?.takeIf { it.phase.pending && it.visible() }

    fun waitingAttempt(): CompanionAttempt? = pendingCards.values
        .filter { it.phase.pending && it.visible() }.maxByOrNull { it.order }

    fun inProgress(): List<CompanionSubject> {
        if (!mayDraw()) return emptyList()
        val rows = pendingCards.values.filter { it.phase.pending && it.visible() }.sortedBy { it.order }
        return buildList {
            visibleTimer?.takeIf { timer -> rows.none { it.selection.uuid == timer.uuid } }?.let { add(it.subject(inquiryPanel)) }
            rows.forEach { add(it.subject(inquiryPanel)) }
        }
    }

    /** D-027 updates only the open answer. There is no local Stop gesture or follow-up. */
    fun remoteTimerAnswer(asked: CompanionSubject, verified: Boolean) {
        val open = question ?: return
        val subject = open.subject
        val key = asked.key as? String ?: return
        if (subject.attempt != null || subject.key != key || subject.uuid != asked.uuid ||
            subject.window !== asked.window || !mayDraw() || timerSession != null ||
            subject.timerPublication?.isCurrentInMemory() != true || subject.endedElsewhere == verified) return
        if (verified) rememberEnded(key)
        restartQuietInterval()
        question = open.copy(subject = subject.copy(endedElsewhere = verified))
    }

    fun activeAnswer(): CompanionSubject? {
        val asked = question?.subject ?: return null
        if (!mayDraw()) return null
        val input = asked.attempt
        if (input == null) {
            if (asked.timerPublication?.isCurrentInMemory() != true) return null
            // The running row can leave before the Stop is published. Keep just the
            // question, with no suggestion of continued activity or a successful save.
            return visibleTimer?.takeIf { it.session == asked.key && it.uuid == asked.uuid }?.subject(inquiryPanel)
                ?: asked.copy(paused = false, verifyingTimer = !asked.endedElsewhere)
        }
        if (!input.visible() || input.phase.pending && waiting(asked.uuid) !== input) return null
        return asked
    }

    // A settled answer can outlive its card receipt. Never feed it into CompletionButton.
    fun subject(uuid: String): CompanionSubject? {
        if (!mayDraw()) return null
        return activeAnswer()?.takeIf { it.uuid == uuid } ?: waiting(uuid)?.subject(inquiryPanel)
            ?: visibleTimer?.takeIf { it.uuid == uuid }?.subject(inquiryPanel)
    }

    fun ask(target: CompanionSubject, owner: Any) {
        if (target.window !== inquiryPanel) return
        val latest = subject(target.uuid) ?: return
        if (latest.key != target.key) return
        cancelRelief()
        restartQuietInterval()
        growth = null
        interruptedThrough = inputSequence
        questionSequence = ++inputSequence
        current?.skipGrowth()
        question = CompanionQuestion(latest, owner, questionSequence)
    }

    fun answerFor(owner: Any): CompanionSubject? =
        if (question?.owner === owner) activeAnswer() else null

    fun answered(attempt: CompanionAttempt) = activeAnswer()?.attempt === attempt

    fun awaitingAnswer(attempt: CompanionAttempt) =
        question?.subject?.attempt === attempt && pendingCards[attempt.selection.uuid] === attempt && accepts(attempt)

    fun releaseCard(owner: Any) {
        val open = question ?: return
        if (open.owner !== owner) return
        if (!mayDraw() || activeAnswer() == null) {
            question = null
            return
        }
        // Filtering, sorting or collapsing a parent must not swallow the last reply.
        question = open.copy(owner = inquiryPanel)
        if (touching) openAfterRelease = true else inquiryPanel.expanded = true
    }

    fun closeAnswer(owner: Any) {
        if (question?.owner === owner) question = null
    }

    fun ownsSource(attempt: CompanionAttempt): Boolean =
        enabled && belongsHere() && attempt.sourceCurrent()

    fun retainsProblems(attempt: CompanionAttempt): Boolean = ownsSource(attempt) && handlesProblems()

    fun canInspect(attempt: CompanionAttempt): Boolean = attempt in problems && ownsSource(attempt)

    fun firstResult(key: String, observed: Boolean): Boolean = unbound.remember(key, observed)

    private fun originalStatus(habitUuid: String): CompanionAttempt? =
        waiting(habitUuid) ?: current?.takeIf { it.selection.uuid == habitUuid && it.visible() }

    // Guard from publication, independent of the time spent reading or
    // explicitly dismissing a result. Pending and failed rows keep their rules.
    fun buttonStatus(habitUuid: String): CompanionAttempt? {
        val original = originalStatus(habitUuid)
        if (original != null && !original.timedCheck) return original
        return buttonGuard?.takeIf { it.selection.uuid == habitUuid && it.visible() }
    }

    fun endButtonGuard(attempt: CompanionAttempt) {
        if (buttonGuard === attempt) buttonGuard = null
    }

    fun cardStatus(habitUuid: String): CompanionAttempt? {
        val row = originalStatus(habitUuid) ?: saved[habitUuid]?.takeIf { it.visible() } ?: return null
        if (row.activity == CompanionActivity.TIMER && !row.timerCardEligible) return null
        if (row.hasDirectReceipt && (answered(row) || row.receiptPlace == CompanionReceiptPlace.ANSWER)) return null
        return row
    }

    fun nowMillis(): Long = clock()

    fun receipts(): List<CompanionAttempt> {
        if (!mayDraw()) return emptyList()
        return saved.visible().sortedBy { it.order }
    }

    // The final projection can be drawn before the producer returns from its
    // follow-up. Register it during publication, before finishCard releases the row.
    fun observePhase(attempt: CompanionAttempt) {
        if (!holds(attempt)) return
        val phase = attempt.phase
        if (phase.readingCheck || phase.readingCount || phase.refreshFailed || attempt.hasDirectReceipt)
            saved.supersede(attempt)
        if (phase.pending) return
        if (!attempt.hasDirectReceipt || !mayDraw() || !attempt.visible()) {
            saved.remove(attempt)
            endButtonGuard(attempt)
            return
        }
        if (current === attempt) {
            if (attempt.timedCheck) buttonGuard = attempt
            // The original standalone no-change feedback stays on its card.
            // An overlapping or explicitly asked operation needs its own handoff.
            if (attempt.activity == CompanionActivity.CHECK && phase == CompanionPhase.NO_CHANGE &&
                !attempt.overlapped && question == null) return
        }
        saved.retain(attempt)
    }

    fun ownsReceipt(attempt: CompanionAttempt): Boolean =
        mayDraw() && attempt.visible() && attempt.hasDirectReceipt &&
            (saved[attempt.selection.uuid] === attempt ||
                attempt.activity == CompanionActivity.TIMER && answered(attempt))

    fun expireReceipt(attempt: CompanionAttempt) {
        if (!attempt.hasDirectReceipt) return
        saved.remove(attempt)
        dismiss(attempt)
    }

    fun holds(attempt: CompanionAttempt) = pendingCards[attempt.selection.uuid] === attempt

    fun canShowLocalCheck(attempt: CompanionAttempt, change: CheckFactChange): Boolean =
        holds(attempt) && (attempt.origin?.matches(change) ?: (attempt.checkKey(change)?.let { it in unbound } != true))

    fun canShowLocalCount(attempt: CompanionAttempt, commandId: String): Boolean =
        holds(attempt) && (attempt.origin?.matches(commandId) ?: ("count/$commandId" !in unbound)) &&
            pendingCards.values.none { it.localCommandId == commandId }

    fun finishCard(attempt: CompanionAttempt) {
        if (pendingCards[attempt.selection.uuid] !== attempt) return
        restartQuietInterval()
        if (!attempt.sourceCurrent() || !attempt.hasDirectReceipt) saved.remove(attempt)
        pendingCards.remove(attempt.selection.uuid)
        if (!mayDraw()) dismiss(attempt)
        if (pendingCards.isEmpty()) sharedTurn = false
        if (!attempt.hasSavedReceipt || !attempt.visible()) {
            sharedTurn = pendingCards.values.count { it.phase.pending && it.visible() } > 1
            cancelRelief()
        }
        if (pendingCards.isEmpty() && overlap.isNotEmpty()) {
            // Both authorizations may have arrived after the question was already closed.
            // Only gestures requested after the interruption may form a new ending.
            if (!interruptedGroup && question == null && growth == null &&
                overlap.all { it.order > maxOf(interruptedThrough, questionSequence) && it.hasSavedReceipt && it.visible() }) {
                relief = overlap.sortedBy { it.order }
            }
            overlap.clear()
        }
    }

    fun endGroup(attempt: CompanionAttempt) {
        attempt.group?.closed = true
    }

    fun summaryDelayMillis(attempt: CompanionAttempt): Long? {
        val group = attempt.group ?: return null
        if (attempt.summary != 0 || group.pending != 0 || group.additions == 0 ||
            attempt.phase != CompanionPhase.COUNT_SAVED || !ownsReceipt(attempt)) return null
        return group.remainingQuietMillis()
    }

    fun announceCount(attempt: CompanionAttempt) {
        if (summaryDelayMillis(attempt) != 0L) return
        val group = requireNotNull(attempt.group)
        // An older overlapping command can invalidate the group after this
        // exact command has committed. Keep its one receipt without aggregating.
        attempt.summary = if (group.closed) 1 else group.additions
        group.closed = true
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
        attempt.skipGrowth()
        if (current === attempt) current = null
    }

    fun refresh(attempt: CompanionAttempt, retry: () -> ProgressReadRequest?) {
        if (!canInspect(attempt)) return
        progressRead?.second?.close()
        progressRead = retry()?.let { attempt to it }
    }

    fun discardExpiredChecks() {
        fun expired(item: CompanionAttempt) = !item.sourceCurrent()
        if (question?.subject?.attempt?.let(::expired) == true) question = null
        progressRead?.takeIf { expired(it.first) }?.let {
            it.second.close()
            progressRead = null
        }
        current?.takeIf(::expired)?.let(::dismiss)
        buttonGuard?.takeIf(::expired)?.let(::endButtonGuard)
        saved.discardExpired()
        pendingCards.values.filter(::expired).forEach(::finishCard)
        problems.removeAll(::expired)
    }

    fun progressObserved(generation: Long, row: DatabaseObjectSelection?) {
        val (attempt, request) = progressRead ?: return
        if (row == null || !mayDraw() || !canInspect(attempt)) return
        request.publish(generation, row) {
            problems.remove(attempt)
            if (question?.subject?.attempt === attempt) question = null
            dismiss(attempt)
            progressRead = null
        }
    }

    private var covered = false

    /** A dialog owns focus, but the same resumed page still owns its in-flight writes. */
    fun cover() {
        progressRead?.second?.close()
        progressRead = null
        interruptPerformance()
        inquiryPanel = InquiryPanel()
        current = null
        buttonGuard = null
        covered = true
        pendingCards.values.forEach { it.skipGrowth() }
        saved.cover()
    }

    fun uncover() {
        if (!mayDraw()) return
        discardExpiredChecks()
        if (!covered) return
        covered = false
        val rows = pendingCards.values.filter { it.phase.pending && it.visible() }
        sharedTurn = rows.size > 1
        if (sharedTurn) rows.forEach { it.overlapped = true }
        val latest = rows.maxByOrNull { it.order } ?: return
        // Don't replay earlier additions. A count which is still running must
        // nevertheless have its own result and a bounded reading interval.
        for (row in rows) if (row.activity == CompanionActivity.COUNT) {
            row.group = CompanionCountGroup(row.selection.uuid, row.round, clock).also {
                it.lastAdmission = row.group?.lastAdmission ?: clock()
                it.pending = 1
            }
        }
        current = latest
    }

    fun obscure() {
        cover()
        covered = false
        generation++
        checkingSources = 0
        current = null
        saved.clear()
        unbound.clear()
        pendingCards.clear()
        sharedTurn = false
    }

    fun leave() {
        enabled = false
        timerSources.clear()
        problems.clear()
        playedGrowth.clear()
        obscure()
    }
}

class CompanionAttempt internal constructor(private val visit: CompanionVisit, internal val generation: Long,
    internal val selection: DatabaseObjectSelection, internal val name: String,
    internal val activity: CompanionActivity, private var inspectSource: (() -> Unit)?, internal val round: String?,
    private var refreshSource: (() -> ProgressReadRequest?)?,
    internal val order: Long, internal val intent: CompanionIntent) {
    internal var phaseStartedAt = visit.nowMillis()
        private set
    internal val originCard = visit.inputCard?.takeIf { it.habitUuid == selection.uuid && it.isCurrent() }?.receiptToken
    internal var deliveredCard: Any? = null
    internal var deliveredSummaryCard: Any? = null
    internal var timerCardPublication: DatabaseEpochPublication? = null
    internal var timerCardEligible = true
    private var timerPublication: DatabaseEpochPublication? = null
    internal var announcementOwner by mutableStateOf<Any?>(null)
    internal var summaryAnnouncementOwner by mutableStateOf<Any?>(null)
    internal var overlapped = false
    internal var buttonGuardAt by mutableStateOf<Long?>(null)
        private set
    private var growthSource: GrowthCapture? = null
    private var node: GrowthNode? = null

    internal fun watchGrowth(capture: GrowthCapture?, session: String? = null) {
        if (!admitted && capture?.before?.habit?.uuid == selection.uuid &&
            capture.before.habit.id == selection.id && visit.aloneForGrowth(activity, session)) growthSource = capture
    }

    internal fun skipGrowth() {
        growthSource = null
        node = null
    }

    private fun markGrowth(candidate: GrowthNode?, timer: com.dayforge.data.repository.TimerTerminalFeedback? = null) {
        if (candidate != null && visit.claimNode(this, candidate, timer)) node = candidate
        else skipGrowth()
    }

    internal val autoGrowth: GrowthStage?
        get() = node?.stage?.takeIf { hasSavedReceipt && visit.current === this && visible() && growthSource?.stillShown() == true }

    internal var answeredDuringResult = false
        private set
    private var publishedPhase by mutableStateOf(CompanionPhase.WRITING)
    internal var phase: CompanionPhase
        get() = publishedPhase
        private set(value) {
            // Delivery and dismissing the answer can land in one composition
            // frame. Capture precedence at delivery, not on the following draw.
            if (!value.pending && visit.question != null) answeredDuringResult = true
            if (publishedPhase == value) return
            visit.restartQuietInterval(this)
            phaseStartedAt = visit.nowMillis()
            publishedPhase = value
            if (timedCheck && visit.current === this && buttonGuardAt == null) buttonGuardAt = visit.nowMillis()
            visit.observePhase(this)
        }
    internal var headerClaimed by mutableStateOf(false)
    internal var summaryHeaderClaimed by mutableStateOf(false)
    internal var receiptPlace by mutableStateOf<CompanionReceiptPlace?>(null)
        private set
    internal var deliveredAt by mutableStateOf<Long?>(null)
        private set
    internal var summaryPlace by mutableStateOf<CompanionReceiptPlace?>(null)
        private set
    internal var summaryDeliveredAt by mutableStateOf<Long?>(null)
        private set
    private var confirmedAddition = false
    private var confirmedDirection: CompanionPhase? = null
    private var addedFact: Long? = null
    internal var latestCompletion: (() -> Long?)? = null

    internal fun additionStillShown(): Boolean = hasSavedReceipt && visible() &&
        addedFact != null && latestCompletion?.invoke() == addedFact

    private var acceptedCount: CountButtonModel? = null
    private var drawnCount: CountButtonModel? = null

    internal val awaitingCheckRow get() = activity == CompanionActivity.CHECK && (
        phase == CompanionPhase.CHECK_ADD_READING || phase == CompanionPhase.ALREADY_RECORDED ||
            confirmedAddition && (phase == CompanionPhase.SAVED || phase == CompanionPhase.REFRESH_FAILED))

    internal val hasSavedReceipt get() = confirmedAddition && (phase == CompanionPhase.SAVED || phase == CompanionPhase.COUNT_SAVED)
    // Only the original result/proof can confirm the direction. A phase chosen
    // for an illustration, or a pending local proof, cannot authorize delivery.
    internal val hasDirectReceipt get() = hasSavedReceipt || confirmedDirection == phase
    internal val timedCheck get() = activity == CompanionActivity.CHECK && hasDirectReceipt &&
        (phase == CompanionPhase.SAVED || phase == CompanionPhase.ALREADY_RECORDED)

    private fun canDeliver(place: CompanionReceiptPlace, header: Boolean): Boolean {
        if (!visit.ownsReceipt(this)) return false
        if (visit.answered(this)) return place == CompanionReceiptPlace.ANSWER
        return place != CompanionReceiptPlace.ANSWER && (!header || place == CompanionReceiptPlace.HEADER)
    }

    internal fun markReceiptDrawn(place: CompanionReceiptPlace) {
        if (receiptPlace != null || !canDeliver(place, headerClaimed)) return
        deliveredAt = visit.nowMillis()
        receiptPlace = place
    }

    internal fun markSummaryDrawn(place: CompanionReceiptPlace) {
        if (summary <= 1 || summaryPlace != null || !canDeliver(place, summaryHeaderClaimed)) return
        summaryDeliveredAt = visit.nowMillis()
        summaryPlace = place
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
    private var sourceCheckOpen = activity == CompanionActivity.CHECK || activity == CompanionActivity.COUNT
    private var admitted = false
    private var finished = false
    private var terminalKey: String? = null
    internal fun belongsToTimer(session: String, uuid: String) =
        activity == CompanionActivity.TIMER && selection.uuid == uuid && terminalKey?.startsWith("timer/$session/") == true
    internal var origin: com.dayforge.domain.service.CompletionReceiptOrigin? = null
    private var earlyKey: String? = null
    private var received = false

    /** Consume the early observation and the terminal separately. Keep the key
     * consumed even if the progress read fails and there is no success callback. */
    private fun observeEarly(key: String?): Boolean {
        if (earlyKey != null || received) return false
        if (key != null && !visit.firstResult(key, origin != null)) return false
        earlyKey = key
        return true
    }

    private fun receive(key: String?, verified: Boolean?): Boolean {
        if (received || finished || verified == false) return false
        if (earlyKey != null && earlyKey != key) return false
        if (earlyKey == null && key != null && !visit.firstResult(key, verified == true)) return false
        received = true
        return true
    }

    internal fun terminal(evidence: com.dayforge.data.repository.TimerTerminalFeedback) {
        if (activity != CompanionActivity.TIMER || !visit.accepts(this) || visit.hasEnded(evidence.sessionUuid)) return
        val source = visit.timerSource(evidence.sessionUuid, selection) ?: return
        val key = "timer/${evidence.sessionUuid}/${evidence.sequence}"
        val unknown = evidence.outcome == com.dayforge.data.repository.TimerTerminalFeedback.Unknown
        if (!visit.firstTimerResult(evidence.sessionUuid, evidence.sequence, unknown)) return
        timerPublication = source
        terminalKey = key
        if (!unknown) visit.problems.removeAll { it.terminalKey == key }
        admitted()
        when (val outcome = evidence.outcome) {
            is com.dayforge.data.repository.TimerTerminalFeedback.Saved -> {
                confirmedAddition = true
                inspectSource = null
                refreshSource = null
                durationSeconds = outcome.seconds
                markGrowth(growthSource?.settlement(evidence), evidence)
                result(CompanionPhase.SAVED)
            }
            com.dayforge.data.repository.TimerTerminalFeedback.Abandoned -> result(CompanionPhase.ABANDONED)
            com.dayforge.data.repository.TimerTerminalFeedback.Unknown -> { result(CompanionPhase.UNKNOWN); visit.problem(this) }
        }
        visit.timerResult(evidence.sessionUuid, this)
    }

    internal fun metricSaved(delivery: MetricPresentation) {
        if (!visit.accepts(this) || activity != CompanionActivity.METRIC || delivery.take(selection) == null) return
        admitted()
        result(CompanionPhase.SAVED)
    }

    internal fun endSourceCheck() {
        if (!sourceCheckOpen) return
        sourceCheckOpen = false
        visit.sourceCheckEnded(this)
    }

    internal fun admitted() {
        if (finished || admitted || !visit.ownsSource(this)) return
        endSourceCheck()
        admitted = true
        phaseStartedAt = visit.nowMillis()
        visit.admitted(this)
    }

    internal var localCommandId: String? = null
        private set
    private var localSourceCurrent: (() -> Boolean)? = null
    private var conflictingReceipt = false
    private var countSource: (() -> Boolean)? = null
    private var checkSource: (() -> Boolean)? = null

    internal fun bindCheck(current: () -> Boolean) {
        check(!admitted && checkSource == null)
        checkSource = current
    }

    internal fun sourceCurrent() = selection.publication.isCurrentInMemory() &&
        timerPublication?.isCurrentInMemory() != false && checkSource?.invoke() != false && countSource?.invoke() != false

    internal fun visible(): Boolean = visit.accepts(this) &&
        (!phase.readingCount || localSourceCurrent?.invoke() == true)

    /** Read only on the main thread. Avoid re-evaluating predicates that retire old identities. */
    internal fun admissionFor(expected: String) = com.dayforge.ui.CompletionDeliveryTiming.Admission(
        selection.uuid == expected, visit.holds(this), selection.publication.isCurrentInMemory(), visit.mayDraw())

    internal fun removing() {
        if (admitted && !finished && activity == CompanionActivity.CHECK &&
            phase == CompanionPhase.WRITING && visit.tracks(this)) phase = CompanionPhase.REMOVING
    }

    /** The original write has returned. Progress, celebrations and deduplication still belong
     * to the final projection. A late result must never replace another habit's current turn. */
    @androidx.annotation.MainThread
    internal fun localCheck(change: CheckFactChange) {
        if (!admitted || finished || activity != CompanionActivity.CHECK || phase != CompanionPhase.WRITING ||
            !visit.canShowLocalCheck(this, change) || !visit.tracks(this)) return
        selection.publication.publish {
            if (!observeEarly(checkKey(change))) return@publish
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
        unfilteredIdentity: (() -> Boolean)? = null,
        displayed: () -> CountActionIdentity?): ((CountLocalFact) -> Unit)? {
        if (!admitted || finished || identity == null || gate == null || activity != CompanionActivity.COUNT ||
            identity.habitUuid != selection.uuid || identity.habitId != selection.id || identity.roundHead?.roundUuid != round) return null
        fun matches(row: CountActionIdentity) = row.habitUuid == identity.habitUuid &&
            row.habitId == identity.habitId && row.session == identity.session &&
            row.deviceId == identity.deviceId && row.roundHead == identity.roundHead
        // A filtered-out row is not a new owner. The short submission lease ends before
        // the user may finish reading the original answer.
        var expired = false
        countSource = {
            if (!expired && (unfilteredIdentity?.invoke() == false || displayed()?.let(::matches) == false)) expired = true
            !expired
        }
        val current = {
            gate.isCurrent(identity) && (displayed()?.let(::matches) ?: (unfilteredIdentity?.invoke() == true))
        }
        return { fact ->
            if (!finished && phase == CompanionPhase.WRITING && fact.habitUuid == selection.uuid &&
                current() && visit.tracks(this)) {
                selection.publication.publish {
                    if (visit.canShowLocalCount(this, fact.commandId) && observeEarly("count/${fact.commandId}")) {
                        localCommandId = fact.commandId
                        localSourceCurrent = current
                        phase = if (fact.undone) CompanionPhase.COUNT_UNDO_READING else CompanionPhase.COUNT_ADD_READING
                    }
                }
            }
        }
    }

    internal fun count(result: CountButtonModel, factUuid: String? = null, recordedId: Long? = null,
        snapshot: com.dayforge.data.repository.WidgetFactSnapshot? = null) {
        if (!admitted || finished || received || conflictingReceipt || !visit.accepts(this)) return
        if (origin?.matches(result.commandId) == false) return
        if (localCommandId != null && localCommandId != result.commandId) {
            // A failure from delivering the other model cannot qualify the original command.
            conflictingReceipt = true
            retainFailure(CompanionPhase.UNKNOWN)
            visit.finishCard(this)
            visit.dismiss(this)
            return
        }
        if (!receive("count/${result.commandId}", origin?.matches(result.commandId))) {
            if (phase == CompanionPhase.WRITING || phase.readingCount) {
                visit.finishCard(this)
                visit.dismiss(this)
            }
            return
        }
        acceptedCount = result
        if (result.kind == CountButtonModel.Kind.SAVED_ADD) {
            confirmedAddition = true
            if (recordedId != null && factUuid != null && snapshot != null && snapshot.claim.completionUuid == factUuid) {
                addedFact = recordedId
                markGrowth(growthSource?.addition(snapshot, recordedId, factUuid))
            }
            group?.let { it.additions++ }
        } else visit.endGroup(this)
        val finalPhase = when (result.kind) {
            CountButtonModel.Kind.SAVED_ADD -> CompanionPhase.COUNT_SAVED
            CountButtonModel.Kind.SAVED_UNDO -> CompanionPhase.UNDONE
            CountButtonModel.Kind.NO_EFFECT -> CompanionPhase.NO_CHANGE
        }
        if (finalPhase != CompanionPhase.COUNT_SAVED) confirmedDirection = finalPhase
        phase = finalPhase
        if (result === drawnCount) markReceiptDrawn(CompanionReceiptPlace.CARD)
    }

    internal fun result(value: CompanionPhase, progress: Int? = null) {
        if (!admitted || finished || !visit.accepts(this)) return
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
        if (!admitted || finished || received || !visit.accepts(this)) return
        if (outcome.rejectedBeforeWrite) {
            rejectBeforeWrite()
            return
        }
        val change = outcome.checkChange ?: return
        if (origin?.matches(change) == false) return
        if (!receive(checkKey(change), origin?.matches(change))) {
            visit.dismiss(this)
            return
        }
        val phase = when (change.kind) {
            CheckFactChange.Kind.ADDED -> CompanionPhase.SAVED
            CheckFactChange.Kind.REMOVED -> CompanionPhase.UNDONE
            CheckFactChange.Kind.NO_CHANGE -> CompanionPhase.NO_CHANGE
        }
        confirmedAddition = change.kind == CheckFactChange.Kind.ADDED && change.factId != null
        if (activity == CompanionActivity.CHECK &&
            (phase == CompanionPhase.UNDONE || phase == CompanionPhase.NO_CHANGE)) confirmedDirection = phase
        if (confirmedAddition) addedFact = change.factId
        result(phase, progress = outcome.goalProgress)
        if (confirmedAddition && hasSavedReceipt && outcome.followUp != null && change.factId != null)
            markGrowth(growthSource?.addition(outcome.followUp, change.factId, null))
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
        if (!admitted || finished || activity != CompanionActivity.CHECK || !visit.accepts(this) ||
            (visit.current !== this && !visit.awaitingAnswer(this))) return false
        confirmedDirection = CompanionPhase.ALREADY_RECORDED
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
        endSourceCheck()
        // Keep the original source only while a committed milestone is on stage.
        if (node == null) growthSource = null
        group?.let { it.pending-- }
        if (phase.pending) {
            if (visit.awaitingAnswer(this)) {
                val fact = when (phase) {
                    CompanionPhase.CHECK_ADD_READING, CompanionPhase.COUNT_ADD_READING -> CompanionPhase.REFRESH_FAILED
                    CompanionPhase.CHECK_UNDO_READING, CompanionPhase.COUNT_UNDO_READING -> CompanionPhase.UNDO_REFRESH_FAILED
                    CompanionPhase.CHECK_UNCHANGED_READING -> CompanionPhase.UNCHANGED_REFRESH_FAILED
                    else -> CompanionPhase.UNKNOWN
                }
                retainFailure(fact)
            }
            visit.dismiss(this)
        }
        visit.finishCard(this)
        if (hasDirectReceipt && !visit.canInspect(this)) {
            inspectSource = null
            refreshSource = null
        }
        localSourceCurrent = null
        localCommandId = null
        earlyKey = null
    }

    internal val canRefresh get() = (phase.refreshFailed || phase == CompanionPhase.NOT_RECORDED) && refreshSource != null
    internal fun refresh() { if (canRefresh) refreshSource?.let { visit.refresh(this, it) } }
    internal fun inspect() { if (visit.canInspect(this)) inspectSource?.invoke() }
}
