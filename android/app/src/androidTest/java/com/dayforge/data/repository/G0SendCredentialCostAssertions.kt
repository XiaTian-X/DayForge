package com.dayforge.data.repository

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue

/** Successful, single-attempt G0 cost samples. Both sockets are observed across all
 * threads. Only the ACK's own coroutine trace is used during a competing dashboard read.
 */
internal enum class G0SendCredentialCostAssertions {
    INDEX_REFERENCE, SEPARATE_COUNT, JOINT_COUNT;

    // Each validation reads a new persisted snapshot. The separate COUNT owner validates
    // core and sync independently. Network guards first check the replica switch fence.
    private val access = listOf("datastore_first", "decrypt_access")
    private val local get() = if (this == SEPARATE_COUNT) access + access else access
    private val network = listOf("datastore_first") + access

    fun send(trace: G0PhaseTrace, sample: G0SendWindowTrace.Snapshot, decryptions: Int) {
        assertTrue(sample.complete && sample.returned && sample.events.all { it.ok })
        val calls = sample.events.filter { it.kind.startsWith("http_") }
        assertEquals(listOf("http_identity", "http_push"), calls.map { it.kind })
        val (identity, push) = calls
        val transactions = trace.spans.filter { it.phase == "tx_begin_outer" || it.phase == "tx_end_outer" }
        assertEquals(listOf("tx_begin_outer", "tx_end_outer", "tx_begin_outer", "tx_end_outer"),
            transactions.map { it.phase })
        assertTrue(transactions.all { it.ok })
        val (begin, end, verifyBegin, verifyEnd) = transactions

        val events = sample.events.filterNot { it.kind.startsWith("http_") }
        var checked = 0
        fun expect(stage: String, from: Long, to: Long, expected: List<String>) {
            assertTrue("$this $stage order", from <= to)
            val observed = events.filter { it.start >= from && it.end <= to }
            assertEquals("$this $stage", expected, observed.map { it.kind })
            checked += observed.size
        }

        // Index captures access() inside the measured send. Both owners then enter the
        // session, authorize execute, resolve the pinned URL and prove identity on the wire.
        val capture = if (this == INDEX_REFERENCE) access else emptyList()
        expect("session and identity admission", sample.started, identity.start, capture + network + network)
        // Only the real identity AuthInterceptor consumes a full authentication snapshot.
        expect("route, identity credentials and exchange", identity.start, identity.end,
            listOf("datastore_first") + access + "decrypt_refresh" + network)
        // NextSyncHttp checks the returned bytes, decoded identity and validated identity.
        expect("identity return, decode, validation and preparation entry", identity.end, begin.start,
            network + network + network + local)
        expect("transmission final", begin.end, end.start, local)
        expect("release before push", end.end, push.start, emptyList())
        expect("historical push exchange", push.start, push.end, network)
        expect("response entry", push.end, verifyBegin.start, local)
        // G0StorageReference revalidates inside its read transaction. The short COUNT
        // owner checks the pre-read lease and immutable transmission in that transaction.
        expect("response verification", verifyBegin.end, verifyEnd.start,
            if (this == INDEX_REFERENCE) access else emptyList())
        expect("response return", verifyEnd.end, sample.ended, emptyList())
        assertEquals("All snapshot and cipher events must belong to a phase", events.size, checked)
        assertEquals(decryptions, events.count { it.kind.startsWith("decrypt_") })
        for (kind in listOf("decrypt_access", "decrypt_refresh")) {
            assertEquals("$this attached $kind", events.count { it.legacyAttached && it.kind == kind }, trace.count(kind))
        }
    }

    fun verifyCommit(trace: G0PhaseTrace) {
        val steps = trace.spans.filter { it.phase == "datastore_read" || it.phase.startsWith("decrypt_") ||
            it.phase == "tx_begin_outer" || it.phase == "tx_end_outer" }
        val guard = local.map { if (it == "datastore_first") "datastore_read" else it }
        assertEquals("$this entry and pre-commit credentials", guard + "tx_begin_outer" + guard + "tx_end_outer",
            steps.map { it.phase })
        assertTrue(steps.all { it.ok } && steps.zipWithNext().all { (a, b) -> a.end <= b.start })
    }
}
