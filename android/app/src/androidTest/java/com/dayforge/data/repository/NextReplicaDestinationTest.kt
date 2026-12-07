package com.dayforge.data.repository

import android.database.sqlite.SQLiteFullException
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.room.withTransaction
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.dayforge.data.api.NextSyncHttp
import com.dayforge.data.api.dto.*
import com.dayforge.data.appearance.*
import com.dayforge.data.local.*
import com.dayforge.data.model.*
import com.dayforge.domain.appearance.*
import com.dayforge.domain.model.*
import com.dayforge.domain.service.AccountIconRuntime
import com.dayforge.domain.service.IconMaterialOutcome
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.first
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*
import okhttp3.RequestBody.Companion.toRequestBody
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/** Actual destination workflow tests; helpers are shared with final completion only. */
@RunWith(AndroidJUnit4::class)
class NextReplicaDestinationTest : NextReplicaDestinationFixture() {
    private val nativePageLimit = DestinationPageLimitFactory()
    init { storage.isolatedBuilder = { HabitDatabaseProvider.build(it, storage.queryCallback, nativePageLimit) } }

    /** One fixed real storage-full counterexample; no raw handle or SQL escapes. */
    private inner class DestinationPageLimitFactory : SupportSQLiteOpenHelper.Factory {
        @Volatile private var native: SupportSQLiteDatabase? = null
        @Volatile private var limited: SupportSQLiteDatabase? = null
        @Volatile private var limitPages = 0L
        @Volatile private var guardDrops: Set<String> = emptySet()
        private val writer = ThreadLocal<SupportSQLiteDatabase?>()
        private val claimed = AtomicBoolean()
        private val dropped = AtomicInteger()
        private val deleted = AtomicInteger()
        private val inserts = AtomicInteger()
        private val ended = AtomicInteger()
        private val returnedEnds = AtomicInteger()
        private val thrownEnds = AtomicInteger()
        private val nativeEndFailure = AtomicReference<Throwable?>()
        private val originalFull = AtomicReference<SQLiteFullException?>()
        private val observationFailure = AtomicReference<Throwable?>()

        private fun primary(): SupportSQLiteDatabase = requireNotNull(native).also {
            check(db.inTransaction() && it.isOpen && it.inTransaction())
        }
        private fun pragma(raw: SupportSQLiteDatabase, name: String): Long = raw.query("PRAGMA $name").use {
            check(it.moveToFirst() && it.getType(0) == android.database.Cursor.FIELD_TYPE_INTEGER)
            it.getLong(0).also { _ -> check(!it.moveToNext()) }
        }
        fun limitToCurrentPages(): Long {
            check(limited == null && !claimed.get())
            val raw = primary()
            val maximum = pragma(raw, "max_page_count")
            val pages = pragma(raw, "page_count")
            guardDrops = (ReplicaProjection.TABLES + CountCommandV20Schema.localTables(raw.version)).flatMap { table ->
                listOf("insert", "update", "delete").map { "DROP TRIGGER `replica_fence_${table}_$it`" }
            }.toSet()
            assertEquals(pages, pragma(raw, "max_page_count=$pages"))
            limitPages = pages; limited = raw
            return maximum
        }
        fun restore(maximum: Long) {
            val raw = primary()
            check(limited === raw && writer.get() == null)
            assertEquals(maximum, pragma(raw, "max_page_count=$maximum"))
            limited = null
        }
        fun requireReplacementFailure(failure: Throwable) {
            val raw = requireNotNull(limited)
            assertSame(raw, native); assertFalse(raw.inTransaction())
            assertTrue("The original approved guard DROP claimed the real writer", claimed.get())
            assertTrue("Original guard DDL really completed", dropped.get() > 0)
            assertTrue("Original replacement DELETE really completed", deleted.get() > 0)
            assertTrue("Original projection INSERT was really attempted", inserts.get() > 0)
            val original = requireNotNull(originalFull.get())
            assertTrue("The same native replacement SQLiteFull escaped", generateSequence(failure) { it.cause }.any { it === original })
            assertEquals("Actual outer business END was observed", 1, ended.get())
            assertEquals("END has one actual returned or thrown result", 1, returnedEnds.get() + thrownEnds.get())
            assertTrue((returnedEnds.get() == 0) == (nativeEndFailure.get() != null))
            assertNull("Observation must not replace a native error", observationFailure.get())
            // SQLITE_FULL may auto-rollback before Android issues its own ROLLBACK.
            // Neither END result nor Android's cleared transaction stack proves SQL fate.
            android.util.Log.d("DestinationSqlFullFault", "guard_drops=${dropped.get()} deletes=${deleted.get()} " +
                "insert_attempts=${inserts.get()} end_returned=${returnedEnds.get()} end_threw=${thrownEnds.get()} " +
                "end_error_type=${nativeEndFailure.get()?.javaClass?.simpleName ?: "none"}")
        }
        private fun execute(raw: SupportSQLiteDatabase, sql: String, action: () -> Unit) {
            if (limited !== raw) { action(); return }
            val drop = sql in guardDrops
            if (drop && writer.get() == null) {
                check(primary() === raw && pragma(raw, "max_page_count") == limitPages)
                check(claimed.compareAndSet(false, true))
                writer.set(raw)
            }
            if (writer.get() !== raw) { action(); return }
            check(raw.inTransaction())
            val delete = ReplicaProjection.TABLES.any { sql == "DELETE FROM `$it`" }
            val insert = ReplicaProjection.TABLES.any { sql.startsWith("INSERT INTO `$it`(") }
            if (insert) inserts.incrementAndGet()
            try {
                action()
                if (drop) dropped.incrementAndGet()
                if (delete) deleted.incrementAndGet()
            } catch (failure: SQLiteFullException) {
                originalFull.compareAndSet(null, failure)
                throw failure
            }
        }
        override fun create(configuration: SupportSQLiteOpenHelper.Configuration): SupportSQLiteOpenHelper {
            check(configuration.context.packageName == "com.dayforge.testbed")
            var original: SupportSQLiteDatabase? = null; var adapted: SupportSQLiteDatabase? = null
            val monitor = Any()
            fun wrap(raw: SupportSQLiteDatabase): SupportSQLiteDatabase = synchronized(monitor) {
                check(limited == null || limited === raw) { "Quota cannot move to another live owner" }
                if (original !== raw) {
                    original = raw; native = raw
                    adapted = object : SupportSQLiteDatabase by raw {
                        override fun execSQL(sql: String) = execute(raw, sql) { raw.execSQL(sql) }
                        override fun execSQL(sql: String, bindArgs: Array<out Any?>) = execute(raw, sql) { raw.execSQL(sql, bindArgs) }
                        override fun endTransaction() {
                            if (limited !== raw || writer.get() !== raw) {
                                if (limited !== raw) writer.remove()
                                raw.endTransaction(); return
                            }
                            var returned = false
                            var endingFailure: Throwable? = null
                            try { raw.endTransaction(); returned = true }
                            catch (failure: Throwable) { endingFailure = failure; throw failure }
                            finally {
                                try {
                                    if (!raw.inTransaction()) {
                                        try {
                                            ended.incrementAndGet()
                                            if (returned) returnedEnds.incrementAndGet()
                                            else {
                                                check(nativeEndFailure.compareAndSet(null, requireNotNull(endingFailure)))
                                                thrownEnds.incrementAndGet()
                                            }
                                        } finally { writer.remove() }
                                    }
                                } catch (observation: Throwable) { observationFailure.compareAndSet(null, observation) }
                            }
                        }
                    }
                }
                requireNotNull(adapted)
            }
            val parent = configuration.callback
            val callback = object : SupportSQLiteOpenHelper.Callback(parent.version) {
                override fun onConfigure(db: SupportSQLiteDatabase) = parent.onConfigure(wrap(db))
                override fun onCreate(db: SupportSQLiteDatabase) = parent.onCreate(wrap(db))
                override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = parent.onUpgrade(wrap(db), oldVersion, newVersion)
                override fun onDowngrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = parent.onDowngrade(wrap(db), oldVersion, newVersion)
                override fun onOpen(db: SupportSQLiteDatabase) = parent.onOpen(wrap(db))
                override fun onCorruption(db: SupportSQLiteDatabase) = parent.onCorruption(wrap(db))
            }
            val helper = FrameworkSQLiteOpenHelperFactory().create(SupportSQLiteOpenHelper.Configuration.builder(configuration.context)
                .name(configuration.name).callback(callback).noBackupDirectory(configuration.useNoBackupDirectory).build())
            return object : SupportSQLiteOpenHelper by helper {
                override val writableDatabase get() = wrap(helper.writableDatabase)
                override val readableDatabase get() = wrap(helper.readableDatabase)
            }
        }
    }

