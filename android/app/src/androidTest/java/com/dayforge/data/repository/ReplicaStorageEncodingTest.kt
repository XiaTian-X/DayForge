package com.dayforge.data.repository

import android.os.SystemClock
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.util.Random
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Executed on the physical Android device; exact old encoding remains the independent oracle. */
@RunWith(AndroidJUnit4::class)
class ReplicaStorageEncodingTest {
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
