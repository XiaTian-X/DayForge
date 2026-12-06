package com.dayforge.data.repository

import androidx.room.withTransaction
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import com.dayforge.data.api.authenticator.TokenAuthenticator
import com.dayforge.data.api.interceptor.BaseUrlInterceptor
import com.dayforge.data.api.interceptor.AuthInterceptor
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import okhttp3.OkHttpClient
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.work.ListenableWorker.Result
import androidx.work.WorkerParameters
import com.dayforge.data.api.*
import com.dayforge.data.api.dto.*
import com.dayforge.data.appearance.MaterialSocketServer
import com.dayforge.data.appearance.AccountIconStore
import com.dayforge.data.appearance.AccountIconFiles
import com.dayforge.data.appearance.AccountIconTransfers
import com.dayforge.data.appearance.ConfigFileFixture
import com.dayforge.domain.model.IconReference
import com.dayforge.domain.model.ObjectAppearance
import com.dayforge.data.local.PendingDeviceRegistration
import com.dayforge.data.local.PreferencesManager
import com.dayforge.data.local.TokenManager
import com.dayforge.data.local.entity.NextSyncStateEntity
import com.dayforge.data.local.replicaStageFixture
import com.dayforge.domain.service.SyncManager
import com.dayforge.sync.AutoSyncWorker
import io.mockk.*
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Real discovery, registration, Room cursor and runtime. Only LAN observation and unused v4 engine are mocked. */
@RunWith(AndroidJUnit4::class)
class BusinessSyncRepositoryTest : NextObjectEditorFixture() {
    private val json = Json { encodeDefaults = true }
    private val legacy = mockk<SyncProblemRepository>(relaxed = true)
    private fun driver(http: NextSyncHttp, materials: NextMaterialDependencyGate = UnavailableMaterialDependencies): BusinessSyncRepository {
        val monitor = mockk<NetworkMonitor>()
        coEvery { monitor.localNetworks() } returns emptyList()
        every { monitor.state } returns kotlinx.coroutines.flow.MutableStateFlow(NetworkMonitor.Snapshot())
        val resolver = EndpointResolver(monitor, preferences, tokens, json, SelectedNetworkTransport())
        return BusinessSyncRepository(resolver, db, tokens, sessions, http,
            NextSyncRuntime(db, tokens, sessions, http, preferences, materials))
    }

    private suspend fun consent(manager: SyncManager): kotlin.Result<Unit> = manager.confirmDeviceAndSync(
        requireNotNull(tokens.authenticationSnapshot()).session, id(2), id(3), tokens.getOrCreateInstallationId(),
        preferences.trustedActiveOrigin(id(2)).toString()
    )

    private suspend fun enroll(service: BusinessSyncRepository) = consent(SyncManager(legacy, service)).getOrThrow()

    private fun response(input: MaterialSocketServer.Input, revision: Int = 1): MaterialSocketServer.Reply {
        if (input.path.endsWith("/identity")) return reply(input)
        assertEquals("5", input.headers["x-dayforge-protocol"])
        assertEquals(id(2), input.headers["x-dayforge-server-instance"])
        assertEquals(id(3), input.headers["x-dayforge-sync-epoch"])
        return when (input.path) {
            "/api/v2/devices/register" -> {
                val request = json.decodeFromString<DeviceRegisterRequest>(input.body.toString(Charsets.UTF_8))
                assertEquals(5, request.protocolVersion)
                MaterialSocketServer.Reply(json.encodeToString(DeviceResponse(id(4), request.installationId, "android",
                    isPrimaryEditor = true, structuralEditEnabled = true, capabilityRevision = revision,
                    capabilities = caps.toList(), lastSeenAt = time)).toByteArray())
            }
            "/api/v2/sync/rounds/bootstrap" -> {
                assertTrue(input.target.contains("challenge_contract=1"))
                MaterialSocketServer.Reply(json.encodeToString(RoundSyncBootstrapResponse(emptyList(), 20, time,
                    emptyList(), 1, emptyList(), emptyList())).toByteArray())
            }
            "/api/v2/sync/rounds/changes" -> {
                assertTrue(input.target.contains("challenge_contract=1"))
                MaterialSocketServer.Reply(json.encodeToString(RoundSyncPullResponse(emptyList(), 20, false, time,
                    1, emptyList(), emptyList())).toByteArray())
            }
            "/api/v2/sync/rounds/push" -> {
                val plain = Json.parseToJsonElement(successReply(input).bytes.toString(Charsets.UTF_8)).jsonObject
                MaterialSocketServer.Reply(JsonObject(plain + mapOf("challenge_contract" to JsonPrimitive(1),
                    "checkpoints" to JsonArray(emptyList()), "births" to JsonArray(emptyList())))
                    .toString().toByteArray())
            }
            else -> error("Unexpected production route: ${input.target}")
        }
    }

