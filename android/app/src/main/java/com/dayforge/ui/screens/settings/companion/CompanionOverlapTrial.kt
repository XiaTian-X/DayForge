package com.dayforge.ui.screens.settings.companion

import android.content.res.Resources
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.unit.dp
import com.dayforge.R

/** Purely fictional trial. No repository, timer service, original habit or outbox is reachable. */
internal enum class TrialTask(val label: Int, val action: String, val saved: String, val entry: String) {
    STRETCH(R.string.trial_stretch, "writing", "celebrate", "check_saved"),
    DRINK(R.string.trial_drink, "counting", "count_mark", "count_saved"),
    WALK(R.string.trial_walk, "writing", "celebrate", "check_saved")
}

internal enum class TrialResult(val status: Int, val pending: Boolean = false) {
    WRITING(R.string.trial_in_flight, true),
    READING(R.string.trial_local_read, true),
    SAVED(R.string.trial_stored),
    UNKNOWN(R.string.trial_uncertain),
    REJECTED(R.string.trial_not_saved),
    REVERSED(R.string.trial_removed),
    UNCHANGED(R.string.trial_same),
    REFRESH(R.string.trial_not_refreshed)
}

internal enum class TrialBeat { REST, ANSWER, RESULT, RELIEF }

internal data class OverlapTrial(
    val outcomes: Map<TrialTask, TrialResult> = emptyMap(),
    // Settled facts stay readable, but a later independent group starts fresh.
    val group: Set<TrialTask> = emptySet(),
    val paused: Boolean = false,
    val asked: TrialTask? = null,
    val askingTimer: Boolean = false,
    // Only an admitted new gesture may start an entrance. Returning to an earlier
    // waiting row must not acquire a new event or a fresh speaking interval.
    val direct: TrialTask? = null,
    val last: TrialTask? = null,
    val beat: TrialBeat = TrialBeat.REST,
    val mayFinishTogether: Boolean = true,
    val event: Int = 0
) {
    val answering get() = asked != null || askingTimer
    val timerPose get() = if (paused) "timer_pause" else "timer_focus"
    val waiting get() = outcomes.keys.lastOrNull { outcomes.getValue(it).pending }
    val canCloseGroup get() = mayFinishTogether && group.size >= 2 && group.all { outcomes[it] == TrialResult.SAVED }
    val busy get() = outcomes.values.count { it.pending } > 1 || group.size >= 2 && waiting != null && group.all {
        val state = outcomes.getValue(it)
        state.pending || state == TrialResult.SAVED
    }

    fun admit(task: TrialTask): OverlapTrial {
        if (task in outcomes) return this
        // A new input after settlement interrupts the old ending, even before it was drawn.
        return copy(outcomes = outcomes + (task to TrialResult.WRITING), asked = null, askingTimer = false, last = null, direct = task,
            group = if (waiting == null) setOf(task) else group + task,
            beat = TrialBeat.REST, mayFinishTogether = waiting == null || mayFinishTogether,
            event = event + 1)
    }

    fun choose(task: TrialTask, result: TrialResult): OverlapTrial {
        if (result !in choices(task)) return this
        // A late reply updates its own row without displacing the current entry.
        val next = outcomes + (task to result)
        val focus = !answering && direct == task
        val end = !answering && mayFinishTogether && group.size >= 2 && task in group &&
            group.all { next[it] == TrialResult.SAVED }
        // A finishes inside B's short result. The joint ending gets its own
        // start time, without replacing B's owner, event or remaining duration.
        if (end && !focus && beat == TrialBeat.RESULT && last == direct)
            return copy(outcomes = next)
        val cancelTail = task in group && (beat == TrialBeat.RELIEF ||
            beat == TrialBeat.RESULT && direct == null && canCloseGroup)
        val change = focus || end || asked == task || cancelTail
        return copy(outcomes = next, last = if (focus || end) task else if (cancelTail) null else last,
            beat = when {
                end || focus && !result.pending -> TrialBeat.RESULT
                change -> TrialBeat.REST
                else -> beat
            },
            mayFinishTogether = mayFinishTogether && (task !in group || result.pending || result == TrialResult.SAVED),
            event = if (change) event + 1 else event)
    }

    fun choices(task: TrialTask) = when (outcomes[task]) {
        TrialResult.WRITING -> listOf(TrialResult.READING, TrialResult.SAVED, TrialResult.REVERSED,
            TrialResult.UNCHANGED, TrialResult.UNKNOWN, TrialResult.REJECTED)
        TrialResult.READING -> listOf(TrialResult.SAVED, TrialResult.REFRESH)
        TrialResult.SAVED -> listOf(TrialResult.REVERSED)
        else -> emptyList()
    }

    fun ask(task: TrialTask) = if (outcomes[task]?.pending != true) this else copy(asked = task,
        askingTimer = false, direct = null, last = null, mayFinishTogether = false, event = event + 1,
        beat = if (outcomes[task] == TrialResult.WRITING) TrialBeat.ANSWER else TrialBeat.REST)

    fun askTimer() = copy(asked = null, askingTimer = true, direct = null, last = null,
        beat = TrialBeat.ANSWER, mayFinishTogether = false, event = event + 1)

    fun settle() = if (beat == TrialBeat.RESULT && canCloseGroup)
        copy(beat = TrialBeat.RELIEF, direct = null, last = null, event = event + 1)
    else copy(beat = TrialBeat.REST, direct = null, last = null, event = event + 1)

    fun rest() = copy(last = null, beat = TrialBeat.REST, asked = null, askingTimer = false,
        direct = null, event = event + 1)

    fun interrupt() = rest().copy(mayFinishTogether = false)

    fun toggleTimer() = when {
        beat == TrialBeat.RELIEF || canCloseGroup -> interrupt().copy(paused = !paused)
        askingTimer -> copy(paused = !paused, beat = TrialBeat.REST, event = event + 1)
        else -> copy(paused = !paused)
    }

    fun fact(resources: Resources): String {
        val status = resources.getString(if (paused) R.string.trial_timer_pause else R.string.trial_timer_run)
        val order = listOfNotNull(asked) + outcomes.keys.filter { it != asked }
        return (listOf(status) + order.map { task ->
            resources.getString(R.string.trial_status, resources.getString(task.label),
                resources.getString(outcomes.getValue(task).status))
        }).joinToString("\n")
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun TrialControls(resources: Resources, trial: OverlapTrial, full: Boolean, update: (OverlapTrial) -> Unit) {
    FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        TextButton({ update(trial.toggleTimer()) }, Modifier.testTag("trial-timer-toggle")) {
            Text(resources.getString(if (trial.paused) R.string.trial_resume_action else R.string.trial_pause_action))
        }
        if (full) TextButton({ update(trial.askTimer()) }, Modifier.testTag("trial-ask-timer")) {
            Text(resources.getString(R.string.companion_ask_named, resources.getString(R.string.trial_timer_name)))
        }
        if (full && trial.answering) TextButton({ update(trial.rest()) }, Modifier.testTag("trial-dismiss-answer")) {
            Text(resources.getString(R.string.trial_dismiss))
        }
        TextButton({ update(OverlapTrial()) }, Modifier.testTag("trial-reset")) {
            Text(resources.getString(R.string.trial_reset))
        }
    }
    for (task in TrialTask.entries) key(task) {
        val name = resources.getString(task.label)
        val result = trial.outcomes[task]
        val options = trial.choices(task)
        FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(name, Modifier.padding(top = 12.dp))
            if (result == null) TextButton({ update(trial.admit(task)) }, Modifier.testTag("trial-admit-${task.name}")) {
                ActionLabel(name, resources.getString(if (task == TrialTask.DRINK) R.string.trial_add_count else R.string.trial_add_check))
            } else {
                if (full && result.pending) TextButton({ update(trial.ask(task)) },
                    Modifier.testTag("trial-ask-${task.name}")) { ActionLabel(name, resources.getString(R.string.trial_ask)) }
                if (options.isNotEmpty()) Box {
                    var open by remember(task, result) { mutableStateOf(false) }
                    TextButton({ open = true }, Modifier.testTag("trial-result-${task.name}")) {
                        ActionLabel(name, resources.getString(R.string.trial_deliver))
                    }
                    DropdownMenu(open, onDismissRequest = { open = false }) {
                        options.forEach { outcome ->
                            DropdownMenuItem(text = { Text(resources.getString(outcome.status)) },
                                modifier = Modifier.testTag("trial-deliver-${outcome.name}"),
                                onClick = { open = false; update(trial.choose(task, outcome)) })
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ActionLabel(name: String, action: String) {
    Text(action, Modifier.clearAndSetSemantics { contentDescription = "$name · $action" })
}
