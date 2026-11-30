package com.dayforge.data.repository

import android.database.Cursor
import androidx.room.withTransaction
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.dayforge.data.appearance.*
import com.dayforge.data.local.*
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Capture the exact v5 bytes from an on-disk KSP v5 database before opening it with v6. */
@RunWith(AndroidJUnit4::class)
class NextReplicaIconV5RecoveryCompatibilityTest : NextReplicaDestinationFixture() {
    private val choiceSql = "INSERT INTO icon_pack_selection(rowid,accountId,serverInstanceId,syncEpoch,generation,packId,revision) VALUES(83,?,?,?,7,NULL,NULL)"
    private fun scopeArgs(): Array<Any> = arrayOf(id(1), id(2), id(3))

    private fun readV5BeforeUpgrade(): JsonObject {
        val schema = InstrumentationRegistry.getInstrumentation().context.assets
            .open("com.dayforge.data.appearance.AccountIconDatabase/5.json").bufferedReader().use {
                Json.parseToJsonElement(it.readText()).jsonObject.getValue("database").jsonObject
            }
        val entities = schema.getValue("entities").jsonArray.map { it.jsonObject }
        val callback = object : SupportSQLiteOpenHelper.Callback(5) {
            override fun onCreate(db: SupportSQLiteDatabase) {
                for (entity in entities) {
                    val name = entity.getValue("tableName").jsonPrimitive.content
                    fun create(sql: JsonElement) = db.execSQL(sql.jsonPrimitive.content.replace("\${TABLE_NAME}", name))
                    create(entity.getValue("createSql"))
                    entity["indices"]?.jsonArray.orEmpty().forEach { create(it.jsonObject.getValue("createSql")) }
                }
                schema.getValue("setupQueries").jsonArray.forEach { db.execSQL(it.jsonPrimitive.content) }
                db.execSQL(choiceSql, scopeArgs())
            }
            override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = error("unexpected upgrade")
        }
        val config = SupportSQLiteOpenHelper.Configuration.builder(app).name(AccountIconDatabase.NAME).callback(callback).build()
        return FrameworkSQLiteOpenHelperFactory().create(config).use { helper ->
            val sql = helper.writableDatabase
            assertEquals(5, sql.version)
            fun rows(query: String, args: Array<Any> = emptyArray()): JsonArray = sql.query(query, args).use { c ->
                buildJsonArray {
                    while (c.moveToNext()) add(buildJsonObject {
                        for (i in 0 until c.columnCount) put(c.getColumnName(i), buildJsonObject {
                            val type = c.getType(i)
                            put("sqlite_type", type)
                            put("value", when (type) {
                                Cursor.FIELD_TYPE_NULL -> JsonNull
                                Cursor.FIELD_TYPE_INTEGER -> JsonPrimitive(c.getLong(i))
                                Cursor.FIELD_TYPE_STRING -> JsonPrimitive(c.getString(i))
                                else -> error("unexpected icon fixture column type")
                            })
                        })
                    })
                }
            }
            buildJsonObject {
                put("user_version", sql.version)
                put("room_identity", rows("SELECT id,identity_hash FROM room_master_table WHERE id=42").single())
                put("schema", rows("SELECT type,name,tbl_name,rootpage,sql FROM sqlite_master ORDER BY type,name"))
                put("namespace", buildJsonObject {
                    put("account_id", id(1)); put("server_instance_id", id(2)); put("sync_epoch", id(3))
                })
                put("tables", buildJsonObject {
                    for (name in entities.map { it.getValue("tableName").jsonPrimitive.content }.sorted()) {
                        put(name, rows("SELECT rowid AS __recovery_rowid,* FROM `$name` WHERE accountId=? AND serverInstanceId=? AND syncEpoch=? ORDER BY rowid", scopeArgs()))
                    }
                })
            }
        }
    }