    @Test fun persistentStageBlocksManualRetryAndDeviceChangesBeforeDiscoveryOrLegacyFallback() = runBlocking<Unit> {
        register(); val (http, server) = channel { error("No ordinary discovery or sync") }; val service = driver(http)
        val stage = tokens.replicaStageFixture(); tokens.persistReplicaStage(null, stage)
        for (work in listOf<suspend () -> Unit>({ service.sync() }, { service.retrySync() },
            { service.makeCurrentDevicePrimary() }, { service.setCurrentDeviceStructuralEditing(true) }))
            assertEquals(com.dayforge.data.local.ReplicaSwitchGuard.PENDING, rejected(work).message)
        assertTrue(server.requests.isEmpty()); io.mockk.confirmVerified(legacy)
        assertEquals(stage, tokens.activeReplicaStage())
    }

    @Test fun orphanSqlBlocksManualDevicesAndActualWorkerBeforeAnyDiscoveryAcrossColdReopen() = runBlocking<Unit> {
        register(); val (http, server) = channel { error("No HTTP on orphan SQL") }
        val stage = tokens.replicaStageFixture()
        NextReplicaWriteFence(db).acquire(stage.fence)
        assertFalse(tokens.replicaSwitchPending())
        fun worker(service: BusinessSyncRepository): AutoSyncWorker {
            val entry = mockk<AutoSyncWorker.AutoSyncWorkerEntryPoint>()
            every { entry.tokenManager() } returns tokens
            every { entry.businessSyncRepository() } returns service
            return AutoSyncWorker(app, mockk<WorkerParameters>(relaxed = true)) { entry }
        }
        suspend fun verifyClosed(service: BusinessSyncRepository) {
            for (work in listOf<suspend () -> Unit>({ service.sync() }, { service.retrySync() },
                { service.makeCurrentDevicePrimary() }, { service.setCurrentDeviceStructuralEditing(true) }))
                assertEquals(com.dayforge.data.local.ReplicaSwitchGuard.PENDING, rejected(work).message)
            assertEquals(Result.failure(), worker(service).doWork())
        }
        verifyClosed(driver(http)); storage.reopen(); verifyClosed(driver(http))
        assertEquals(stage.fence, db.nextReplicaFenceDao().state()); assertTrue(server.requests.isEmpty())
        io.mockk.confirmVerified(legacy)
    }

    @Test fun lostPointerAndDamagedOrphanJournalAreAttentionNotConnectivityOrLegacyFallback() = runBlocking<Unit> {
        register(); val (http, server) = channel { error("No HTTP on damaged journal") }
        val stage = tokens.replicaStageFixture(); tokens.persistReplicaStage(null, stage)
        dataStore.edit { it.remove(com.dayforge.data.local.ReplicaSwitchGuard.POINTER) }
        val service = driver(http)
        assertEquals(com.dayforge.data.local.ReplicaSwitchGuard.PENDING, rejected { service.sync() }.message)
        dataStore.edit { it[com.dayforge.data.local.ReplicaSwitchStage.key(stage.recoveryId)] = "synthetic-secret" }
        val entry = mockk<AutoSyncWorker.AutoSyncWorkerEntryPoint>()
        every { entry.tokenManager() } returns tokens
        every { entry.businessSyncRepository() } returns service
        assertEquals(Result.failure(), AutoSyncWorker(app, mockk<WorkerParameters>(relaxed = true)) { entry }.doWork())
        assertTrue(server.requests.isEmpty()); assertNull(db.nextReplicaFenceDao().state())
        io.mockk.confirmVerified(legacy)
    }

    @Test fun priorLoginCannotStartInitialSyncForNewGenerationOfSameAccount() = runBlocking<Unit> {
        val (http, server) = channel { error("Expired initial sync contacted the server") }
        val manager = SyncManager(legacy, driver(http))
        val original = requireNotNull(tokens.authenticationSnapshot()).session
        val before = db.syncOutboxDao().getAll()
        val queued = sessions.exclusive {
            val call = async(start = CoroutineStart.UNDISPATCHED) { manager.syncForAuthentication(original) }
            tokens.saveLoginSession("synthetic-replacement", "synthetic-refresh", "member", original.userId, false)
            call
        }
        assertEquals("SYNC_ACCOUNT_CHANGED", queued.await().exceptionOrNull()?.message)
        assertNotEquals(original, tokens.authenticationSnapshot()?.session)
        assertEquals(before, db.syncOutboxDao().getAll())
        assertTrue(server.requests.isEmpty())
        assertEquals(com.dayforge.data.model.SyncProgress.Idle, manager.syncProgress.first())
        io.mockk.confirmVerified(legacy)
    }

