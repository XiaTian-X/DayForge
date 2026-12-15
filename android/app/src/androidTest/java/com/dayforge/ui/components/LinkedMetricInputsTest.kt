package com.dayforge.ui.components

import com.dayforge.util.NumericInputUtils.editMetricValue
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.dayforge.ui.metrics.SavedMetricSubmission
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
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
            val edited = editMetricValue(raw, 0)
            assertEquals(raw, edited)
            val result = LinkedMetricInputs.validate(listOf(field(1, "12"), field(2, edited), field(3, "-")))
            assertEquals(setOf(2L, 3L), result.invalidIds)
            assertNull(result.submission)
        }
    }

    @Test fun completingAndEditingScientificInputPreservesTheValueAndSpelling() {
        val prefix = editMetricValue("1e", 0)
        assertEquals("1e", prefix)
        assertNull(LinkedMetricInputs.validate(listOf(field(1, prefix))).submission)
        val complete = editMetricValue(prefix + "2", 0)
        assertEquals("1e2", complete)
        val restored = field(2, "-1.5E-3", "retained note")
        val edited = restored.copy(inputValue = editMetricValue(restored.inputValue + "0", 0))
        assertEquals("-1.5E-30", edited.inputValue)
        val spaced = editMetricValue("  -12.75  ", 0)
        assertEquals("  -12  ", spaced)
        val rejected = LinkedMetricInputs.validate(listOf(field(1, complete), edited, field(3, spaced)))
        assertEquals(setOf(2L), rejected.invalidIds)
        assertNull(rejected.submission)
        val actual = LinkedMetricInputs.validate(listOf(field(1, complete), restored, field(3, spaced))).submission
        assertEquals(listOf(MetricValueInput(1, 100.0), MetricValueInput(2, -1.5E-3, "retained note"),
            MetricValueInput(3, -12.0)), actual)
    }

    @Test fun onlyTheExactCommittedCountGroupCanReachHistoricalReceiptVerification() {
        val values = mapOf(1L to ("1.2345678" to "old"), 2L to ("-0.0" to ""))
        val original = listOf(field(1, "1.2345678", "old"), field(2, "-0.0"), field(3, ""))
        assertNull(LinkedMetricInputs.validate(original).submission)
        val replay = requireNotNull(LinkedMetricInputs.validate(original, values).submission)
        assertEquals(listOf(MetricValueInput(1, 1.2345678, "old"), MetricValueInput(2, -0.0)), replay)
        for (edited in listOf(original.dropLast(2), original + field(4, "2"),
            listOf(field(1, "1.2345678", "edited")) + original.drop(1),
            listOf(original.first(), field(2, "0.0")))) {
            assertNull(LinkedMetricInputs.validate(edited, values).submission)
        }
    }

    @Test fun ordinaryDecimalPrecisionUsesTheSignedNumberInsideItsOriginalWhitespace() {
        for ((raw, expected) in listOf("-12.75" to "-12", " -12.75 " to " -12 ",
            " +12.75 " to " +12 ", "+.5" to "+0", " -.5 " to " -0 ", " -0.0 " to " -0 ",
            " +1.25E-4 " to " +1.25E-4 ")) {
            assertEquals(raw, expected, editMetricValue(raw, 0))
        }
        assertEquals("  +12.34  ", editMetricValue("  +12.349  ", 2))
        assertEquals(-12.75, LinkedMetricInputs.validate(listOf(field(1, " -12.75 "))).submission!!.single().value, 0.0)
    }

    @Test fun anInFlightOrSavedOwnerPreventsFreshDraftFlushAndAnOwnershipChangePreventsRecording() = runBlocking {
        for (phase in MetricSubmissionPhase.entries) {
            val progress = MutableStateFlow<MetricSubmissionPhase?>(phase)
            withEditableLinkedMetricDraft(progress, { fail("Existing owner must not flush") }, { fail("Unexpected record") })
            progress.value = null
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            var records = 0
            val attempt = async(start = CoroutineStart.UNDISPATCHED) {
                withEditableLinkedMetricDraft(progress, { entered.complete(Unit); release.await() }, { records++ })
            }
            try { entered.await(); progress.value = phase } finally { release.complete(Unit) }
            attempt.await()
            assertEquals(phase.name, 0, records)
        }
        var records = 0
        withEditableLinkedMetricDraft(null, {}, { records++ })
        assertEquals(1, records)
    }

    @Test fun savedContinuationRequiresAnAvailableOriginalAndAUserControlledPhase() {
        val saved = SavedMetricSubmission(listOf(MetricValueInput(1, 3.0)), false)
        val another = SavedMetricSubmission(saved.values, saved.neverAskAgain)
        for (phase in listOf(null) + MetricSubmissionPhase.entries) {
            val allowed = phase == MetricSubmissionPhase.SAVED_PENDING || phase == MetricSubmissionPhase.DELIVERED
            assertEquals(allowed, canContinueLinkedMetrics(phase, saved) { saved })
            assertFalse(canContinueLinkedMetrics(phase, saved) { another })
            assertFalse(canContinueLinkedMetrics(phase, saved) { null })
        }
    }

    @Test fun truncatingALeadingDotFractionToZeroNeverDropsTheFieldOrSign() {
        assertEquals(".", editMetricValue(".", 0))
        assertEquals("-.", editMetricValue("-.", 0))
        assertEquals(".5", editMetricValue(".5", 1))
        assertEquals("-.5", editMetricValue("-.5", 1))
        val positive = editMetricValue(".5", 0)
        val negative = editMetricValue("-.5", 0)
        assertEquals("0", positive)
        assertEquals("-0", negative)
        val actual = requireNotNull(LinkedMetricInputs.validate(listOf(field(1, positive), field(2, negative),
            field(3, editMetricValue("-0.0", 0)), field(4, editMetricValue(" -0.0 ", 0)))).submission)
        assertEquals(listOf(0.0, -0.0, -0.0, -0.0).map { it.toRawBits() }, actual.map { it.value.toRawBits() })
    }

    @Test fun optionalBlanksDoNotInventAValueAndFiniteRestoredNumbersKeepTheirMeaning() {
        val blank = field(1, "  ", "a note alone is not a value")
        assertNull(LinkedMetricInputs.validate(listOf(blank)).submission)
        val oversized = LinkedMetricInputs.validate(listOf(blank, field(4, Double.MAX_VALUE.toString())))
        assertEquals(setOf(4L), oversized.invalidIds)
        assertNull(oversized.submission)
        val result = LinkedMetricInputs.validate(listOf(blank, field(2, "-0.0", "original"), field(3, "1.25E-4"),
            field(4, "99999999999999"), field(5, "-27")))
        val values = requireNotNull(result.submission)
        assertTrue(result.invalidIds.isEmpty())
        assertEquals(listOf(2L, 3L, 4L, 5L), values.map { it.metricId })
        assertEquals((-0.0).toRawBits(), values.first().value.toRawBits())
        assertEquals("original", values.first().note)
        assertEquals(listOf(0.000125, 99999999999999.0, -27.0), values.drop(1).map { it.value })
        assertEquals("12", editMetricValue("12.9", 0))
        assertEquals("-0.12", editMetricValue("-0.129", 2))
    }
}
