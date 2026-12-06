package com.dayforge.ui.components

import com.dayforge.util.NumericInputUtils.editMetricValue
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.error
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.dayforge.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.StateFlow

/**
 * State for a single metric input in the post-check-in dialog.
 *
 * @param metricId The ID of the metric
 * @param name The display name of the metric
 * @param unit The unit of measurement
 * @param decimalPlaces Number of decimal places allowed
 * @param inputValue Current input value as string
 * @param note Optional note for this record
 */
data class MetricInputState(
    val metricId: Long,
    val name: String,
    val unit: String,
    val decimalPlaces: Int,
    val inputValue: String = "",
    val note: String = ""
)

/** A validated metric value submitted by the dialog. */
data class MetricValueInput(
    val metricId: Long,
    val value: Double,
    val note: String = ""
)

/** Current-operation display only. DELIVERED means the original T2 returned, not ACK or a rendered frame. */
enum class MetricSubmissionPhase { SAVING, SAVED_DELIVERING, SAVED_PENDING, DELIVERED }

/** Optional presentation-only suspension. Callers retain ownership of validation and
 * cancellation; this value never authorizes personal content or a business operation. */
data class PostCheckInDialogPresentation(
    val showContent: Boolean,
    val waitingText: String,
    val onWaitingDismiss: () -> Unit
)

/**
 * Dialog for recording linked metrics after habit check-in.
 *
 * Per METRIC-09: Prompts user to record linked metrics after checking in.
 * Per D-15 to D-19:
 * - D-15: Dialog appears after check-in for habits with linked metrics
 * - D-16: Dialog shows all linked metrics with promptOnComplete=true
 * - D-17: Inline input for recording values
 * - D-18: "不再询问" checkbox per habit
 * - D-19: "记录" and "跳过" buttons
 *
 * @param habitName The name of the habit that was checked in
 * @param linkedMetrics List of linked metrics to display
 * @param onRecord Callback that submits all valid values as one operation
 * @param onSkip Callback when user skips recording
 * @param onDismiss Callback to dismiss the dialog
 */