    @Test fun manualAndWorkerUseSameRealRegistrationAndRoundsChainAcrossColdReopen() = runBlocking<Unit> {
        db.clearAllData()
        db.openHelper.writableDatabase.execSQL("ANALYZE") // SQLite statistics are metadata, not business rows.
        val retired = requireNotNull(com.dayforge.data.local.CountTrustRuntime.forDatabase(db))
        assertTrue(retired.isRetired)
        storage.reopen()
        val reopened = requireNotNull(com.dayforge.data.local.CountTrustRuntime.forDatabase(db))
        assertNotSame(retired, reopened)
        assertFalse(reopened.isRetired)
        db.openHelper.readableDatabase.query("SELECT 1 FROM sqlite_master WHERE type='table' AND name='sqlite_stat1'").use {
            assertTrue(it.moveToFirst())
        }
        val (http, server) = channel { response(it) }
        val service = driver(http)
        enroll(service)
        val installation = tokens.getOrCreateInstallationId()
        val auth = requireNotNull(tokens.authenticationSnapshot()).session
        val networkBeforeLocalCheck = server.requests.size
        storage.reopen()
        assertTrue(SyncManager(legacy, driver(http)).firstReleaseReplicaReady(auth))
        assertEquals(networkBeforeLocalCheck, server.requests.size)
        assertEquals(1, db.nextSyncStateDao().rows().single().challengeContract)
        assertEquals(id(4), tokens.localSyncAccess()!!.deviceId)
        assertEquals(0L, tokens.syncCursor.first())
        assertNotNull(preferences.lastSyncTimestamp.first())
        storage.reopen()
        val entry = mockk<AutoSyncWorker.AutoSyncWorkerEntryPoint>()
        every { entry.tokenManager() } returns tokens
        every { entry.businessSyncRepository() } returns driver(http)
        assertEquals(Result.success(), AutoSyncWorker(app, mockk<WorkerParameters>(relaxed = true)) { entry }.doWork())
        val registrations = server.requests.filter { it.path.endsWith("/register") }
        assertEquals(2, registrations.size)
        assertTrue(registrations.all {
            json.decodeFromString<DeviceRegisterRequest>(it.body.toString(Charsets.UTF_8)).installationId == installation
        })
        assertEquals(1, server.requests.count { it.path.endsWith("/bootstrap") })
        io.mockk.confirmVerified(legacy)
    }

    @Test fun formalNavigationTicketCreatesAndUploadsMetricWithoutLegacyRowOrPlainV5Fallback() = runBlocking<Unit> {
        db.clearAllData(); val (http, server) = channel { response(it) }; val service = driver(http)
        enroll(service)
        val ticket = requireNotNull(creator.captureForNavigation())
        assertNotNull(ticket.rounds)
        val saved = creatingMetrics().createMetric(metric.copy(id = 0), creationAuthority = ticket)
        val source = db.syncOutboxDao().getAll().single()
        assertNotNull(roundOperationIntent(originalIntent(source).intentJson))
        service.sync()
        assertTrue(db.syncOutboxDao().getAll().isEmpty())
        assertNotNull(db.nextRequestDao().acceptance(NEXT_OPERATION, source.operationId))
        assertEquals(metric.appearance, db.metricDao().getMetricById(saved)!!.appearance)
        assertEquals(1, server.requests.count { it.path == "/api/v2/sync/rounds/push" })
        storage.reopen(); assertEquals(metric.appearance, db.metricDao().getMetricById(saved)!!.appearance)
    }

    @Test fun materialWaitingFencesEarlierSuccessAndDoesNotStarveIndependentRoleDefinitions() = runBlocking<Unit> {
        db.clearAllData(); val (http, server) = channel { response(it) }
        val service = driver(http, AccountMaterialDependencyGate(icons))
        enroll(service)
        assertEquals(1L, service.completions.value.sequence)
        val context = icons.capture()
        val asset = ConfigFileFixture.manifest().iconPack!!.assets.first().copy(assetId = id(901), purpose = "general")
        val store = AccountIconStore(iconMetadata, AccountIconFiles(directory))
        AccountIconTransfers(iconDatabase, iconMetadata, store).reserveAndEnqueueAsset(context, asset)
        for (blob in listOfNotNull(asset.light, asset.dark))
            store.install(context, asset.assetId, blob.sha256, ConfigFileFixture.content(blob))
        val fixed = creatingMetrics().createMetric(metric.copy(id = 0, uuid = id(902), name = "Waiting fixed reference",
            appearance = ObjectAppearance(IconReference.Asset(asset.assetId), "#123456", "theme")),
            creationAuthority = requireNotNull(creator.captureForNavigation()))
        val role = creatingMetrics().createMetric(metric.copy(id = 0, uuid = id(903), name = "Independent role reference"),
            creationAuthority = requireNotNull(creator.captureForNavigation()))
        val operations = db.syncOutboxDao().getAll()
        val fixedOperation = operations.single { it.entityUuid == db.metricDao().getMetricById(fixed)!!.uuid }
        val roleOperation = operations.single { it.entityUuid == db.metricDao().getMetricById(role)!!.uuid }
        val pending = rejected { service.sync() }
        assertTrue(pending is NextMaterialPending)
        assertEquals(context.access.session, (pending as NextMaterialPending).session)
        assertEquals(1L, pending.completedAfter)
        assertEquals(1L, service.completions.value.sequence)
        assertEquals(listOf(fixedOperation.operationId), db.syncOutboxDao().getAll().map { it.operationId })
        assertNull(db.nextRequestDao().acceptance(NEXT_OPERATION, fixedOperation.operationId))
        assertNotNull(db.nextRequestDao().acceptance(NEXT_OPERATION, roleOperation.operationId))
        assertTrue(db.nextSyncStateDao().rejections().isEmpty())
        val sent = server.requests.filter { it.path.endsWith("/push") }.map { wireOperation(it)
            .getValue("operation_id").jsonPrimitive.content }
        assertEquals(listOf(roleOperation.operationId), sent)
    }

