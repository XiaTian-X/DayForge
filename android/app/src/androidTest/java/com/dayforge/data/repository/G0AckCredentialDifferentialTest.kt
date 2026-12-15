package com.dayforge.data.repository

import android.database.Cursor
import android.util.Log
import androidx.room.withTransaction
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Both the current registered ACK and the split probe validate access only. Compare
 * fresh authorization, attempted writes, persistent cells and exact rejection sites.
 */
@RunWith(AndroidJUnit4::class)
class G0AckCredentialDifferentialTest : G0DomainFixture() {
    private data class Outcome(val value: String?, val failure: String?, val writes: List<String>, val decrypts: Long, val state: Map<String, String>)
    private var clockWindow: LongRange? = null

    private fun state(): Map<String, String> {
        val sql = db.openHelper.writableDatabase
        val tables = sql.query("SELECT name FROM sqlite_master WHERE type='table' ORDER BY name").use { c ->
            buildList { while (c.moveToNext()) add(c.getString(0)) }
        }
        return tables.associateWith { table ->
            val escaped = table.replace("\"", "\"\"")
            val rows = sql.query("SELECT * FROM \"$escaped\"").use { c -> buildList {
                add(c.columnNames.toList().toString())
                val values = mutableListOf<String>()
                while (c.moveToNext()) values.add((0 until c.columnCount).joinToString("|") { i ->
                    val clockCell = table == "sync_entity_state" && c.columnNames[i] == "updatedAt" &&
                        shadowClockKey == (c.getString(c.getColumnIndexOrThrow("entityType")) to c.getString(c.getColumnIndexOrThrow("entityUuid"))) && clockWindow != null
                    if (clockCell) {
                        assertEquals(Cursor.FIELD_TYPE_INTEGER, c.getType(i))
                        assertTrue(c.getLong(i) in requireNotNull(clockWindow))
                        assertTrue("Persisted clock must equal the actually bound clock", c.getLong(i) in shadowClockValues)
                        "GENERATED_SHADOW_CLOCK"
                    } else when (c.getType(i)) {
                        Cursor.FIELD_TYPE_NULL -> "N"
                        Cursor.FIELD_TYPE_INTEGER -> "I${c.getLong(i)}"
                        Cursor.FIELD_TYPE_FLOAT -> "F${java.lang.Double.doubleToRawLongBits(c.getDouble(i))}"
                        Cursor.FIELD_TYPE_BLOB -> "B${digest(c.getBlob(i).toList().toString())}"
                        else -> "S${digest(c.getString(i))}"
                    }
                })
                addAll(values.sorted())
            } }
            digest(rows.toString())
        }
    }

    private suspend fun compare(label: String, accepted: Boolean, action: suspend (scheduled: Boolean) -> Any?): Outcome {
        val image = storage.snapshotClosedDatabase()
        storage.reopen() // Use the instrumented builder on BOTH executions, after the same image.
        val before = state()
        suspend fun execute(scheduled: Boolean): Outcome {
            writes.clear(); shadowClockValues.clear()
            val beforeDecrypts = decrypts.get()
            val started = System.currentTimeMillis()
            var value: String? = null; var failure: String? = null
            try { value = action(scheduled).toString() } catch (error: Exception) {
                val rawSite = error.stackTrace.firstOrNull { it.className.startsWith("com.dayforge.data.repository.") &&
                    (!it.className.contains("G0") || it.className.startsWith("com.dayforge.data.repository.G0AckCredentialProbe")) }
                val site = if (rawSite?.className?.startsWith("com.dayforge.data.repository.G0AckCredentialProbe") == true) {
                    val line = G0AckCredentialProbe.originalLine(rawSite.lineNumber)
                    check(line > 0) { "Missing original rejection mapping: $rawSite" }
                    "NextCoreRequestStore.kt:$line"
                } else if (rawSite?.fileName == "NextCoreRequestStore.kt") "NextCoreRequestStore.kt:${rawSite.lineNumber}" else rawSite.toString()
                failure = "${error.javaClass.name}:${error.message}:$site"
            }
            clockWindow = started..System.currentTimeMillis()
            shadowClockValues.forEach { assertTrue("Generated clock outside actual execution", it in requireNotNull(clockWindow)) }
            val attempts = writes.toList()
            Log.i("G0CredentialDifferential", "case=$label scheduled=$scheduled clock_start=$started clock_end=${clockWindow!!.last} shadow_clocks=${shadowClockValues.toList()}")
            return Outcome(value, failure, attempts, decrypts.get() - beforeDecrypts, state())
        }
        val reference = execute(false)
        assertEquals("$label reference acceptance", accepted, reference.failure == null)
        if (accepted) assertTrue("$label accepted operation must perform actual credential decryption", reference.decrypts > 0)
        if (!accepted) assertEquals("$label reference rollback", before, reference.state)
        storage.restoreClosedDatabase(image); storage.reopen(); clockWindow = null
        assertEquals("$label identical starting image", before, state())
        val candidate = execute(true)
        assertEquals("$label exact required decrypt count", reference.decrypts, candidate.decrypts)
        assertEquals("$label outcome / rejection point / attempted writes / entire persisted state", reference, candidate)
        Log.i("G0CredentialDifferential", "case=$label accepted=$accepted tables=${candidate.state.size} attempted_writes=${candidate.writes.size} state=${digest(candidate.state.toString())}")
        clockWindow = null
        return candidate
    }

