package com.dayforge.ui.companion

import android.os.SystemClock
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.platform.LocalAccessibilityManager
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import com.dayforge.data.companion.CompanionTemperament
import kotlinx.coroutines.delay

internal val LocalCompanionStageClock = compositionLocalOf<() -> Long> { SystemClock::uptimeMillis }
internal val LocalCompanionStage = compositionLocalOf<CompanionStageFrame?> { null }
internal fun interface CompanionFrameProbe {
    fun drawn(part: String, frame: CompanionStageFrame)
}
internal val LocalCompanionFrameProbe = compositionLocalOf<CompanionFrameProbe?> { null }

internal enum class CompanionSpeech { SINGLE, PAIR_WRITING, PAIR_SAVED, PENDING_COUNT }

/** Compare the captured input and focus with the live visit at draw time. */
internal class StageOrigin(private val visit: CompanionVisit) {
    private val current = visit.current
    private val waiting = visit.waitingAttempt()
    private val revision = visit.stageRevision
    private val through = visit.interruptedThrough
    private val panel = visit.inquiryPanel
    private val expanded = panel.expanded
    private val growth = visit.growth
    private val tail = visit.relief

    fun valid(page: CompanionVisit) = visit === page && revision == visit.stageRevision &&
        current === visit.current && waiting === visit.waitingAttempt() && through == visit.interruptedThrough &&
        panel === visit.inquiryPanel && expanded == panel.expanded && growth === visit.growth && tail === visit.relief
}

/** Only commit a cue after there was space to draw the optional sentence. */
internal class StageUtterance {
    private var busyAtFirstDraw: Boolean? = null
    private var retired = false
    fun accepts(busy: Boolean) = !retired && (busyAtFirstDraw?.let { it == busy } ?: true)
    fun observe(busy: Boolean) {
        if (!accepts(busy)) retired = true
    }
    fun drawn(busy: Boolean) {
        if (busyAtFirstDraw == null) busyAtFirstDraw = busy
    }
}

/** The group action can finish before the last words are ready to leave. */
internal class ReliefReading {
    var drawnAt: Long? = null
        private set
    fun drew(now: Long) { if (drawnAt == null) drawnAt = now }
}

/** A decision lasts for this rendering only. A card's delivery has its own lifetime. */
internal data class CompanionStageFrame(
    val pose: String,
    val timerSession: String?,
    val timerPose: String?,
    val origin: StageOrigin,
    val owner: CompanionAttempt? = null,
    val phase: CompanionPhase? = owner?.phase,
    val operationPose: String? = owner?.operationPose,
    val event: Any? = null,
    val busy: Boolean = false,
    val quiet: QuietTarget? = null,
    val answerKey: Any? = null,
    val question: Long? = null,
    val response: String? = null,
    val group: List<CompanionAttempt> = emptyList(),
    val bubbleOwners: List<CompanionAttempt> = emptyList(),
    val speech: CompanionSpeech = CompanionSpeech.SINGLE,
    val summary: Int = owner?.summary ?: 0,
    val node: GrowthStage? = null,
    val reading: ReliefReading? = null,
    val utterance: StageUtterance? = null,
    val latestStartAt: Long = Long.MAX_VALUE,
    val allowAside: Boolean = false
) {
    fun currentIn(visit: CompanionVisit): Boolean {
        if (!origin.valid(visit) || !visit.mayDraw() || timerSession != visit.timerSession || timerPose != visit.timerPose ||
            visit.activeAnswer()?.key != answerKey || question != visit.question?.input) return false
        if (owner != null && (!owner.visible() || owner.phase != phase || owner.summary != summary)) return false
        if (pose == "relief") return visit.relief === group && group.all { it.additionStillShown() }
        if (speech == CompanionSpeech.PAIR_WRITING) return visit.writingPair() == group
        if (speech == CompanionSpeech.PENDING_COUNT) return visit.pendingTurns() == bubbleOwners
        return true
    }
}

@Composable
internal fun Modifier.stageDraw(visit: CompanionVisit, frame: CompanionStageFrame, part: String, withAside: Boolean = false): Modifier {
    val observer = LocalCompanionFrameProbe.current
    return drawWithContent {
        if (frame.currentIn(visit)) {
            drawContent()
            if (part == "bubble") {
                frame.reading?.drew(visit.nowMillis())
                if (withAside) frame.utterance?.drawn(frame.busy)
            }
            observer?.drawn(part, frame)
        }
    }
}