    @Test fun nonemptyOrOrphanOrPlainProfileNeverRegistersConvertsOrClears() = runBlocking<Unit> {
        val (http, server) = channel { response(it) }
        val error = rejected { driver(http).sync() }
        assertEquals("SYNC_CONTROLLED_REBUILD_REQUIRED", error.message)
        assertEquals(habit, db.habitDao().getHabitById(habit.id))
        db.clearAllData(); register()
        db.nextSyncStateDao().insert(NextSyncStateEntity(id(1), id(2), id(3), id(4), 1, 0, "a".repeat(64), "b".repeat(64)))
        rejected { driver(http).sync() }
        assertEquals(0, db.nextSyncStateDao().rows().single().challengeContract)
        db.clearAllData()
        db.syncOutboxDao().upsertState(com.dayforge.data.local.entity.SyncEntityStateEntity("metric", id(101), 1, payloadJson = "{}"))
        rejected { driver(http).sync() }
        assertEquals(0, server.requests.count { it.path.endsWith("/register") })
        assertNull(preferences.lastSyncTimestamp.first())
    }

    @Test fun reauthenticationDuringRegisterDoesNotPublishResponseOrRunCleanup() = runBlocking<Unit> {
        db.clearAllData()
        val (http, server) = channel { input ->
            if (input.path.endsWith("/register")) runBlocking {
                tokens.saveLoginSession("new", "new-refresh", "next", id(1), false)
            }
            response(input, revision = 2)
        }
        var cleaned = false
        register()
        val original = requireNotNull(tokens.authenticationSnapshot()).session
        rejected { driver(http).sync(afterSync = { cleaned = true }) }
        assertFalse(cleaned)
        assertNotEquals(original, tokens.authenticationSnapshot()?.session)
        assertEquals(1, tokens.localSyncAccess()?.capabilityRevision)
        assertNotNull(server.requests.singleOrNull { it.path.endsWith("/register") })
        assertTrue(db.nextSyncStateDao().rows().isEmpty())
        assertFalse(server.requests.any { it.path.endsWith("/bootstrap") })
        assertEquals("new", tokens.accessToken.first())
    }

    @Test fun concurrentLocalCreationBeforeRegisterResponseIsPreservedAndRequiresRebuild() = runBlocking<Unit> {
        db.clearAllData()
        val (http, _) = channel { input ->
            if (input.path.endsWith("/register")) runBlocking { db.habitDao().insert(habit.copy(id = 0, appearance = null, completionPolicy = null, planMetadata = null)) }
            response(input)
        }
        assertEquals("SYNC_CONTROLLED_REBUILD_REQUIRED", rejected { enroll(driver(http)) }.message)
        assertNotNull(db.habitDao().getHabitByUuid(habit.uuid))
        assertTrue(db.syncOutboxDao().getAll().isNotEmpty())
        assertNull(tokens.syncDeviceId.first()); assertTrue(db.nextSyncStateDao().rows().isEmpty())
    }

    @Test fun firstBootstrapCommitRechecksEmptyCacheEvenForAnUnqueuedConcurrentLegacyRow() = runBlocking<Unit> {
        db.clearAllData()
        val (http, _) = channel { input ->
            if (input.path.endsWith("/bootstrap")) runBlocking {
                db.withTransaction {
                    val sql = db.openHelper.writableDatabase
                    sql.execSQL("UPDATE sync_control SET suppressOutbox=1 WHERE id=1")
                    db.habitDao().insert(habit.copy(id = 0, appearance = null, completionPolicy = null, planMetadata = null))
                    sql.execSQL("UPDATE sync_control SET suppressOutbox=0 WHERE id=1")
                }
            }
            response(input)
        }
        assertEquals("SYNC_CONTROLLED_REBUILD_REQUIRED", rejected { enroll(driver(http)) }.message)
        assertNotNull(db.habitDao().getHabitByUuid(habit.uuid)); assertEquals(0, db.syncOutboxDao().count())
        assertTrue(db.nextSyncStateDao().rows().isEmpty()); assertNull(preferences.lastSyncTimestamp.first())
        assertNotNull(tokens.localSyncAccess()) // Registration is not bootstrap success.
        assertFalse(SyncManager(legacy, driver(http)).firstReleaseReplicaReady(requireNotNull(tokens.authenticationSnapshot()).session))
    }

