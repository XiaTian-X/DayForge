package com.dayforge.data.export

import android.util.JsonReader
import android.util.JsonToken
import com.dayforge.domain.model.MetricWriteRules
import java.io.StringReader

/** Inspect original literals before a new import can persist rounded Double values.
 * Both formats have separate habit targets, which are integers and keep their own validation.
 */
internal fun requireImportMetricNumbers(text: String, legacy: Boolean) {
    val targets = if (legacy) setOf("targetValue", "targetValueUpper")
        else setOf("target_value", "target_value_upper")
    JsonReader(StringReader(text)).use { reader ->
        reader.beginObject()
        while (reader.hasNext()) {
            val fields = when (reader.nextName()) {
                "metrics" -> targets
                "links" -> setOf("coefficient")
                else -> { reader.skipValue(); continue }
            }
            reader.beginArray()
            while (reader.hasNext()) {
                reader.beginObject()
                while (reader.hasNext()) {
                    if (reader.nextName() !in fields || reader.peek() == JsonToken.NULL) {
                        reader.skipValue()
                    } else {
                        require(reader.peek() == JsonToken.NUMBER && MetricWriteRules.parse(reader.nextString()) != null) {
                            "CONFIG_METRIC_NUMBER_INVALID"
                        }
                    }
                }
                reader.endObject()
            }
            reader.endArray()
        }
        reader.endObject()
    }
}
