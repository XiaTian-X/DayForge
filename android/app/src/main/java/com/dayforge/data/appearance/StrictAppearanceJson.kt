package com.dayforge.data.appearance

import android.util.JsonReader
import android.util.JsonToken
import java.io.IOException
import java.io.Reader
import java.io.StringReader
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction

/** Decoded-key checks precede serializers which otherwise overwrite duplicate object keys. */
internal fun strictAppearanceJson(
    bytes: ByteArray, limit: Int, checkpoint: () -> Unit, fail: (String) -> Nothing
): String {
    if (bytes.size > limit) fail("LIMIT")
    val text = try {
        Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString().removePrefix("\uFEFF")
    } catch (_: CharacterCodingException) { fail("UTF8") }
    requireStrictAppearanceJson(StringReader(text), checkpoint, fail)
    return text
}

/** The caller supplies a strictly decoded reader, after byte limit and UTF-8 checks. */
internal fun requireStrictAppearanceJson(
    source: Reader, checkpoint: () -> Unit, fail: (String) -> Nothing
) {
    try {
        JsonReader(source).use { reader ->
            reader.isLenient = false
            fun string(value: String) {
                var i = 0
                while (i < value.length) {
                    val ch = value[i++]
                    if (ch.isHighSurrogate()) {
                        if (i >= value.length || !value[i++].isLowSurrogate()) fail("UNICODE")
                    } else if (ch.isLowSurrogate()) fail("UNICODE")
                }
            }
            fun value(depth: Int) {
                checkpoint()
                when (reader.peek()) {
                    JsonToken.BEGIN_OBJECT -> {
                        if (depth >= 16) fail("DEPTH")
                        reader.beginObject()
                        val names = hashSetOf<String>()
                        while (reader.hasNext()) {
                            val name = reader.nextName(); string(name)
                            if (!names.add(name)) fail("DUPLICATE")
                            value(depth + 1)
                        }
                        reader.endObject()
                    }
                    JsonToken.BEGIN_ARRAY -> {
                        if (depth >= 16) fail("DEPTH")
                        reader.beginArray(); while (reader.hasNext()) value(depth + 1); reader.endArray()
                    }
                    JsonToken.STRING -> string(reader.nextString())
                    JsonToken.NUMBER -> reader.nextString()
                    JsonToken.BOOLEAN -> reader.nextBoolean()
                    JsonToken.NULL -> reader.nextNull()
                    else -> fail("JSON")
                }
            }
            value(0)
            if (reader.peek() != JsonToken.END_DOCUMENT) fail("JSON")
        }
    } catch (_: IOException) { fail("JSON") }
}
