package com.dayforge.ui.screens.settings.companion

import android.content.res.Configuration
import android.content.res.Resources
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.dayforge.R
import com.dayforge.data.companion.*
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalAccessibilityManager
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.rememberTextMeasurer
import com.dayforge.ui.companion.*
import kotlinx.coroutines.delay
import java.util.Locale

/** Finite fictional scenes. This component has no business repositories, personal rows or write callbacks. */
private enum class Moment(val fact: Int, val pose: String, val voice: String? = null,
    val saved: Boolean = false, val milestone: Boolean = false) {
    READY(R.string.trial_ready, "idle"),
    ACCEPTED(R.string.trial_accepted, "writing", "received"),
    WRITING(R.string.trial_writing, "writing", "writing"),
    CHECK(R.string.trial_check_done, "celebrate", saved = true),
    UNDO(R.string.trial_undo, "undone"),
    PREPARE_COUNT(R.string.trial_count_start, "counting", "writing"),
    COUNT(R.string.trial_count_one, "count_mark", saved = true),
    TWO(R.string.trial_count_two, "count_mark", saved = true),
    COUNTDOWN(R.string.trial_count_down, "count_mark", saved = true),
    NO_CHANGE(R.string.trial_no_change, "unchanged"),
    RUN(R.string.trial_timer_run, "timer_focus"),
    PAUSE(R.string.trial_timer_pause, "timer_pause"),
    RESUME(R.string.trial_timer_resume, "timer_focus"),
    WATER(R.string.trial_timer_water, "count_mark", saved = true),
    STOP(R.string.trial_timer_stop, "timer_saved", saved = true),
    DISCARD(R.string.trial_timer_discard, "abandoned"),
    MILESTONE(R.string.trial_milestone, "celebrate", saved = true, milestone = true),
    PROMPT(R.string.trial_prompt, "idle"),
    FILLED(R.string.trial_filled, "idle"),
    FAILURE(R.string.trial_failure, "concerned", "rolled_back"),
    UNKNOWN(R.string.trial_unknown, "concerned", "unknown"),
    REFRESH(R.string.trial_refresh, "concerned", "refresh_failed")
}
private enum class Scene(val label: Int, val activity: String, val moments: List<Moment>) {
    READING(R.string.trial_reading, "check_saved", listOf(Moment.READY, Moment.ACCEPTED, Moment.WRITING, Moment.CHECK, Moment.UNDO)),
    WATER(R.string.trial_water, "count_saved", listOf(Moment.READY, Moment.PREPARE_COUNT, Moment.COUNT, Moment.TWO, Moment.COUNTDOWN, Moment.NO_CHANGE)),
    FOCUS(R.string.trial_focus, "timer_saved", listOf(Moment.READY, Moment.RUN, Moment.PAUSE, Moment.RESUME, Moment.WATER, Moment.STOP, Moment.DISCARD)),
    TOGETHER(R.string.trial_together, "", emptyList()),
    ALBUM(R.string.album_title, "", emptyList())
}
private val common = listOf(Moment.MILESTONE, Moment.PROMPT, Moment.FAILURE, Moment.UNKNOWN, Moment.REFRESH)

private data class TrialFrame(
    val pose: String, val fact: String, val operation: String? = null, val timer: String? = null,
    val busy: Boolean = false, val savedActivity: String? = null, val milestone: Boolean = false,
    val voice: String? = null, val reply: String? = null, val bubble: String? = null,
    val bubbleSources: List<TrialTask> = emptyList(),
    val entrance: Boolean = false, val speak: Boolean = true
)