    private suspend fun interruptedV5(archiveVerified: Boolean): ReplicaSwitchStage {
        initialize()
        iconDb.openHelper.writableDatabase.execSQL(choiceSql, scopeArgs())
        val original = access()
        val candidate = NextReplicaCandidateValidator(app, tokens, sessions, preferences).validate(original,
            tokens.registeredInstallationId()!!, http.recoveryPreview(original, id(99), tokens.registeredInstallationId()!!))
        suspend fun business() = db.withTransaction { NextReplicaStorageProof(db).readInTransaction() }
        val template = NextReplicaArchiveInputReader(app, db, tokens, sessions, preferences, http,
            iconDb, icons, transfers, files, dataStore, themes, builtIns).inspect(original, business().hash) { input, _ -> input }
        assertTrue(template.iconFiles.files.isEmpty() && template.themes.files.isEmpty())
        assertEquals(AccountIconSelection(7, null), template.icons.metadata.selection)

        // Replace only the testbed fixture. Capture the actual legacy SQLite file and leave
        // it at v5 until the retained stage and (when applicable) the original archive exist.
        iconDb.close()
        check(app.packageName == "com.dayforge.testbed" && app.deleteDatabase(AccountIconDatabase.NAME))
        val oldContents = readV5BeforeUpgrade()
        val oldIcons = IconRecoveryDatabaseProof(template.icons.original, oldContents,
            syncPayloadHash(oldContents.toString()), template.icons.metadata, template.icons.remote)
        fun oldManifest(businessHash: String) = JsonObject(template.manifest + mapOf(
            "business_hash" to JsonPrimitive(businessHash), "icon_database_hash" to JsonPrimitive(oldIcons.hash)))
        val sourceHash = NextReplicaSourceClosure.storage(template.storage, null)
        val stores = NextReplicaStageStore(db, tokens, sessions)
        val prepared = stores.begin(tokens.replicaStageFixture(sourceHash).copy(
            newEpoch = candidate.newEpoch, candidateHash = candidate.contentHash, candidateWireHash = candidate.wireHash,
            candidateCursor = candidate.cursor, inputHash = syncPayloadHash(oldManifest(sourceHash).toString())))
        NextReplicaWriteFence(db).acquire(prepared.fence)
        val frozen = stores.recordFrozen(prepared)
        val interrupted = if (!archiveVerified) frozen else {
            val storage = business()
            val oldInput = ReplicaArchiveInput(template.business, storage, oldIcons, template.iconFiles, template.themes,
                template.uses, template.missingAssets, oldManifest(storage.hash))
            val access = ReplicaArchiveFileAccess(currentCoroutineContext().job, { check(tokens.isCurrentSyncAuthority(original)) },
                AccountIconRecoveryFileAccess { error("fixture has no icon files") },
                ThemeRecoveryFileAccess { error("fixture has no theme files") })
            val archives = ReplicaPrivateArchiveStore(directory)
            val receipt = try { archives.create(oldInput, access) { check(tokens.isCurrentSyncAuthority(original)) } }
                finally { access.close() }
            archives.verify(receipt) { check(tokens.isCurrentSyncAuthority(original)) }
            assertEquals(oldIcons.hash, receipt.entries[2].contentHash)
            stores.recordArchive(frozen, ReplicaStageArchive(receipt.archiveId, receipt.inputHash, receipt.byteLength,
                receipt.contentHash, receipt.entries.map { ReplicaStageArchiveEntry(it.name, it.byteLength, it.contentHash) }))
        }

        iconDb = AccountIconDatabase.open(app)
        assertEquals(6, iconDb.openHelper.writableDatabase.version)
        coldReopen()
        assertEquals(interrupted, tokens.activeReplicaStage())
        assertNull(tokens.localCoreWriteAccess())
        return interrupted
    }

    @Test fun frozenV5ResumesAfterMigrationAndCreatesVerifiedArchive() = recoveryRunBlocking<Unit> {
        val frozen = interruptedV5(false)
        assertNull(frozen.archive)
        val archived = workflow().resume(frozen)
        assertEquals(ReplicaSwitchPhase.ARCHIVE_VERIFIED, archived.phase)
        assertEquals(frozen.inputHash, archived.inputHash)
        assertTrue(archive(archived).isFile)
        assertEquals(archived, workflow().verifyForConfirmation(archived).stage)
    }

    @Test fun verifiedV5ResumesWithOriginalArchiveReceiptAndBytes() = recoveryRunBlocking<Unit> {
        val saved = interruptedV5(true)
        val bytes = archive(saved).readBytes()
        assertEquals(saved, workflow().resume(saved))
        materialReply = { materialResponse(it, emptyList()) }
        val evidence = workflow().verifyForConfirmation(saved)
        assertEquals(saved, evidence.stage)
        val committed = workflow().confirm(evidence)
        val destination = workflow().bindDestination(committed)
        val outcome = workflow().finishRecovery(destination, runtime(), AccountIconHttp(client, tokens, peer.origin))
        val completed = (outcome as ReplicaCompletionOutcome.Completed).stage
        assertEquals(ReplicaSwitchPhase.COMPLETED, completed.phase)
        assertNull(tokens.activeReplicaStage())
        assertEquals(saved.archive, completed.archive)
        assertArrayEquals(bytes, archive(completed).readBytes())
        val context = icons.capture()
        assertEquals(id(99), context.namespace.syncEpoch)
        assertEquals(AccountIconSelection(1, null), icons.selection(context))
        assertEquals(AccountPackPreference(following = false), icons.preference(context))
    }

    @Test fun changedOldRowidOrNewPreferenceCannotQualifyForFrozenV5View() = recoveryRunBlocking<Unit> {
        val frozen = interruptedV5(false)
        val sql = iconDb.openHelper.writableDatabase
        suspend fun remainsFrozen() {
            assertEquals("SYNC_RECOVERY_PREVIEW_CHANGED", rejected { workflow().resume(frozen) }.message)
            assertEquals(frozen, tokens.activeReplicaStage())
            assertNull(tokens.localCoreWriteAccess())
        }
        sql.execSQL("UPDATE icon_pack_selection SET rowid=84 WHERE rowid=83")
        remainsFrozen()
        sql.execSQL("UPDATE icon_pack_selection SET rowid=83 WHERE rowid=84")
        iconDb.icons().savePreference(AccountPackPreferenceRow(id(1), id(2), id(3), AccountPackPreference(following=false).encode()))
        remainsFrozen()
    }
}