    @Test fun actualCatchupPublishesOneNewCheckpointPreservesOriginalArchiveAndKeepsAllConsumersFrozen() = runBlocking<Unit> {
        initialize(); val initial = workflow().bindDestination(committed())
        val archiveBytes = archive(initial).readBytes(); val oldSql = ReplicaProjection.capture(db).hash
        val before = dataStore.data.first(); val calls = peer.requests.size
        assertEquals(initial, workflow().catchUp(initial)); assertEquals(before, dataStore.data.first())
        changedDestination("Caught up", 21)
        val changes = destinationTransform
        destinationTransform = { response -> changes(response).let { updated -> updated.copy(snapshot = updated.snapshot.copy(
            changes = updated.snapshot.changes + canonical("metric_observation", id(54), buildJsonObject {
                put("metric_uuid", metric.uuid); put("value", "21.125"); put("unit", "kg")
                put("occurred_at", time); put("received_at", time); put("local_date", "2026-10-06"); put("timezone", "Asia/Shanghai")
                put("note", "Caught up observation"); put("source_type", "app"); put("source_device_id", id(4))
                put("external_event_id", JsonNull); put("metadata", buildJsonObject {})
            }))) } }
        val current = workflow().catchUp(initial)
        assertEquals(ReplicaSwitchPhase.CATCHUP_BOUND, current.phase); assertEquals(8L, current.generation)
        assertEquals(initial.target, current.target); assertEquals(initial.candidateHash, current.candidateHash)
        assertEquals(initial.archive, current.archive); assertArrayEquals(archiveBytes, archive(current).readBytes())
        assertNotEquals(oldSql, ReplicaProjection.capture(db).hash)
        assertEquals("Caught up", db.habitDao().getHabitByUuid(habit.uuid)!!.name)
        val observation = db.metricLogDao().getLogByUuid(id(54))!!
        assertEquals(21.125, observation.value, 0.0); assertEquals(millis, observation.date)
        assertEquals("Asia/Shanghai", observation.recordedTimezone); assertEquals("Caught up observation", observation.note)
        assertTrue(db.syncOutboxDao().getAll().isEmpty()); assertFalse(db.nextRequestDao().hasAny())
        assertEquals(21L, tokens.syncCursor.first()); assertEquals(21L, db.nextSyncStateDao().rows().single().cursor)
        assertEquals(current.publishedSnapshot.contentHash, db.nextSyncStateDao().rows().single().batchHash)
        assertEquals(ReplicaSwitchStage.encodeCatchup(current), dataStore.data.first()[ReplicaSwitchStage.catchupKey(current)])
        assertNotNull(rejected { workflow().catchUp(initial) }); assertFrozen(current)
        assertTrue(peer.requests.drop(calls).all { it.method == "GET" })
        coldReopen(); assertEquals(current, workflow().resume(current))
        assertTrue(workflow().verifyDestinationSnapshot(current).matchesCommittedSnapshot)
        assertEquals(current, workflow().catchUp(current)); assertFrozen(current)
        materialReply = { materialResponse(it) }
        assertEquals(IconMaterialOutcome.RETRY, workflow().recoverMaterials(current, runtime(), AccountIconHttp(client, tokens, peer.origin)))
        val verified = workflow().verifyMaterials(current, runtime(), AccountIconHttp(client, tokens, peer.origin)) as ReplicaMaterialVerification.Verified
        assertFalse(verified.proof.activationAuthorized); assertFrozen(current)
    }

    @Test fun failedCatchupSqlRollsBackAllTablesAndDdlThenColdReplansFreshServerWithoutErasingOldIntent() = runBlocking<Unit> {
        initialize(); val initial = workflow().bindDestination(committed())
        val sql = ReplicaProjection.capture(db).hash; val schema = ReplicaProjection.schemaHash(db)
        val bytes = archive(initial).readBytes(); changedDestination("Blocked catchup", 21)
        val changes = destinationTransform
        destinationTransform = { response -> changes(response).let { updated -> updated.copy(snapshot = updated.snapshot.copy(
            changes = updated.snapshot.changes + (200..229).map {
                canonical("metric", id(it), NextStructureMapper.writeMetric(metric.copy(uuid = id(it), name = "Catchup metric $it",
                    description = "x".repeat(1000))))
            })) } }
        // The original real quota is applied to Room's actual native writer below the unchanged SQL guard.
        val maximum = db.withTransaction { nativePageLimit.limitToCurrentPages() }
        var failure: Throwable? = null
        try {
            val error = rejected { workflow().catchUp(initial) }
            assertTrue("Must exercise actual SQLiteFull rollback, got $error", generateSequence(error as Throwable?) { it.cause }
                .any { it is android.database.sqlite.SQLiteFullException })
            nativePageLimit.requireReplacementFailure(error)
        } catch (error: Throwable) { failure = error; throw error }
        finally {
            try { withContext(NonCancellable) { db.withTransaction { nativePageLimit.restore(maximum) } } }
            catch (cleanup: Throwable) {
                val original = failure
                if (original == null) throw cleanup
                if (original !== cleanup) original.addSuppressed(cleanup)
            }
        }
        val pending = tokens.activeReplicaStage()!!
        assertEquals(ReplicaSwitchPhase.CATCHUP_COMMITTING, pending.phase); assertEquals(7L, pending.generation)
        assertEquals(ReplicaCatchupFate.PREVIOUS, NextReplicaCommitStore(db, tokens, sessions).catchupFate(pending))
        assertEquals(sql, ReplicaProjection.capture(db).hash); assertEquals(schema, ReplicaProjection.schemaHash(db))
        assertEquals(20L, tokens.syncCursor.first()); assertEquals(initial.fence, db.nextReplicaFenceDao().state())
        assertNotNull(rejected { db.habitDao().update(habit.copy(name = "Forbidden writer")) })
        val savedIntent = dataStore.data.first()[ReplicaSwitchStage.catchupKey(pending)]!!
        coldReopen(); changedDestination("Fresh after rollback", 22)
        val current = workflow().resume(pending)
        assertEquals(10L, current.generation); assertEquals(ReplicaSwitchPhase.CATCHUP_BOUND, current.phase)
        assertEquals("Fresh after rollback", db.habitDao().getHabitByUuid(habit.uuid)!!.name)
        assertEquals(22L, tokens.syncCursor.first()); assertEquals(schema, ReplicaProjection.schemaHash(db))
        assertEquals(savedIntent, dataStore.data.first()[ReplicaSwitchStage.catchupKey(pending)])
        assertNotNull(dataStore.data.first()[ReplicaSwitchStage.catchupKey(current)])
        assertArrayEquals(bytes, archive(current).readBytes()); assertFrozen(current)
    }

