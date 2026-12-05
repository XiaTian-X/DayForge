package com.dayforge.domain.model

import java.math.BigDecimal
import java.math.RoundingMode

/** Only for new writes. Historical commands retain their original decoding and fingerprint. */
internal object MetricWriteRules {
    private val limit = BigDecimal("1e14")

    fun parse(raw: String): Double? {
        val text = raw.trim()
        val exact = text.toBigDecimalOrNull() ?: return null
        // Bound the magnitude before scaling. Preserve the original sign of a zero input.
        if (exact.abs() >= limit) return null
        val number = text.toDoubleOrNull()?.takeIf(Double::isFinite) ?: return null
        if (BigDecimal.valueOf(number).compareTo(exact) != 0) return null
        return number.takeIf { BigDecimal(it).setScale(6, RoundingMode.HALF_EVEN).compareTo(exact) == 0 }
    }

    fun accepts(value: Double): Boolean = value.isFinite() && parse(value.toString()) != null
}
