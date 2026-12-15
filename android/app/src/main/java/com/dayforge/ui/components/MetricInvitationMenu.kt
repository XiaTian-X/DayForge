package com.dayforge.ui.components

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.AlertDialog
import androidx.compose.foundation.layout.Column
import com.dayforge.data.local.DatabaseObjectSelection
import com.dayforge.data.repository.LegacyTimerGoalReview
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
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
    stops: List<PageTimerStop>, onOpenStop: suspend (PageTimerStop, Boolean?) -> LegacyTimerGoalReview?,
    onViewHabit: (DatabaseObjectSelection) -> Unit) {
    val total = items.size + stops.size
    if (total == 0) return
    var expanded by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    var reviewed by remember { mutableStateOf<Pair<PageTimerStop, LegacyTimerGoalReview>?>(null) }
    fun openStop(entry: PageTimerStop, complete: Boolean? = null) {
        // Keep the menu's cancellation lifetime, but enter the database operation on
        // Main. A frame interceptor can otherwise resume after the operation's
        // thread context has been restored, losing the original database binding.
        scope.launch(Dispatchers.Main.immediate) {
            val review = onOpenStop(entry, complete)
            reviewed = if (review == null || !entry.publication.isCurrentInMemory()) null else entry to review
        }
    }
    reviewed?.let { (entry, review) ->
        if (entry.publication.isCurrentInMemory() && stops.any { entry.matches(it) }) {
            val writable = review == LegacyTimerGoalReview.READY
            AlertDialog(onDismissRequest = { reviewed = null }, title = { Text(entry.name) },
                text = { Text(stringResource(when (review) {
                    LegacyTimerGoalReview.PREVIOUS_LOGIN -> R.string.timer_review_previous_login
                    LegacyTimerGoalReview.READY -> R.string.timer_goal_review_choice
                    LegacyTimerGoalReview.EDITOR_REQUIRED -> R.string.timer_goal_review_editor
                    LegacyTimerGoalReview.ORIGINAL_PLAN_UNAVAILABLE -> R.string.timer_goal_review_plan
                })) }, confirmButton = {
                    if (writable) Column {
                        TextButton(onClick = { reviewed = null; openStop(entry, true) }) {
                            Text(stringResource(R.string.action_confirm_complete))
                        }
                        TextButton(onClick = { reviewed = null; openStop(entry, false) }) {
                            Text(stringResource(R.string.action_continue_checkin))
                        }
                    } else TextButton(onClick = {
                        reviewed = null
                        onViewHabit(DatabaseObjectSelection.habit(entry.habitId, entry.habitUuid, entry.publication))
                    }) { Text(stringResource(R.string.timer_goal_review_details)) }
                }, dismissButton = { TextButton(onClick = { reviewed = null }) { Text(stringResource(R.string.action_cancel)) } })
        }
    }
    Box(Modifier.companionBounds()) {
        TextButton(onClick = { when {
            total > 1 -> expanded = true
            items.isNotEmpty() -> onOpen(items.single())
            else -> openStop(stops.single())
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
                DropdownMenuItem(text = { Text(stopLabel(stop)) }, onClick = { expanded = false; openStop(stop) })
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
    if (entry is PageTimerStop.LegacyReminder) return stringResource(R.string.timer_review_old_reminder, entry.name)
    val whenStopped = java.text.DateFormat.getDateTimeInstance(java.text.DateFormat.SHORT, java.text.DateFormat.SHORT)
        .format(java.util.Date(requireNotNull(entry.stoppedAt)))
    val action = when {
        entry is PageTimerStop.Earlier -> R.string.timer_review_previous_stop
        entry is PageTimerStop.Active && entry.stop.goalPending -> R.string.followup_timer_goal
        entry is PageTimerStop.Active && entry.stop.metricStage == "saved" -> R.string.followup_timer_deliver
        else -> R.string.followup_fill_metric
    }
    return stringResource(action, entry.name) + " · " + whenStopped
}