    @Test fun lostCatchupSqlReturnFinishesForwardAfterSameOwnerReauthenticationThenCanCatchUpAgain() = runBlocking<Unit> {
        initialize(); val initial = workflow().bindDestination(committed()); val bytes = archive(initial).readBytes()
        changedDestination("First committed catchup", 21)
        val (pending, fresh) = pendingCatchup(initial)
        NextReplicaCommitStore(db, tokens, sessions).catchup(pending, fresh)
        assertEquals(ReplicaCatchupFate.COMMITTED, NextReplicaCommitStore(db, tokens, sessions).catchupFate(pending))
        assertEquals(20L, tokens.syncCursor.first()); assertEquals(21L, db.nextSyncStateDao().rows().single().cursor)
        assertNotNull(rejected { workflow().cancel(pending) })
        val calls = peer.requests.size; coldReopen(); changedDestination("Second committed catchup", 22)
        tokens.clearAuthenticationTokens(); assertNotNull(rejected { workflow().resume(pending) })
        tokens.saveLoginSession("synthetic-catchup-new", "synthetic-catchup-refresh", "member", id(1), false)
        val first = workflow().resume(pending)
        assertEquals(8L, first.generation); assertEquals(calls, peer.requests.size)
        assertEquals("First committed catchup", db.habitDao().getHabitByUuid(habit.uuid)!!.name)
        assertEquals(21L, tokens.syncCursor.first()); assertFrozen(first)
        val second = workflow().catchUp(first)
        assertEquals(10L, second.generation); assertEquals(first.publishedSnapshot, second.catchup!!.previous)
        assertEquals("Second committed catchup", db.habitDao().getHabitByUuid(habit.uuid)!!.name)
        assertEquals(22L, tokens.syncCursor.first()); assertArrayEquals(bytes, archive(second).readBytes())
        assertNotNull(dataStore.data.first()[ReplicaSwitchStage.catchupKey(first)])
        assertNotNull(dataStore.data.first()[ReplicaSwitchStage.catchupKey(second)])
        val before = dataStore.data.first()
        dataStore.edit { it[ReplicaSwitchStage.catchupKey(second)] = "{}" }
        val callsBeforeDamage = peer.requests.size
        assertEquals("SYNC_REPLICA_CATCHUP_INTENT_CHANGED", rejected { workflow().catchUp(second) }.message)
        assertEquals(callsBeforeDamage, peer.requests.size); assertNull(tokens.localCoreWriteAccess())
        dataStore.updateData { before }; assertFrozen(second)
    }

    @Test fun catchupRejectsGrantRegressionOrSameVersionDriftAndBindsOnlyFreshGrantsWhileRemainingFrozen() = runBlocking<Unit> {
        initialize(); val initial = workflow().bindDestination(committed())
        val before = dataStore.data.first(); val sql = ReplicaProjection.capture(db).hash
        destinationTransform = { it.copy(device = it.device.copy(capabilityRevision = 1)) }
        assertEquals("SYNC_RECOVERY_PERMISSION_CHANGED", rejected { workflow().catchUp(initial) }.message)
        destinationTransform = { it.copy(device = it.device.copy(capabilities = listOf("sync.read"))) }
        assertEquals("SYNC_RECOVERY_PERMISSION_CHANGED", rejected { workflow().catchUp(initial) }.message)
        changedDestination("Regressed cursor", 19); assertNotNull(rejected { workflow().catchUp(initial) })
        val timer = TimerSessionResponse(id(60), timerHabit.uuid, "paused", id(61), 1, 2, 3,
            time, time, null, "Asia/Shanghai", false, 1, 1, 500, time, null)
        destinationTransform = { it.copy(activeTimer = timer, snapshot = it.snapshot.copy(births =
            it.snapshot.births + ChallengeBirth("timer_session", id(60), initialChallengeRoundHead(timerHabit.uuid)))) }
        assertEquals("SYNC_RECOVERY_REVIEW_REQUIRED", rejected { workflow().catchUp(initial) }.message)
        assertEquals(before, dataStore.data.first()); assertEquals(sql, ReplicaProjection.capture(db).hash)
        assertTrue(peer.requests.all { it.method == "GET" }); assertFrozen(initial)
        destinationTransform = { it.copy(device = it.device.copy(capabilityRevision = 3, capabilities = listOf("sync.read"))) }
        val bound = workflow().catchUp(initial)
        assertEquals(initial.target, bound.target); assertEquals(3, bound.publishedSnapshot.target.capabilityRevision)
        assertEquals(listOf("sync.read"), bound.publishedSnapshot.target.capabilities)
        assertEquals(3, tokens.replicaDestinationAccess(bound).capabilityRevision)
        assertEquals(setOf("sync.read"), tokens.replicaDestinationAccess(bound).capabilities)
        assertEquals(20L, tokens.syncCursor.first()); assertFrozen(bound)
        coldReopen(); assertTrue(workflow().verifyDestinationSnapshot(bound).matchesCommittedSnapshot)
        assertEquals(bound, workflow().catchUp(bound)); assertFrozen(bound)
    }

    @Test fun cancellationAfterCatchupDsPublicationJoinsDurabilityAndColdResumeDoesNotRepeatSqlOrHttp() = runBlocking<Unit> {
        initialize(); val initial = workflow().bindDestination(committed()); changedDestination("Cancellation catchup", 21)
        val (pending, fresh) = pendingCatchup(initial)
        NextReplicaCommitStore(db, tokens, sessions).catchup(pending, fresh)
        val armed = AtomicBoolean(true); val calls = peer.requests.size
        lateinit var writing: Deferred<ReplicaSwitchStage>
        val actualDataStore = dataStore
        dataStore = object : androidx.datastore.core.DataStore<androidx.datastore.preferences.core.Preferences> by actualDataStore {
            override suspend fun updateData(transform: suspend (androidx.datastore.preferences.core.Preferences) ->
                androidx.datastore.preferences.core.Preferences): androidx.datastore.preferences.core.Preferences = actualDataStore.updateData { before ->
                val after = transform(before)
                val saved = after[ReplicaSwitchStage.key(pending.recoveryId)]?.let { ReplicaSwitchStage.decode(it) }
                if (saved?.phase == ReplicaSwitchPhase.CATCHUP_BOUND && armed.compareAndSet(true, false)) writing.cancel()
                after
            }
        }
        tokens = TokenManager(dataStore); preferences = PreferencesManager(dataStore, tokens = tokens); materialParticipants()
        writing = async(start = CoroutineStart.LAZY) { workflow().resume(pending) }; writing.start()
        val error = runCatching { writing.await() }.exceptionOrNull()
        assertTrue("Expected cancellation at actual DS transform, got $error", error is CancellationException)
        writing.cancelAndJoin(); assertFalse(armed.get())
        val bound = tokens.activeReplicaStage()!!
        assertEquals(ReplicaSwitchPhase.CATCHUP_BOUND, bound.phase); assertEquals(21L, tokens.syncCursor.first())
        coldReopen(); assertEquals(bound, workflow().resume(bound)); assertEquals(calls, peer.requests.size)
        assertFrozen(bound)
    }

