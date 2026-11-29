package com.dayforge.ui.components

import com.dayforge.util.NumericInputUtils

/** Apply the field's existing precision only to complete, ordinary decimal edits.
 * An incomplete draft and other spellings accepted by the storage parser keep their text. */
internal fun linkedMetricEdit(text: String, decimalPlaces: Int): String {
    if (text.any { it !in '0'..'9' && it != '.' && it != '-' } ||
        NumericInputUtils.parseFiniteDouble(text) == null) return text
    val filtered = NumericInputUtils.filterNumericInput(text, decimalPlaces)
    // At zero precision, truncating a leading-dot fraction must still produce a signed value.
    return if (filtered.isEmpty() || filtered == "-") filtered + "0" else filtered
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
