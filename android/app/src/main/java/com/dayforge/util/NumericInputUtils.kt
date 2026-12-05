package com.dayforge.util

import com.dayforge.domain.model.MetricWriteRules
import java.math.BigDecimal
import java.text.DecimalFormatSymbols
import java.util.Locale

/**
 * Utility object for numeric input filtering.
 *
 * Provides functions to filter and validate numeric input strings,
 * handling decimal places, negative numbers, and multiple decimal points.
 */
object NumericInputUtils {

    /** Reject overflow and non-finite values that cannot be synchronized as JSON numbers. */
    fun parseFiniteDouble(input: String): Double? =
        input.trim().toDoubleOrNull()?.takeIf { it.isFinite() }

    /** An editable target must parse back to the stored value even when only its name is edited. */
    internal fun metricTargetText(value: Double?): String {
        if (value == null) return ""
        val text = value.toString()
        return if ('E' in text) BigDecimal.valueOf(value).stripTrailingZeros().toPlainString()
        else text.removeSuffix(".0")
    }

    internal fun editMetricTarget(text: String, decimalPlaces: Int, locale: Locale = Locale.getDefault()): String {
        val separator = DecimalFormatSymbols.getInstance(locale).decimalSeparator
        val draft = if (separator != '.' && '.' !in text) text.replace(separator, '.') else text
        return editMetricValue(draft, decimalPlaces)
    }

    internal fun validOptionalTargets(lower: String, upper: String): Boolean =
        listOf(lower, upper).all { it.isBlank() || MetricWriteRules.parse(it) != null }

    /** Apply the field's existing precision only to complete, ordinary decimal edits.
     * An incomplete draft and other spellings accepted by the storage parser keep their text. */
    internal fun editMetricValue(text: String, decimalPlaces: Int): String {
        val trimmed = text.trim()
        val decimal = trimmed.removePrefix("+")
        if (decimal.any { it !in '0'..'9' && it != '.' && it != '-' } ||
            MetricWriteRules.parse(trimmed) == null) return text
        val filtered = filterNumericInput(decimal, decimalPlaces)
        // At zero precision, truncating a leading-dot fraction must still produce a signed value.
        val result = if (filtered.isEmpty() || filtered == "-") filtered + "0" else filtered
        if (result == decimal) return text
        val start = text.indexOf(trimmed) + trimmed.length - decimal.length
        return text.replaceRange(start, start + decimal.length, result)
    }

    /**
     * Filter numeric input based on decimal places, preserving negative sign.
     *
     * Behavior:
     * - decimalPlaces = 0: only integers (0-9), negative sign allowed at start
     * - decimalPlaces > 0: allow one decimal point, max decimalPlaces digits after
     * - Negative sign allowed only at start
     * - Multiple decimal points: only first is kept
     * - Excess decimals are silently truncated
     *
     * @param input The input string to filter
     * @param decimalPlaces Maximum decimal places allowed (0 for integers only)
     * @return Filtered string respecting the decimal places constraint
     */
    fun filterNumericInput(input: String, decimalPlaces: Int): String {
        if (input.isEmpty()) return ""

        val allowedDecimalPlaces = decimalPlaces.coerceAtLeast(0)
        val isNegative = input.startsWith('-')
        val absInput = if (isNegative) input.substring(1) else input

        // Keep a lone minus while the user is in the middle of typing a negative value.
        if (isNegative && (absInput.isEmpty() || absInput.startsWith('-'))) {
            return "-"
        }

        val numericInput = absInput.filter { it.isDigit() || it == '.' }
        val firstDecimalIndex = numericInput.indexOf('.')

        val filtered = if (allowedDecimalPlaces == 0) {
            numericInput.substringBefore('.').filter(Char::isDigit)
        } else if (firstDecimalIndex >= 0) {
            val integerPart = numericInput.substring(0, firstDecimalIndex).filter(Char::isDigit)
            val fractionalPart = numericInput.substring(firstDecimalIndex + 1)
                .filter(Char::isDigit)
                .take(allowedDecimalPlaces)
            "$integerPart.$fractionalPart"
        } else {
            numericInput.filter(Char::isDigit)
        }

        return if (isNegative) "-$filtered" else filtered
    }
}
