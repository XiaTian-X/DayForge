package com.dayforge.data.repository

import androidx.room.withTransaction
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.dayforge.data.appearance.*
import com.dayforge.data.local.*
import java.io.DataOutputStream
import java.io.File
import java.security.DigestOutputStream
import java.security.MessageDigest
import java.util.UUID
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Real v6 Room schema and physical archive frames. Padding tests byte accounting only;
 * migration and domain acceptance use real v5 SQLite rows in NextReplicaIconV5RecoveryCompatibilityTest.
 */
@RunWith(AndroidJUnit4::class)
class NextReplicaIconCapacityTest : NextReplicaDestinationFixture() {
    private val policy = "icon_pack_preferences"
    private val limit = ReplicaArchiveLimits.BUSINESS_BYTES

    // Measure the old/new format delta independently of the production allowance.
    // v5 and v6 user_version numbers and Room identity strings have equal encoded lengths.
    private fun delta(body: JsonObject): Long {
        val before = JsonObject(body + mapOf(
            "schema" to JsonArray(body.getValue("schema").jsonArray.filterNot {
                it.jsonObject.getValue("tbl_name").jsonObject["value"] == JsonPrimitive(policy)
            }),
            "tables" to JsonObject(body.getValue("tables").jsonObject - policy)
        ))
        return (body.toString().toByteArray().size - before.toString().toByteArray().size).toLong()
    }

    @Test fun creationRetainsFullV6AtOldCapacityAndChargesEveryPreferenceByte() = recoveryRunBlocking<Unit> {
        initialize()
        val expected = access()
        val storage = db.withTransaction { NextReplicaStorageProof(db).readInTransaction() }
        val reader = NextReplicaArchiveInputReader(app, db, tokens, sessions, preferences, http,
            iconDb, icons, transfers, files, dataStore, themes, builtIns)
        val receipt = reader.inspect(expected, storage.hash) { input, fileAccess ->
            val base = input.icons.contents
            val overhead = delta(base)
            assertTrue(overhead in 1L..1024L)
            val tables = base.getValue("tables").jsonObject
            fun rows(values: List<String>) = JsonObject(base + ("tables" to JsonObject(tables +
                ("icon_packs" to JsonArray(values.map { buildJsonObject { put("metadataJson", it) } })))))
            val count = 64
            val target = limit + overhead
            val empty = rows(List(count) { "" })
            val required = (target - empty.toString().toByteArray().size).toInt()
            val part = "p".repeat(required / count)
            val longer = part + "p"
            val body = rows(List(count) { if (it < required % count) longer else part })
            fun archiveInput(contents: JsonObject): ReplicaArchiveInput {
                val icons = IconRecoveryDatabaseProof(input.icons.original, contents, syncPayloadHash(contents.toString()),
                    input.icons.metadata, input.icons.remote)
                return ReplicaArchiveInput(input.business, input.storage, icons, input.iconFiles, input.themes, input.uses,
                    input.missingAssets, JsonObject(input.manifest + ("icon_database_hash" to JsonPrimitive(icons.hash))))
            }
            val archives = ReplicaPrivateArchiveStore(directory)
            val archived = archives.create(archiveInput(body), fileAccess) { check(tokens.isCurrentSyncAuthority(expected)) }
            assertEquals(target, archived.entries[2].byteLength)
            val addedRow = JsonObject(body + ("tables" to JsonObject(body.getValue("tables").jsonObject +
                (policy to JsonArray(listOf(buildJsonObject { put("contents", "must count") }))))))
            assertEquals("ICON_RECOVERY_PREVIEW_TOO_LARGE", rejected {
                archives.create(archiveInput(addedRow), fileAccess) { check(tokens.isCurrentSyncAuthority(expected)) }
            }.message)
            archived
        }
        val stage = ReplicaStageArchive(receipt.archiveId, receipt.inputHash, receipt.byteLength, receipt.contentHash,
            receipt.entries.map { ReplicaStageArchiveEntry(it.name, it.byteLength, it.contentHash) })
        assertEquals(receipt.entries[2].contentHash, stage.entries[2].contentHash)
        val cold = ReplicaPrivateArchiveStore(directory)
        cold.verify(receipt) { check(tokens.isCurrentSyncAuthority(expected)) }
        assertEquals(0L, cold.iconIntent(receipt) { check(tokens.isCurrentSyncAuthority(expected)) }.originalGeneration)
    }