private fun OverlapTrial.frame(resources: Resources, authored: Boolean, builtin: Boolean, animate: Boolean): TrialFrame {
    val table = fact(resources)
    if (answering) {
        val state = asked?.let(outcomes::get)
        val operation = if (askingTimer) timerPose else asked?.action
        val response = when {
            askingTimer || state == TrialResult.WRITING -> "listening"
            state == TrialResult.READING -> "waiting"
            state == TrialResult.UNKNOWN || state == TrialResult.REJECTED || state == TrialResult.REFRESH -> "concerned"
            else -> null
        }
        val hear = beat == TrialBeat.ANSWER && builtin && response == "listening"
        val hold = when (state) {
            TrialResult.WRITING -> operation
            TrialResult.READING -> "waiting"
            else -> null
        }
        val pose = answerPose(response, hear, hold, timerPose.takeIf { askingTimer })
        return TrialFrame(pose, table, operation, timerPose, busy && asked != null && pose != "concerned",
            reply = response, entrance = hear, speak = response != null)
    }
    if (beat == TrialBeat.RELIEF && builtin && canCloseGroup) {
        val pair = authored && animate && group.size == 2
        return TrialFrame("relief", table, timer = timerPose, entrance = true, speak = pair, bubbleSources = group.toList(),
            bubble = if (pair) resources.groupFact(CompanionSpeech.PAIR_SAVED, group.map { resources.getString(it.label) }) else null)
    }
    val task = if (beat == TrialBeat.RESULT) last?.takeIf { it == direct } else waiting
    if (task == null) return TrialFrame(timerPose, table, timer = timerPose, speak = false)
    val state = outcomes.getValue(task)
    val pose = when (state) {
        TrialResult.WRITING -> task.action
        TrialResult.READING -> "waiting"
        TrialResult.SAVED -> task.saved
        TrialResult.REVERSED -> "undone"
        TrialResult.UNCHANGED -> "unchanged"
        else -> "concerned"
    }
    // A running or paused timer is always present here. A 750 ms result has
    // no readable speech window. Its original row continues to carry the fact.
    val eligible = task == direct && state.pending
    val pending = outcomes.filterValues { it.pending }.keys
    val pair = mayFinishTogether && group.size == 2 && pending == group &&
        pending.all { outcomes[it] == TrialResult.WRITING }
    val speech = if (authored) pendingSpeech(pending.size, pair) else CompanionSpeech.SINGLE
    val bubble = when {
        !eligible -> null
        speech != CompanionSpeech.SINGLE -> resources.groupFact(speech, pending.map { resources.getString(it.label) })
        else -> resources.getString(R.string.trial_status, resources.getString(task.label),
            resources.getString(if (state == TrialResult.READING) R.string.companion_count_saved_reading else R.string.companion_recording))
    }
    return TrialFrame(pose, table, task.action, timerPose, busy && pose != "concerned",
        voice = "writing".takeIf { state == TrialResult.WRITING }, bubble = bubble, entrance = task == direct,
        bubbleSources = if (speech == CompanionSpeech.SINGLE) listOf(task) else pending.toList(),
        speak = eligible && allowsStageLine(authored, task.action, state.pending, false, speech = speech))
}

private fun Scene.frame(moment: Moment, resources: Resources, authored: Boolean, inserted: Boolean): TrialFrame {
    val activity = if (moment == Moment.WATER) "count_saved" else this.activity
    val pose = when {
        moment == Moment.WATER && !inserted -> "timer_focus"
        moment != Moment.MILESTONE -> moment.pose
        activity == "timer_saved" -> "timer_saved"
        activity == "count_saved" -> "count_mark"
        else -> "celebrate"
    }
    val operation = when (pose) {
        "writing", "celebrate" -> "writing"
        "counting", "count_mark" -> "counting"
        "undone" -> "removing"
        else -> null
    }
    val speak = moment != Moment.WATER && allowsStageLine(authored, operation,
        pose == "writing" || pose == "counting", moment.saved && activity != "timer_saved",
        summary = if (moment == Moment.TWO) 2 else 0)
    return TrialFrame(pose, resources.getString(moment.fact), operation,
        "timer_focus".takeIf { moment == Moment.WATER }, savedActivity = activity.takeIf { moment.saved },
        milestone = moment.milestone, voice = moment.voice, speak = speak)
}

private fun TrialFrame.phrase(resources: Resources, language: String, cast: CompanionCast,
    image: TrialMaterial, personality: TrialMaterial): String? {
    if (!speak || !image.available || !personality.available) return null
    val style = cast.temperament.takeIf { personality == TrialMaterial.Builtin }
    val actor = cast.actor.takeIf { image == TrialMaterial.Builtin }
    if (reply != null) return style?.let { companionLine(resources, actor, it, reply, busy, operation) }
    val author = (personality as? TrialMaterial.Ready)?.candidate
    return stageLine(resources, actor, style, pose, busy, operation, voice?.let { author?.voice(it) },
        pose == "writing" || pose == "counting", savedActivity) {
        savedActivity?.let { author?.line(it, language, milestone) }
    }
}