internal fun CompanionSubject.replyPose(): String? = when {
    endedElsewhere -> null
    verifyingTimer -> "concerned"
    attempt == null -> "listening"
    attempt.phase == CompanionPhase.WRITING && operationPose != "removing" -> "listening"
    attempt.phase.pending || attempt.performancePose() == "concerned" -> attempt.performancePose()
    else -> null
}

/** The delay starts with this fact, even if no safe place is immediately available. */
@Composable
private fun speechWindow(visit: CompanionVisit, item: CompanionAttempt?, timed: Boolean): Long? {
    if (item == null) return null
    if (!timed) return Long.MAX_VALUE
    val phase = item.phase
    val accessibility = LocalAccessibilityManager.current
    val base = if (item.targetProgress != null || item.remainingDays != null || item.weekShown == true || item.summary > 1)
        5_000L else SIMPLE_READING_MS
    val duration = remember(item, phase, accessibility, base) {
        accessibility?.calculateRecommendedTimeoutMillis(base, containsText = true) ?: base
    }
    val lead = if (phase == CompanionPhase.WRITING || phase == CompanionPhase.REMOVING) WRITING_LEAD_MS else 0L
    return speechDeadline(item to phase, item.phaseStartedAt, visit::nowMillis, lead, duration)
}

@Composable
internal fun speechDeadline(key: Any, start: Long, now: () -> Long, lead: Long, duration: Long): Long? {
    val elapsed = remember(key) { (now() - start).coerceAtLeast(0L) }
    var speak by remember(key) { mutableStateOf(elapsed in lead until duration) }
    LaunchedEffect(key, duration) {
        val age = (now() - start).coerceAtLeast(0L)
        if (age < lead) delay(lead - age)
        val available = duration - maxOf(age, lead)
        if (available > 0) {
            speak = true
            delay(available)
        }
        speak = false
    }
    return if (speak) start + duration - MIN_OPEN_MS else null
}

@Composable
private fun reliefBeat(visit: CompanionVisit, interrupted: Boolean, builtin: Boolean, animate: Boolean,
    temperament: CompanionTemperament, reading: ReliefReading?): List<CompanionAttempt>? {
    val group = visit.relief ?: return null
    val startedWithMotion = remember(visit, group) { animate }
    var started by remember(visit, group) { mutableStateOf<Pair<String?, String?>?>(null) }
    val interruptedTail = started != null && (started != (visit.timerSession to visit.timerPose) ||
        !group.all { it.additionStillShown() })
    val blocked = interrupted || !builtin || startedWithMotion != animate || interruptedTail
    val accessibility = LocalAccessibilityManager.current
    val duration = remember(group, reading, accessibility) {
        if (reading == null) 0L else accessibility?.calculateRecommendedTimeoutMillis(
            PAIR_READING_MS, containsText = true) ?: PAIR_READING_MS
    }
    LaunchedEffect(visit, group, blocked) {
        if (!blocked) {
            if (animate) delay(RESULT_BEAT_MS)
            if (visit.relief === group && group.all { it.additionStillShown() }) {
                started = visit.timerSession to visit.timerPose
                holdEnding(temperament, duration, reading, visit::nowMillis)
            }
        }
        if (visit.relief === group) visit.cancelRelief()
    }
    return group.takeIf { started != null && !blocked }
}

internal suspend fun holdEnding(temperament: CompanionTemperament, duration: Long,
    reading: ReliefReading?, now: () -> Long) {
    delay(temperament.beatMillis.toLong() + 120L)
    // Only a drawn named pair needs more time in its final still pose.
    val first = reading?.drawnAt ?: return
    delay((duration - (now() - first)).coerceAtLeast(0L))
}

private fun List<CompanionAttempt>.distinctPair() =
    size == 2 && this[0].selection.uuid != this[1].selection.uuid &&
        this[0].name.isNotBlank() && this[1].name.isNotBlank() &&
        this[0].name.trim() != this[1].name.trim()

