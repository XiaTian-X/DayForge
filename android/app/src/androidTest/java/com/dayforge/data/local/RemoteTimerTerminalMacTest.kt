package com.dayforge.data.local

import androidx.room.withTransaction
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.dayforge.data.local.entity.RemoteTimerTerminalEntity
import java.security.KeyStore
import java.security.MessageDigest
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class RemoteTimerTerminalMacTest {
    @get:Rule val files = PhysicalDatabaseRule()
    private val db get() = files.database
    private val namespace = UUID.randomUUID()
    private val other = UUID.randomUUID()
    private fun alias(id: UUID) = "com.dayforge.test.remote-timer-terminal.hmac.v1.$id"
    private fun keys() = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
    private fun store(id: UUID = namespace) = RemoteTimerTerminalStorage(db, RemoteTimerTerminalHmac(id))
    private fun uuid() = UUID.randomUUID().toString()
    private fun sample() = RemoteTimerTerminalEntity(uuid(), uuid(), uuid(), uuid(), uuid(), uuid(), uuid(), uuid(),
        "[\"original\"]", "{\"state\":\"completed\"}", "{\"duration\":60000}", "[\"known-segment\"]")
    private suspend fun reject(block: suspend () -> Unit): Throwable {
        try { block() }
        catch (e: CancellationException) { throw e }
        catch (e: Exception) { return e }
        throw AssertionError("Expected evidence rejection")
    }
    private fun body(row: RemoteTimerTerminalEntity) =
        Json.encodeToString(RemoteTimerTerminalEntity.serializer(), row.copy(evidenceHash = "")).encodeToByteArray()

    @After fun removeOwnKeys() {
        check(InstrumentationRegistry.getInstrumentation().targetContext.packageName == "com.dayforge.testbed")
        for (id in listOf(namespace, other)) keys().deleteEntry(alias(id))
    }

    @Test fun coldReopenVerifiesExistingDeviceKeyAndOrdinaryDigestCannotReplaceARecord() = runBlocking<Unit> {
        val original = sample()
        assertFalse(keys().containsAlias(alias(namespace)))
        db.withTransaction { assertNull(store().read(original.sessionUuid)) }
        assertFalse(keys().containsAlias(alias(namespace)))
        db.withTransaction { store().insert(original) }
        assertNull(keys().getKey(alias(namespace), null).encoded)
        val signed = db.withTransaction { requireNotNull(store().read(original.sessionUuid)) }
        val digest = MessageDigest.getInstance("SHA-256")
        val hex: (ByteArray) -> String = { bytes -> bytes.joinToString("") { "%02x".format(it.toInt() and 255) } }
        assertNotEquals(hex(digest.digest(body(original))), signed.evidenceHash)
        files.reopen()
        db.withTransaction {
            assertEquals(signed, store().read(original.sessionUuid))
            store().insert(original)
            store().insert(signed)
            assertEquals(signed, store().read(original.sessionUuid))
        }
        val rollback = IllegalStateException("restore original installation")
        assertSame(rollback, reject { db.withTransaction {
            val wrongInstallation = body(original.copy(installationId = uuid()))
            db.openHelper.writableDatabase.execSQL("UPDATE remote_timer_terminals SET payload=? WHERE sessionUuid=?",
                arrayOf(wrongInstallation, original.sessionUuid))
            assertNotNull(reject { store().read(original.sessionUuid) })
            throw rollback
        } })
        val changed = original.copy(prefixJson = "[\"fake-segment\"]", statusJson = "{\"state\":\"rewritten\"}")
        assertNotNull(reject { db.withTransaction { store().insert(changed) } })
        assertEquals(signed, db.withTransaction { store().read(original.sessionUuid) })
        val replacement = body(changed)
        db.withTransaction {
            db.openHelper.writableDatabase.execSQL("UPDATE remote_timer_terminals SET payload=?,totalBytes=?,evidenceHash=? WHERE sessionUuid=?",
                arrayOf(replacement, replacement.size, hex(digest.digest(replacement)), original.sessionUuid))
        }
        files.reopen()
        assertNotNull(reject { db.withTransaction { store().read(original.sessionUuid) } })
        assertNotNull(reject { db.withTransaction { store().insert(changed) } })
    }

    @Test fun missingKeyOrAnotherInstallationCannotReadReplayOrResignExistingEvidence() = runBlocking<Unit> {
        val empty = files.snapshotClosedDatabase()
        val original = sample()
        db.withTransaction { store().insert(original) }
        val signed = db.withTransaction { requireNotNull(store().read(original.sessionUuid)) }
        val backup = files.snapshotClosedDatabase()
        files.restoreClosedDatabase(empty)
        db.withTransaction { store(other).insert(sample()) }
        assertTrue(keys().containsAlias(alias(other)))
        files.restoreClosedDatabase(backup)
        assertEquals(signed, db.withTransaction { store().read(original.sessionUuid) })
        assertNotNull(reject { db.withTransaction { store(other).read(original.sessionUuid) } })
        assertNotNull(reject { db.withTransaction { store(other).insert(signed) } })
        assertEquals(signed, db.withTransaction { store().read(original.sessionUuid) })
        keys().deleteEntry(alias(other))
        // A restored DB is never authority to create a missing installation key.
        for (id in listOf(other, namespace)) {
            if (id == namespace) keys().deleteEntry(alias(id))
            assertFalse(keys().containsAlias(alias(id)))
            files.reopen()
            assertNotNull(reject { db.withTransaction { store(id).read(original.sessionUuid) } })
            assertNotNull(reject { db.withTransaction { store(id).insert(signed) } })
            assertNotNull(reject { db.withTransaction { store(id).insert(original.copy(installationId = uuid())) } })
            assertNotNull(reject { db.withTransaction { store(id).insert(sample()) } })
            assertFalse(keys().containsAlias(alias(id)))
            db.openHelper.readableDatabase.query("SELECT sessionUuid,evidenceHash,payload FROM remote_timer_terminals").use {
                assertTrue(it.moveToFirst()); assertEquals(original.sessionUuid, it.getString(0))
                assertEquals(signed.evidenceHash, it.getString(1)); assertArrayEquals(body(original), it.getBlob(2))
                assertFalse(it.moveToNext())
            }
        }
    }
}