    private enum class Ack(val accepted: Boolean) {
        COMMITTED(true), REPLAYED(true), DOMAIN_REJECTED(false), STALE_ACCESS(false)
    }

    private suspend fun compareAck(label: String, expected: Ack,
        action: suspend (scheduled: Boolean) -> NextOperationAcceptance): Outcome {
        val reference = G0PhaseTrace()
        val candidate = G0PhaseTrace()
        val outcome = compare(label, expected.accepted) { scheduled ->
            val trace = if (scheduled) candidate else reference
            trace.run { action(scheduled) }
        }
        if (expected.accepted) assertEquals(label, expected.name, outcome.value)
        if (expected == Ack.STALE_ACCESS) assertTrue(label, requireNotNull(outcome.failure)
            .startsWith("${NextRequestException::class.java.name}:${NextRequestException.Reason.STALE_ACCESS}:"))

        // Metadata mismatch stops before decryption and BEGIN. Domain rejection rolls back
        // without a final guard. Both commit and exact replay need a second fresh snapshot.
        val steps = buildList {
            add("datastore_read")
            if (expected != Ack.STALE_ACCESS) {
                add("decrypt_access")
                add("tx_begin_outer")
                if (expected.accepted) {
                    add("datastore_read")
                    add("decrypt_access")
                }
                add("tx_end_outer")
            }
        }
        assertEquals(label, steps.count { it == "decrypt_access" }.toLong(), outcome.decrypts)
        for ((source, trace) in listOf("production" to reference, "scheduled" to candidate)) {
            val events = trace.spans.filter { it.phase == "datastore_read" || it.phase.startsWith("decrypt_") ||
                it.phase == "tx_begin_outer" || it.phase == "tx_end_outer" }
            assertEquals("$label $source fresh ACK guards", steps, events.map { it.phase })
            assertTrue("$label $source failed credential or transaction step", events.all { it.ok })
            assertTrue("$label $source overlapping ACK steps", events.zipWithNext().all { (a, b) -> a.end <= b.start })
            if (expected.accepted) {
                // Observe the real SQL boundary on both paths, including production where
                // the probe's entry_auth/domain/final_auth labels are unavailable.
                val begin = events.single { it.phase == "tx_begin_outer" }
                val end = events.single { it.phase == "tx_end_outer" }
                val lastRead = events.last { it.phase == "datastore_read" }
                val sql = trace.spans.filter { it.start >= begin.end && it.start < end.start &&
                    it.phase in setOf("sql_cursor", "sql_cursor_step", "sql_statement") }
                assertTrue("$label $source authorization must follow all ACK statements and reads",
                    sql.isNotEmpty() && sql.all { it.end <= lastRead.start })
            }
        }
        val entry = candidate.spans.single { it.phase == "entry_auth" }
        assertEquals(label, expected != Ack.STALE_ACCESS, entry.ok)
        val entryRead = candidate.spans.first { it.phase == "datastore_read" }
        assertTrue(label, entry.start <= entryRead.start && entryRead.end <= entry.end)
        if (expected != Ack.STALE_ACCESS) assertTrue(label, candidate.spans.first { it.phase == "decrypt_access" }.end <= entry.end)
        assertEquals(label, if (expected.accepted) 1 else 0, candidate.count("final_auth"))
        if (expected == Ack.DOMAIN_REJECTED) {
            assertFalse(label, candidate.spans.single { it.phase == "domain" }.ok)
            val reason = requireNotNull(outcome.failure)
            when (label) {
                "ack-changed-value" -> assertTrue(reason, reason.startsWith(
                    "${NextFactMergeException::class.java.name}:${NextFactMergeException.Reason.FACT_DIVERGED}:"))
                "ack-recreated-outbox" -> assertTrue(reason, reason.startsWith(
                    "${NextRequestException::class.java.name}:${NextRequestException.Reason.INVALID_LOCAL_STATE}:"))
                "ack-missing-parent", "ack-name-conflict" -> {
                    val store = if (label == "ack-missing-parent") "NextCommonFactStore" else "NextStructureStore"
                    assertTrue(reason, reason.startsWith("java.lang.IllegalArgumentException:") && reason.contains(store))
                    assertTrue(label, outcome.writes.isEmpty())
                }
                "ack-late-origin" -> {
                    assertTrue(reason, reason.startsWith("java.lang.IllegalStateException:") &&
                        reason.contains("NextCoreRequestStore.kt:"))
                    assertTrue(label, outcome.writes.isNotEmpty() && shadowClockValues.isNotEmpty())
                }
                else -> error("Missing ACK rejection contract for $label")
            }
        }
        if (expected.accepted) {
            val domain = candidate.spans.single { it.phase == "domain" }
            val final = candidate.spans.single { it.phase == "final_auth" }
            val lastRead = candidate.spans.last { it.phase == "datastore_read" }
            val lastDecrypt = candidate.spans.last { it.phase == "decrypt_access" }
            assertTrue(label, domain.ok && final.ok && domain.end <= final.start &&
                final.start <= lastRead.start && lastDecrypt.end <= final.end)
        }
        return outcome
    }