/** Only the actual owner supplies a prop, event, aside and identity. Never match by pose. */
@Composable
internal fun companionStageFrame(
    visit: CompanionVisit,
    attempt: CompanionAttempt?,
    answer: CompanionSubject?,
    waiting: CompanionAttempt?,
    interrupted: Boolean,
    builtin: Boolean,
    temperament: CompanionTemperament,
    durationScale: Float = rememberCoroutineScope().coroutineContext[MotionDurationScale]?.scaleFactor ?: 1f,
    full: Boolean = true,
    offCard: Boolean = false,
    authored: Boolean = builtin && temperament != CompanionTemperament.QUIET,
    hasActorSpace: Boolean = true
): CompanionStageFrame {
    val origin = StageOrigin(visit)
    val timerPose = visit.timerPose
    val session = visit.timerSession
    val rest = timerPose ?: "idle"
    val question = visit.question?.input
    val growth = visit.growth?.takeIf { it.currentSource() }
    val phase = attempt?.phase
    val animate = durationScale > 0f
    val selectable = attempt != null && attempt.order > visit.interruptedThrough && !attempt.answeredDuringResult
    val occupied = answer != null || growth != null || visit.inquiryPanel.expanded
    // The panel can occupy the last safe spot. Only the floating performance
    // loses its space. The named answer is already inside the user's own row.
    val stageBlocked = interrupted || !hasActorSpace
    val canAct = selectable && !stageBlocked && !occupied && !offCard
    val latestStart = speechWindow(visit, attempt, authored)
    val utterance = remember(visit, attempt, phase) { StageUtterance() }
    val anotherTurn = timerPose != null || waiting != null || attempt?.overlapped == true
    var returned by remember(visit, attempt, phase) { mutableStateOf(false) }
    var retired by remember(visit, attempt, phase) { mutableStateOf(!canAct) }
    if (!canAct && !retired) SideEffect { retired = true }
    val startMotion = remember(visit, attempt, phase) { animate }
    var transient by remember(visit, attempt, phase) {
        mutableStateOf(canAct && phase != null && !phase.pending)
    }
    LaunchedEffect(attempt, phase, canAct, animate) {
        if (transient && canAct && startMotion == animate) {
            val age = (visit.nowMillis() - requireNotNull(attempt).phaseStartedAt).coerceAtLeast(0L)
            delay((RESULT_BEAT_MS - age).coerceAtLeast(0L))
        }
        transient = false
    }

    val response = answer?.replyPose()
    val initialReply = remember(visit, question) { answer?.operationPose to response }
    val replyMotion = remember(visit, question) { animate }
    var listening by remember(visit, question) {
        mutableStateOf(answer != null && response == "listening" && !stageBlocked)
    }
    val sameReply = initialReply == (answer?.operationPose to response)
    LaunchedEffect(question, stageBlocked, animate, sameReply) {
        if (listening && !stageBlocked && sameReply && replyMotion == animate)
            delay(temperament.beatMillis.toLong() + 80L)
        listening = false
    }
    val tail = visit.relief
    val reading = remember(visit, tail, authored, animate) {
        if (authored && animate && tail != null && tail.distinctPair() &&
            tail.all { it.intent == CompanionIntent.ADD }) ReliefReading() else null
    }
    val group = reliefBeat(visit, stageBlocked || occupied, builtin && full, animate, temperament, reading)
    // In reduced motion the group still starts immediately. Do not uncover
    // a leftover single-result pose when that shorter still ends.
    val replacingSingle = group != null || tail != null && !animate && builtin && full
    if (replacingSingle && transient) SideEffect { transient = false }
    if (answer != null) {
        val hear = listening && !stageBlocked && sameReply && replyMotion == animate && builtin
        val pose = answerPose(response, hear, answer.attempt?.takeIf { it.phase.pending }?.performancePose(),
            rest.takeIf { answer.attempt == null })
        return CompanionStageFrame(pose, session, timerPose, origin, owner = answer.attempt,
            operationPose = answer.operationPose, event = question.takeIf { hear && pose == "listening" },
            busy = visit.busy && answer.attempt != null && pose != "concerned",
            answerKey = answer.key, question = question, response = response.takeUnless {
                interrupted || !full || answer.operationPose == "removing" ||
                    answer.attempt?.phase == CompanionPhase.CHECK_UNCHANGED_READING
            })
    }
    if (occupied) return CompanionStageFrame(rest, session, timerPose, origin, question = question)
    if (group != null) {
        val pair = reading != null
        return CompanionStageFrame("relief", session, timerPose, origin, event = group, group = group, reading = reading,
            bubbleOwners = if (pair) group else emptyList(), speech = CompanionSpeech.PAIR_SAVED, allowAside = pair)
    }
    val result = canAct && transient && !replacingSingle && startMotion == animate
    // When the stage returns to a previous operation, do not replay its entrance.
    // Its live status and inquiry remain available even when its aside has expired.
    val turn = if (result) attempt else waiting
    if (!returned && phase?.pending == false && !result && anotherTurn) SideEffect { returned = true }
    val speaker = when {
        turn != null -> turn.takeIf { it === attempt }
        anotherTurn || returned -> null
        else -> attempt
    }
    val owner = turn ?: speaker?.takeIf { canAct }
    // A solo gesture can hold its own final still during reading. No event
    // restarts, and any active timer or pending operation takes precedence.
    val still = owner?.takeIf { authored && turn == null && !retired && !anotherTurn &&
        it.hasSavedReceipt && (it.activity == CompanionActivity.CHECK || it.activity == CompanionActivity.COUNT) }
    val pose = (turn ?: still)?.performancePose() ?: rest
    val busy = visit.busy && turn != null && pose != "concerned"
    SideEffect { utterance.observe(busy) }
    val event = turn?.takeIf { canAct && !retired && it === attempt && pose != "idle" }
    val quiet = if (stageBlocked || result) null else visit.quietTarget(pose)?.takeIf {
        if (turn == null) it.source == session else it.source === turn
    }
    val summary = speaker?.summary ?: 0
    // A result that must yield to another subject after its brief gesture
    // cannot fit a readable line. Its card, answer or header delivers the fact.
    val brief = result && anotherTurn
    val eligible = !brief && speaker != null && selectable && !offCard && !stageBlocked && latestStart != null &&
        (full || summary > 1 || phase == CompanionPhase.UNKNOWN || phase?.refreshFailed == true) &&
        (phase != CompanionPhase.COUNT_SAVED || summary > 0) &&
        (summary <= 1 || !speaker.summaryHeaderClaimed &&
            (speaker.summaryPlace == null || speaker.summaryPlace == CompanionReceiptPlace.BUBBLE))
    val pair = if (eligible && authored && phase == CompanionPhase.WRITING) visit.writingPair() else emptyList()
    val pending = if (eligible && authored && phase?.pending == true) visit.pendingTurns() else emptyList()
    val speech = pendingSpeech(pending.size, pair.distinctPair())
    val owners = when {
        !eligible -> emptyList()
        speech == CompanionSpeech.PENDING_COUNT -> pending
        speech == CompanionSpeech.PAIR_WRITING -> pair
        else -> listOfNotNull(speaker)
    }
    return CompanionStageFrame(pose, session, timerPose, origin, owner, event = event, busy = busy, quiet = quiet,
        question = question, group = if (speech == CompanionSpeech.PAIR_WRITING) pair else emptyList(),
        bubbleOwners = owners, speech = speech,
        node = turn?.autoGrowth?.takeIf { full && builtin && result && !busy },
        utterance = utterance, latestStartAt = latestStart ?: Long.MIN_VALUE,
        allowAside = eligible && full && (!authored || utterance.accepts(busy)) &&
            allowsStageLine(authored, owner?.operationPose, phase?.pending == true,
                owner?.hasSavedReceipt == true && owner.activity != CompanionActivity.TIMER,
                summary, speech, phase == CompanionPhase.CHECK_UNCHANGED_READING))
}

/** Only open the view when a complete sentence still fits in the original interval.
 * Once visible, leave it alone until the deadline. A gap discards this remembered decision. */
@Composable
internal fun CompanionStageFrame.canOpenBubble(visit: CompanionVisit, hasSpace: Boolean): Boolean {
    if (!hasSpace || bubbleOwners.isEmpty()) return false
    return remember(utterance, speech, bubbleOwners, summary, latestStartAt) {
        visit.nowMillis() <= latestStartAt
    }
}

/** The text-only placement and the placement with a second line can change independently. */
@Composable
internal fun CompanionStageFrame.canOpenAside(visit: CompanionVisit, hasSpace: Boolean): Boolean {
    if (!hasSpace || !allowAside) return false
    return remember(utterance, reading, speech, bubbleOwners, summary, latestStartAt) {
        reading?.drawnAt == null && visit.nowMillis() <= latestStartAt
    }
}

@Composable
internal fun CompanionStageFrame.bubbleText(item: CompanionAttempt): String {
    if (speech == CompanionSpeech.SINGLE) return "${item.name} · ${factText(item)}"
    LocalConfiguration.current
    return LocalContext.current.resources.groupFact(speech, bubbleOwners.map { it.name })
}