@Composable
fun PostCheckInDialog(
    habitName: String,
    linkedMetrics: List<LinkedMetricInfo>,
    onRecord: suspend (values: List<MetricValueInput>, neverAskAgain: Boolean) -> Unit,
    onSkip: suspend (neverAskAgain: Boolean) -> Unit,
    onDismiss: suspend () -> Unit,
    modifier: Modifier = Modifier,
    initialInputs: Map<Long, Pair<String, String>> = emptyMap(),
    promptIdentity: String? = null,
    onDraftChange: suspend (List<MetricInputState>) -> Unit = {},
    onRefreshMetadata: (suspend () -> Unit)? = null,
    missingTargets: List<String> = emptyList(),
    presentation: PostCheckInDialogPresentation? = null,
    submissionProgress: StateFlow<MetricSubmissionPhase?>? = null,
    savedSubmission: (() -> com.dayforge.ui.metrics.SavedMetricSubmission?)? = null,
    onContinue: (suspend () -> Unit)? = null,
    countInputDraft: com.dayforge.ui.metrics.CountMetricInputDraft? = null,
    allowNeverAsk: Boolean = true,
    sourcePublication: com.dayforge.data.local.DatabaseEpochPublication? = null
) {
    val visit = com.dayforge.ui.companion.currentCompanionVisit()
    val showContent = presentation?.showContent != false
    val submissionPhase = submissionProgress?.let { progress ->
        key(progress) { progress.collectAsState().value }
    }
    fun savedNow() = submissionProgress?.value in setOf(MetricSubmissionPhase.SAVED_DELIVERING,
        MetricSubmissionPhase.SAVED_PENDING, MetricSubmissionPhase.DELIVERED)
    val savedPhase = submissionPhase in setOf(MetricSubmissionPhase.SAVED_DELIVERING,
        MetricSubmissionPhase.SAVED_PENDING, MetricSubmissionPhase.DELIVERED)
    val saved = if (savedPhase) savedSubmission?.invoke() else null
    val editorIdentity: Any? = countInputDraft ?: promptIdentity
    val retainedDraft = remember(editorIdentity, linkedMetrics, showContent) {
        if (showContent) countInputDraft?.snapshot(linkedMetrics) else null
    }
    var neverAskAgain by remember(editorIdentity, showContent, allowNeverAsk) { mutableStateOf(allowNeverAsk && retainedDraft?.neverAskAgain == true) }
    var busy by remember(editorIdentity, showContent) { mutableStateOf(false) }
    fun busyNow() = busy || submissionProgress?.value in setOf(MetricSubmissionPhase.SAVING, MetricSubmissionPhase.SAVED_DELIVERING)
    val processing = busy || submissionPhase in setOf(MetricSubmissionPhase.SAVING, MetricSubmissionPhase.SAVED_DELIVERING)
    // Retire the previous editor’s callbacks when its count prompt or presentation is replaced.
    val scope = if (presentation == null && countInputDraft == null) rememberCoroutineScope()
        else key(editorIdentity, showContent) { rememberCoroutineScope() }
    val context = androidx.compose.ui.platform.LocalContext.current
    var draftJob by remember(editorIdentity, showContent) { mutableStateOf<kotlinx.coroutines.Job?>(null) }
    fun submit(block: suspend () -> Unit) {
        if (!scope.isActive || busyNow()) return
        busy = true // Set before launching: even two callbacks before recomposition cannot submit twice.
        scope.launch {
            try {
                draftJob?.cancel(); draftJob?.join()
                // Keep editor cancellation and click ordering. Enter source-bound callbacks
                // on Main so frame deferral cannot resume them without their thread context.
                withContext(Dispatchers.Main.immediate) { block() }
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                withContext(Dispatchers.Main.immediate) {
                    android.widget.Toast.makeText(context, com.dayforge.ui.actionFailureMessage(context, error),
                        android.widget.Toast.LENGTH_LONG).show()
                }
            } finally { busy = false }
        }
    }

    // State for each metric's input
    val inputStates = remember(editorIdentity, linkedMetrics, showContent) {
        if (!showContent) return@remember emptyList()
        val inputs = if (countInputDraft == null) initialInputs else retainedDraft?.inputs.orEmpty()
        linkedMetrics.map { info ->
            mutableStateOf(
                MetricInputState(
                    metricId = info.metricId,
                    name = info.metricName,
                    unit = info.unit,
                    decimalPlaces = info.decimalPlaces,
                    inputValue = inputs[info.metricId]?.first.orEmpty(),
                    note = inputs[info.metricId]?.second.orEmpty()
                )
            )
        }
    }

    fun validate(draft: List<MetricInputState>) =
        LinkedMetricInputs.validate(draft, countInputDraft?.committedInputs().orEmpty())
    val validation = if (showContent && !savedPhase) validate(inputStates.map { it.value }) else null

    AlertDialog(
        modifier = modifier,
        onDismissRequest = {
            if (!showContent) requireNotNull(presentation).onWaitingDismiss()
            else submit {
                if (savedPhase) {
                    if (canLeaveSavedLinkedMetrics(submissionProgress?.value)) onDismiss()
                } else withEditableLinkedMetricDraft(submissionProgress,
                    flush = { onDraftChange(inputStates.map { it.value }) }, action = { onDismiss() })
            }
        },
        title = {
            if (showContent) Text(
                text = stringResource(R.string.post_checkin_title),
                style = MaterialTheme.typography.headlineSmall
            )
        },
        text = {
            val session = visit?.editorSession
            if (showContent && !savedPhase && linkedMetrics.isNotEmpty() && sourcePublication != null && session != null) {
                // Read the dialog's window; its underlying Activity window loses focus while the editor is open.
                val view = androidx.compose.ui.platform.LocalView.current
                val owner = androidx.lifecycle.compose.LocalLifecycleOwner.current
                DisposableEffect(visit, sourcePublication, view, owner) {
                    val editor = com.dayforge.domain.service.ForegroundMetricEditors.register(session) {
                        view.isAttachedToWindow && view.hasWindowFocus() &&
                            owner.lifecycle.currentState == androidx.lifecycle.Lifecycle.State.RESUMED &&
                            sourcePublication.isCurrentInMemory() && visit.ownsEditor()
                    }
                    onDispose { editor.close() }
                }
            }
            if (!showContent) {
                Text(requireNotNull(presentation).waitingText)
            } else Column(
                modifier = Modifier.verticalScroll(rememberScrollState())
            ) {
                // Dialog message
                Text(
                    text = stringResource(R.string.post_checkin_message, habitName),
                    style = MaterialTheme.typography.bodyMedium
                )

                Spacer(modifier = Modifier.height(16.dp))
                if (missingTargets.isNotEmpty()) {
                    Text(stringResource(R.string.once_metrics_missing, missingTargets.joinToString()),
                        color = MaterialTheme.colorScheme.error)
                }

                // A missing display copy is not permission to edit or infer saved values.
                if (savedPhase && saved == null) Text(stringResource(R.string.metric_submission_saved_input_missing),
                    color = MaterialTheme.colorScheme.error)
                // Inline input for each metric (D-17)
                if (!savedPhase || saved != null) linkedMetrics.forEachIndexed { index, info ->
                    val state = inputStates[index]
                    val invalid = validation?.invalidIds?.contains(info.metricId) == true
                    val inputError = if (invalid) stringResource(R.string.metric_input_error_invalid_number) else null

                    OutlinedTextField(
                        isError = invalid,
                        supportingText = inputError?.let { { Text(it) } },
                        enabled = !processing && !savedPhase,
                        value = if (savedPhase) saved?.values?.singleOrNull { it.metricId == info.metricId }?.value?.toString().orEmpty()
                            else state.value.inputValue,
                        onValueChange = input@ { newValue ->
                            if (busyNow() || savedNow()) return@input
                            val edited = editMetricValue(newValue, state.value.decimalPlaces)
                            if (!scope.isActive || countInputDraft?.edit(linkedMetrics, index, edited, state.value.note) == false) return@input
                            state.value = state.value.copy(inputValue = edited)
                            val draft = inputStates.map { it.value }
                            val previous = draftJob
                            previous?.cancel()
                            draftJob = scope.launch {
                                previous?.join()
                                if (submissionProgress?.value != null) return@launch
                                try {
                                    withContext(Dispatchers.Main.immediate) { onDraftChange(draft) }
                                } catch (error: Exception) {
                                    if (error is CancellationException) throw error
                                    android.widget.Toast.makeText(context, context.getString(R.string.metric_error_record_failed,
                                        error.message.orEmpty()), android.widget.Toast.LENGTH_LONG).show()
                                }
                            }
                        },
                        label = { Text("${info.metricName} (${info.unit})") },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        singleLine = true,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 4.dp)
                            .semantics { if (inputError != null) error(inputError) }
                    )
                }

                Spacer(modifier = Modifier.height(8.dp))

                onRefreshMetadata?.let { refresh ->
                    TextButton(onClick = { submit {
                        withEditableLinkedMetricDraft(submissionProgress,
                            flush = { onDraftChange(inputStates.map { it.value }) }, action = refresh)
                    } }, enabled = !processing && !savedPhase) { Text(stringResource(R.string.once_refresh_metrics)) }
                }

                if (submissionProgress != null) {
                    val status = when (submissionPhase) {
                        MetricSubmissionPhase.SAVING -> stringResource(R.string.metric_submission_saving)
                        MetricSubmissionPhase.SAVED_DELIVERING -> stringResource(R.string.metric_submission_saved_delivering)
                        MetricSubmissionPhase.SAVED_PENDING -> stringResource(R.string.metric_submission_saved_pending)
                        MetricSubmissionPhase.DELIVERED -> stringResource(R.string.metric_submission_delivered)
                        null -> if (processing) stringResource(R.string.metric_submission_processing) else " "
                    }
                    // Reserve the status area for this formal prompt; keep its window and inputs.
                    Text(status, style = MaterialTheme.typography.bodySmall, minLines = 2,
                        modifier = Modifier.fillMaxWidth())
                }

                // A session-only timer choice cannot persist a stable habit preference.
                if (allowNeverAsk) Row(
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Checkbox(
                        enabled = !processing && !savedPhase,
                        checked = saved?.neverAskAgain ?: neverAskAgain,
                        onCheckedChange = { selected ->
                            if (scope.isActive && !busyNow() && !savedNow() &&
                                countInputDraft?.selectNeverAskAgain(linkedMetrics, selected) != false) neverAskAgain = selected
                        }
                    )
                    Text(stringResource(R.string.post_checkin_dont_ask_again))
                }
            }
        },
        confirmButton = {
            if (showContent) Button(
                enabled = !processing && if (savedPhase) saved != null && onContinue != null
                    else validation?.submission != null,
                onClick = click@ {
                    if (savedPhase) {
                        val continuation = onContinue ?: return@click
                        fun canContinue() = canContinueLinkedMetrics(submissionProgress?.value, saved, savedSubmission)
                        if (!canContinue()) return@click
                        submit { if (canContinue()) continuation() }
                        return@click
                    }
                    if (submissionProgress?.value != null) return@click
                    val draft = inputStates.map { it.value }
                    val values = validate(draft).submission ?: return@click
                    val capturedNeverAskAgain = neverAskAgain
                    submit {
                        // Flush the draft and submit the values and choice captured by the same click.
                        withEditableLinkedMetricDraft(submissionProgress, flush = { onDraftChange(draft) },
                            action = { onRecord(values, capturedNeverAskAgain) })
                    }
                }
            ) {
                val recordLabel = stringResource(R.string.post_checkin_record)
                val continueLabel = stringResource(R.string.metric_submission_continue)
                val processingLabel = stringResource(R.string.metric_submission_processing)
                Box(contentAlignment = Alignment.Center) {
                    // Reserve the entire action area, including progress, before the first click.
                    listOf(recordLabel, continueLabel, processingLabel).forEach { label ->
                        Row(Modifier.alpha(0f).clearAndSetSemantics {}) {
                            Spacer(Modifier.size(18.dp)); Spacer(Modifier.width(8.dp)); Text(label)
                        }
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        if (processing) { CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp); Spacer(Modifier.width(8.dp)) }
                        Text(if (processing) processingLabel else if (savedPhase) continueLabel else recordLabel)
                    }
                }
            }
        },
        dismissButton = {
            if (!showContent) {
                TextButton(onClick = { requireNotNull(presentation).onWaitingDismiss() }) {
                    Text(stringResource(android.R.string.cancel))
                }
            } else TextButton(
                enabled = !processing,
                onClick = {
                    val choice = neverAskAgain
                    submit {
                        if (savedPhase) {
                            if (canLeaveSavedLinkedMetrics(submissionProgress?.value)) onDismiss()
                        } else if (submissionProgress?.value == null) onSkip(choice)
                    }
                }
            ) {
                Text(stringResource(if (savedPhase) R.string.metric_submission_later else R.string.post_checkin_skip))
            }
        }
    )
}
