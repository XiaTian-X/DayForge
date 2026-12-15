package com.dayforge.ui.components

import com.dayforge.domain.model.MetricWriteRules
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.Button
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.dayforge.R
import com.dayforge.util.NumericInputUtils
import java.util.Locale

/**
 * MetricValueInput dialog for recording metric values with optional notes.
 *
 * Per D-12 to D-14:
 * - Dialog for inputting value + optional note
 * - Uses a compact numeric-entry dialog
 * - Save to MetricLogEntity via onConfirm callback
 *
 * @param metricName Display name of the metric
 * @param unit Unit of measurement (e.g., "kg", "steps")
 * @param decimalPlaces Number of decimal places allowed (0 for integers)
 * @param currentValue Latest recorded value, null if none
 * @param targetValue Optional target value for context display
 * @param targetDirection Optional direction ("increase", "decrease", "range") for display
 * @param targetValueUpper Upper endpoint when the metric has a range target
 * @param onConfirm Callback with (value, note) when user confirms
 * @param onDismiss Callback when user dismisses dialog
 */
@Composable
fun MetricValueInput(
    metricName: String,
    unit: String,
    decimalPlaces: Int,
    currentValue: Double?,
    targetValue: Double?,
    targetDirection: String?,
    onConfirm: (value: Double, note: String) -> Unit,
    onDismiss: () -> Unit,
    busy: Boolean = false,
    targetValueUpper: Double? = null,
    currentValueUnit: String = unit
) {
    val context = LocalContext.current
    var inputValue by rememberSaveable { mutableStateOf("") }
    var noteValue by rememberSaveable { mutableStateOf("") }
    val currentBusy by rememberUpdatedState(busy)
    val parsedValue = MetricWriteRules.parse(inputValue)
    val validationError = if (inputValue.isNotEmpty() && parsedValue == null)
        stringResource(R.string.metric_input_error_invalid_number) else null

    // Build context text showing current/target info
    val contextText = buildString {
        currentValue?.let { current ->
            append(context.getString(R.string.metric_input_current, formatMetricValue(current, decimalPlaces), currentValueUnit))
        }
        targetValue?.let { target ->
            if (isNotEmpty()) append(" | ")
            val lower = formatMetricValue(target, decimalPlaces)
            if (targetDirection == "range") {
                val bounds = targetValueUpper?.let { "$lower - ${formatMetricValue(it, decimalPlaces)}" } ?: lower
                append(context.getString(R.string.metric_input_target_range_format, bounds, unit))
            } else {
                append(context.getString(R.string.metric_input_target_format, lower, unit))
            }
        }
    }

    AlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        title = {
            Text(
                text = stringResource(R.string.metric_input_title),
                style = MaterialTheme.typography.headlineSmall
            )
        },
        text = {
            Column {
                // Metric name
                Text(
                    text = metricName,
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.primary
                )

                // Context info (current/target)
                if (contextText.isNotEmpty()) {
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = contextText,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }

                Spacer(modifier = Modifier.height(16.dp))

                // Value input
                OutlinedTextField(
                    enabled = !busy,
                    value = inputValue,
                    onValueChange = { newValue ->
                        if (!currentBusy) inputValue = NumericInputUtils.editMetricValue(newValue, decimalPlaces)
                    },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                    placeholder = { Text(stringResource(R.string.metric_input_enter_value)) },
                    isError = validationError != null,
                    supportingText = validationError?.let { { Text(it) } },
                    suffix = { Text(unit) }
                )

                Spacer(modifier = Modifier.height(8.dp))

                // Note input (optional)
                OutlinedTextField(
                    enabled = !busy,
                    value = noteValue,
                    onValueChange = { if (!currentBusy) noteValue = it },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                    placeholder = { Text(stringResource(R.string.metric_input_note_optional)) },
                    supportingText = { Text(stringResource(R.string.metric_input_note_hint)) }
                )
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    if (!currentBusy) MetricWriteRules.parse(inputValue)?.let { value ->
                        onConfirm(value, noteValue.trim())
                    }
                },
                enabled = !busy && parsedValue != null
            ) {
                if (busy) androidx.compose.material3.CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                else Text(text = stringResource(R.string.metric_record_value))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, enabled = !busy) {
                Text(text = stringResource(R.string.action_cancel))
            }
        }
    )
}

/**
 * Formats a metric value according to its decimal places setting.
 */
private fun formatMetricValue(value: Double, decimalPlaces: Int): String {
    return if (decimalPlaces == 0) {
        value.toLong().toString()
    } else {
        String.format(Locale.getDefault(), "%.${decimalPlaces}f", value)
    }
}