    @Test fun coldReadbackRejectsOneExtraByteAndMalformedSchemaCannotClaimCredit() = recoveryRunBlocking<Unit> {
        register()
        val context = icons.capture()
        val body = AccountIconRecoveryDatabase(app, iconDb, icons, transfers).read(context).contents
        val atLimit = limit + delta(body)
        val schema = body.getValue("schema").jsonArray
        fun changed(edit: (JsonObject) -> JsonObject) = JsonObject(body + ("schema" to JsonArray(schema.map {
            val row = it.jsonObject
            if (row.getValue("name").jsonObject["value"] == JsonPrimitive(policy)) edit(row) else row
        })))
        for (invalid in listOf(changed { JsonObject(it + ("payload" to JsonPrimitive("must count"))) },
            changed { row -> JsonObject(row + ("rootpage" to JsonObject(row.getValue("rootpage").jsonObject +
                ("value" to JsonPrimitive(0))))) })) {
            assertEquals("ICON_RECOVERY_SCHEMA_INVALID", rejected {
                ReplicaIconV5Comparison.requireWithinBudget(invalid, atLimit)
            }.message)
        }
        // Produce an independent, hash-correct file with exactly one extra source byte.
        // Outside-string JSON whitespace is charged at its actual physical length.
        val receipt = framed(context.namespace, body, atLimit + 1)
        val files = ReplicaPrivateArchiveStore(directory)
        suspend fun authorize() { icons.reauthorize(context) }
        assertEquals("ICON_RECOVERY_PREVIEW_TOO_LARGE", rejected { files.verify(receipt, ::authorize) }.message)
        assertEquals("ICON_RECOVERY_PREVIEW_TOO_LARGE", rejected { files.iconIntent(receipt, ::authorize) }.message)
    }

    private fun framed(namespace: AccountIconNamespace, body: JsonObject, size: Long): ReplicaArchiveReceipt {
        val raw = body.toString().toByteArray()
        val padding = ByteArray(65536) { 0x20 }
        fun writeBody(consume: (ByteArray, Int, Int) -> Unit) {
            consume(raw, 0, raw.size)
            var remaining = size - raw.size
            while (remaining > 0) {
                val n = minOf(remaining, padding.size.toLong()).toInt()
                consume(padding, 0, n)
                remaining -= n
            }
        }
        fun hex(digest: MessageDigest) = digest.digest().joinToString("") { "%02x".format(it) }
        val iconHash = MessageDigest.getInstance("SHA-256").let { digest -> writeBody(digest::update); hex(digest) }
        val business = "{}"
        val manifest = buildJsonObject {
            put("business_hash", syncPayloadHash(business)); put("icon_database_hash", iconHash)
        }.toString()
        val entries = listOf(ReplicaArchiveEntry("input.json", manifest.length.toLong(), syncPayloadHash(manifest)),
            ReplicaArchiveEntry("business.json", business.length.toLong(), syncPayloadHash(business)),
            ReplicaArchiveEntry("icons.json", size, iconHash))
        val id = UUID.randomUUID().toString()
        val root = File(directory, "replica-archives-v1/${namespace.accountId}/${namespace.serverInstanceId}/${namespace.syncEpoch}")
        check(root.mkdirs() || root.isDirectory)
        val file = File(root, "$id.candidate")
        val digest = MessageDigest.getInstance("SHA-256")
        DataOutputStream(DigestOutputStream(file.outputStream().buffered(), digest)).use { output ->
            output.writeBytes("DayForge private replica candidate\n1\n")
            entries.forEachIndexed { i, entry ->
                output.writeInt(entry.name.length); output.writeBytes(entry.name); output.writeLong(entry.byteLength)
                when (i) {
                    0 -> output.writeBytes(manifest)
                    1 -> output.writeBytes(business)
                    else -> writeBody(output::write)
                }
            }
            output.writeInt(0)
        }
        return ReplicaArchiveReceipt(namespace, id, entries.first().contentHash, file.length(), hex(digest), entries)
    }
}