    @Test fun deterministicWarmWritePreservesOriginalOriginAndOutboxAtomically() = runBlocking<Unit> {
        register(); val session = local()
        compare("warm-write", true) { scheduled ->
            val body: suspend () -> Unit = {
                db.metricDao().update(metric.copy(name = "Immutable input", updatedAt = millis))
                // Stabilize only fixture-generated UUID/time BEFORE original source capture.
                val row = db.syncOutboxDao().getAll().single()
                db.openHelper.writableDatabase.execSQL("UPDATE sync_outbox SET operationId=?,createdAt=? WHERE id=?",
                    arrayOf<Any>(id(901), millis, row.id))
            }
            if (scheduled) bridge(true).write(session, body) else producer().write(session, body)
        }
        assertEquals(1, count("sync_outbox")); assertEquals(1, count("next_request_origins"))
    }

    @Test fun originalWriteRejectsMutationOfExistingSourceWithIdenticalRollback() = runBlocking<Unit> {
        register(); val old = editMetric("Earlier"); val session = local()
        compare("warm-source-rewrite", false) { scheduled ->
            val body: suspend () -> Unit = {
                db.metricDao().update(metric.copy(name = "Must roll back", updatedAt = millis))
                db.openHelper.writableDatabase.execSQL("UPDATE sync_outbox SET referenceUuid=? WHERE id=?", arrayOf<Any>(id(902), old.id))
            }
            if (scheduled) bridge(true).write(session, body) else producer().write(session, body)
        }
    }

    @Test fun actualAckAndExactReplayHaveIdenticalReceiptRetirementAndNoExtraHttp() = runBlocking<Unit> {
        register(); val row = observation(); val (http, server) = channel { successReply(it) }
        val delivery = requireNotNull(historicalReference(http).sendOperation(access(), row.operationId)); val requests = server.requests.size
        suspend fun accept(scheduled: Boolean) = if (scheduled) bridge(true).acknowledge(http, delivery) else sender(http).acceptOperation(delivery)
        shadowClockKey = "metric_observation" to row.entityUuid
        compareAck("ack-commit", Ack.COMMITTED, ::accept)
        assertNull(db.syncOutboxDao().getById(row.id)); assertNotNull(db.nextRequestDao().acceptance(NEXT_OPERATION, row.operationId))
        shadowClockKey = null
        compareAck("ack-replay", Ack.REPLAYED, ::accept)
        assertEquals(requests, server.requests.size)
    }

    @Test fun missingParentIsNotTreatedAsAuthorizedDeletion() = runBlocking<Unit> {
        register(); val row = observation(); val (http, _) = channel { successReply(it) }
        val delivery = requireNotNull(historicalReference(http).sendOperation(access(), row.operationId))
        db.withTransaction {
            db.openHelper.writableDatabase.execSQL("UPDATE sync_control SET suppressOutbox=1 WHERE id=1")
            db.metricDao().delete(metric)
            db.openHelper.writableDatabase.execSQL("UPDATE sync_control SET suppressOutbox=0 WHERE id=1")
        }
        compareAck("ack-missing-parent", Ack.DOMAIN_REJECTED) { if (it) bridge(true).acknowledge(http, delivery) else sender(http).acceptOperation(delivery) }
        assertUnaccepted(row)
    }

