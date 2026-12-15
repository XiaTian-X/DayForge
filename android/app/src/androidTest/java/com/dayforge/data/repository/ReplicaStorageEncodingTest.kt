package com.dayforge.data.repository

import android.os.SystemClock
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.dayforge.data.appearance.strictAppearanceJson
import java.util.Random
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Executed on the physical Android device; exact old encoding remains the independent oracle. */
@RunWith(AndroidJUnit4::class)
class ReplicaStorageEncodingTest {
    @Test fun archiveReaderMatchesStrictDecoderAcrossBuffersAndRejectsInvalidMembers() {
        fun parse(bytes: ByteArray, limit: Int = bytes.size) =
            readArchiveObject(bytes, limit, {}, ::error)
        fun compare(bytes: ByteArray) {
            val text = strictAppearanceJson(bytes, bytes.size, {}, ::error)
            val expected = Json.parseToJsonElement(text).jsonObject
            val actual = parse(bytes)
            assertEquals(expected, actual)
            assertEquals(expected.toString(), actual.toString())
        }
        fun rejected(bytes: ByteArray, reason: String, limit: Int = bytes.size) {
            assertEquals(reason, runCatching { strictAppearanceJson(bytes, limit, {}, ::error) }.exceptionOrNull()?.message)
            assertEquals(reason, runCatching { parse(bytes, limit) }.exceptionOrNull()?.message)
        }
        val bom = "\uFEFF".toByteArray()
        val value = """{"z":-0,"a":1e200,"n":9223372036854775808,"items":[null,true,{"n":false}]}"""
        compare(bom + value.toByteArray())
        val prefix = "{\"a\":\""
        for (offset in listOf(8190, 8191, 8192, 8193, 8194, 8195, 16383, 524288)) {
            compare((prefix + "x".repeat(offset - prefix.length) + "\uD83D\uDE00中文\\n\\uD83D\\uDE00\"}").toByteArray())
        }
        compare((prefix + "x".repeat(16381 - prefix.length) + "\\uD83D\\uDE00\"}").toByteArray())
        val duplicate = "{\"a\":1,\"\\u0061\":2}".toByteArray()
        rejected(duplicate, "DUPLICATE")
        rejected("{\"a\":\"\\uD800\"}".toByteArray(), "UNICODE")
        rejected(("{\"a\":" + "[".repeat(16) + "]".repeat(16) + "}").toByteArray(), "DEPTH")
        rejected("{\"a\":}".toByteArray(), "JSON")
        val badTail = duplicate + " ".repeat(8192).toByteArray() + byteArrayOf(0xf0.toByte(), 0x90.toByte())
        rejected(badTail, "UTF8")
        rejected(badTail, "LIMIT", badTail.size - 1)
        val stop = CancellationException("Stop during archive readback")
        var polls = 0
        assertSame(stop, runCatching {
            readArchiveObject(badTail, badTail.size, { if (++polls == 2) throw stop }, ::error)
        }.exceptionOrNull())
        compare(value.toByteArray())
    }

    @Test fun completeStorageDigestPreservesOriginalUtf8FramingAndOrder() {
        fun verify(image: JsonObject): ReplicaStorageFingerprint {
            val old = image.toString().toByteArray(Charsets.UTF_8)
            val result = replicaStorageFingerprint(image)
            assertEquals(old.size.toLong(), result.bytes)
            assertEquals(nextRequestHash(old), result.hash)
            return result
        }
        verify(buildJsonObject { })
        val escaped = (0..31).joinToString("") { it.toChar().toString() } + "\"\\中文"
        val row = buildJsonObject {
            put("z", Long.MIN_VALUE)
            put("a", Long.MAX_VALUE)
            put("signed_zero", (-0.0).toRawBits().toString(16))
            put("blob", replicaStorageBlobHex(ByteArray(256) { it.toByte() }))
            put("missing", JsonNull)
            put(escaped, "x".repeat(8191) + "\uD83D\uDE00" + escaped)
        }
        fun image(rows: List<JsonObject>) = buildJsonObject {
            put("user_version", 22)
            put("schema", JsonArray(listOf(row)))
            put("tables", buildJsonObject {
                put("z", JsonArray(emptyList()))
                put("a", JsonArray(rows))
            })
        }
        val other = buildJsonObject { put("zero", 0) }
        val original = image(listOf(row, other))
        val measured = verify(original)
        assertNotEquals(measured.hash, verify(image(listOf(other, row))).hash)
        assertEquals(measured.bytes, ReplicaStorageBudget.requireWithin(original, measured.bytes))
        val mismatch = runCatching { ReplicaStorageBudget.requireWithin(original, measured.bytes + 1) }.exceptionOrNull()
        assertEquals("SYNC_RECOVERY_PREVIEW_TOO_LARGE", mismatch?.message)
        // Compare even ill-formed UTF-16 with the old Android encoder, without admitting it for recovery.
        verify(buildJsonObject { put("\uD800", "\uDC00"); put("literal", Json.parseToJsonElement("1e2")) })
    }

    @Test fun interruptedStorageDigestCannotReturnAPrefixOrContaminateTheNextRead() {
        val image = buildJsonObject {
            put("tables", buildJsonObject {
                put("facts", JsonArray(List(730) { n -> buildJsonObject { put("id", n) } }))
            })
        }
        val stop = CancellationException("Stop inside a table")
        var polls = 0
        val failure = runCatching {
            replicaStorageFingerprint(image) { if (++polls == 365) throw stop }
        }.exceptionOrNull()
        assertSame(stop, failure)
        assertEquals(365, polls)
        assertEquals(syncPayloadHash(image.toString()), replicaStorageFingerprint(image).hash)
    }

    @Test fun fullByteAlphabetAndLargeBlobsMatchOriginalLowercaseEncoding() {
        assertEquals("", replicaStorageBlobHex(byteArrayOf()))
        assertEquals("00ff807f", replicaStorageBlobHex(byteArrayOf(0, -1, -128, 127)))
        for (size in listOf(256, 16384, 262144)) {
            val bytes = ByteArray(size)
            if (size == 256) bytes.indices.forEach { bytes[it] = it.toByte() } else Random(41L).nextBytes(bytes)
            val untouched = bytes.copyOf()
            val oldStart = SystemClock.elapsedRealtimeNanos()
            val expected = bytes.joinToString("") { "%02x".format(it) }
            val oldElapsed = SystemClock.elapsedRealtimeNanos() - oldStart
            val newStart = SystemClock.elapsedRealtimeNanos()
            val actual = replicaStorageBlobHex(bytes)
            val newElapsed = SystemClock.elapsedRealtimeNanos() - newStart
            assertEquals(expected, actual); assertArrayEquals(untouched, bytes); assertEquals(size * 2, actual.length)
            Log.i("ReplicaStorageEncoding", "bytes=$size old_ns=$oldElapsed new_ns=$newElapsed exact=true")
        }
    }
    @Test fun cancellationNeverReturnsAPrefixAndFollowingEncodeStartsFresh() {
        val bytes = ByteArray(16384) { it.toByte() }; var polls = 0
        val cancellation = CancellationException("STORAGE_HEX_CANCELLED")
        val caught = try {
            replicaStorageBlobHex(bytes) { if (++polls == 3) throw cancellation }
            throw AssertionError("Cancellation must propagate")
        } catch (error: CancellationException) { error }
        assertSame(cancellation, caught); assertEquals(3, polls)
        assertEquals(bytes.joinToString("") { "%02x".format(it) }, replicaStorageBlobHex(bytes))
    }
}