    @Test fun actualDestinationReadRevalidatesColdSqlArchiveAndScopeWithoutOpeningConsumers() = runBlocking<Unit> {
        initialize(); val stage = workflow().bindDestination(committed())
        val sql = ReplicaProjection.capture(db).hash; val preferencesBefore = dataStore.data.first()
        val bytes = archive(stage).readBytes(); val calls = peer.requests.size
        assertNotNull(rejected { http.recoveryPreview(access(), stage.newEpoch, stage.installationId) })
        assertEquals(calls, peer.requests.size) // Old preview must still reject same-epoch access.
        val preview = workflow().verifyDestinationSnapshot(stage)
        assertTrue(preview.matchesCommittedSnapshot); assertFalse(preview.activationAuthorized)
        assertEquals(stage.newEpoch, preview.candidate.original.session.syncEpoch)
        assertEquals(sql, preview.candidate.projection.hash)
        for (input in peer.requests.drop(calls)) {
            assertEquals("GET", input.method); assertTrue(input.body.isEmpty())
            assertTrue(input.path in setOf("/api/v2/system/identity", "/api/v2/sync/rounds/recovery-preview"))
            if (input.path.endsWith("recovery-preview")) assertEquals(stage.newEpoch, input.headers["x-dayforge-sync-epoch"])
        }
        coldReopen(); assertTrue(workflow().verifyDestinationSnapshot(stage).matchesCommittedSnapshot)
        assertEquals(preferencesBefore, dataStore.data.first()); assertEquals(sql, ReplicaProjection.capture(db).hash)
        assertArrayEquals(bytes, archive(stage).readBytes()); assertFrozen(stage)
    }

    @Test fun freshDestinationChangeBypassesInheritedHttpCacheButDoesNotReplaceFrozenSql() = runBlocking<Unit> {
        initialize(); val stage = workflow().bindDestination(committed())
        val sql = ReplicaProjection.capture(db).hash; val preferencesBefore = dataStore.data.first()
        okhttp3.Cache(File(directory, "destination-http-cache"), 1024 * 1024).use { cache ->
            client = client.newBuilder().cache(cache).build(); http = NextSyncHttp(client, tokens, peer.origin)
            assertTrue(workflow().verifyDestinationSnapshot(stage).matchesCommittedSnapshot)
            val calls = peer.requests.size
            destinationTransform = { response -> response.copy(snapshot = response.snapshot.copy(nextCursor = 21,
                changes = response.snapshot.changes.map { change -> if (change.entityUuid != habit.uuid) change else
                    change.copy(revision = 2, payload = JsonObject(change.payload + mapOf("title" to JsonPrimitive("Fresh destination"),
                        "revision" to JsonPrimitive(2)))) })) }
            val fresh = workflow().verifyDestinationSnapshot(stage)
            assertFalse(fresh.matchesCommittedSnapshot); assertFalse(fresh.activationAuthorized)
            assertEquals(21L, fresh.candidate.cursor)
            assertEquals(JsonPrimitive("Fresh destination"), fresh.candidate.records.getValue(ReplicaRecordKey("plan_node", habit.uuid)).jsonObject["title"])
            assertEquals(2, peer.requests.size - calls)
        }
        assertEquals(preferencesBefore, dataStore.data.first()); assertEquals(sql, ReplicaProjection.capture(db).hash)
        assertFrozen(stage)
    }

    @Test fun destinationReadLeaseCannotEscapeOwnerOrFactoryAnd401NeverRefreshes() = runBlocking<Unit> {
        initialize(); val stage = workflow().bindDestination(committed())
        lateinit var retained: ReplicaDestinationReadAccess
        ReplicaDestinationReadAccess.verified(db, tokens, sessions, ReplicaPrivateArchiveStore(directory), stage) { read ->
            retained = read
            val calls = peer.requests.size
            coroutineScope { assertEquals("SYNC_RECOVERY_READ_OWNER_CHANGED", async { rejected { read.read(http) } }.await().message) }
            assertEquals(calls, peer.requests.size)
            val good = okhttp3.Request.Builder().url(peer.origin.newBuilder().encodedPath("/api/v2/sync/rounds/recovery-preview")
                .addQueryParameter("device_id", stage.deviceId).addQueryParameter("challenge_contract", "1")
                .addQueryParameter("installation_id", stage.installationId).build())
                .tag(com.dayforge.data.api.MaterialHttpRoute::class.java, com.dayforge.data.api.MaterialHttpRoute(peer.origin, null))
                .tag(ReplicaDestinationReadAccess::class.java, read).tag(LocalSyncAccess::class.java, read.access)
                .tag(AuthenticationSession::class.java, read.access.session.authentication)
                .header("X-DayForge-Protocol", "5").header("X-DayForge-Server-Instance", stage.serverInstanceId)
                .header("X-DayForge-Sync-Epoch", stage.newEpoch).build()
            read.authorizeRequest(tokens, good)
            for (request in listOf(good.newBuilder().method("POST", byteArrayOf().toRequestBody()).build(),
                good.newBuilder().url(good.url.newBuilder().encodedPath("/api/v2/auth/refresh").build()).build(),
                good.newBuilder().url(good.url.newBuilder().addQueryParameter("device_id", stage.deviceId).build()).build(),
                good.newBuilder().url(good.url.newBuilder().addQueryParameter("owner", stage.accountId).build()).build(),
                good.newBuilder().header("X-DayForge-Sync-Epoch", stage.oldEpoch).build(),
                good.newBuilder().tag(ReplicaDestinationReadAccess::class.java, null).build())) {
                assertTrue(rejected { read.authorizeRequest(tokens, request) } is java.io.IOException)
            }
            assertEquals(calls, peer.requests.size)
            assertTrue(NextReplicaCandidateValidator(app, tokens, sessions, preferences)
                .validateDestination(read, read.read(http)).projection.hash == stage.target!!.projectionHash)
        }
        val calls = peer.requests.size
        assertEquals("SYNC_RECOVERY_READ_CLOSED", rejected { retained.read(http) }.message)
        assertEquals(calls, peer.requests.size)
        destinationFailure = 401
        val preferencesBefore = dataStore.data.first()
        assertTrue(rejected { workflow().verifyDestinationSnapshot(stage) } is com.dayforge.data.api.NextSyncHttpFailure)
        assertEquals(2, peer.requests.size - calls)
        assertTrue(peer.requests.drop(calls).all { it.method == "GET" && !it.path.contains("refresh") })
        assertEquals(preferencesBefore, dataStore.data.first()); assertFrozen(stage)
    }

    @Test fun damagedActualControlTypeOrArchiveDeniesDestinationReadBeforeNetworkAndLeavesBytesUntouched() = runBlocking<Unit> {
        initialize(); val stage = workflow().bindDestination(committed())
        // Isolated corruption fixture: restore the exact guard DDL after changing raw storage.
        // This is not a product mutation API or an ordinary fence bypass.
        suspend fun fenceRevision(value: Number) = db.withTransaction {
            val sql = db.openHelper.writableDatabase
            val guard = sql.query("SELECT sql FROM sqlite_master WHERE name='replica_fence_control_update'").use {
                check(it.moveToFirst()); it.getString(0)
            }
            sql.execSQL("DROP TRIGGER replica_fence_control_update")
            sql.execSQL("UPDATE next_replica_fence SET capabilityRevision=? WHERE id=1", arrayOf<Any>(value))
            sql.execSQL(guard)
        }
        val callsBeforeDamage = peer.requests.size
        fenceRevision(stage.capabilityRevision + 0.5)
        assertEquals(stage.fence, db.nextReplicaFenceDao().state()) // DAO coercion alone hides it.
        assertEquals("real", db.openHelper.writableDatabase.query("SELECT typeof(capabilityRevision) FROM next_replica_fence").use {
            check(it.moveToFirst()); it.getString(0)
        })
        assertEquals("SYNC_REPLICA_FENCE_INVALID", rejected { workflow().verifyDestinationSnapshot(stage) }.message)
        assertEquals(callsBeforeDamage, peer.requests.size)
        fenceRevision(stage.capabilityRevision.toLong())
        assertTrue(workflow().verifyDestinationSnapshot(stage).matchesCommittedSnapshot)
        val damaged = archive(stage).readBytes().also { it[it.lastIndex] = (it.last().toInt() xor 1).toByte() }
        archive(stage).writeBytes(damaged)
        val calls = peer.requests.size; val before = dataStore.data.first(); val sql = ReplicaProjection.capture(db).hash
        assertNotNull(rejected { workflow().verifyDestinationSnapshot(stage) })
        assertEquals(calls, peer.requests.size); assertEquals(before, dataStore.data.first())
        assertEquals(sql, ReplicaProjection.capture(db).hash); assertArrayEquals(damaged, archive(stage).readBytes())
        assertFrozen(stage)
    }

