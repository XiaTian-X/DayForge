package com.dayforge.ui.screens.settings.companion

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.navigation.NavBackStackEntry
import androidx.navigation.NavController
import com.dayforge.R
import com.dayforge.data.companion.*
import com.dayforge.domain.service.ReplicaDisplayPermit
import kotlinx.coroutines.CancellationException

private tailrec fun Context.activity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.activity()
    else -> null
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun CompanionSettingsScreen(nav: NavController, entry: NavBackStackEntry, permit: ReplicaDisplayPermit,
    onBack: () -> Unit, model: CompanionSettingsViewModel = hiltViewModel()) {
    val activity = LocalContext.current.activity()
    DisposableEffect(nav, entry, permit, model) {
        val changes = NavController.OnDestinationChangedListener { controller, _, _ ->
            if (controller.currentBackStackEntry === entry) model.enter(permit) else model.leave()
        }
        nav.addOnDestinationChangedListener(changes)
        onDispose {
            nav.removeOnDestinationChangedListener(changes)
            if (activity?.isChangingConfigurations != true) model.leave()
        }
    }
    CompanionSettingsPanel(model, permit, onBack)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun CompanionSettingsPanel(model: CompanionSettingsViewModel, permit: ReplicaDisplayPermit, onBack: () -> Unit) {
    val state by model.screen.collectAsState()
    Scaffold(topBar = {
        TopAppBar(title = { Text(stringResource(R.string.companion_title)) }, navigationIcon = {
            IconButton(onBack) { Icon(Icons.AutoMirrored.Rounded.ArrowBack, stringResource(R.string.action_back)) }
        })
    }) { padding ->
        Column(Modifier.padding(padding).verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)) {
            val form = (state as? CompanionSettingsState.Editing)?.form
            when {
                form != null && form.access.isLive() -> key(form.access) {
                    Column(Modifier.fillMaxWidth().drawWithContent { if (form.access.isLive()) drawContent() },
                        verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        Form(form, model)
                    }
                }
                state is CompanionSettingsState.Loading -> CircularProgressIndicator()
                else -> {
                    Text(stringResource(R.string.companion_unavailable))
                    Button({ model.enter(permit, force = true) }) { Text(stringResource(R.string.companion_retry)) }
                }
            }
        }
    }
}