    @Test fun successfulV5CleanupKeepsOriginalAuthenticationUntilAllRequestsComplete() = runBlocking<Unit> {
        db.clearAllData(); val original = tokens.authenticationSnapshot()!!.session
        val (http, server) = channel { response(it) }
        var cleaned = false
        register()
        assertTrue(SyncManager(legacy, driver(http)).syncAndThen {
            assertEquals(original, tokens.authenticationSnapshot()!!.session)
            assertEquals(1, db.nextSyncStateDao().rows().single().challengeContract)
            assertTrue(server.requests.any { it.path.endsWith("/changes") })
            tokens.clearAuthenticationTokens(); cleaned = true
        }.isSuccess)
        assertTrue(cleaned); assertNull(tokens.authenticationSnapshot())
    }

    @Test fun actualPermissionAndInvalidRegistrationRepliesAreNotReportedAsConnectivityLoss() = runBlocking<Unit> {
        db.clearAllData()
        for (status in listOf(403, 422, 200)) {
            val (http, _) = channel { input ->
                if (input.path.endsWith("/register")) MaterialSocketServer.Reply(
                    if (status == 200) "{}".toByteArray() else """{"detail":{"code":"INVALID_PAYLOAD"}}""".toByteArray(), status)
                else response(input)
            }
            val manager = SyncManager(legacy, driver(http))
            assertTrue(consent(manager).isFailure)
            assertFalse((manager.syncProgress.first() as com.dayforge.data.model.SyncProgress.Error).isNetworkFailure)
            assertNull(tokens.syncDeviceId.first()); assertTrue(db.nextSyncStateDao().rows().isEmpty())
        }
    }

    @Test fun registrationCannotRestoreRevokedRightsOrElectAPrimaryAtTheSameRevision() = runBlocking<Unit> {
        db.clearAllData()
        var adjust: (DeviceResponse) -> DeviceResponse = { it.copy(isPrimaryEditor = false, structuralEditEnabled = false) }
        val (http, server) = channel { input ->
            val raw = response(input)
            if (!input.path.endsWith("/register")) raw else {
                val body = json.decodeFromString<DeviceResponse>(raw.bytes.decodeToString())
                val bytes = json.encodeToString(adjust(body)).toByteArray()
                raw.copy(bytes = bytes, length = bytes.size)
            }
        }
        val service = driver(http)
        rejected { enroll(service) }
        assertNull(tokens.localSyncAccess())
        assertFalse(server.requests.any { it.path.endsWith("/bootstrap") })
        adjust = { it }
        enroll(service)
        tokens.saveDeviceRegistration(id(4), caps - "structure.write", false, 3)
        val secondary = requireNotNull(tokens.localSyncAccess())
        val cursor = db.nextSyncStateDao().rows().single()
        for (revision in listOf(2, 3)) {
            adjust = { it.copy(capabilityRevision = revision) }
            assertEquals("SYNC_DEVICE_CAPABILITIES_CHANGED", rejected { service.sync() }.message)
            assertEquals(secondary, tokens.localSyncAccess())
            assertFalse(tokens.isPrimaryEditor.first())
            assertEquals(cursor, db.nextSyncStateDao().rows().single())
        }
        // Structural editing may be delegated to a secondary, independently of primary status.
        adjust = { it.copy(capabilityRevision = 4, isPrimaryEditor = false, structuralEditEnabled = true) }
        service.sync()
        assertTrue("structure.write" in requireNotNull(tokens.localSyncAccess()).capabilities)
        assertFalse(tokens.isPrimaryEditor.first())
        adjust = { it.copy(capabilityRevision = 4, isPrimaryEditor = true) }
        assertEquals("SYNC_DEVICE_CAPABILITIES_CHANGED", rejected { service.sync() }.message)
        assertFalse(tokens.isPrimaryEditor.first())
    }

    @Test fun changedDeviceCapabilityProofCannotBeOverwrittenByLateRegistration() = runBlocking<Unit> {
        db.clearAllData(); val (http, _) = channel { response(it) }; enroll(driver(http))
        val before = db.nextSyncStateDao().rows().single()
        val (second, _) = channel { input ->
            if (input.path.endsWith("/register")) runBlocking { tokens.saveDeviceRegistration(id(4), caps - "structure.write", false, 2) }
            response(input)
        }
        rejected { driver(second).sync() }
        assertEquals(2, tokens.localSyncAccess()!!.capabilityRevision)
        assertFalse("structure.write" in tokens.localSyncAccess()!!.capabilities)
        assertEquals(before, db.nextSyncStateDao().rows().single())
    }

