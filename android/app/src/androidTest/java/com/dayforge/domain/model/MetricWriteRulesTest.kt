package com.dayforge.domain.model

import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import com.dayforge.util.NumericInputUtils

class MetricWriteRulesTest {
    @Test fun matchesServerExamplesAndRetainsRejectedDraftText() {
        val json = InstrumentationRegistry.getInstrumentation().context.assets
            .open("validation/metric-values.json").bufferedReader().use { JSONObject(it.readText()) }
        fun examples(key: String, check: (String) -> Unit) {
            val array = json.getJSONArray(key)
            assertTrue(array.length() > 0)
            repeat(array.length()) { check(array.getString(it)) }
        }
        examples("accepted") { assertNotNull(it, MetricWriteRules.parse(it)) }
        examples("rejected") {
            assertNull(it, MetricWriteRules.parse(it))
            assertEquals(it, NumericInputUtils.editMetricValue(it, 6))
        }
        examples("valid_text") { assertTrue(isContractName(it, 100)) }
        examples("invalid_text") { assertFalse(isContractName(it, 100)) }
    }
}