    @Test fun coherentlyChangedResponseCannotChangeImmutableFact() = runBlocking<Unit> {
        register(); val row = observation(); val (http, _) = channel { successReply(it) }
        val delivery = requireNotNull(historicalReference(http).sendOperation(access(), row.operationId))
        val result = delivery.result.results.single()
        val changed = delivery.copy(result = delivery.result.copy(results = listOf(result.copy(
            entity = JsonObject(requireNotNull(result.entity) + ("value" to JsonPrimitive(99)))))))
        compareAck("ack-changed-value", Ack.DOMAIN_REJECTED) { if (it) bridge(true).acknowledge(http, changed) else sender(http).acceptOperation(changed) }
        assertUnaccepted(row)
    }

    @Test fun lateReceiptTriggerCannotRewriteOriginalEvidence() = runBlocking<Unit> {
        register(); val row = observation(); val (http, _) = channel { successReply(it) }
        val delivery = requireNotNull(historicalReference(http).sendOperation(access(), row.operationId))
        db.openHelper.writableDatabase.execSQL("CREATE TRIGGER g0_late_origin_fault AFTER INSERT ON next_acceptances BEGIN UPDATE next_request_origins SET intentJson='{}' WHERE requestId='${row.operationId}'; END")
        shadowClockKey = "metric_observation" to row.entityUuid
        compareAck("ack-late-origin", Ack.DOMAIN_REJECTED) { if (it) bridge(true).acknowledge(http, delivery) else sender(http).acceptOperation(delivery) }
        assertUnaccepted(row)
    }

    @Test fun recreatedOutboxAfterReceiptIsRejectedAsNegativeDependencyViolation() = runBlocking<Unit> {
        register(); val row = observation(); val (http, _) = channel { successReply(it) }
        val delivery = requireNotNull(historicalReference(http).sendOperation(access(), row.operationId))
        sender(http).acceptOperation(delivery)
        db.syncOutboxDao().insert(row)
        compareAck("ack-recreated-outbox", Ack.DOMAIN_REJECTED) { if (it) bridge(true).acknowledge(http, delivery) else sender(http).acceptOperation(delivery) }
        assertNotNull(db.syncOutboxDao().getById(row.id))
    }

    @Test fun oldAccountDeliveryIsRejectedBeforeAnyMainTableWrite() = runBlocking<Unit> {
        register(); val row = observation(); val (http, _) = channel { successReply(it) }
        val delivery = requireNotNull(historicalReference(http).sendOperation(access(), row.operationId))
        tokens.saveLoginSession("synthetic-new", "synthetic-new-refresh", "member", id(999), false)
        val outcome = compareAck("ack-old-account", Ack.STALE_ACCESS) { if (it) bridge(true).acknowledge(http, delivery) else sender(http).acceptOperation(delivery) }
        assertTrue(outcome.writes.isEmpty()); assertUnaccepted(row)
    }
    @Test fun metricDefinitionAckPreservesLaterLocalEditAndShadow() = runBlocking<Unit> {
        register(); val row = editMetric("Sent name")
        val (http, _) = channel { successReply(it) }
        val delivery = requireNotNull(historicalReference(http).sendOperation(access(), row.operationId))
        editMetric("Later local name")
        shadowClockKey = "metric" to metric.uuid
        compareAck("ack-metric-successor", Ack.COMMITTED) { if (it) bridge(true).acknowledge(http, delivery) else sender(http).acceptOperation(delivery) }
        assertEquals("Later local name", db.metricDao().getMetricById(metric.id)!!.name)
        assertEquals(1, db.syncOutboxDao().getAll().size)
    }

    @Test fun metricNameConflictHasIdenticalRollback() = runBlocking<Unit> {
        register(); val row = editMetric("Sent name")
        val (http, _) = channel { successReply(it) }
        val delivery = requireNotNull(historicalReference(http).sendOperation(access(), row.operationId))
        db.withTransaction {
            db.openHelper.writableDatabase.execSQL("UPDATE sync_control SET suppressOutbox=1 WHERE id=1")
            db.metricDao().insert(metric.copy(id = 0, uuid = id(850), name = "Sent name"))
            db.openHelper.writableDatabase.execSQL("UPDATE sync_control SET suppressOutbox=0 WHERE id=1")
        }
        shadowClockKey = "metric" to metric.uuid
        compareAck("ack-name-conflict", Ack.DOMAIN_REJECTED) { if (it) bridge(true).acknowledge(http, delivery) else sender(http).acceptOperation(delivery) }
        assertUnaccepted(row)
    }

}