    @Test fun exactIdentityReproofRejectsVersionFlipBeforeRegisterAndNoPlainFallback() = runBlocking<Unit> {
        db.clearAllData(); var identities = 0
        val (http, server) = channel { input ->
            if (input.path.endsWith("/identity")) reply(input, if (++identities == 1) 5 else 4) else response(input)
        }
        assertTrue(rejected { enroll(driver(http)) } is SyncProtocolException)
        assertFalse(server.requests.any { it.path.endsWith("/register") })
        io.mockk.confirmVerified(legacy)
        assertNull(tokens.syncDeviceId.first())
    }

    @Test fun originalReplicaEpochAndDeviceIdentityAreNeverAutomaticallyReplaced() = runBlocking<Unit> {
        db.clearAllData(); register()
        val (http, server) = channel { input ->
            if (input.path.endsWith("/identity")) MaterialSocketServer.Reply(
                reply(input).bytes.toString(Charsets.UTF_8).replace(id(3), id(99)).toByteArray()) else response(input)
        }
        rejected { driver(http).sync() }
        assertEquals(id(3), tokens.syncEpoch.first()); assertEquals(id(4), tokens.syncDeviceId.first())
        assertFalse(server.requests.any { it.path.endsWith("/register") })
        val (second, _) = channel { input ->
            val r = response(input)
            if (input.path.endsWith("/register")) r.copy(bytes = r.bytes.toString(Charsets.UTF_8).replace(id(4), id(99)).toByteArray()) else r
        }
        rejected { driver(second).sync() }
        assertEquals(id(4), tokens.syncDeviceId.first()); assertTrue(db.nextSyncStateDao().rows().isEmpty())
    }

    @Test fun cancellationOfRegisterCannotPublishLateResponseAndColdRetryKeepsInstallation() = runBlocking<Unit> {
        db.clearAllData()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val changedEpoch = AtomicBoolean(false)
        val (http, original) = channel { input ->
            if (input.path.endsWith("/register")) {
                entered.countDown()
                check(release.await(10, TimeUnit.SECONDS))
                response(input).copy(allowClientClose = true)
            } else if (input.path.endsWith("/identity") && changedEpoch.get()) {
                val identity = response(input)
                identity.copy(bytes = identity.bytes.toString(Charsets.UTF_8).replace(id(3), id(9)).toByteArray())
            } else response(input)
        }
        try {
            val attempt = async { enroll(driver(http)) }
            assertTrue(withContext(Dispatchers.IO) { entered.await(10, TimeUnit.SECONDS) })
            val installation = requireNotNull(tokens.registeredInstallationId())
            val witness = PendingDeviceRegistration(id(1), installation, id(2), id(3), original.origin.toString())
            assertEquals(witness, tokens.pendingRegistration(id(1)))
            attempt.cancelAndJoin()
            release.countDown()
            assertNull(tokens.syncDeviceId.first())
            storage.reopen()
            // Close the actor so the next manager actually reads the on-disk Preferences file.
            scope.coroutineContext.job.cancelAndJoin()
            scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            dataStore = PreferenceDataStoreFactory.create(scope = scope, produceFile = { File(directory, "auth.preferences_pb") })
            tokens = TokenManager(dataStore, tokenCipher())
            preferences = PreferencesManager(dataStore, tokens = tokens)
            client = OkHttpClient.Builder().addInterceptor(BaseUrlInterceptor(preferences)).addInterceptor(AuthInterceptor(tokens))
                .authenticator(TokenAuthenticator(tokens, preferences, SelectedNetworkTransport())).build()
            assertEquals(witness, tokens.pendingRegistration(id(1)))
            fun originalService() = driver(NextSyncHttp(client, tokens, original.origin))
            assertEquals("SYNC_REGISTRATION_CONFIRMATION_REQUIRED", rejected { originalService().sync() }.message)
            assertEquals(1, original.requests.count { it.path.endsWith("/register") })

            val (otherHttp, other) = channel { response(it) }
            assertEquals("SYNC_REGISTRATION_TARGET_CHANGED", consent(SyncManager(legacy, driver(otherHttp))).exceptionOrNull()?.message)
            assertFalse(other.requests.any { it.path.endsWith("/register") })
            assertEquals(witness, tokens.pendingRegistration(id(1)))
            preferences.pinTestServer(original.origin, id(2))
            changedEpoch.set(true)
            val wrongEpoch = SyncManager(legacy, originalService()).confirmDeviceAndSync(
                requireNotNull(tokens.authenticationSnapshot()).session, id(2), id(9), installation, original.origin.toString())
            assertEquals("SYNC_REGISTRATION_TARGET_CHANGED", wrongEpoch.exceptionOrNull()?.message)
            assertEquals(1, original.requests.count { it.path.endsWith("/register") })
            changedEpoch.set(false)

            tokens.clearTokens()
            tokens.saveLoginSession("synthetic-other", "synthetic-refresh", "other", id(8), false)
            assertNull(tokens.pendingRegistration(id(8)))
            assertEquals("SYNC_REGISTRATION_CONFIRMATION_REQUIRED", rejected { originalService().retrySync() }.message)
            assertEquals(witness, tokens.pendingRegistration(id(1)))
            tokens.saveLoginSession("synthetic-return", "synthetic-refresh", "member", id(1), false)
            enroll(originalService())
            val requests = original.requests.filter { it.path.endsWith("/register") }
            assertEquals(2, requests.size)
            assertTrue(requests.all { json.decodeFromString<DeviceRegisterRequest>(it.body.toString(Charsets.UTF_8)).installationId == installation })
            assertNull(tokens.pendingRegistration(id(1)))
            assertEquals(id(4), tokens.syncDeviceId.first())
            assertEquals(1, db.nextSyncStateDao().rows().single().challengeContract)
        } finally { release.countDown() }
    }

