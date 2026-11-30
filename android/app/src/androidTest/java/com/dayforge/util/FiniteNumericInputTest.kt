package com.dayforge.util

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.runner.RunWith

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.util.Locale

@RunWith(AndroidJUnit4::class)
class FiniteNumericInputTest {
    @Test
    fun overflow_and_non_finite_input_are_rejected() {
        for (input in listOf("9".repeat(400), "-" + "9".repeat(400), "NaN", "Infinity", "-Infinity", "", "-")) {
            assertNull(input, NumericInputUtils.parseFiniteDouble(input))
        }
    }

    @Test
    fun normal_positive_negative_and_zero_values_are_retained() {
        assertEquals(12.5, NumericInputUtils.parseFiniteDouble("12.5")!!, 0.0)
        assertEquals(-12.5, NumericInputUtils.parseFiniteDouble(" -12.5 ")!!, 0.0)
        assertEquals(0.0, NumericInputUtils.parseFiniteDouble("0")!!, 0.0)
    }

    @Test
    fun persisted_targets_round_trip_independently_of_display_precision() {
        assertEquals("", NumericInputUtils.metricTargetText(null))
        assertEquals("3000000000", NumericInputUtils.metricTargetText(3_000_000_000.0))
        assertEquals("0.0000125", NumericInputUtils.metricTargetText(0.0000125))
        for (target in listOf(-0.0, 0.0, -1.23456, Double.MIN_VALUE, Double.MAX_VALUE)) {
            val draft = NumericInputUtils.metricTargetText(target)
            assertEquals(target.toBits(), requireNotNull(NumericInputUtils.parseFiniteDouble(draft)).toBits())
        }
    }

    @Test
    fun target_edits_keep_the_number_or_remain_invalid_until_corrected() {
        assertEquals("2.75", NumericInputUtils.editMetricTarget("2,75", 2, Locale.GERMANY))
        assertEquals("3.1", NumericInputUtils.editMetricTarget("3.125", 1, Locale.US))
        assertEquals("1e3", NumericInputUtils.editMetricTarget("1e3", 0, Locale.US))
        for (draft in listOf("-", "3,5", "1,2.3", "2kg", "1e999")) {
            val edited = NumericInputUtils.editMetricTarget(draft, 2, Locale.US)
            assertEquals(draft, edited)
            assertEquals(false, NumericInputUtils.validOptionalTargets(edited, ""))
            assertEquals(false, NumericInputUtils.validOptionalTargets("4", edited))
        }
        assertEquals(true, NumericInputUtils.validOptionalTargets("", ""))
    }

}