private fun TrialMaterial.notice(resources: Resources, slot: Int): String? {
    val message = when (this) {
        TrialMaterial.Unsupported -> R.string.companion_unknown_builtin
        TrialMaterial.Loading -> R.string.companion_load_pending
        TrialMaterial.Damaged -> R.string.companion_load_damaged
        TrialMaterial.Unavailable -> R.string.companion_load_unavailable
        else -> return null
    }
    return resources.getString(R.string.trial_status, resources.getString(slot), resources.getString(message))
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun CompanionTrial(image: TrialMaterial, personality: TrialMaterial, cast: CompanionCast, mode: CompanionMode,
    autonomousMotion: Boolean = false) {
    val initialLanguage = LocalConfiguration.current.locales[0].language
    val initialDark = isSystemInDarkTheme()
    var language by remember { mutableStateOf(if (initialLanguage == "zh") "zh" else "en") }
    var dark by remember { mutableStateOf(initialDark) }
    var currentScene by remember { mutableStateOf(Scene.READING) }
    // A queued click can still target the previous controls before the next frame.
    // Keep their moment list fixed and ignore their edits after a scene change.
    val scene = currentScene
    var moment by remember { mutableStateOf(Moment.READY) }
    var options by remember { mutableStateOf(false) }
    val context = LocalContext.current
    val resources = remember(context, language) {
        context.createConfigurationContext(Configuration(context.resources.configuration).apply { setLocale(Locale.forLanguageTag(language)) }).resources
    }
    val full = mode == CompanionMode.FULL
    val together = scene == Scene.TOGETHER
    val builtin = image == TrialMaterial.Builtin && cast.actor != null
    val style = if (personality == TrialMaterial.Builtin) cast.temperament else null
    val authored = builtin && style != null && style != CompanionTemperament.QUIET
    val animate = (rememberCoroutineScope().coroutineContext[MotionDurationScale]?.scaleFactor ?: 1f) > 0f
    val materials = remember(image, personality, cast, mode) { Any() }
    val identity = remember(materials, animate) { Any() }
    var previous by remember { mutableStateOf(identity) }
    var previousMaterials by remember { mutableStateOf(materials) }
    var trial by remember { mutableStateOf(OverlapTrial()) }
    var selection by remember { mutableStateOf<Any?>(null) }
    fun select(next: Moment) {
        if (scene != currentScene) return
        moment = next
        selection = Any()
    }
    // A motion switch retires only the current beat. Keep pending speech, an open
    // answer and a still-unfinished group, but never replay an already eligible ending.
    val active = when {
        !full || previousMaterials !== materials -> trial.interrupt()
        previous === identity || trial.beat == TrialBeat.REST -> trial
        trial.answering || trial.waiting != null -> trial.settle()
        else -> trial.interrupt()
    }
    if (previous !== identity) SideEffect {
        previous = identity
        previousMaterials = materials
        selection = null
        trial = active
    }
    val album = if (scene == Scene.ALBUM && mode != CompanionMode.OFF) remember { mutableStateOf(AlbumTrial()) } else null
    val selectedEvent = selection.takeIf { full && previous === identity }
    if (moment == Moment.WATER && selectedEvent != null) LaunchedEffect(selectedEvent) {
        delay(RESULT_BEAT_MS)
        if (selection === selectedEvent) selection = null
    }
    val immediateTail = builtin && !animate && active.beat == TrialBeat.RESULT && active.canCloseGroup
    val shown = if (immediateTail) active.settle() else active
    val frame = if (together) shown.frame(resources, authored, builtin, animate)
        else scene.frame(moment, resources, authored, selectedEvent != null)
    val clock = LocalCompanionStageClock.current
    // The speech window belongs to the input, regardless of its animation.
    val token = remember(materials, scene, shown.event) { Any() }
    val started = remember(token) { clock() }
    val speech = remember(token) { StageUtterance() }
    val reading = remember(token) { if (shown.beat == TrialBeat.RELIEF && frame.bubble != null) ReliefReading() else null }
    val legacyIntro = together && !authored && frame.voice == "writing"
    var received by remember(token) { mutableStateOf(legacyIntro) }
    if (legacyIntro) LaunchedEffect(token) {
        delay(WRITING_LEAD_MS)
        received = false
    }
    val phrase = remember(frame, image, personality, cast, language, full, received) {
        val cue = if (legacyIntro && received) frame.copy(voice = "received") else frame
        if (full && scene != Scene.ALBUM) cue.phrase(resources, language, cast, image, personality) else null
    }
    if (authored) SideEffect { speech.observe(frame.busy) }
    val accessibility = LocalAccessibilityManager.current
    val beat = (style ?: CompanionTemperament.QUIET).beatMillis.toLong()
    val lifetime = if (frame.bubble != null && shown.beat == TrialBeat.RELIEF)
        accessibility?.calculateRecommendedTimeoutMillis(PAIR_READING_MS, containsText = true) ?: PAIR_READING_MS
    else 0L
    if (together && full && builtin && animate && active.beat == TrialBeat.RESULT && active.canCloseGroup) {
        LaunchedEffect(identity, active.event) {
            delay(RESULT_BEAT_MS)
            if (trial.event == active.event && trial.canCloseGroup) trial = trial.settle()
        }
    }
    if (together && full && active.beat != TrialBeat.REST) LaunchedEffect(identity, active.event, immediateTail) {
        when (shown.beat) {
            TrialBeat.ANSWER -> delay(beat + 80L)
            TrialBeat.RELIEF -> holdEnding(style ?: CompanionTemperament.QUIET, lifetime, reading, clock)
            else -> delay(RESULT_BEAT_MS)
        }
        if (trial.event == active.event && previous === identity) {
            // Another row can receive a result during this beat. Settle the latest
            // table, never restore the snapshot from the start of the delay.
            trial = when {
                immediateTail || !builtin -> trial.copy(beat = TrialBeat.REST, last = null, direct = null)
                trial.beat == TrialBeat.RESULT && trial.canCloseGroup -> trial.copy(direct = null, last = null)
                else -> trial.settle()
            }
        }
    }
    val latestStart = if (together && full && frame.bubble != null) {
        if (reading != null || !authored) Long.MAX_VALUE else {
            val lead = if (frame.pose == "writing" || frame.pose == "counting") WRITING_LEAD_MS else 0L
            val timeout = accessibility?.calculateRecommendedTimeoutMillis(SIMPLE_READING_MS, containsText = true) ?: SIMPLE_READING_MS
            speechDeadline(token, started, clock, lead, timeout)
        }
    } else null
    val asking = together && shown.answering
    // Once the display changes, the same pending event can only hold its still.
    val entrance = remember(token) { identity }
    val actorEvent = if (together) shown.event.takeIf { frame.entrance && entrance === identity } else selectedEvent
    var touching by remember { mutableStateOf(false) }
    var revision by remember { mutableLongStateOf(0) }
    val interval = when (frame.pose) {
        "timer_focus", "timer_pause" -> TIMER_QUIET_MS
        "writing", "counting" -> WRITE_QUIET_MS
        else -> null
    }
    val window = LocalWindowInfo.current
    val motion = if (autonomousMotion && animate && builtin && full && !touching && !asking &&
        window.isWindowFocused && !options && interval != null && scene != Scene.ALBUM &&
        (!together || shown.beat == TrialBeat.REST))
        quietPulse(remember(token, moment, frame.pose, revision) { Any() }, interval) {
            !touching && window.isWindowFocused && previous === identity
        }
    else 0f
    Column(Modifier.fillMaxWidth().pointerInput(Unit) {
        awaitEachGesture {
            awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
            touching = true
            revision++
            try {
                while (awaitPointerEvent(PointerEventPass.Initial).changes.any { it.pressed }) { /* observe only */ }
            } finally { touching = false }
        }
    }) {
        Text(stringResource(R.string.companion_preview), style = MaterialTheme.typography.titleMedium)
        FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Scene.entries.forEach { item ->
                FilterChip(scene == item, {
                    currentScene = item
                    options = false
                    selection = null
                    moment = Moment.READY
                    trial = OverlapTrial()
                }, label = { Text(resources.getString(item.label)) }, modifier = Modifier.testTag("trial-scene-${item.name}"))
            }
        }
        if (scene == Scene.ALBUM && mode == CompanionMode.OFF) {
            Text(resources.getString(R.string.album_off))
            return
        }
        Surface(Modifier.fillMaxWidth().testTag("trial-stage"), color = if (dark) Color(0xff242525) else Color(0xfff4f1e8),
            contentColor = if (dark) Color.White else Color(0xff262724), shape = MaterialTheme.shapes.medium) {
            Column(Modifier.padding(12.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                if (album != null) {
                    AlbumPreview(resources, album.value, mode == CompanionMode.FULL, dark, image, personality, cast)
                } else if (mode == CompanionMode.FULL && personality != TrialMaterial.Unsupported) {
                    val actor = cast.actor
                    val modifier = Modifier.testTag("companion-trial-actor")
                    if (image == TrialMaterial.Builtin && actor != null) {
                        CompanionActorArt(actor, style ?: CompanionTemperament.QUIET, frame.pose, 64.dp,
                            modifier = modifier, busy = frame.busy, timerPose = frame.timer, operationPose = frame.operation,
                            motion = motion, event = actorEvent)
                    } else if (image is TrialMaterial.Ready) {
                        CompanionArt(importedPose(frame.pose, frame.operation), image.candidate, 64.dp, modifier, dark = dark)
                    }
                }
                if (together && full) {
                    if (asking) {
                        val label = shown.asked?.label ?: R.string.trial_timer_name
                        Text(resources.getString(R.string.trial_answering, resources.getString(label)),
                            Modifier.testTag("trial-answering"), style = MaterialTheme.typography.labelMedium)
                    } else TrialBubble(frame, phrase.takeIf { !authored || speech.accepts(frame.busy) },
                        dark, latestStart, speech, reading, clock)
                }
                if (album == null) Text(frame.fact, modifier = Modifier.testTag("companion-trial-fact"))
                if (phrase != null && (!together || asking)) {
                    Text(phrase, Modifier.testTag("companion-trial-line"), style = MaterialTheme.typography.bodySmall)
                }
                image.notice(resources, R.string.companion_appearance)?.let {
                    Text(it, Modifier.testTag("trial-image-status"), style = MaterialTheme.typography.bodySmall)
                }
                personality.notice(resources, R.string.companion_personality)?.let {
                    Text(it, Modifier.testTag("trial-voice-status"), style = MaterialTheme.typography.bodySmall)
                }
            }
        }
        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            TextButton({ dark = !dark }) { Text(stringResource(if (dark) R.string.trial_light else R.string.trial_dark)) }
            TextButton({ language = if (language == "zh") "en" else "zh" }, Modifier.testTag("trial-language")) { Text(if (language == "zh") "English" else "中文") }
            if (!together && album == null) Box {
                TextButton({ if (scene == currentScene) { revision++; options = true } }) { Text(stringResource(R.string.trial_choose)) }
                DropdownMenu(options, { options = false }) {
                    (scene.moments + common).forEach { option -> DropdownMenuItem(text = { Text(resources.getString(option.fact)) },
                        onClick = { select(option); options = false }) }
                }
            }
        }
        if (album != null) {
            AlbumControls(resources, album.value, mode == CompanionMode.FULL) { album.value = it }
            return
        }
        if (together) {
            TrialControls(resources, active, full) {
                if (scene == currentScene) {
                    revision++
                    trial = if (full) it else it.interrupt()
                }
            }
            return
        }
        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button({
                val at = scene.moments.indexOf(moment)
                select(scene.moments[(at + 1) % scene.moments.size])
            }, modifier = Modifier.testTag("companion-trial-next")) { Text(stringResource(R.string.trial_next)) }
            when (moment) {
                Moment.PROMPT -> TextButton({ select(Moment.FILLED) }) { Text(resources.getString(R.string.trial_fill)) }
                Moment.FAILURE -> TextButton({ select(scene.moments[1]) }) { Text(resources.getString(R.string.companion_retry)) }
                Moment.UNKNOWN, Moment.REFRESH -> TextButton({ select(Moment.READY) }) { Text(resources.getString(R.string.trial_review)) }
                else -> Unit
            }
        }
    }
}

