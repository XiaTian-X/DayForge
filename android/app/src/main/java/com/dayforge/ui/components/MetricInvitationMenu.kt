package com.dayforge.ui.components

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.dayforge.ui.companion.companionBounds
import com.dayforge.ui.metrics.PageTimerStop
import com.dayforge.R
import com.dayforge.ui.metrics.MetricInvitation

@Composable
internal fun MetricInvitationMenu(items: List<MetricInvitation>, onOpen: (MetricInvitation) -> Unit,
    stops: List<PageTimerStop>, onOpenStop: (PageTimerStop) -> Unit) {
    val total = items.size + stops.size
    if (total == 0) return
    var expanded by remember { mutableStateOf(false) }
    Box(Modifier.companionBounds()) {
        TextButton(onClick = { when {
            total > 1 -> expanded = true
            items.isNotEmpty() -> onOpen(items.single())
            else -> onOpenStop(stops.single())
        } },
            modifier = Modifier.widthIn(max = 200.dp)) {
            Text(when {
                total > 1 -> stringResource(R.string.followup_metric_count, total)
                items.isNotEmpty() -> stringResource(R.string.followup_fill_metric, items.single().habitName)
                else -> stopLabel(stops.single())
            }, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            stops.forEach { stop ->
                DropdownMenuItem(text = { Text(stopLabel(stop)) }, onClick = { expanded = false; onOpenStop(stop) })
            }
            items.forEach { item ->
                DropdownMenuItem(text = { Text(stringResource(R.string.followup_fill_metric, item.habitName)) },
                    onClick = { expanded = false; onOpen(item) })
            }
        }
    }
}

@Composable
private fun stopLabel(entry: PageTimerStop): String {
    val whenStopped = java.text.DateFormat.getDateTimeInstance(java.text.DateFormat.SHORT, java.text.DateFormat.SHORT)
        .format(java.util.Date(entry.stop.stoppedAt))
    val action = when {
        entry.stop.goalPending -> R.string.followup_timer_goal
        entry.stop.metricStage == "saved" -> R.string.followup_timer_deliver
        else -> R.string.followup_fill_metric
    }
    return stringResource(action, entry.stop.habit.name) + " · " + whenStopped
}