    @Test fun frozenDestinationDownloadsAuthenticatedNewScopeBytesWithoutBorrowingOldReadyOrSelecting() = runBlocking<Unit> {
        initialize(); val old = icons.capture()
        icons.reserveAsset(old, asset); icons.reservePack(old, pack)
        store.install(old, asset.assetId, hash, svg); store.select(old, 0, IconPackVersion(pack.packId, 1))
        val committed = committed(); val calls = peer.requests.size
        assertNotNull(rejected { workflow().recoverMaterials(committed, runtime(), AccountIconHttp(client, tokens, peer.origin)) })
        assertEquals(calls, peer.requests.size)
        val destination = workflow().bindDestination(committed); val archiveBytes = archive(destination).readBytes()
        val sql = ReplicaProjection.capture(db).hash; val metadata = dataStore.data.first()
        materialReply = { materialResponse(it) }
        assertNotNull(rejected { runtime().synchronize(icons.capture(), AccountIconHttp(client, tokens, peer.origin)) })
        assertEquals(calls, peer.requests.size)
        assertEquals(IconMaterialOutcome.RETRY, workflow().recoverMaterials(destination, runtime(), AccountIconHttp(client, tokens, peer.origin)))
        val context = icons.capture(); assertNull(icons.installation(context, asset.assetId, hash).validationProfile)
        assertTrue(destinationJobs().all { it.kind == "download" && it.state == "pending" })
        assertNull(icons.selection(context).pack); assertNotNull(rejected { store.read(context, asset.assetId, hash) })
        assertEquals(IconMaterialOutcome.COMPLETE, workflow().recoverMaterials(destination, runtime(), AccountIconHttp(client, tokens, peer.origin)))
        assertArrayEquals(svg, store.read(context, asset.assetId, hash)); store.verifyPack(context, pack)
        assertTrue(destinationJobs().all { it.state == "complete" })
        assertNull(icons.selection(context).pack); assertNotNull(rejected { store.select(context, 0, IconPackVersion(pack.packId, 1)) })
        assertNotNull(rejected { transfers.enqueueAsset(context, asset.assetId) })
        assertNotNull(rejected { icons.authorized(context) { error("Publication must remain blocked") } })
        assertEquals(metadata, dataStore.data.first()); assertEquals(sql, ReplicaProjection.capture(db).hash)
        assertArrayEquals(archiveBytes, archive(destination).readBytes()); assertFrozen(destination)
        val materialCalls = peer.requests.drop(calls).filter { it.path.startsWith("/api/v2/appearance/") }
        assertEquals(1, materialCalls.count { it.path.endsWith("/content/light") }); assertTrue(materialCalls.all { it.method == "GET" })
        coldReopen(); assertEquals(IconMaterialOutcome.COMPLETE,
            workflow().recoverMaterials(destination, runtime(), AccountIconHttp(client, tokens, peer.origin)))
        assertArrayEquals(svg, store.read(icons.capture(), asset.assetId, hash)); assertFrozen(destination)
        assertEquals(1, peer.requests.count { it.path.endsWith("/content/light") })
        val verified = workflow().verifyMaterials(destination, runtime(), AccountIconHttp(client, tokens, peer.origin)) as ReplicaMaterialVerification.Verified
        assertEquals(AccountIconSelection(1, IconPackVersion(pack.packId, 1)), verified.proof.selection)
        assertFalse(verified.proof.activationAuthorized); assertTrue(verified.proof.unresolvedRoles.isEmpty())
        coldReopen()
        val again = workflow().verifyMaterials(destination, runtime(), AccountIconHttp(client, tokens, peer.origin)) as ReplicaMaterialVerification.Verified
        assertEquals(verified.proof.hash, again.proof.hash); assertEquals(verified.proof.selection, again.proof.selection)
        assertArrayEquals(archiveBytes, archive(destination).readBytes()); assertEquals(metadata, dataStore.data.first())
        assertEquals(sql, ReplicaProjection.capture(db).hash); assertFrozen(destination)
        val ready = File(directory, "account-icons-v1/${id(1)}/${id(2)}/${id(99)}/$hash")
        val damaged = svg.copyOf().also { it[10] = (it[10].toInt() xor 1).toByte() }; ready.writeBytes(damaged)
        assertNotNull(rejected { workflow().verifyMaterials(destination, runtime(), AccountIconHttp(client, tokens, peer.origin)) })
        assertArrayEquals(damaged, ready.readBytes()); assertEquals(verified.proof.selection, icons.selection(icons.capture()))
        assertFrozen(destination)
    }

    @Test fun transientMaterialFailureRetainsNewDownloadIdentityAndColdResumeNeverReplaysOldNamespaceWork() = runBlocking<Unit> {
        initialize(); val destination = workflow().bindDestination(committed()); materialReply = { materialResponse(it) }
        assertEquals(IconMaterialOutcome.RETRY, workflow().recoverMaterials(destination, runtime(), AccountIconHttp(client, tokens, peer.origin)))
        val pending = destinationJobs().single(); assertEquals("download", pending.kind)
        for (status in listOf(503, 401)) {
            materialReply = { input -> if (input.path.endsWith("/content/light"))
                MaterialSocketServer.Reply(byteArrayOf(), status = status) else materialResponse(input) }
            assertEquals(IconMaterialOutcome.RETRY, workflow().recoverMaterials(destination, runtime(), AccountIconHttp(client, tokens, peer.origin)))
            assertEquals(pending.operationId, destinationJobs().single().operationId)
        }
        val retried = destinationJobs().single()
        assertEquals(pending.operationId, retried.operationId); assertEquals("pending", retried.state)
        assertNull(icons.installation(icons.capture(), asset.assetId, hash).validationProfile)
        ReplicaMaterialAccess.verified(db, tokens, sessions, ReplicaPrivateArchiveStore(directory), destination) { context ->
            assertEquals(pending.operationId, transfers.prepareNext(context)!!.job.operationId)
        }
        assertEquals("sending", destinationJobs().single().state)
        coldReopen(); materialReply = { materialResponse(it) }
        assertEquals(IconMaterialOutcome.COMPLETE, workflow().recoverMaterials(destination, runtime(), AccountIconHttp(client, tokens, peer.origin)))
        val complete = destinationJobs().single(); assertEquals(pending.operationId, complete.operationId)
        assertTrue(complete.generation > retried.generation); assertEquals("complete", complete.state)
        assertArrayEquals(svg, store.read(icons.capture(), asset.assetId, hash)); assertFrozen(destination)
        assertTrue(peer.requests.filter { it.path.startsWith("/api/v2/appearance/") }.all { it.method == "GET" && it.target.contains("sync_epoch=${id(99)}") })
        val verified = workflow().verifyMaterials(destination, runtime(), AccountIconHttp(client, tokens, peer.origin)) as ReplicaMaterialVerification.Verified
        assertEquals(AccountIconSelection(0, null), verified.proof.selection)
        assertFalse(verified.proof.activationAuthorized)
        assertEquals(setOf("habit.custom", "metric.custom"), verified.proof.unresolvedRoles)
        assertFrozen(destination)
    }

