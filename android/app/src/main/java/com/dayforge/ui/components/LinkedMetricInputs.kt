package com.dayforge.ui.components

import com.dayforge.ui.metrics.SavedMetricSubmission
import com.dayforge.util.NumericInputUtils
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.StateFlow

/** Apply the field's existing precision only to complete, ordinary decimal edits.
 * An incomplete draft and other spellings accepted by the storage parser keep their text. */
internal fun linkedMetricEdit(text: String, decimalPlaces: Int): String {
    val trimmed = text.trim()
    val decimal = trimmed.removePrefix("+")
    if (decimal.any { it !in '0'..'9' && it != '.' && it != '-' } ||
        NumericInputUtils.parseFiniteDouble(trimmed) == null) return text
    val filtered = NumericInputUtils.filterNumericInput(decimal, decimalPlaces)
    // At zero precision, truncating a leading-dot fraction must still produce a signed value.
    val result = if (filtered.isEmpty() || filtered == "-") filtered + "0" else filtered
    if (result == decimal) return text
    val start = text.indexOf(trimmed) + trimmed.length - decimal.length
    return text.replaceRange(start, start + decimal.length, result)
}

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
        fun validate(draft: List<MetricInputState>): LinkedMetricInputs {
            val invalid = mutableSetOf<Long>()
            val values = mutableListOf<MetricValueInput>()
            for (field in draft) {
                if (field.inputValue.isBlank()) continue
                val value = NumericInputUtils.parseFiniteDouble(field.inputValue)
                if (value == null) invalid.add(field.metricId)
                else values.add(MetricValueInput(field.metricId, value, field.note))
            }
            return LinkedMetricInputs(invalid, values.takeIf { it.isNotEmpty() && invalid.isEmpty() })
        }
    }
}