@Composable
private fun Form(form: CompanionForm, model: CompanionSettingsViewModel) {
    val ticket = form.picker
    if (ticket != null) key(ticket) {
        val pick = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri -> model.receive(ticket, uri) }
        LaunchedEffect(ticket) {
            if (!ticket.launched && form.access.isLive()) {
                ticket.launched = true
                val types = if (ticket.kind == CompanionKind.APPEARANCE)
                    arrayOf("application/zip", "application/x-zip-compressed", "application/octet-stream")
                else arrayOf("application/json", "text/plain", "application/octet-stream")
                try { pick.launch(types) }
                catch (failure: Exception) {
                    if (failure is CancellationException) throw failure
                    model.receive(ticket, null, failed = true)
                }
            }
        }
    }
    val catalog = form.catalog
    val selection = catalog.selection
    val enabled = !form.busy && ticket == null
    Text(stringResource(R.string.companion_current), style = MaterialTheme.typography.titleMedium)
    if (selection == null) {
        Text(stringResource(if (form.legacyCount) R.string.companion_legacy_enabled else R.string.companion_inactive))
    } else {
        Text(stringResource(R.string.companion_selection, selection.appearance?.label() ?: stringResource(selection.cast.actor.label()),
            selection.personality?.label() ?: stringResource(selection.cast.temperament.label()), modeLabel(selection.mode)))
        Text(stringResource(R.string.companion_slot_sources,
            stringResource(if (selection.appearance == null) R.string.companion_builtin else R.string.companion_imported),
            stringResource(if (selection.personality == null) R.string.companion_builtin else R.string.companion_imported)),
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
    catalog.damaged.forEach { Text(stringResource(R.string.companion_damaged, it.label()), color = MaterialTheme.colorScheme.error) }

    var imageRequest by remember { mutableIntStateOf(0) }
    var voiceRequest by remember { mutableIntStateOf(0) }
    val image = key(imageRequest) { trialMaterial(form, CompanionKind.APPEARANCE, model::material) }
    val personality = key(voiceRequest) { trialMaterial(form, CompanionKind.PERSONALITY, model::material) }
    CompanionJournal(form, model)
    CompanionTrial(image, personality, form.cast, form.mode, form.canChooseMotion && form.autonomousMotion)
    if (image == TrialMaterial.Unavailable || personality == TrialMaterial.Unavailable) {
        TextButton(onClick = {
            if (image == TrialMaterial.Unavailable) imageRequest++
            if (personality == TrialMaterial.Unavailable) voiceRequest++
        }, enabled = enabled, modifier = Modifier.testTag("trial-load-again")) {
            Text(stringResource(R.string.companion_retry))
        }
    }
    for (kind in CompanionKind.entries) SlotPicker(kind, form, model, enabled)
    Text(stringResource(R.string.companion_display), style = MaterialTheme.typography.titleMedium)
    Column {
        for (mode in CompanionMode.entries) {
            val label = modeLabel(mode)
            FilterChip(selected = form.mode == mode, onClick = { model.mode(form, mode) },
                label = { Text(label) }, enabled = enabled)
        }
    }
    if (form.canChooseMotion) {
        Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("companion-autonomous-motion")
            .toggleable(value = form.autonomousMotion, enabled = enabled, role = Role.Switch,
                onValueChange = { model.motion(form, it) }).padding(vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(stringResource(R.string.companion_autonomous_motion), style = MaterialTheme.typography.bodyLarge)
                Text(stringResource(R.string.companion_autonomous_motion_summary), style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Spacer(Modifier.width(12.dp))
            Switch(checked = form.autonomousMotion, onCheckedChange = null, enabled = enabled)
        }
    }
    val ready = form.canApply && image.available && personality.available
    Button({ model.apply(form) }, enabled = enabled && ready, modifier = Modifier.fillMaxWidth().testTag("companion-apply")) {
        Text(stringResource(R.string.companion_apply))
    }
    if (form.appearance.frozen != null || form.personality.frozen != null) {
        Text(stringResource(R.string.companion_install_before_apply), style = MaterialTheme.typography.bodySmall)
    }
    OutlinedButton({ model.disable(form) }, enabled = enabled && selection?.mode != CompanionMode.OFF,
        modifier = Modifier.fillMaxWidth().testTag("companion-disable")) { Text(stringResource(R.string.companion_disable)) }
    if (form.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
    form.notice?.let {
        Text(stringResource(when (it) {
            CompanionForm.Notice.VERSION -> R.string.companion_format_version
            CompanionForm.Notice.CONFLICT -> R.string.companion_version_conflict
            CompanionForm.Notice.DAMAGED -> R.string.companion_file_damaged
            CompanionForm.Notice.LIMIT -> R.string.companion_quota
            CompanionForm.Notice.INSTALLED -> R.string.companion_installed
            CompanionForm.Notice.APPLIED -> R.string.companion_applied
            CompanionForm.Notice.REMOVED -> R.string.companion_version_removed
            CompanionForm.Notice.DISABLED -> R.string.companion_disabled
            CompanionForm.Notice.FAILED -> R.string.companion_failed
            CompanionForm.Notice.RECHECK -> R.string.companion_recheck
        }))
    }
}

private fun CompanionActor?.label() = when (this) {
    CompanionActor.PANDA -> R.string.companion_panda
    CompanionActor.CAT -> R.string.companion_cat
    null -> R.string.companion_unknown_builtin
}

private fun CompanionTemperament?.label() = when (this) {
    CompanionTemperament.QUIET -> R.string.companion_quiet
    CompanionTemperament.CALM -> R.string.companion_calm
    CompanionTemperament.HURRIED -> R.string.companion_hurried
    CompanionTemperament.PLAYFUL -> R.string.companion_playful
    CompanionTemperament.GENTLE -> R.string.companion_gentle
    CompanionTemperament.TACITURN -> R.string.companion_taciturn
    CompanionTemperament.SHY -> R.string.companion_shy
    null -> R.string.companion_unknown_builtin
}

private fun CompanionEntry.label() = "$name · r$revision"
@Composable
private fun modeLabel(mode: CompanionMode) = stringResource(when (mode) {
    CompanionMode.FULL -> R.string.companion_full
    CompanionMode.COMPACT -> R.string.companion_compact
    CompanionMode.OFF -> R.string.companion_off
})

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SlotPicker(kind: CompanionKind, form: CompanionForm, model: CompanionSettingsViewModel, enabled: Boolean) {
    val image = kind == CompanionKind.APPEARANCE
    val title = stringResource(if (image) R.string.companion_appearance else R.string.companion_personality)
    val builtin = stringResource(if (image) form.cast.actor.label() else form.cast.temperament.label())
    val draft = form.slot(kind)
    var removing by remember(form.access) { mutableStateOf<CompanionEntry?>(null) }
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            val frozen = draft.frozen
            Text(stringResource(R.string.companion_trying, frozen?.let { "${it.name} · r${it.revision}" } ?: draft.entry?.label() ?: builtin))
            if (frozen != null) {
                Text(stringResource(R.string.companion_features, frozen.formatVersion, frozen.features.sorted().joinToString(", ")))
                Button({ model.install(form, kind) }, enabled = enabled) { Text(stringResource(R.string.companion_install)) }
            }
            Text(stringResource(R.string.companion_builtin), style = MaterialTheme.typography.labelMedium)
            val local = frozen == null && draft.entry == null
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (image) {
                    for (actor in CompanionActor.entries) {
                        FilterChip(selected = local && form.cast.actor == actor, onClick = { model.chooseActor(form, actor) },
                            label = { Text(stringResource(actor.label())) }, enabled = enabled,
                            modifier = Modifier.testTag("companion-actor-${actor.name}"))
                    }
                } else {
                    for (temperament in CompanionTemperament.entries) {
                        FilterChip(selected = local && form.cast.temperament == temperament,
                            onClick = { model.chooseTemperament(form, temperament) },
                            label = { Text(stringResource(temperament.label())) }, enabled = enabled,
                            modifier = Modifier.testTag("companion-temperament-${temperament.name}"))
                    }
                }
            }
            OutlinedButton({ model.pick(form, kind) }, enabled = enabled,
                modifier = Modifier.testTag(if (image) "companion-pick-appearance" else "companion-pick-personality")) {
                Text(stringResource(if (image) R.string.companion_import_image else R.string.companion_import_personality))
            }
            if (form.catalog.entries.any { it.kind == kind }) {
                Text(stringResource(R.string.companion_imported), style = MaterialTheme.typography.labelMedium)
            }
            form.catalog.entries.filter { it.kind == kind }.forEach { entry ->
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    TextButton({ model.choose(form, kind, entry) }, Modifier.weight(1f), enabled = enabled) { Text(entry.label()) }
                    TextButton({ removing = entry }, enabled = enabled && entry != form.catalog.selection?.appearance &&
                        entry != form.catalog.selection?.personality) { Text(stringResource(R.string.companion_delete)) }
                }
            }
        }
    }
    removing?.let { target ->
        AlertDialog(onDismissRequest = { removing = null }, title = { Text(stringResource(R.string.companion_delete_title, target.label())) },
            confirmButton = { TextButton({ removing = null; model.delete(form, target) }) { Text(stringResource(R.string.companion_delete)) } },
            dismissButton = { TextButton({ removing = null }) { Text(stringResource(R.string.action_cancel)) } })
    }
}