/** A separate preview slot keeps the fictional controls stationary when the line expires.
 * The original table below it is never clipped, even with very large accessibility text. */
@Composable
private fun TrialBubble(frame: TrialFrame, phrase: String?, dark: Boolean, latestStart: Long?,
    speech: StageUtterance, reading: ReliefReading?, clock: () -> Long) {
    val fact = frame.bubble
    val density = LocalDensity.current
    val measurer = rememberTextMeasurer()
    val main = MaterialTheme.typography.labelMedium
    val extra = MaterialTheme.typography.labelSmall
    val height = with(density) {
        measurer.measure("Ag\nAg", style = main).size.height +
            measurer.measure("Ag\nAg", style = extra).size.height + 2 * bubbleVertical.roundToPx()
    }
    BoxWithConstraints(Modifier.fillMaxWidth().height(with(density) { height.toDp() }),
        contentAlignment = Alignment.Center) {
        if (fact != null && latestStart != null) {
            val available = Rect(0f, 0f, constraints.maxWidth.toFloat(), constraints.maxHeight.toFloat())
            val proposed = rememberBubblePlan(fact, phrase, available, null, emptyList())
            val canSpeak = proposed?.withAside == true && remember(speech, frame.bubbleSources) {
                reading?.drawnAt == null && clock() <= latestStart
            }
            val plan = if (!canSpeak && proposed?.withAside == true)
                rememberBubblePlan(fact, null, available, null, emptyList()) else proposed
            if (plan != null && remember(speech, frame.bubbleSources) { clock() <= latestStart }) {
                MaterialTheme(colorScheme = if (dark) darkColorScheme() else lightColorScheme()) {
                    CompanionBubble(fact, phrase.takeIf { canSpeak }, announce = false,
                        modifier = Modifier.width(with(density) { plan.size.width.toDp() }).drawWithContent {
                            drawContent()
                            reading?.drew(clock())
                            if (canSpeak) speech.drawn(frame.busy)
                        }, preview = true)
                }
            }
        }
    }
}
