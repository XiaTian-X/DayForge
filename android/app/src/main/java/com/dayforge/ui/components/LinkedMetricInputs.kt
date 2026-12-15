package com.dayforge.ui.components

import com.dayforge.ui.metrics.SavedMetricSubmission
import com.dayforge.domain.model.MetricWriteRules
import com.dayforge.util.NumericInputUtils
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.StateFlow

/** A completed delivery may still have outer preference/close work. In-flight or missing
 * submissions cannot be continued by a stale rendered button. */
internal fun canLeaveSavedLinkedMetrics(phase: MetricSubmissionPhase?) =
    phase == MetricSubmissionPhase.SAVED_PENDING || phase == MetricSubmissionPhase.DELIVERED

internal fun canContinueLinkedMetrics(phase: MetricSubmissionPhase?, rendered: SavedMetricSubmission?,
    current: (() -> SavedMetricSubmission?)?): Boolean =
    canLeaveSavedLinkedMetrics(phase) &&
        rendered != null && current?.invoke() === rendered

/** Called after the previous draft job was drained. A suspended final flush must not
 * turn into a new recording after another owner has begun saving or delivery. */
internal suspend fun withEditableLinkedMetricDraft(progress: StateFlow<MetricSubmissionPhase?>?,
    flush: suspend () -> Unit, action: suspend () -> Unit) {
    if (progress?.value != null) return
    flush()
    currentCoroutineContext().ensureActive()
    if (progress?.value == null) action()
}

internal class LinkedMetricInputs private constructor(
    val invalidIds: Set<Long>,
    val submission: List<MetricValueInput>?
) {
    companion object {
        fun validate(draft: List<MetricInputState>,
            committed: Map<Long, Pair<String, String>> = emptyMap()): LinkedMetricInputs {
            // Let an unchanged historical group reach the repository's original receipt checks.
            // Any edited value, note or selection must satisfy the current new-write rules.
            val selected = draft.filter { it.inputValue.isNotBlank() }
            val replay = committed.isNotEmpty() && selected.size == committed.size &&
                selected.associate { it.metricId to (it.inputValue to it.note) } == committed
            val invalid = mutableSetOf<Long>()
            val values = mutableListOf<MetricValueInput>()
            for (field in selected) {
                val value = if (replay) NumericInputUtils.parseFiniteDouble(field.inputValue)
                    else MetricWriteRules.parse(field.inputValue)
                if (value == null) invalid.add(field.metricId)
                else values.add(MetricValueInput(field.metricId, value, field.note))
            }
            return LinkedMetricInputs(invalid, values.takeIf { it.isNotEmpty() && invalid.isEmpty() })
        }
    }
}