    @Test fun recoveryLeaseCannotAuthorizeWritesMalformedScopeRefreshOrWorkAfterReauthenticationOrReturn() = runBlocking<Unit> {
        initialize(); val destination = workflow().bindDestination(committed()); materialReply = { materialResponse(it) }
        val otherStore = AccountIconStore(icons, AccountIconFiles(directory))
        val otherTransfers = AccountIconTransfers(iconDb, icons, otherStore)
        val otherImports = AccountIconImport(icons, otherStore, otherTransfers)
        val otherRuntime = AccountIconRuntime(icons, otherStore, AccountIconRenderer(icons, otherStore), otherImports,
            AccountIconDocuments(otherImports, app.contentResolver), {})
        val beforeCalls = peer.requests.size
        assertEquals("ICON_RECOVERY_STORE_MISMATCH", rejected {
            workflow().verifyMaterials(destination, otherRuntime, AccountIconHttp(client, tokens, peer.origin))
        }.message)
        assertEquals(beforeCalls, peer.requests.size)
        var captured: AccountIconContext? = null
        ReplicaMaterialAccess.verified(db, tokens, sessions, ReplicaPrivateArchiveStore(directory), destination) { context ->
            captured = context; val lease = context.recovery!!
            val route = com.dayforge.data.api.MaterialHttpRoute(peer.origin, null)
            val url = peer.origin.newBuilder().encodedPath("/api/v2/appearance/catalog")
                .addQueryParameter("server_instance_id", id(2)).addQueryParameter("sync_epoch", id(99))
                .addQueryParameter("device_id", id(4)).addQueryParameter("after", "0").addQueryParameter("limit", "4").build()
            val valid = okhttp3.Request.Builder().url(url).header("X-DayForge-Protocol", "5")
                .tag(com.dayforge.data.api.MaterialHttpRoute::class.java, route)
                .tag(AuthenticationSession::class.java, context.access.session.authentication)
                .tag(LocalIconAccess::class.java, context.access).tag(ReplicaMaterialAccess::class.java, lease).build()
            lease.authorizeRequest(tokens, valid)
            val invalid = listOf(valid.newBuilder().delete().build(), valid.newBuilder().url(url.newBuilder()
                .addQueryParameter("limit", "4").build()).build(), valid.newBuilder().url(url.newBuilder()
                .setQueryParameter("sync_epoch", id(3)).build()).build(), valid.newBuilder().url(url.newBuilder()
                .encodedPath("/api/v2/auth/refresh").build()).build(), valid.newBuilder().url(url.newBuilder()
                .setQueryParameter("after", "00").build()).build())
            val calls = peer.requests.size
            for (request in invalid) {
                assertNotNull(rejected { lease.authorizeRequest(tokens, request) })
                assertNotNull(rejected { withContext(Dispatchers.IO) { client.newCall(request).execute().close() } })
            }
            assertEquals(calls, peer.requests.size)
            assertNotNull(rejected { transfers.enqueueAsset(context, asset.assetId) })
        }
        assertNotNull(rejected { icons.library(captured!!) })
        assertNotNull(rejected { captured!!.recovery!!.authorize(tokens) })
        assertNotNull(rejected {
            ReplicaMaterialAccess.verified(db, tokens, sessions, ReplicaPrivateArchiveStore(directory), destination) { context ->
                captured = context
                tokens.saveLoginSession("synthetic-fresh", "synthetic-refresh-fresh", "member", id(1), false)
                assertNotNull(rejected { context.recovery!!.authorize(tokens) })
                assertNotNull(rejected { icons.library(context) })
                // Factory must also reject its return if authentication changed during owned work.
            }
        })
        assertNotNull(rejected { captured!!.recovery!!.authorize(tokens) })
        assertEquals(IconMaterialOutcome.RETRY, workflow().recoverMaterials(destination, runtime(), AccountIconHttp(client, tokens, peer.origin)))
        assertEquals(IconMaterialOutcome.COMPLETE, workflow().recoverMaterials(destination, runtime(), AccountIconHttp(client, tokens, peer.origin)))
        assertEquals("synthetic-fresh", tokens.accessToken.first()); assertFrozen(destination)
    }

    @Test fun explicitNoPackSurvivesFreshEmptyRemoteCatalogAndColdRepeatWithoutActivating() = runBlocking<Unit> {
        initialize(); val old = icons.capture()
        icons.reserveAsset(old, asset); icons.reservePack(old, pack)
        store.install(old, asset.assetId, hash, svg)
        store.select(old, 0, IconPackVersion(pack.packId, 1)); store.select(old, 1, null)
        val destination = workflow().bindDestination(committed()); val archiveBytes = archive(destination).readBytes()
        val sql = ReplicaProjection.capture(db).hash; val preferencesBefore = dataStore.data.first()
        materialReply = { materialResponse(it, emptyList()) }
        val verified = workflow().verifyMaterials(destination, runtime(), AccountIconHttp(client, tokens, peer.origin)) as ReplicaMaterialVerification.Verified
        assertEquals(AccountIconSelection(1, null), verified.proof.selection); assertFalse(verified.proof.activationAuthorized)
        assertEquals(setOf("habit.custom", "metric.custom"), verified.proof.unresolvedRoles)
        assertFalse(File(directory, "account-icons-v1/${id(1)}/${id(2)}/${id(99)}").exists())
        assertTrue(destinationJobs().isEmpty()); assertTrue(peer.requests.any { it.path == "/api/v2/appearance/catalog" })
        coldReopen()
        val again = workflow().verifyMaterials(destination, runtime(), AccountIconHttp(client, tokens, peer.origin)) as ReplicaMaterialVerification.Verified
        assertEquals(verified.proof.hash, again.proof.hash); assertEquals(verified.proof.selection, again.proof.selection)
        assertEquals(preferencesBefore, dataStore.data.first()); assertEquals(sql, ReplicaProjection.capture(db).hash)
        assertArrayEquals(archiveBytes, archive(destination).readBytes())
        assertNotNull(rejected { store.select(icons.capture(), 1, null) }); assertFrozen(destination)
    }