    @Test fun unsupportedVersionsStopBeforePrivateRequestsOnManualOrWorkerPaths() = runBlocking<Unit> {
        for (version in listOf(4, 6)) {
            val (http, server) = channel { reply(it, version) }
            val service = driver(http)
            for (work in listOf<suspend () -> Unit>({ service.sync() }, { service.retrySync() }))
                assertTrue(rejected(work) is EndpointIdentityMismatchException)
            assertTrue(server.requests.isNotEmpty())
            assertTrue(server.requests.all { it.path.endsWith("/identity") && it.headers["authorization"] == null })
        }
        io.mockk.confirmVerified(legacy)
        io.mockk.confirmVerified(legacy)
    }

    @Test fun loginPreflightFinishesInsideTheSameAccountLockAndRejectsExistingData() = runBlocking<Unit> {
        val (http, server) = channel { error("Local preflight contacted the network") }
        val manager = SyncManager(legacy, driver(http))
        withTimeout(10_000) {
            sessions.exclusive {
                assertEquals("SYNC_CONTROLLED_REBUILD_REQUIRED",
                    rejected { manager.requireEmptyFirstReleaseReplicaWhileAccountLocked() }.message)
            }
            assertNotNull(db.habitDao().getHabitById(habit.id))
            db.clearAllData()
            sessions.exclusive { manager.requireEmptyFirstReleaseReplicaWhileAccountLocked() }
        }
        assertTrue(server.requests.isEmpty()); assertNull(tokens.syncDeviceId.first())
    }

    @Test fun manualRetryAndActualWorkerCannotEnrollWithoutConsent() = runBlocking<Unit> {
        db.clearAllData(); val (http, server) = channel { response(it) }
        val service = driver(http)
        val manager = SyncManager(legacy, service)
        val entry = mockk<AutoSyncWorker.AutoSyncWorkerEntryPoint>()
        every { entry.tokenManager() } returns tokens
        every { entry.businessSyncRepository() } returns service
        assertEquals("SYNC_REGISTRATION_CONFIRMATION_REQUIRED", manager.retrySync().exceptionOrNull()?.message)
        assertEquals(Result.failure(), AutoSyncWorker(app, mockk<WorkerParameters>(relaxed = true)) { entry }.doWork())
        assertTrue(server.requests.all { it.path.endsWith("/identity") && it.headers["authorization"] == null })
        assertNull(tokens.registeredInstallationId())
        assertNull(tokens.syncDeviceId.first()); assertTrue(db.nextSyncStateDao().rows().isEmpty())
        assertNull(preferences.lastSyncTimestamp.first())
        val auth = requireNotNull(tokens.authenticationSnapshot()).session
        val installation = tokens.getOrCreateInstallationId()
        assertEquals("SYNC_REGISTRATION_TARGET_CHANGED",
            manager.confirmDeviceAndSync(auth, id(2), id(99), installation, server.origin.toString()).exceptionOrNull()?.message)
        assertEquals("SYNC_INSTALLATION_CHANGED",
            manager.confirmDeviceAndSync(auth, id(2), id(3), id(99), server.origin.toString()).exceptionOrNull()?.message)
        assertTrue(server.requests.none { it.path.endsWith("/register") })
        consent(manager).getOrThrow()
        assertEquals(1, db.nextSyncStateDao().rows().single().challengeContract)
        assertNotNull(preferences.lastSyncTimestamp.first())
        assertEquals(1, server.requests.count { it.path.endsWith("/bootstrap") })
        coVerify(exactly = 0) { legacy.retryAllDeadLetters() }
        io.mockk.confirmVerified(legacy)
    }

