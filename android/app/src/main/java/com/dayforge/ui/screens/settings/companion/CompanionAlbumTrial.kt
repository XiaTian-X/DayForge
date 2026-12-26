package com.dayforge.ui.screens.settings.companion

import android.content.res.Resources
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.unit.dp
import com.dayforge.R
import com.dayforge.data.companion.CompanionCast
import com.dayforge.data.companion.CompanionTemperament
import com.dayforge.ui.companion.CompanionArt
import com.dayforge.ui.companion.GrowthActor
import com.dayforge.ui.companion.challengeStage
import com.dayforge.ui.companion.growthLine
import com.dayforge.ui.companion.importedPose

private fun Resources.roundName(round: AlbumRound) =
    getString(R.string.album_round, getString(round.title), round.number)

@Composable
internal fun AlbumPreview(resources: Resources, trial: AlbumTrial, full: Boolean, dark: Boolean,
    image: TrialMaterial, personality: TrialMaterial, cast: CompanionCast) {
    val record = trial.active
    val round = record.round
    val status = record.status
    Text(resources.getString(R.string.album_sample), style = MaterialTheme.typography.bodySmall)
    val visible = full && status != AlbumStatus.MISSING && personality != TrialMaterial.Unsupported
    val actor = cast.actor?.takeIf { visible && image == TrialMaterial.Builtin }
    val temperament = cast.temperament?.takeIf { personality == TrialMaterial.Builtin } ?: CompanionTemperament.QUIET
    val stage = challengeStage(record.days, round.target, status == AlbumStatus.FAILED || status == AlbumStatus.CORRECTED)
    if (actor != null) {
        GrowthActor(actor, temperament, stage, 84.dp, Modifier.testTag("album-actor-${actor.name}"), leaf = trial.wearing)
    } else if (visible && image is TrialMaterial.Ready) {
        CompanionArt(importedPose("idle"), image.candidate, 84.dp, Modifier.testTag("album-installed"), dark = dark)
    }
    val state = when (status) {
        AlbumStatus.OPEN -> if (record.reached) R.string.album_decide else R.string.album_in_progress
        AlbumStatus.FAILED -> R.string.album_failed
        AlbumStatus.CONFIRMED -> R.string.album_confirmed
        AlbumStatus.CORRECTED -> R.string.album_corrected
        AlbumStatus.MISSING -> R.string.album_missing
    }
    val name = resources.roundName(round)
    val fact = if (status == AlbumStatus.MISSING) name else
        resources.getString(R.string.album_progress, name, record.days, round.target)
    Text(resources.getString(R.string.trial_status, fact, resources.getString(state)), Modifier.testTag("album-current"))
    if (actor != null) {
        growthLine(actor, temperament, stage)?.let {
            Text(resources.getString(it), Modifier.testTag("album-line"), style = MaterialTheme.typography.bodySmall)
        }
        if (trial.wearing) Text(resources.getString(R.string.album_wearing), Modifier.testTag("album-wearing"),
            style = MaterialTheme.typography.labelMedium)
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun AlbumControls(resources: Resources, trial: AlbumTrial, full: Boolean, update: (AlbumTrial) -> Unit) {
    val active = trial.active
    FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        if (active.status == AlbumStatus.OPEN) {
            if (active.reached) Button({ update(trial.confirm()) }, Modifier.testTag("album-confirm")) {
                Text(resources.getString(R.string.album_confirm))
            }
            if (active.days <= active.round.target) OutlinedButton({ update(trial.advance()) }, Modifier.testTag("album-next")) {
                Text(resources.getString(if (active.reached) R.string.album_continue else R.string.album_day))
            }
            if (active.days > 0) TextButton({ update(trial.undo()) }, Modifier.testTag("album-back")) {
                Text(resources.getString(R.string.album_undo))
            }
            if (!active.reached) TextButton({ update(trial.fail()) }, Modifier.testTag("album-fail")) {
                Text(resources.getString(R.string.album_fail))
            }
        }
        if (active.canRestart) Button({ update(trial.restart()) }, Modifier.testTag("album-restart")) {
            Text(resources.getString(R.string.album_restart))
        }
        TextButton({ update(trial.switchHabit()) }, Modifier.testTag("album-switch")) {
            Text(resources.getString(R.string.album_switch, resources.getString(trial.other.title)))
        }
        TextButton({ update(AlbumTrial()) }, Modifier.testTag("trial-reset")) {
            Text(resources.getString(R.string.trial_reset))
        }
    }
    HorizontalDivider()
    if (trial.entries.isEmpty()) {
        Text(resources.getString(R.string.album_empty), Modifier.testTag("album-empty"), style = MaterialTheme.typography.bodyMedium)
        return
    }
    if (trial.available) {
        FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(resources.getString(R.string.album_leaf), Modifier.padding(top = 12.dp).testTag("album-leaf"),
                style = MaterialTheme.typography.titleMedium)
            if (full) TextButton({ update(if (trial.wearing) trial.remove() else trial.tryOn()) },
                Modifier.testTag("album-equip")) {
                Text(resources.getString(if (trial.wearing) R.string.album_remove else R.string.album_try))
            }
        }
        if (full) Text(resources.getString(R.string.album_position), style = MaterialTheme.typography.bodySmall)
    }
    for (entry in trial.entries) key(entry.round) {
        val id = entry.round
        val name = resources.roundName(id)
        val summary = if (entry.readable) {
            val result = if (entry.reached) R.string.album_valid else R.string.album_corrected
            resources.getString(R.string.album_recheck, name, requireNotNull(entry.confirmedAt), id.target, entry.days,
                resources.getString(result))
        } else resources.getString(R.string.trial_status, name, resources.getString(R.string.album_missing))
        Text(summary, Modifier.testTag("album-entry-${id.name}"), style = MaterialTheme.typography.bodyMedium)
        FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            if (entry.readable && entry.days > 0) {
                EntryAction(name, resources.getString(R.string.album_undo), "album-undo-${id.name}") { update(trial.undo(id)) }
            }
            if (entry.readable && entry.days < requireNotNull(entry.confirmedAt)) {
                EntryAction(name, resources.getString(R.string.album_restore), "album-restore-${id.name}") { update(trial.restore(id)) }
            }
            val action = if (entry.readable) R.string.album_hide else R.string.album_read
            EntryAction(name, resources.getString(action), "album-read-${id.name}") {
                update(trial.setReadable(id, !entry.readable))
            }
        }
    }
}

@Composable
private fun EntryAction(name: String, label: String, tag: String, onClick: () -> Unit) {
    TextButton(onClick, Modifier.testTag(tag)) {
        Text(label, Modifier.clearAndSetSemantics { contentDescription = "$name · $label" })
    }
}
