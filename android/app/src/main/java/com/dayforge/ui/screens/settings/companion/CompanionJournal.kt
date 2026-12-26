package com.dayforge.ui.screens.settings.companion

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.dayforge.R
import com.dayforge.data.companion.*
import com.dayforge.data.repository.CompanionMemory
import com.dayforge.ui.companion.GrowthActor
import com.dayforge.ui.companion.GrowthStage

/** The account album is separate from every fictional scene and from the unapplied draft. */
@Composable
internal fun CompanionJournal(form: CompanionForm, model: CompanionSettingsViewModel) {
    var expanded by remember(form.access) { mutableStateOf(false) }
    var retry by remember(form.access) { mutableIntStateOf(0) }
    if (!model.hasJournal) return
    val label = if (expanded) R.string.journal_close else R.string.journal_title
    OutlinedButton({ expanded = !expanded }, modifier = Modifier.fillMaxWidth().testTag("journal-toggle")) {
        Text(stringResource(label))
    }
    if (!expanded) return
    key(form.access, retry) {
        var page by remember { mutableStateOf<MemoryPage?>(null) }
        DisposableEffect(model, form.access) {
            val observation = model.openJournal(form.access) { page = it }
            onDispose { observation.cancel() }
        }
        val verified = page?.takeIf { it.readable() && it.access === form.access }
        if (verified == null || verified.album.incomplete) {
            Text(stringResource(R.string.journal_recheck), style = MaterialTheme.typography.bodyMedium)
            TextButton({ retry++ }) { Text(stringResource(R.string.companion_retry)) }
        }
        if (verified != null) {
            JournalContents(verified, form.catalog.selection, !form.busy && form.picker == null) { on ->
                model.wear(form, verified, on)
            }
        }
    }
}

@Composable
internal fun JournalContents(page: MemoryPage, applied: CompanionSelection?, enabled: Boolean, wear: (Boolean) -> Unit) {
    if (!page.readable()) return
    val album = page.album
    if (album.entries.isEmpty() && !album.incomplete) {
        Text(stringResource(R.string.journal_empty), Modifier.testTag("journal-empty"))
        return
    }
    Column(Modifier.fillMaxWidth().drawWithContent { if (page.readable()) drawContent() },
        verticalArrangement = Arrangement.spacedBy(10.dp)) {
        if (page.available) {
            val wearing = page.wearing()
            val actor = applied?.cast?.actor?.takeIf {
                applied.mode == CompanionMode.FULL && applied.appearance == null
            }
            Surface(Modifier.fillMaxWidth().testTag("journal-leaf"),
                shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.secondaryContainer) {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        if (wearing && actor != null) {
                            GrowthActor(actor, requireNotNull(applied).cast.temperament.takeIf { applied.personality == null }
                                ?: CompanionTemperament.QUIET, GrowthStage.OPEN, 68.dp, leaf = true)
                        } else JournalLeaf()
                        Column(Modifier.weight(1f)) {
                            Text(stringResource(R.string.album_leaf), style = MaterialTheme.typography.titleMedium)
                            Text(stringResource(if (wearing && actor != null) R.string.journal_worn
                                else if (wearing) R.string.journal_kept else R.string.journal_origin),
                                style = MaterialTheme.typography.bodyMedium)
                        }
                    }
                    Button(onClick = { if (page.live()) wear(!wearing) }, enabled = enabled,
                        modifier = Modifier.testTag("journal-equip").fillMaxWidth()) {
                        Text(stringResource(if (wearing) R.string.journal_remove else R.string.journal_equip))
                    }
                }
            }
        }
        for (entry in album.entries) key(entry.head) { MemoryEntry(entry) }
    }
}

@Composable
private fun MemoryEntry(entry: CompanionMemory) {
    HorizontalDivider()
    Column(Modifier.fillMaxWidth().testTag("journal-round-${entry.head.roundUuid}"),
        verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(stringResource(R.string.journal_round, entry.title, entry.head.generation.toLong() + 1L),
            style = MaterialTheme.typography.titleMedium)
        Text(stringResource(R.string.journal_original, entry.confirmedDays, entry.target),
            style = MaterialTheme.typography.bodyMedium)
        Text(stringResource(if (entry.qualified) R.string.journal_verified else R.string.journal_corrected, entry.days),
            style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun JournalLeaf() {
    val ink = MaterialTheme.colorScheme.onSecondaryContainer
    val fill = MaterialTheme.colorScheme.tertiaryContainer
    Canvas(Modifier.size(54.dp)) {
        val u = size.width / 54f
        val blade = Path().apply {
            moveTo(10*u, 42*u)
            cubicTo(6*u, 26*u, 17*u, 12*u, 46*u, 8*u)
            cubicTo(43*u, 34*u, 31*u, 45*u, 10*u, 42*u)
            close()
        }
        drawPath(blade, fill)
        drawPath(blade, ink, style = Stroke(2*u))
        drawLine(ink, Offset(6*u, 46*u), Offset(35*u, 19*u), 2*u)
    }
}