    @Test fun missingPinnedRevisionCannotFallBackAndFailedSelectionSqlColdResumesExactlyOnce() = runBlocking<Unit> {
        initialize(); val old = icons.capture()
        icons.reserveAsset(old, asset); icons.reservePack(old, pack); store.install(old, asset.assetId, hash, svg)
        store.select(old, 0, IconPackVersion(pack.packId, 1))
        val destination = workflow().bindDestination(committed())
        val another = pack.copy(revision = 2)
        var catalog = listOf(AppearanceCatalogEntry.Asset(1, asset), AppearanceCatalogEntry.Pack(2, another))
        materialReply = { materialResponse(it, catalog) }
        assertEquals(ReplicaMaterialVerification.Waiting(IconMaterialOutcome.RETRY),
            workflow().verifyMaterials(destination, runtime(), AccountIconHttp(client, tokens, peer.origin)))
        assertEquals("ICON_PACK_NOT_OWNED", rejected {
            workflow().verifyMaterials(destination, runtime(), AccountIconHttp(client, tokens, peer.origin))
        }.message)
        assertEquals(AccountIconSelection(0, null), icons.selection(icons.capture())); assertFrozen(destination)
        ReplicaMaterialAccess.verified(db, tokens, sessions, ReplicaPrivateArchiveStore(directory), destination) { context ->
            assertEquals("ICON_RECOVERY_PACK_CHANGED", rejected {
                icons.selectValidated(context, 0, another, emptyMap(), IconSelectionAction.Restore)
            }.message)
            assertEquals("ICON_RECOVERY_PACK_CHANGED", rejected {
                icons.selectValidated(context, 0, pack.copy(name = "Altered immutable metadata"), emptyMap(), IconSelectionAction.Restore)
            }.message)
            assertNotNull(rejected { store.select(context, 0, IconPackVersion(another.packId, another.revision)) })
            assertNotNull(rejected { icons.withSelection(context, AccountIconSelection(0, null)) { fail("Publication") } })
        }
        catalog = catalog + AppearanceCatalogEntry.Pack(3, pack)
        iconDb.openHelper.writableDatabase.execSQL("""CREATE TRIGGER synthetic_pin_fault BEFORE INSERT ON icon_pack_selection
            BEGIN SELECT RAISE(ABORT,'synthetic_pin_fault'); END""")
        assertNotNull(rejected { workflow().verifyMaterials(destination, runtime(), AccountIconHttp(client, tokens, peer.origin)) })
        assertEquals(AccountIconSelection(0, null), icons.selection(icons.capture()))
        iconDb.openHelper.writableDatabase.execSQL("DROP TRIGGER synthetic_pin_fault")
        coldReopen()
        val verified = workflow().verifyMaterials(destination, runtime(), AccountIconHttp(client, tokens, peer.origin)) as ReplicaMaterialVerification.Verified
        assertEquals(AccountIconSelection(1, IconPackVersion(pack.packId, 1)), verified.proof.selection)
        assertFalse(verified.proof.activationAuthorized)
        val again = workflow().verifyMaterials(destination, runtime(), AccountIconHttp(client, tokens, peer.origin)) as ReplicaMaterialVerification.Verified
        assertEquals(verified.proof.hash, again.proof.hash); assertEquals(1L, icons.selection(icons.capture()).generation)
        assertEquals(1, peer.requests.count { it.path.endsWith("/content/light") }); assertFrozen(destination)
    }

    @Test fun explicitNewAuthorityAssetMustBeAuthenticatedAndDownloadedBeforeMaterialProof() = runBlocking<Unit> {
        val requiredAsset = asset.copy(assetId = id(102), name = "Required fixed reference")
        initialize(destinationAsset = requiredAsset.assetId)
        val destination = workflow().bindDestination(committed())
        var catalog = listOf(AppearanceCatalogEntry.Asset(1, asset), AppearanceCatalogEntry.Pack(2, pack))
        materialReply = { input ->
            if (input.path == "/api/v2/appearance/assets/${requiredAsset.assetId}/content/light")
                MaterialSocketServer.Reply(svg, type = "image/svg+xml", headers = mapOf("Cache-Control" to "private, no-store",
                    "X-Content-Type-Options" to "nosniff")) else materialResponse(input, catalog)
        }
        assertEquals(ReplicaMaterialVerification.Waiting(IconMaterialOutcome.RETRY),
            workflow().verifyMaterials(destination, runtime(), AccountIconHttp(client, tokens, peer.origin)))
        assertEquals("ICON_RECOVERY_REFERENCE_MISSING", rejected {
            workflow().verifyMaterials(destination, runtime(), AccountIconHttp(client, tokens, peer.origin))
        }.message)
        assertEquals(IconReference.Asset(requiredAsset.assetId), db.habitDao().getHabitByUuid(habit.uuid)!!.appearance!!.icon)
        assertEquals(AccountIconSelection(0, null), icons.selection(icons.capture())); assertFrozen(destination)
        catalog = catalog + AppearanceCatalogEntry.Asset(3, requiredAsset)
        assertEquals(ReplicaMaterialVerification.Waiting(IconMaterialOutcome.RETRY),
            workflow().verifyMaterials(destination, runtime(), AccountIconHttp(client, tokens, peer.origin)))
        coldReopen()
        val verified = workflow().verifyMaterials(destination, runtime(), AccountIconHttp(client, tokens, peer.origin)) as ReplicaMaterialVerification.Verified
        assertEquals(AccountIconSelection(0, null), verified.proof.selection); assertFalse(verified.proof.activationAuthorized)
        assertEquals(setOf("habit.custom", "metric.custom"), verified.proof.unresolvedRoles)
        assertArrayEquals(svg, store.read(icons.capture(), requiredAsset.assetId, hash))
        assertTrue(destinationJobs().all { it.kind == "download" && it.state == "complete" })
        assertFrozen(destination)
    }

    @Test fun destinationPublishesCompleteMetadataAtomicallyWithoutBorrowingOldMaterialOrResettingTheme() = runBlocking<Unit> {
        initialize()
        ThemeCatalogRepository(dataStore, themes, builtIns).initialize()
        DeviceThemeStore(dataStore, themes).select(0, DeviceThemeSelection(ThemeVersionRef(BuiltInTheme.OCEAN.themeId, 1),
            ThemeVersionRef(BuiltInTheme.DUSK.themeId, 1), DeviceThemeMode.SYSTEM, DeviceCardStyle.PERSONALIZED))
        val theme = DeviceThemeStore(dataStore, themes).read()
        val svg = """<svg width="1" height="1"><rect width="1" height="1" fill="#000000"/></svg>""".toByteArray()
        val hash = MessageDigest.getInstance("SHA-256").digest(svg).joinToString("") { "%02x".format(it) }
        val blob = IconBlob(hash, svg.size, "image/svg+xml", 1, 1)
        val asset = IconAsset(id(100), "Old asset", "general", "template", blob, blob)
        val pack = IconPack("dayforge.icon-pack", 1, id(101), 1, "Old pack", listOf(asset),
            mapOf("habit.custom" to id(100), "metric.custom" to id(100)), id(100))
        recoveryPack = pack // Exact restored server metadata, not the other tests' default style.
        val oldContext = icons.capture(); icons.reserveAsset(oldContext, asset); icons.reservePack(oldContext, pack)
        store.install(oldContext, asset.assetId, hash, svg); store.select(oldContext, 0, IconPackVersion(pack.packId, 1))
        val oldMaterial = icons.recoveryMetadata(oldContext)
        val old = access(); val committed = committed(); val before = dataStore.data.first()
        val originalBytes = archive(committed).readBytes(); val sql = ReplicaProjection.capture(db).hash; val calls = peer.requests.size
        val observations = mutableListOf<androidx.datastore.preferences.core.Preferences>()
        val collecting = launch(start = CoroutineStart.UNDISPATCHED) { dataStore.data.collect { observations.add(it) } }
        val destination = workflow().bindDestination(committed)
        val after = dataStore.data.first(); collecting.cancelAndJoin()
        val changed = (before.asMap().keys + after.asMap().keys).filter { before[it] != after[it] }.map { it.name }.toSet()
        assertEquals(setOf("sync_epoch", "sync_device_capabilities", "sync_device_primary_editor", "sync_device_capability_revision",
            "sync_cursor", "sync_bootstrapped", ReplicaSwitchStage.key(destination.recoveryId).name), changed)
        for (value in observations + after) {
            val stage = ReplicaSwitchStage.decode(value[ReplicaSwitchStage.key(destination.recoveryId)]!!)
            assertTrue(stage == committed && value[stringPreferencesKey("sync_epoch")] == old.session.syncEpoch ||
                stage == destination && value[stringPreferencesKey("sync_epoch")] == destination.newEpoch &&
                value[stringPreferencesKey("sync_device_capability_revision")] == "2" &&
                value[booleanPreferencesKey("sync_device_primary_editor")] == false)
        }
        assertEquals(ReplicaSwitchPhase.DESTINATION_BOUND, destination.phase); assertEquals(6L, destination.generation)
        assertEquals(destination.destination(old.session.authentication), tokens.replicaDestinationAccess(destination))
        assertEquals(20L, tokens.syncCursor.first()); assertTrue(tokens.isSyncBootstrapped.first()); assertFalse(tokens.isPrimaryEditor.first())
        assertNull(tokens.syncAuthenticationSnapshot(old)); assertEquals(theme, DeviceThemeStore(dataStore, themes).read())
        assertNotNull(rejected { icons.recoveryMetadata(oldContext) })
        val newMaterial = icons.recoveryMetadata(icons.capture())
        assertNull(newMaterial.selection.pack); assertTrue(newMaterial.assets.isEmpty()); assertTrue(newMaterial.installations.isEmpty())
        assertNotNull(rejected { store.select(icons.capture(), 0, IconPackVersion(pack.packId, 1)) })
        assertEquals(sql, ReplicaProjection.capture(db).hash); assertArrayEquals(originalBytes, archive(destination).readBytes())
        assertFrozen(destination)
        assertEquals(destination, workflow().bindDestination(committed)); assertEquals(destination, workflow().resume(destination))
        coldReopen(); assertEquals(destination, workflow().resume(tokens.activeReplicaStage()!!)); assertFrozen(destination)
        assertEquals(calls, peer.requests.size); assertEquals(sql, ReplicaProjection.capture(db).hash)
        // Old namespace rows/files remain retained; they were not copied/adopted into the new scope.
        assertEquals(1, oldMaterial.assets.size)
        assertTrue(File(directory, "account-icons-v1/${id(1)}/${id(2)}/${id(3)}").isDirectory)
    }

