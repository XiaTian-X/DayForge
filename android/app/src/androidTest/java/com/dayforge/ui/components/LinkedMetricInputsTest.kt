package com.dayforge.ui.components

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Group admission and raw draft semantics; this class needs no Activity, IME or window. */
@RunWith(AndroidJUnit4::class)
class LinkedMetricInputsTest {
    private fun field(id: Long, input: String, note: String = "") =
        MetricInputState(id, "Metric $id", "unit", 0, input, note)

    @Test fun eachInvalidNonblankValueBlocksTheWholeGroupAndRetainsItsText() {
        for (raw in listOf("-", ".", "-.", "broken", "NaN", "-Infinity", "9".repeat(400))) {
            val edited = linkedMetricEdit(raw, 0)
            assertEquals(raw, edited)
            val result = LinkedMetricInputs.validate(listOf(field(1, "12"), field(2, edited), field(3, "-")))
            assertEquals(setOf(2L, 3L), result.invalidIds)
            assertNull(result.submission)
        }
    }

    @Test fun completingAndEditingScientificInputPreservesTheValueAndSpelling() {
        val prefix = linkedMetricEdit("1e", 0)
        assertEquals("1e", prefix)
        assertNull(LinkedMetricInputs.validate(listOf(field(1, prefix))).submission)
        val complete = linkedMetricEdit(prefix + "2", 0)
        assertEquals("1e2", complete)
        val restored = field(2, "-1.5E-3", "retained note")
        val edited = restored.copy(inputValue = linkedMetricEdit(restored.inputValue + "0", 0))
        assertEquals("-1.5E-30", edited.inputValue)
        val spaced = linkedMetricEdit("  -12.75  ", 0)
        assertEquals("  -12.75  ", spaced)
        val actual = LinkedMetricInputs.validate(listOf(field(1, complete), edited, field(3, spaced))).submission
        assertEquals(listOf(MetricValueInput(1, 100.0), MetricValueInput(2, -1.5E-30, "retained note"),
            MetricValueInput(3, -12.75)), actual)
    }

    @Test fun truncatingALeadingDotFractionToZeroNeverDropsTheFieldOrSign() {
        assertEquals(".", linkedMetricEdit(".", 0))
        assertEquals("-.", linkedMetricEdit("-.", 0))
        assertEquals(".5", linkedMetricEdit(".5", 1))
        assertEquals("-.5", linkedMetricEdit("-.5", 1))
        val positive = linkedMetricEdit(".5", 0)
        val negative = linkedMetricEdit("-.5", 0)
        assertEquals("0", positive)
        assertEquals("-0", negative)
        val actual = requireNotNull(LinkedMetricInputs.validate(listOf(field(1, positive), field(2, negative),
            field(3, linkedMetricEdit("-0.0", 0)), field(4, linkedMetricEdit(" -0.0 ", 0)))).submission)
        assertEquals(listOf(0.0, -0.0, -0.0, -0.0).map { it.toRawBits() }, actual.map { it.value.toRawBits() })
    }

    @Test fun optionalBlanksDoNotInventAValueAndFiniteRestoredNumbersKeepTheirMeaning() {
        val blank = field(1, "  ", "a note alone is not a value")
        assertNull(LinkedMetricInputs.validate(listOf(blank)).submission)
        val result = LinkedMetricInputs.validate(listOf(blank, field(2, "-0.0", "original"), field(3, "1.25E-4"),
            field(4, Double.MAX_VALUE.toString()), field(5, "-27")))
        val values = requireNotNull(result.submission)
        assertTrue(result.invalidIds.isEmpty())
        assertEquals(listOf(2L, 3L, 4L, 5L), values.map { it.metricId })
        assertEquals((-0.0).toRawBits(), values.first().value.toRawBits())
        assertEquals("original", values.first().note)
        assertEquals(listOf(0.000125, Double.MAX_VALUE, -27.0), values.drop(1).map { it.value })
        assertEquals("12", linkedMetricEdit("12.9", 0))
        assertEquals("-0.12", linkedMetricEdit("-0.129", 2))
    }
}