    @Test fun settingsRetryReplaysExactV5UnknownResultAcrossColdReopen() = runBlocking<Unit> {
        db.clearAllData(); var loseResponse = true
        val (http, server) = channel { input ->
            val value = response(input)
            if (input.path.endsWith("/push") && loseResponse) value.copy(length = value.bytes.size + 10) else value
        }
        val service = driver(http); enroll(service)
        val ticket = requireNotNull(creator.captureForNavigation())
        val saved = creatingMetrics().createMetric(metric.copy(id = 0), creationAuthority = ticket)
        val source = db.syncOutboxDao().getAll().single()
        assertTrue(SyncManager(legacy, service).sync().exceptionOrNull() is java.io.IOException)
        val original = requireNotNull(db.nextRequestDao().origin(NEXT_OPERATION, source.operationId))
        val frozen = requireNotNull(db.nextRequestDao().transmission(NEXT_OPERATION, source.operationId))
        assertNull(db.nextRequestDao().acceptance(NEXT_OPERATION, source.operationId))
        val failedTimestamp = preferences.lastSyncTimestamp.first()
        storage.reopen(); loseResponse = false
        assertTrue(SyncManager(legacy, driver(http)).retrySync().isSuccess)
        val transmissions = server.requests.filter { it.path.endsWith("/push") }
        assertEquals(2, transmissions.size)
        assertTrue(transmissions.all { it.body.contentEquals(frozen.wireBytes) })
        assertEquals(original, db.nextRequestDao().origin(NEXT_OPERATION, source.operationId))
        assertTrue(frozen.wireBytes.contentEquals(db.nextRequestDao().transmission(NEXT_OPERATION, source.operationId)!!.wireBytes))
        assertNotNull(db.nextRequestDao().acceptance(NEXT_OPERATION, source.operationId))
        assertTrue(db.syncOutboxDao().getAll().isEmpty())
        assertEquals(metric.appearance, db.metricDao().getMetricById(saved)!!.appearance)
        assertTrue(requireNotNull(preferences.lastSyncTimestamp.first()) >= requireNotNull(failedTimestamp))
        io.mockk.confirmVerified(legacy)
    }

    @Test fun retryKeepsV5PermanentRejectionAndFrozenSourceWhileIndependentWorkContinues() = runBlocking<Unit> {
        db.clearAllData(); var denied: String? = null
        val (http, server) = channel { input ->
            if (input.path.endsWith("/push") && denied != null) {
                val request = json.decodeFromString<RoundSyncPushRequest>(input.body.toString(Charsets.UTF_8))
                val operation = request.operations.single()
                if (operation.operationId == denied) MaterialSocketServer.Reply(json.encodeToString(RoundSyncPushResponse(
                    listOf(NextSyncOperationResult(operation.operationId, operation.entityType, operation.entityUuid,
                        "rejected", errorCode = "INVALID_PAYLOAD", message = "Needs correction")),
                    1, emptyList(), emptyList())).toByteArray()) else response(input)
            } else response(input)
        }
        val service = driver(http); enroll(service)
        val ticket = requireNotNull(creator.captureForNavigation())
        creatingMetrics().createMetric(metric.copy(id = 0), creationAuthority = ticket)
        val row = db.syncOutboxDao().getAll().single(); denied = row.operationId
        assertTrue(rejected { service.sync() } is NextSyncAttention)
        val original = db.nextRequestDao().origin(NEXT_OPERATION, row.operationId)
        val frozen = db.nextRequestDao().transmission(NEXT_OPERATION, row.operationId)!!.wireBytes
        val rejection = db.nextSyncStateDao().rejections().single()
        val displayProof = db.withTransaction { nextRestartDatabaseProof(db) }
        val problems = (service.readProblems() as com.dayforge.data.model.SyncProblems.Next).items
        assertEquals(listOf(row.operationId), problems.map { it.requestId }); assertEquals("INVALID_PAYLOAD", problems.single().code)
        assertEquals(displayProof, db.withTransaction { nextRestartDatabaseProof(db) })
        val lastSync = preferences.lastSyncTimestamp.first()
        storage.reopen()
        // Existing creator points to the prior Room instance; reconstruct the real creator after cold reopen.
        creator = NextObjectCreator(db, tokens, sessions, icons)
        val nextTicket = requireNotNull(creator.captureForNavigation())
        creatingMetrics().createMetric(metric.copy(id = 0, uuid = id(190), name = "Independent"), creationAuthority = nextTicket)
        val independent = db.syncOutboxDao().getAll().single { it.operationId != row.operationId }
        assertTrue(SyncManager(legacy, driver(http)).retrySync().exceptionOrNull() is NextSyncAttention)
        assertEquals(listOf(row), db.syncOutboxDao().getAll())
        assertEquals(original, db.nextRequestDao().origin(NEXT_OPERATION, row.operationId))
        assertTrue(frozen.contentEquals(db.nextRequestDao().transmission(NEXT_OPERATION, row.operationId)!!.wireBytes))
        assertEquals(listOf(rejection), db.nextSyncStateDao().rejections())
        assertNull(db.nextRequestDao().acceptance(NEXT_OPERATION, row.operationId))
        assertNotNull(db.nextRequestDao().acceptance(NEXT_OPERATION, independent.operationId))
        assertEquals(lastSync, preferences.lastSyncTimestamp.first())
        assertEquals(2, server.requests.count { it.path.endsWith("/push") })
        assertTrue(server.requests.count { it.path.endsWith("/changes") } >= 3)
        io.mockk.confirmVerified(legacy)
    }

}