    @Test fun sameOwnerFreshAuthenticationCanBindAndColdContinueWithoutRestoringOldCredentialsOrHttp() = runBlocking<Unit> {
        initialize(); val committed = committed(); val original = dataStore.data.first(); val calls = peer.requests.size
        tokens.clearAuthenticationTokens(); assertNotNull(rejected { workflow().bindDestination(committed) })
        assertNotNull(rejected { tokens.saveLoginSession("synthetic-other", "synthetic-refresh", "other", id(90), false) })
        tokens.saveLoginSession("synthetic-new", "synthetic-refresh-new", "member", id(1), false)
        val fresh = tokens.authenticationSnapshot()!!.session
        assertNotEquals(committed.authenticationGeneration, fresh.generation)
        val destination = workflow().bindDestination(committed)
        assertEquals(fresh, tokens.replicaDestinationAccess(destination).session.authentication)
        assertEquals("synthetic-new", tokens.accessToken.first()); assertFrozen(destination)
        coldReopen(); tokens.clearAuthenticationTokens(); assertNotNull(rejected { workflow().resume(destination) })
        tokens.saveLoginSession("synthetic-cold", "synthetic-refresh-cold", "member", id(1), false)
        assertEquals(destination, workflow().resume(destination)); assertEquals("synthetic-cold", tokens.accessToken.first())
        assertEquals(calls, peer.requests.size); assertNotEquals(original, dataStore.data.first()); assertFrozen(destination)
    }

    @Test fun cancellationAfterActualDestinationTransformJoinsPersistenceAndColdForwardProof() = runBlocking<Unit> {
        initialize(); val committed = committed(); val sql = ReplicaProjection.capture(db).hash; val calls = peer.requests.size
        val armed = AtomicBoolean(true)
        val writing = async(start = CoroutineStart.LAZY) { workflow().bindDestination(committed) }
        cancellationCache = object : AccountIconMemory.Cache {
            override fun authenticationTransition(blocked: Boolean) {
                if (blocked && armed.compareAndSet(true, false)) writing.cancel()
            }
        }
        tokens.registerIconCache(cancellationCache)
        writing.start()
        val error = runCatching { writing.await() }.exceptionOrNull()
        assertTrue("Expected caller cancellation; actual=${error?.javaClass?.simpleName ?: "successful return"}",
            error is CancellationException)
        writing.cancelAndJoin(); assertFalse(armed.get())
        val destination = tokens.activeReplicaStage()!!
        assertEquals(committed.transition(ReplicaSwitchPhase.DESTINATION_BOUND), destination)
        coldReopen(); assertEquals(destination, workflow().bindDestination(committed)); assertFrozen(destination)
        assertEquals(sql, ReplicaProjection.capture(db).hash); assertEquals(calls, peer.requests.size)
    }

    @Test fun damagedActualArchiveOrSqlPreventsDestinationPublicationWithoutRollbackOrCredentialReplacement() = runBlocking<Unit> {
        initialize(); val committed = committed(); val before = dataStore.data.first()
        val file = archive(committed); val bytes = file.readBytes()
        file.writeBytes(bytes.copyOf().also { it[it.lastIndex] = (it.last().toInt() xor 1).toByte() })
        assertNotNull(rejected { workflow().bindDestination(committed) }); assertEquals(before, dataStore.data.first())
        file.writeBytes(bytes)
        val sql = db.openHelper.writableDatabase
        val ddl = sql.query("SELECT sql FROM sqlite_master WHERE name='replica_fence_metrics_update'").use { assertTrue(it.moveToFirst()); it.getString(0) }
        db.withTransaction {
            sql.execSQL("DROP TRIGGER replica_fence_metrics_update")
            sql.execSQL("UPDATE metrics SET updatedAt=updatedAt+1")
            sql.execSQL(ddl)
        }
        assertEquals("SYNC_REPLICA_COMMIT_STATE_INVALID", rejected { workflow().bindDestination(committed) }.message)
        assertEquals(before, dataStore.data.first()); assertEquals(committed, tokens.activeReplicaStage())
        assertNotNull(rejected { workflow().cancel(committed) }); assertArrayEquals(bytes, file.readBytes())
    }

    @Test fun coldDestinationChecksCursorBootstrapPermissionsAndPointerRatherThanTrustingPhaseName() = runBlocking<Unit> {
        initialize(); val committed = committed(); val destination = workflow().bindDestination(committed)
        val original = dataStore.data.first()
        val damaged: List<suspend () -> Unit> = listOf(
            { dataStore.edit { it[stringPreferencesKey("sync_cursor")] = "21" } },
            { dataStore.edit { it[booleanPreferencesKey("sync_bootstrapped")] = false } },
            { dataStore.edit { it[booleanPreferencesKey("sync_device_primary_editor")] = true } },
            { dataStore.edit { it[stringPreferencesKey("sync_device_capability_revision")] = "3" } },
            { dataStore.edit { it[stringPreferencesKey("sync_installation_id")] = id(90) } },
            { dataStore.edit { it[ReplicaSwitchGuard.POINTER] = id(91) } }
        )
        for (damage in damaged) {
            damage(); assertNotNull(rejected { workflow().resume(destination) }); assertNull(tokens.localCoreWriteAccess())
            dataStore.updateData { original }; assertEquals(destination, tokens.activeReplicaStage())
        }
        assertEquals(destination, workflow().resume(destination)); assertFrozen(destination)
        assertNotNull(rejected { destination.transition(ReplicaSwitchPhase.ABORTED) })
        assertNotNull(rejected { destination.copy(generation = 5) })
    }
}
