package com.dayforge.ui.metrics

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import com.dayforge.R
import com.dayforge.data.repository.TimerMetricStop

class TimerStopReview internal constructor(val stops: List<TimerMetricStop>, val legacy: Boolean, val history: List<String>)

@Composable
internal fun TimerFollowUpDialog(state: LinkedMetricPromptState, onChoose: (String) -> Unit,
    onFinishSaved: () -> Unit, onResolveLegacy: () -> Unit, onDismiss: () -> Unit) {
    val review = requireNotNull(state.timerReview)
    val saved = state.timerStop?.metricStage == "saved"
    AlertDialog(onDismissRequest = onDismiss, title = { Text(state.habitName) }, text = {
        Column(Modifier.verticalScroll(rememberScrollState())) {
            if (saved) Text(stringResource(R.string.timer_metrics_saved_message))
            if (review.legacy) {
                Text(stringResource(R.string.timer_metrics_historical_message))
                if (review.history.isEmpty()) Text(stringResource(R.string.timer_metrics_no_history))
            }
            review.history.forEach { Text(it) }
            review.stops.forEach { stop ->
                val whenStopped = java.text.DateFormat.getDateTimeInstance().format(java.util.Date(stop.stoppedAt))
                TextButton(onClick = { onChoose(stop.sessionUuid) }) {
                    Text(stringResource(if (stop.metricStage == "saved") R.string.timer_metrics_finish_time
                        else R.string.timer_metrics_fill_time, whenStopped))
                }
            }
        }
    }, confirmButton = {
        if (saved || review.legacy) TextButton(onClick = if (saved) onFinishSaved else onResolveLegacy) {
            Text(stringResource(if (saved) R.string.timer_metrics_finish else R.string.timer_metrics_review_done))
        }
    }, dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_cancel)) } })
}
