package com.dayforge.data.api

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.dayforge.data.api.authenticator.TokenAuthenticator
import com.dayforge.data.api.dto.*
import com.dayforge.data.api.interceptor.AuthInterceptor
import com.dayforge.data.api.interceptor.BaseUrlInterceptor
import com.dayforge.data.appearance.MaterialSocketServer
import com.dayforge.data.local.LocalSyncAccess
import com.dayforge.data.local.PreferencesManager
import com.dayforge.data.local.TokenManager
import com.dayforge.data.local.ReplicaSwitchGuard
import androidx.datastore.preferences.core.edit
import com.dayforge.domain.model.ChallengeRoundRecord
import com.dayforge.domain.model.ChallengeRestartIntent
import com.dayforge.domain.model.initialChallengeRoundHead
import java.io.File
import java.io.IOException
import java.net.Socket
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.*
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/** Independent raw wire fixtures, actual sockets/authentication and file DataStore on the phone. */
@RunWith(AndroidJUnit4::class)
class NextSyncHttpTest {
    private val app = InstrumentationRegistry.getInstrumentation().targetContext
    private lateinit var directory: File
    private lateinit var scope: CoroutineScope
    private lateinit var tokens: TokenManager
    private lateinit var preferences: PreferencesManager
    private lateinit var client: OkHttpClient
    private lateinit var data: DataStore<Preferences>
    private val servers = mutableListOf<MaterialSocketServer>()
    private fun id(n: Int) = "a9600000-0000-4000-8000-${n.toString(16).padStart(12, '0')}"
    private val time = "2026-10-06T00:00:00Z"
    private val capabilities = setOf("sync.read", "structure.write", "facts.append", "timer.control")
    private val fixture by lazy {
        InstrumentationRegistry.getInstrumentation().context.assets.open("next/api.json").bufferedReader().use {
            Json.parseToJsonElement(it.readText()).jsonObject
        }
    }
    private fun json(text: String, status: Int = 200) = MaterialSocketServer.Reply(text.toByteArray(), status)
    private fun identity(version: Int = 5) = """{"server_instance_id":"${id(2)}","sync_epoch":"${id(3)}","protocol_version":$version,"capabilities":["sync.read","structure.write","dayforge_first_release_v1"],"server_time":"$time"}"""
    private fun registration() = """{"device_id":"${id(4)}","installation_id":"installation","platform":"android","device_class":"interactive","app_version":null,"display_name":null,"is_primary_editor":true,"structural_edit_enabled":true,"capability_revision":1,"capabilities":["sync.read","structure.write","facts.append","timer.control"],"last_seen_at":"$time"}"""
    private fun timer(target: Int = 60, countdown: Boolean = true, maximum: Int = 86400) = """{"session_id":"${id(10)}","activity_uuid":"${id(11)}","state":"running","controller_device_id":"${id(4)}","control_generation":1,"revision":1,"next_command_sequence":2,"started_at":"$time","state_changed_at":"$time","ended_at":null,"timezone":"Asia/Shanghai","is_countdown":$countdown,"target_seconds":$target,"max_duration_seconds":$maximum,"active_elapsed_ms":0,"last_heartbeat_at":null,"completed_event_id":null}"""
    private fun status(value: String = timer()) = withRoundMetadata(
        Json.parseToJsonElement("""{"session":$value,"server_time":"$time"}""").jsonObject,
        listOf(ChallengeBirth("timer_session", id(10), roundRecords().last().head))
    ).toString()
    private val emptyEvidence = """"challenge_contract":1,"checkpoints":[],"births":[]"""
    private fun pushReply() = """{$emptyEvidence,"results":[{"operation_id":"${id(20)}","entity_type":"metric","entity_uuid":"${id(21)}","status":"rejected","error_code":"INVALID_PAYLOAD","message":null,"entity":null}]}"""
    private fun metricPush() = RoundSyncPushRequest(1, id(4), listOf(SyncV2Operation(id(20), "metric", id(21), "upsert",
        payload = buildJsonObject { put("deliberately_bad_domain", true) })), listOf(ChallengeSourceContext(id(20), null)))
    private suspend fun login(owner: String = id(1), register: Boolean = true) {
        tokens.saveLoginSession("synthetic-access", "synthetic-refresh", "member", owner, false)
        if (register) {
            tokens.saveServerIdentity(id(2), id(3))
            tokens.saveDeviceRegistration(id(4), capabilities, true, 1)
        }
    }
    private suspend fun capture(): LocalSyncAccess = requireNotNull(tokens.localSyncAccess())
    @Before fun setup() = runBlocking<Unit> {
        check(app.packageName == "com.dayforge.testbed")
        directory = Files.createTempDirectory(app.filesDir.toPath(), "core-http-").toFile()
        scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        data = PreferenceDataStoreFactory.create(scope = scope, produceFile = { File(directory, "auth.preferences_pb") })
        tokens = TokenManager(data); preferences = PreferencesManager(data)
        client = OkHttpClient.Builder().addInterceptor(BaseUrlInterceptor(preferences)).addInterceptor(AuthInterceptor(tokens))
            .authenticator(TokenAuthenticator(tokens, preferences, SelectedNetworkTransport())).build()
        login()
    }
    @After fun cleanup() = runBlocking<Unit> {
        var failure: Throwable? = null
        suspend fun finish(block: suspend () -> Unit) {
            try { block() } catch (error: Throwable) {
                if (failure == null) failure = error else failure!!.addSuppressed(error)
            }
        }
        servers.forEach { finish { it.close() } }
        finish { if (::client.isInitialized) { client.connectionPool.evictAll(); client.dispatcher.executorService.shutdown() } }
        finish { if (::scope.isInitialized) scope.coroutineContext[Job]!!.cancelAndJoin() }
        finish { if (::directory.isInitialized) assertTrue(directory.deleteRecursively()) }
        failure?.let { throw it }
    }
    private suspend fun http(respond: (MaterialSocketServer.Input, Socket) -> MaterialSocketServer.Reply?): Pair<NextSyncHttp, MaterialSocketServer> {
        val server = MaterialSocketServer(tls = true, respond = respond); servers.add(server)
        preferences.pinTestServer(server.origin, id(2))
        return NextSyncHttp(client, tokens, server.origin) to server
    }
    @Test fun lostHeartbeatControlRequestsOnlyReconciliationAndDropsAnObsoleteReply() = runBlocking<Unit> {
        val access = capture()
        var invalidateDuringPost = false
        val current = java.util.concurrent.atomic.AtomicBoolean(true)
        val (channel, peer) = http { request, _ ->
            if (request.path == MaterialHttpRoute.IDENTITY_PATH) json(identity()) else {
                assertEquals("/api/v2/timers/${id(10)}/heartbeat", request.path)
                assertEquals("POST", request.method)
                if (invalidateDuringPost) current.set(false)
                json("""{"detail":{"code":"CONTROL_LOST"}}""", 409)
            }
        }
        // Binding the test server is setup. From here neither heartbeat may change any preference.
        val before = data.data.first()
        suspend fun renew() = com.dayforge.data.repository.renewTimerLease(channel, access, id(11), id(10), 1, false, current::get)
        assertEquals(com.dayforge.data.repository.TimerLeaseResult.REFRESH_REQUIRED, renew())
        assertEquals(before, data.data.first())
        invalidateDuringPost = true
        assertEquals(com.dayforge.data.repository.TimerLeaseResult.OBSOLETE, renew())
        assertEquals(before, data.data.first())
        assertEquals(access, capture())
        assertEquals(2, peer.requests.count { it.method == "POST" })
        assertTrue(peer.requests.all { it.path.endsWith("/identity") || it.path.endsWith("/heartbeat") })
    }

    @Test fun freezePreventsNewSessionAndDiscardsAlreadySentOldResponseWithoutChangingCredentials() = runBlocking<Unit> {
        val context = capture(); val sent = CountDownLatch(1); val release = CountDownLatch(1)
        val (http, server) = http { input, _ ->
            if (input.path.endsWith("/identity")) json(identity()) else {
                sent.countDown(); check(release.await(10, TimeUnit.SECONDS)); json(pushReply())
            }
        }
        val request = async(Dispatchers.IO) { runCatching { http.session(context) { it.roundPush(metricPush()) } } }
        try {
            assertTrue(withContext(Dispatchers.IO) { sent.await(5, TimeUnit.SECONDS) })
            data.edit { it[ReplicaSwitchGuard.POINTER] = "missing-stage" }; val before = data.data.first()
            release.countDown(); assertTrue(withTimeout(5000) { request.await() }.isFailure)
            rejected { http.session(context) { fail("No ordinary session") } }
            assertEquals(2, server.requests.size); assertEquals(before, data.data.first()); assertEquals(context, capture())
        } finally { release.countDown(); request.cancelAndJoin() }
    }

    private fun headers(input: MaterialSocketServer.Input, access: String = "synthetic-access") {
        assertEquals("identity", input.headers["accept-encoding"])
        if (input.path.endsWith("/identity")) {
            assertNull(input.headers["authorization"]); assertNull(input.headers["x-dayforge-protocol"])
            assertNull(input.headers["x-dayforge-server-instance"]); assertNull(input.headers["x-dayforge-sync-epoch"])
        } else {
            assertEquals("Bearer $access", input.headers["authorization"])
            assertEquals("5", input.headers["x-dayforge-protocol"])
            assertEquals(id(2), input.headers["x-dayforge-server-instance"]); assertEquals(id(3), input.headers["x-dayforge-sync-epoch"])
        }
    }
    private fun normal(input: MaterialSocketServer.Input): MaterialSocketServer.Reply {
        headers(input)
        return when (input.path) {
            "/api/v2/system/identity" -> json(identity())
            "/api/v2/devices/register" -> json(registration())
            "/api/v2/sync/rounds/push" -> json(pushReply())
            "/api/v2/sync/rounds/bootstrap" -> json(roundBootstrapReply().toString())
            "/api/v2/sync/rounds/changes" -> json("""{$emptyEvidence,"changes":[],"next_cursor":7,"has_more":false,"server_time":"$time"}""")
            "/api/v2/timers/rounds/commands" -> json(roundCommandReply().toString())
            "/api/v2/timers/rounds/active", "/api/v2/timers/rounds/session/${id(10)}" -> json(status())
            "/api/v2/timers/${id(10)}/heartbeat" -> json("""{"accepted":true,"session":${timer()},"server_time":"$time"}""")
            else -> error("Unexpected path ${input.path}")
        }
    }
    private suspend fun rejected(block: suspend () -> Unit): Throwable {
        try { block() } catch (error: Exception) { if (error is CancellationException) throw error; return error }
        throw AssertionError("Must reject")
    }
    private fun parsed(input: MaterialSocketServer.Input) = Json.parseToJsonElement(input.body.toString(Charsets.UTF_8)).jsonObject

    private fun originalPushBytes() = """
        { "operations" : [{ "payload" : {"deliberately_bad_domain":true,"decimal":1.2300e-2},
          "base_revision":9007199254740993,"action":"upsert","entity_uuid":"${id(21)}",
          "entity_type":"metric","operation_id":"${id(20)}" }], "device_id" : "${id(4)}",
          "challenge_contract":1, "contexts":[{"source_uuid":"${id(20)}","head":null}] }
    """.trimIndent().toByteArray()

    private fun originalCommandBytes() = """
        { "commands" : [{"timezone":"Asia/Shanghai","activity_uuid":"${id(11)}",
          "expected_control_generation":0,"occurred_at":"$time","command_type":"start",
          "sequence":1,"session_id":"${id(10)}","command_id":"${id(12)}",
          "start_policy":{"target_seconds":60,"is_countdown":true,"max_duration_seconds":60}}],"device_id":"${id(4)}",
          "challenge_contract":1,"contexts":[{"source_uuid":"${id(12)}","head":${Json.encodeToJsonElement(roundRecords().last().head)}}] }
    """.trimIndent().toByteArray()

    @Test fun frozenRequestsRetainOriginalWhitespaceOrderDecimalsAndOmittedDefaultsOnActualWire() = runBlocking<Unit> {
        val context = capture(); val (http, server) = http { input, _ -> normal(input) }
        val push = originalPushBytes(); val commands = originalCommandBytes()
        http.session(context) { session ->
            assertEquals("INVALID_PAYLOAD", session.roundPushFrozen(push).results.single().errorCode)
            assertEquals("applied", session.roundCommandsFrozen(commands).results.single().status)
        }
        assertArrayEquals(push, server.requests.single { it.path.endsWith("/push") }.body)
        assertArrayEquals(commands, server.requests.single { it.path.endsWith("/commands") }.body)
        val sentPush = parsed(server.requests.single { it.path.endsWith("/push") })
        assertEquals(1, sentPush.getValue("challenge_contract").jsonPrimitive.int)
        assertEquals(JsonNull, sentPush.getValue("contexts").jsonArray.single().jsonObject.getValue("head"))
        assertEquals(9_007_199_254_740_993L,
            sentPush.getValue("operations").jsonArray.single().jsonObject.getValue("base_revision").jsonPrimitive.long)
        val sentBatch = parsed(server.requests.single { it.path.endsWith("/commands") })
        assertEquals(1, sentBatch.getValue("challenge_contract").jsonPrimitive.int)
        assertEquals(Json.encodeToJsonElement(roundRecords().last().head),
            sentBatch.getValue("contexts").jsonArray.single().jsonObject.getValue("head"))
        val sent = sentBatch.getValue("commands").jsonArray.single().jsonObject
        assertFalse("expected_revision" in sent); assertFalse("active_elapsed_ms" in sent)
        assertEquals(context, capture()); assertEquals(0L, tokens.syncCursor.first())
    }

    @Test fun frozenLostResponseReplaysOriginalBytesWithoutGeneratingIdsOrAddingDefaultFields() = runBlocking<Unit> {
        val context = capture(); var drop = true
        val (http, server) = http { input, _ ->
            headers(input)
            if (!input.path.endsWith("/identity") && drop) null else normal(input)
        }
        val push = originalPushBytes(); val commands = originalCommandBytes()
        for ((body, timer) in listOf(push to false, commands to true)) {
            drop = true
            assertTrue(rejected { http.session(context) { if (timer) it.roundCommandsFrozen(body) else it.roundPushFrozen(body) } } is IOException)
            drop = false
            http.session(context) { if (timer) it.roundCommandsFrozen(body) else it.roundPushFrozen(body) }
            val sent = server.requests.filter { it.path.endsWith(if (timer) "/commands" else "/push") }
            assertEquals(2, sent.size); sent.forEach { assertArrayEquals(body, it.body) }
            assertEquals(context, capture()); assertEquals(0L, tokens.syncCursor.first())
        }
    }

    @Test fun malformedFrozenEnvelopesFailBeforePrivateTrafficAndKeepCallerBytes() = runBlocking<Unit> {
        val context = capture(); val (http, server) = http { input, _ ->
            assertTrue(input.path.endsWith("/identity")); headers(input); json(identity())
        }
        val push = originalPushBytes().toString(Charsets.UTF_8)
        val command = originalCommandBytes().toString(Charsets.UTF_8)
        val badPush = listOf(ByteArray(0), ByteArray(SYNC_REQUEST_LIMIT + 1), byteArrayOf(0xc3.toByte()),
            push.replace("9007199254740993", "9007199254740993e0").toByteArray(),
            push.replace("9007199254740993", "9223372036854775808").toByteArray(),
            push.replace("\"device_id\" :", "\"unknown\" :").toByteArray(),
            push.replace(id(4), id(30)).toByteArray(), push.replace(id(20), "not-an-operation-id").toByteArray(),
            push.replace("{ \"operations\"", "{\"device_id\":\"${id(4)}\", \"operations\"").toByteArray())
        val badCommands = listOf(
            command.replace("\"sequence\":1", "\"sequence\":1e0").toByteArray(),
            command.replace("\"sequence\":1", "\"sequence\":\"1\"").toByteArray(),
            command.replace("\"expected_control_generation\":0", "\"expected_control_generation\":true").toByteArray(),
            command.replace(id(4), id(30)).toByteArray(), command.replace(id(12), "not-a-command-id").toByteArray(),
            command.replace("{ \"commands\"", "{\"device_id\":\"${id(4)}\", \"commands\"").toByteArray())
        for ((cases, timer) in listOf(badPush to false, badCommands to true)) for (body in cases) {
            val original = body.copyOf()
            assertTrue(rejected { http.session(context) { if (timer) it.roundCommandsFrozen(body) else it.roundPushFrozen(body) } } is IllegalArgumentException)
            assertArrayEquals(original, body); assertEquals(context, capture()); assertEquals(0L, tokens.syncCursor.first())
        }
        assertEquals(badPush.size + badCommands.size, server.requests.size)
        assertTrue(server.requests.all { it.headers["authorization"] == null })
    }

    @Test fun frozenUploadOwnsCallerBufferWhileRealResponseIsBlocked() = runBlocking<Unit> {
        val context = capture(); val reached = CountDownLatch(1); val release = CountDownLatch(1)
        val bytes = originalPushBytes(); val original = bytes.copyOf()
        val (http, server) = http { input, _ ->
            if (input.path.endsWith("/push")) { reached.countDown(); check(release.await(5, TimeUnit.SECONDS)) }
            normal(input)
        }
        supervisorScope {
            val task = async(Dispatchers.IO) { http.session(context) { it.roundPushFrozen(bytes) } }
            try {
                assertTrue(reached.await(5, TimeUnit.SECONDS)); bytes.fill(0); release.countDown()
                assertEquals("INVALID_PAYLOAD", task.await()!!.results.single().errorCode)
            } finally { release.countDown(); withContext(NonCancellable) { task.cancelAndJoin() } }
        }
        assertArrayEquals(original, server.requests.single { it.path.endsWith("/push") }.body)
        assertEquals(context, capture()); assertEquals(0L, tokens.syncCursor.first())
    }

    @Test fun typedPushKeepsOpaqueDomainValidationSeparateFromStoredWireValidation() = runBlocking<Unit> {
        val context = capture(); val (http, server) = http { input, _ -> normal(input) }
        var deep: JsonElement = JsonPrimitive(true)
        repeat(20) { deep = buildJsonObject { put("nested", deep) } }
        val original = metricPush().operations.single()
        val body = metricPush().copy(operations = listOf(original.copy(payload = buildJsonObject { put("bad_domain", deep) })))
        assertEquals("INVALID_PAYLOAD", http.session(context) { it.roundPush(body) }!!.results.single().errorCode)
        assertEquals(body.operations.single().payload, parsed(server.requests.single { it.path.endsWith("/push") })
            .getValue("operations").jsonArray.single().jsonObject.getValue("payload"))
        assertEquals(context, capture()); assertEquals(0L, tokens.syncCursor.first())
    }

    @Test fun actualEightPathsCaptureHeadersKeepOriginalIdsAndDoNotPublishReplicaOrCursor() = runBlocking<Unit> {
        val context = capture(); val (http, server) = http { input, _ -> normal(input) }
        val registration = requireNotNull(tokens.registrationSyncAccess(id(2), id(3)))
        assertEquals(id(4), http.session(registration) { it.register(DeviceRegisterRequest("installation", 5, "android", "interactive")) }!!.deviceId)
        assertEquals(context, capture())
        assertEquals(7L, http.session(context) { session ->
            assertEquals("INVALID_PAYLOAD", session.roundPush(metricPush()).results.single().errorCode)
            val bootstrap = session.roundBootstrap()
            assertEquals(1, bootstrap.oneTimeCheckpoints.single().state.version)
            assertEquals(7L, bootstrap.nextCursor)
            val plan = bootstrap.changes.single { it.entityType == "plan_node" }
            assertEquals(1L, plan.revision)
            assertEquals("check", plan.payload.getValue("activity").jsonObject.getValue("tracking_mode").jsonPrimitive.content)
            assertEquals("applied", session.roundCommands(roundCommands()).results.single().status)
            assertEquals(id(10), session.roundActive().session!!.sessionId)
            assertEquals(id(10), session.roundStatus(id(10)).session!!.sessionId)
            assertTrue(session.heartbeat(id(10), 1).accepted)
            session.roundPull(7, 1000).nextCursor
        })
        assertEquals(10, server.requests.size)
        assertEquals(0L, tokens.syncCursor.first()); assertEquals(context, capture())
        val sentPush = parsed(server.requests.single { it.path.endsWith("/push") })
        assertEquals(id(4), sentPush.getValue("device_id").jsonPrimitive.content)
        assertEquals(id(20), sentPush.getValue("operations").jsonArray.single().jsonObject.getValue("operation_id").jsonPrimitive.content)
        assertTrue(sentPush.getValue("operations").jsonArray.single().jsonObject.getValue("payload").jsonObject.getValue("deliberately_bad_domain").jsonPrimitive.boolean)
        assertEquals("POST", server.requests.single { it.path.endsWith("/register") }.method)
        val registered = parsed(server.requests.single { it.path.endsWith("/register") })
        assertEquals(5, registered.getValue("protocol_version").jsonPrimitive.int)
        assertEquals(1, registered.getValue("challenge_contract").jsonPrimitive.int)
        assertEquals(1, sentPush.getValue("challenge_contract").jsonPrimitive.int)
        assertEquals(id(20), sentPush.getValue("contexts").jsonArray.single().jsonObject.getValue("source_uuid").jsonPrimitive.content)
        val pull = server.requests.single { it.path.endsWith("/changes") }
        assertEquals("GET", pull.method); assertEquals("/api/v2/sync/rounds/changes?device_id=${id(4)}&challenge_contract=1&cursor=7&limit=1000", pull.target)
        assertEquals(id(12), parsed(server.requests.single { it.path.endsWith("/commands") }).getValue("commands").jsonArray.single().jsonObject.getValue("command_id").jsonPrimitive.content)
        assertEquals("/api/v2/timers/rounds/active?device_id=${id(4)}&challenge_contract=1", server.requests.single { it.path.endsWith("/active") }.target)
        assertEquals(1, parsed(server.requests.single { it.path.endsWith("/heartbeat") }).getValue("control_generation").jsonPrimitive.int)
    }

    @Test fun firstRegistrationDoesNotInventDeviceOrPersistDiscoveredReplica() = runBlocking<Unit> {
        tokens.clearTokens(); login(register = false)
        assertNull(tokens.localSyncAccess()); assertNull(tokens.serverInstanceId.first())
        val registration = requireNotNull(tokens.registrationSyncAccess(id(2), id(3)))
        val (http, server) = http { input, _ -> normal(input) }
        val request = DeviceRegisterRequest("installation", 5, "android", "interactive", "2.0", "Acceptance phone")
        assertEquals(id(4), http.session(registration) { it.register(request) }!!.deviceId)
        val received = parsed(server.requests.single { it.path == "/api/v2/devices/register" })
        assertEquals(Json.parseToJsonElement("""{"installation_id":"installation","protocol_version":5,"platform":"android","device_class":"interactive","app_version":"2.0","display_name":"Acceptance phone","challenge_contract":1}"""), received)
        assertNull(tokens.syncDeviceId.first()); assertNull(tokens.serverInstanceId.first()); assertNull(tokens.syncEpoch.first())
        assertEquals(2, server.requests.size)
        tokens.saveServerIdentity(id(2), id(30))
        assertNull(tokens.registrationSyncAccess(id(2), id(3)))
        rejected { http.session(registration) { error("Must not enter") } }; assertEquals(2, server.requests.size)
    }

    @Test fun oldAndFutureServersNeverEnterPrivateWorkOrAttachCredentials() = runBlocking<Unit> {
        val context = capture()
        for (version in listOf(4, 6)) {
            val (http, server) = http { input, _ -> headers(input); json(identity(version)) }
            assertNull(http.session(context) { error("Must not enter") })
            assertEquals(1, server.requests.size); assertEquals(context, capture()); assertEquals(0L, tokens.syncCursor.first())
        }
    }

    @Test fun identityMismatchIsExplicitAndNeverRetagsCapturedEpoch() = runBlocking<Unit> {
        val context = capture()
        for ((field, code) in listOf(id(2) to "SERVER_IDENTITY_MISMATCH", id(3) to "SYNC_EPOCH_MISMATCH")) {
            val (http, server) = http { _, _ -> json(identity().replace(field, id(30))) }
            val failure = rejected { http.session(context) { error("Must not enter") } } as NextSyncHttpFailure
            assertEquals(409, failure.status); assertEquals(code, failure.code); assertEquals(1, server.requests.size)
            assertEquals(context, capture())
        }
    }

    @Test fun coercedVersionNeverAllowsPrivateWorkOrChangesPersistedAuthority() = runBlocking<Unit> {
        val context = capture()
        for (value in listOf("5e0", "5.0", "\"5\"", "+5", "05", "2147483648")) {
            val (http, server) = http { _, _ -> json(identity().replace("\"protocol_version\":5", "\"protocol_version\":$value")) }
            assertTrue(rejected { http.session(context) { error("Must not enter") } } is NextSyncReplyInvalid)
            assertEquals(1, server.requests.size); assertNull(server.requests.single().headers["authorization"])
            assertEquals(context, capture())
        }
    }

    @Test fun partialRegistrationAndCoercedScalarsCannotCreateAuthorityProof() = runBlocking<Unit> {
        val context = requireNotNull(tokens.registrationSyncAccess(id(2), id(3)))
        var reply = registration()
        val (http, _) = http { input, _ -> if (input.path.endsWith("/identity")) json(identity()) else json(reply) }
        val original = Json.parseToJsonElement(registration()).jsonObject
        val broken = listOf(original - "capability_revision", original - "device_class", original - "last_seen_at",
            original + ("capability_revision" to JsonPrimitive("1")), original + ("is_primary_editor" to JsonPrimitive("true")),
            original + ("installation_id" to JsonPrimitive(5)), original + ("last_seen_at" to JsonNull),
            original + ("device_id" to JsonPrimitive(id(30))))
        // The returned ID is assigned by the server; a different canonical new ID is legitimate.
        for (raw in broken.dropLast(1)) {
            reply = JsonObject(raw).toString()
            assertTrue(rejected { http.session(context) { it.register(DeviceRegisterRequest("installation", 5, "android", "interactive")) } } is NextSyncReplyInvalid)
        }
        reply = JsonObject(broken.last()).toString()
        assertEquals(id(30), http.session(context) { it.register(DeviceRegisterRequest("installation", 5, "android", "interactive")) }!!.deviceId)
        assertEquals(id(4), tokens.syncDeviceId.first())
    }

    @Test fun typedCursorBooleanIntegersStringsUnknownAndDuplicateJsonFailClosed() = runBlocking<Unit> {
        val context = capture()
        val good = """{$emptyEvidence,"changes":[],"next_cursor":7,"has_more":false,"server_time":"$time"}"""
        val broken = listOf(good.replace("\"next_cursor\":7", "\"next_cursor\":\"7\""),
            good.replace("\"next_cursor\":7", "\"next_cursor\":7.0"), good.replace("\"next_cursor\":7", "\"next_cursor\":9223372036854775808"),
            good.replace("\"next_cursor\":7", "\"next_cursor\":7e0"), good.replace("\"next_cursor\":7", "\"next_cursor\":70e-1"),
            good.replace("\"next_cursor\":7", "\"next_cursor\":7E+0"), good.replace("\"next_cursor\":7", "\"next_cursor\":07"),
            good.replace("\"next_cursor\":7", "\"next_cursor\":+7"),
            good.replace("\"has_more\":false", "\"has_more\":\"false\""), good.replace("\"$time\"", "5"),
            good.dropLast(1) + ",\"extra\":true}", good.dropLast(1) + ",\"next_cursor\":7}", good + " {}",
            good.replace("\"server_time\"", "\"server_\\u0074ime\"").dropLast(1) + ",\"server_time\":\"$time\"}",
            good.replace(time, "\\ud800"), good.replace("\"changes\":[]", "\"changes\":[[[[[[[[[[[[[[[[[[]]]]]]]]]]]]]]]]]]"))
        var reply = good
        val (http, _) = http { input, _ -> if (input.path.endsWith("/identity")) json(identity()) else json(reply) }
        assertEquals(7L, http.session(context) { it.roundPull(7) }!!.nextCursor)
        for (raw in broken) {
            reply = raw; assertTrue(rejected { http.session(context) { it.roundPull(7) } } is NextSyncReplyInvalid)
            assertEquals(0L, tokens.syncCursor.first())
        }
    }

    @Test fun malformedUtf8AndBodyFramingRedirectCompressionTypeAndCharsetNeverReturnData() = runBlocking<Unit> {
        val context = capture(); val good = status().toByteArray()
        val replies = listOf(MaterialSocketServer.Reply(byteArrayOf(0xc3.toByte(), 0x28)),
            MaterialSocketServer.Reply(good, type = "text/html"), MaterialSocketServer.Reply(good, type = "application/json; charset=iso-8859-1"),
            MaterialSocketServer.Reply(good, type = "application/json; charset=unknown-charset"),
            MaterialSocketServer.Reply(good, type = "application/json; charset=utf-8; charset=iso-8859-1"),
            MaterialSocketServer.Reply(good, headers = mapOf("Content-Type" to "application/json")),
            MaterialSocketServer.Reply(good, headers = mapOf("Content-Encoding" to "gzip")),
            MaterialSocketServer.Reply(good, status = 302, headers = mapOf("Location" to "/must-not-follow")),
            MaterialSocketServer.Reply(good, length = good.size + 1))
        var reply = replies.first()
        val (http, server) = http { input, _ -> if (input.path.endsWith("/identity")) json(identity()) else reply }
        for (raw in replies) { reply = raw; assertTrue(rejected { http.session(context) { it.roundActive() } } is IOException) }
        assertEquals(replies.size * 2, server.requests.size)
        assertTrue(server.requests.none { it.path == "/must-not-follow" }); assertEquals(context, capture())
    }

    @Test fun oversizedKnownAndChunkedRepliesFailWithoutTruncatingOrAdvancingCursor() = runBlocking<Unit> {
        val context = capture()
        val replies = listOf(MaterialSocketServer.Reply(byteArrayOf(), length = 8 * 1024 * 1024 + 1),
            MaterialSocketServer.Reply(ByteArray(8 * 1024 * 1024 + 1) { 32 }, chunked = true, allowClientClose = true))
        var reply = replies.first()
        val (http, server) = http { input, _ -> if (input.path.endsWith("/identity")) json(identity()) else reply }
        for (raw in replies) { reply = raw; assertTrue(rejected { http.session(context) { it.roundPull(7) } } is NextSyncReplyInvalid) }
        assertEquals(4, server.requests.size); assertEquals(0L, tokens.syncCursor.first())
    }

    @Test fun oversizedAsciiAndUtf8RequestsStopDuringEncodingBeforePrivateTraffic() = runBlocking<Unit> {
        val context = capture()
        val (http, server) = http { input, _ -> assertTrue(input.path.endsWith("/identity")); json(identity()) }
        for (text in listOf("a".repeat(1_048_576), "😀".repeat(300_000))) {
            val request = metricPush().copy(operations = listOf(metricPush().operations.single().copy(
                payload = buildJsonObject { put("oversized", text) })))
            assertTrue(rejected { http.session(context) { it.roundPush(request) } } is IllegalArgumentException)
            assertEquals(context, capture()); assertEquals(0L, tokens.syncCursor.first())
        }
        assertEquals(2, server.requests.size); assertTrue(server.requests.all { it.headers["authorization"] == null })
    }

    @Test fun separateTaskConflictAndFullBootstrapCheckpointsSurviveActualWire() = runBlocking<Unit> {
        val context = capture()
        val operations = Json.decodeFromJsonElement<List<SyncV2Operation>>(fixture.getValue("push").jsonObject.getValue("operations"))
        val push = RoundSyncPushRequest(1, id(4), operations, operations.map { ChallengeSourceContext(it.operationId, null) })
        var result = fixture.getValue("conflict").toString()
        val (http, _) = http { input, _ -> when {
            input.path.endsWith("/identity") -> json(identity())
            input.path.endsWith("/bootstrap") -> json(roundBootstrapReply().toString())
            else -> json("""{$emptyEvidence,"results":[$result]}""")
        } }
        val conflict = http.session(context) { it.roundPush(push) }!!.results.single()
        assertNotNull(conflict.oneTimeConflict); assertNull(conflict.entity); assertNull(conflict.revision)
        assertEquals(1, http.session(context) { it.roundBootstrap() }!!.oneTimeCheckpoints.single().state.version)
        result = fixture.getValue("accepted").toString()
        assertNotNull(http.session(context) { it.roundPush(push) }!!.results.single().entity)
        result = JsonObject(fixture.getValue("accepted").jsonObject + ("operation_id" to JsonPrimitive(id(30)))).toString()
        assertTrue(rejected { http.session(context) { it.roundPush(push) } } is NextSyncReplyInvalid)
    }

    @Test fun missingHistoryOrCheckpointAndPartialOldStructureCannotPretendRestored() = runBlocking<Unit> {
        val context = capture(); val original = roundBootstrapReply()
        val changes = original.getValue("changes").jsonArray
        val node = changes.first().jsonObject
        val payload = node.getValue("payload").jsonObject
        val partialNode = JsonObject(node + ("payload" to JsonObject(payload - "appearance")))
        val broken = listOf(JsonObject(original - "one_time_checkpoints"),
            JsonObject(original + ("changes" to JsonArray(changes.take(1)))),
            JsonObject(original + ("one_time_checkpoints" to JsonArray(emptyList()))),
            JsonObject(original + ("changes" to JsonArray(listOf(partialNode) + changes.drop(1)))))
        var reply = original.toString()
        val (http, _) = http { input, _ -> if (input.path.endsWith("/identity")) json(identity()) else json(reply) }
        assertEquals(1, http.session(context) { it.roundBootstrap() }!!.oneTimeCheckpoints.single().state.version)
        for (raw in broken) { reply = raw.toString(); assertTrue(rejected { http.session(context) { it.roundBootstrap() } } is NextSyncReplyInvalid) }
        reply = """{$emptyEvidence,"changes":[${JsonObject(partialNode + ("sequence" to JsonPrimitive(8)))}],"next_cursor":8,"has_more":false,"server_time":"$time"}"""
        assertTrue(rejected { http.session(context) { it.roundPull(7) } } is NextSyncReplyInvalid)
        assertEquals(0L, tokens.syncCursor.first())
    }

    @Test fun pushMustEchoEveryOriginalTupleExactlyAndCannotDiscardRejectedOperation() = runBlocking<Unit> {
        val context = capture(); val original = Json.parseToJsonElement(pushReply()).jsonObject
        val result = original.getValue("results").jsonArray.single().jsonObject
        val broken = listOf(JsonArray(emptyList()), JsonArray(listOf(result, result)),
            JsonArray(listOf(JsonObject(result + ("entity_uuid" to JsonPrimitive(id(30)))))),
            JsonArray(listOf(JsonObject(result + ("entity_type" to JsonPrimitive("plan_node"))))))
        var reply = original.toString()
        val (http, _) = http { input, _ -> if (input.path.endsWith("/identity")) json(identity()) else json(reply) }
        for (raw in broken) {
            reply = JsonObject(original + ("results" to raw)).toString()
            assertTrue(rejected { http.session(context) { it.roundPush(metricPush()) } } is NextSyncReplyInvalid)
        }
        reply = pushReply(); assertEquals("rejected", http.session(context) { it.roundPush(metricPush()) }!!.results.single().status)
    }

    @Test fun sparseGlobalSequenceIsLegalButRepeatedReverseFutureEmptyMoreOrRetreatFail() = runBlocking<Unit> {
        val context = capture()
        fun change(sequence: Long) = """{"sequence":$sequence,"entity_type":"metric","entity_uuid":"${id(21)}","operation":"delete","revision":2,"payload":{},"changed_at":"$time","origin_device_id":null}"""
        fun page(changes: String, cursor: Long, more: Boolean = false) = """{$emptyEvidence,"changes":[$changes],"next_cursor":$cursor,"has_more":$more,"server_time":"$time"}"""
        var reply = page(change(10) + "," + change(17), 17)
        val (http, _) = http { input, _ -> if (input.path.endsWith("/identity")) json(identity()) else json(reply) }
        assertEquals(listOf(10L, 17L), http.session(context) { it.roundPull(7) }!!.changes.map { it.sequence })
        for (raw in listOf(page(change(10) + "," + change(10), 10), page(change(17) + "," + change(10), 17),
            page(change(17), 10), page("", 7, true), page("", 6), page(change(10), 17, true))) {
            reply = raw; assertTrue(rejected { http.session(context) { it.roundPull(7) } } is NextSyncReplyInvalid)
        }
        assertEquals(0L, tokens.syncCursor.first())
    }

    @Test fun timerZeroTargetBothModesAndFullMillisecondsArePreserved() = runBlocking<Unit> {
        val context = capture(); var reply = status()
        val (http, _) = http { input, _ -> if (input.path.endsWith("/identity")) json(identity()) else json(reply) }
        for (countdown in listOf(true, false)) {
            reply = status(timer(0, countdown).replace("\"active_elapsed_ms\":0", "\"active_elapsed_ms\":86400000"))
            val received = http.session(context) { it.roundStatus(id(10)) }!!.session!!
            assertEquals(0, received.targetSeconds); assertEquals(countdown, received.isCountdown); assertEquals(86_400_000L, received.activeElapsedMs)
        }
    }

    @Test fun explicitKnownUtf8AliasesAndQuotedCharsetRemainValidOnActualWire() = runBlocking<Unit> {
        val context = capture(); var type = "application/json"
        val (http, _) = http { input, _ -> MaterialSocketServer.Reply(
            (if (input.path.endsWith("/identity")) identity() else status()).toByteArray(), type = type) }
        for (value in listOf("application/json", "application/json; charset=utf-8", "Application/JSON; CHARSET=\"UTF-8\"", "application/json; charset=utf8")) {
            type = value; assertEquals(id(10), http.session(context) { it.roundActive() }!!.session!!.sessionId)
        }
    }

    @Test fun timerWrongEchoAndCoercionOverflowOrUnknownStateCannotAcknowledgeCommand() = runBlocking<Unit> {
        val context = capture(); var reply = roundCommandReply().toString()
        val broken = listOf(reply.replace(id(12), id(30)), reply.replace(id(10), id(30)),
            reply.replace("\"control_generation\":1", "\"control_generation\":\"1\""),
            reply.replace("\"revision\":1", "\"revision\":2147483648"), reply.replace("\"is_countdown\":true", "\"is_countdown\":\"true\""),
            reply.replace("\"revision\":1", "\"revision\":1e0"), reply.replace("\"active_elapsed_ms\":0", "\"active_elapsed_ms\":0e0"),
            reply.replace("\"active_elapsed_ms\":0", "\"active_elapsed_ms\":86400001"), reply.replace("\"running\"", "\"unknown\""),
            reply.replace("Asia/Shanghai", "unknown/zone"))
        val (http, _) = http { input, _ -> if (input.path.endsWith("/identity")) json(identity()) else json(reply) }
        for (raw in broken) { reply = raw; assertTrue(rejected { http.session(context) { it.roundCommands(roundCommands()) } } is NextSyncReplyInvalid) }
        reply = status().replace(id(10), id(30))
        assertTrue(rejected { http.session(context) { it.roundStatus(id(10)) } } is NextSyncReplyInvalid)
        reply = """{"accepted":true,"session":${timer().replace(id(4), id(30))},"server_time":"$time"}"""
        assertTrue(rejected { http.session(context) { it.heartbeat(id(10), 1) } } is NextSyncReplyInvalid)
        reply = reply.replace("\"accepted\":true", "\"accepted\":false")
        assertFalse(http.session(context) { it.heartbeat(id(10), 1) }!!.accepted)
    }

    @Test fun responseLossKeepsExactOperationAndCommandBodiesWithoutImplicitRetry() = runBlocking<Unit> {
        val context = capture(); var drop = true
        val (http, server) = http { input, _ -> if (drop && !input.path.endsWith("/identity")) null else normal(input) }
        assertTrue(rejected { http.session(context) { it.roundPush(metricPush()) } } is IOException)
        assertEquals(2, server.requests.size); drop = false
        assertEquals("rejected", http.session(context) { it.roundPush(metricPush()) }!!.results.single().status)
        val sent = server.requests.filter { it.path.endsWith("/push") }; assertEquals(2, sent.size)
        assertArrayEquals(sent[0].body, sent[1].body); assertEquals(sent[0].headers, sent[1].headers)
        drop = true; assertTrue(rejected { http.session(context) { it.roundCommands(roundCommands()) } } is IOException)
        assertEquals(6, server.requests.size); drop = false
        assertEquals("applied", http.session(context) { it.roundCommands(roundCommands()) }!!.results.single().status)
        val commandBodies = server.requests.filter { it.path.endsWith("/commands") }
        assertArrayEquals(commandBodies[0].body, commandBodies[1].body); assertEquals(context, capture())
    }

    @Test fun replicaRotationAfterDiscoveryRejectsOriginalHeadersWithoutSavingNewContext() = runBlocking<Unit> {
        val context = capture()
        val (http, server) = http { input, _ ->
            headers(input)
            if (input.path.endsWith("/identity")) json(identity()) else json("""{"detail":{"code":"SYNC_EPOCH_MISMATCH"}}""", 409)
        }
        val failure = rejected { http.session(context) { it.roundPush(metricPush()) } } as NextSyncHttpFailure
        assertEquals(409, failure.status); assertEquals("SYNC_EPOCH_MISMATCH", failure.code)
        assertEquals(2, server.requests.size); assertEquals(context, capture()); assertEquals(0L, tokens.syncCursor.first())
    }

    @Test fun finiteErrorsRetainSafeCodeAndRetryAfterButNeverExposeServerPayload() = runBlocking<Unit> {
        val context = capture(); var code = "DATABASE_BUSY"; var retry = "2"
        val (http, _) = http { input, _ -> if (input.path.endsWith("/identity")) json(identity()) else
            MaterialSocketServer.Reply("""{"detail":{"code":"$code","message":"private diagnostic"}}""".toByteArray(), 503, headers = mapOf("Retry-After" to retry)) }
        val failure = rejected { http.session(context) { it.roundPush(metricPush()) } } as NextSyncHttpFailure
        assertEquals("DATABASE_BUSY", failure.code); assertEquals(2, failure.retryAfterSeconds); assertEquals("SYNC_HTTP_503", failure.message)
        code = "unsafe private diagnostic"; retry = "999999"
        val invalid = rejected { http.session(context) { it.roundPush(metricPush()) } } as NextSyncHttpFailure
        assertNull(invalid.code); assertNull(invalid.retryAfterSeconds); assertEquals("SYNC_HTTP_503", invalid.message)
    }

    @Test fun changedAccountLoginReplicaDeviceOrCapabilitiesInvalidateLateReplyAndNextRequest() = runBlocking<Unit> {
        val changes: List<suspend () -> Unit> = listOf({ login(id(30)) }, { login() },
            { tokens.saveServerIdentity(id(30), id(3)) }, { tokens.saveServerIdentity(id(2), id(30)) },
            { tokens.saveDeviceRegistration(id(30), capabilities, true, 1) },
            { tokens.saveDeviceRegistration(id(4), capabilities - "facts.append", true, 1) },
            { tokens.saveDeviceRegistration(id(4), capabilities, true, 2) })
        for (change in changes) {
            login(); val context = capture(); val sent = CountDownLatch(1); val release = CountDownLatch(1)
            val (http, server) = http { input, _ ->
                if (!input.path.endsWith("/identity")) { sent.countDown(); check(release.await(5, TimeUnit.SECONDS)) }
                normal(input)
            }
            supervisorScope {
                val task = async(Dispatchers.IO) { rejected { http.session(context) { it.roundPush(metricPush()) } } }
                try {
                    assertTrue(sent.await(5, TimeUnit.SECONDS)); change(); release.countDown()
                    assertTrue(task.await() is IOException)
                } finally { release.countDown(); withContext(NonCancellable) { task.cancelAndJoin() } }
            }
            rejected { http.session(context) { error("Must not enter") } }; assertEquals(2, server.requests.size)
            assertEquals(0L, tokens.syncCursor.first())
        }
    }

    @Test fun mutableOriginAndEscapedSessionNeverSendPrivateDataToReplacementServer() = runBlocking<Unit> {
        val context = capture()
        val elsewhere = MaterialSocketServer(tls = true) { _, _ -> error("Must not send credentials") }; servers.add(elsewhere)
        val (http, server) = http { input, _ ->
            assertTrue(input.path.endsWith("/identity")); headers(input)
            runBlocking { preferences.pinTestServer(elsewhere.origin, id(2)) }; json(identity())
        }
        assertTrue(rejected { http.session(context) { it.roundPush(metricPush()) } } is IOException)
        assertEquals(1, server.requests.size); assertTrue(elsewhere.requests.isEmpty())
        val (working, actual) = http { input, _ -> normal(input) }; var escaped: NextSyncHttp.Session? = null
        working.session(context) { escaped = it }
        assertTrue(rejected { escaped!!.roundActive() } is IllegalStateException); assertEquals(1, actual.requests.size)
        working.session(context) { session ->
            val error = withContext(Dispatchers.IO) { rejected { session.roundActive() } }
            assertTrue(error is IllegalStateException)
        }
        assertEquals(2, actual.requests.size)
    }

    private fun refreshReply() = """{"access_token":"fresh-access","refresh_token":"fresh-refresh","user_id":"${id(1)}","username":"member","is_admin":false}"""
    @Test fun actualRefreshKeepsReplicaHeadersAndOriginalOperationIdentity() = runBlocking<Unit> {
        val context = capture()
        val (http, server) = http { input, _ -> when (input.path) {
            "/api/v2/system/identity" -> normal(input)
            "/api/v2/auth/refresh" -> {
                assertNull(input.headers["authorization"]); assertEquals("synthetic-refresh", parsed(input).getValue("refresh_token").jsonPrimitive.content)
                json(refreshReply())
            }
            else -> {
                headers(input, if (input.headers["authorization"] == "Bearer fresh-access") "fresh-access" else "synthetic-access")
                if (input.headers["authorization"] == "Bearer fresh-access") json(pushReply()) else json("{}", 401)
            }
        } }
        assertEquals("rejected", http.session(context) { it.roundPush(metricPush()) }!!.results.single().status)
        assertEquals(context, capture()); assertEquals("fresh-access", tokens.authenticationSnapshot()!!.accessToken)
        assertEquals(4, server.requests.size)
        val bodies = server.requests.filter { it.path.endsWith("/push") }; assertArrayEquals(bodies[0].body, bodies[1].body)
        assertEquals(bodies[0].headers["x-dayforge-sync-epoch"], bodies[1].headers["x-dayforge-sync-epoch"])
    }

    @Test fun refreshedTokensCannotCommitAfterReplicaDeviceOrPermissionChange() = runBlocking<Unit> {
        val changes: List<suspend () -> Unit> = listOf({ tokens.saveServerIdentity(id(2), id(30)) },
            { tokens.saveDeviceRegistration(id(30), capabilities, true, 1) },
            { tokens.saveDeviceRegistration(id(4), capabilities - "timer.control", true, 2) })
        for (change in changes) {
            login(); val context = capture(); val sent = CountDownLatch(1); val release = CountDownLatch(1)
            val (http, server) = http { input, _ -> when (input.path) {
                "/api/v2/system/identity" -> normal(input)
                "/api/v2/auth/refresh" -> { sent.countDown(); check(release.await(5, TimeUnit.SECONDS)); json(refreshReply()) }
                else -> json("{}", 401)
            } }
            supervisorScope {
                val task = async(Dispatchers.IO) { rejected { http.session(context) { it.roundPush(metricPush()) } } }
                try {
                    assertTrue(sent.await(5, TimeUnit.SECONDS)); change(); release.countDown(); assertTrue(task.await() is IOException)
                } finally { release.countDown(); withContext(NonCancellable) { task.cancelAndJoin() } }
            }
            val credentials = tokens.authenticationSnapshot()!!
            assertEquals(context.session.authentication, credentials.session); assertEquals("synthetic-access", credentials.accessToken)
            assertEquals("synthetic-refresh", credentials.refreshToken); assertEquals(3, server.requests.size)
        }
    }

    @Test fun currentSnapshotRequiredInsideRefreshDataStoreTransactionNotOnlyBeforeIt() = runBlocking<Unit> {
        val context = capture(); val credentials = tokens.authenticationSnapshot()!!
        val reached = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
        val queued = TokenManager(object : DataStore<Preferences> {
            override val data = this@NextSyncHttpTest.data.data
            override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences {
                reached.complete(Unit); release.await()
                return this@NextSyncHttpTest.data.updateData(transform)
            }
        })
        supervisorScope {
            val saved = async(Dispatchers.IO) { queued.saveRefreshedSyncTokens(credentials, context,
                "fresh-access", "fresh-refresh", "member", id(1), false) }
            try {
                withTimeout(5000) { reached.await() }
                tokens.saveDeviceRegistration(id(4), capabilities - "facts.append", true, 1)
                release.complete(Unit); assertFalse(saved.await())
            } finally { release.complete(Unit); withContext(NonCancellable) { saved.cancelAndJoin() } }
        }
        assertEquals("synthetic-access", tokens.authenticationSnapshot()!!.accessToken)
        val current = capture()
        assertTrue(tokens.saveRefreshedSyncTokens(credentials, current, "fresh-access", "fresh-refresh", "member", id(1), false))
        assertEquals(current, capture()); assertEquals("fresh-refresh", tokens.authenticationSnapshot()!!.refreshToken)
    }

    @Test fun lateRejectedRefreshCannotEraseCredentialsAfterReplicaChanged() = runBlocking<Unit> {
        val context = capture(); val sent = CountDownLatch(1); val release = CountDownLatch(1)
        val (http, server) = http { input, _ -> when (input.path) {
            "/api/v2/system/identity" -> json(identity())
            "/api/v2/auth/refresh" -> { sent.countDown(); check(release.await(5, TimeUnit.SECONDS)); json("{}", 401) }
            else -> json("{}", 401)
        } }
        supervisorScope {
            val task = async(Dispatchers.IO) { rejected { http.session(context) { it.roundActive() } } }
            try {
                assertTrue(sent.await(5, TimeUnit.SECONDS)); tokens.saveServerIdentity(id(2), id(30))
                release.countDown(); assertTrue(task.await() is IOException)
            } finally { release.countDown(); withContext(NonCancellable) { task.cancelAndJoin() } }
        }
        assertEquals("synthetic-access", tokens.authenticationSnapshot()!!.accessToken)
        assertEquals("synthetic-refresh", tokens.authenticationSnapshot()!!.refreshToken)
        assertEquals(id(30), tokens.syncEpoch.first()); assertEquals(3, server.requests.size)
    }

    @Test fun currentDefinitivelyRejectedRefreshStillInvalidatesAuthenticationOnly() = runBlocking<Unit> {
        val context = capture()
        val (http, server) = http { input, _ -> if (input.path.endsWith("/identity")) json(identity()) else json("{}", 401) }
        assertTrue(rejected { http.session(context) { it.roundActive() } } is IOException)
        assertNull(tokens.authenticationSnapshot()); assertEquals(id(1), tokens.syncAccountId.first())
        assertEquals(id(4), tokens.syncDeviceId.first()); assertEquals(id(3), tokens.syncEpoch.first()); assertEquals(3, server.requests.size)
    }

    @Test fun badRefreshWireNeverSavesPartialCredentialsOrRetriesPrivateWork() = runBlocking<Unit> {
        val context = capture(); var reply = json(refreshReply())
        val broken = listOf(json(refreshReply().replace("\"is_admin\":false", "\"is_admin\":\"false\"")),
            json(refreshReply().replace(id(1), id(30))), json(refreshReply().replace("fresh-access", "fresh\\ninvalid")),
            json(refreshReply().dropLast(1) + ",\"user_id\":\"${id(1)}\"}"),
            MaterialSocketServer.Reply(refreshReply().toByteArray(), type = "application/json; charset=unknown-charset"),
            MaterialSocketServer.Reply(refreshReply().toByteArray(), headers = mapOf("Content-Type" to "application/json")),
            MaterialSocketServer.Reply(byteArrayOf(), length = 65_537))
        val (http, server) = http { input, _ -> when (input.path) {
            "/api/v2/system/identity" -> json(identity())
            "/api/v2/auth/refresh" -> reply
            else -> json("{}", 401)
        } }
        for (raw in broken) {
            reply = raw; assertTrue(rejected { http.session(context) { it.roundActive() } } is IOException)
            assertEquals("synthetic-access", tokens.authenticationSnapshot()!!.accessToken)
            assertEquals("synthetic-refresh", tokens.authenticationSnapshot()!!.refreshToken); assertEquals(context, capture())
        }
        assertEquals(broken.size * 3, server.requests.size)
    }

    @Test fun unknownDevicePermissionsOrUnsafeCapturedCredentialsCannotStartPersonalTraffic() = runBlocking<Unit> {
        val context = capture(); val (http, server) = http { _, _ -> error("Must not reach server") }
        tokens.saveDeviceRegistration(id(4), emptySet(), false, 1)
        assertNull(tokens.localSyncAccess()); rejected { http.session(context) { error("Must not enter") } }
        assertTrue(server.requests.isEmpty())
        login(); tokens.saveLoginSession("synthetic\ninvalid", "synthetic-refresh", "member", id(1), false)
        val invalid = capture()
        // Public identity is anonymous even with a bad local token; private attachment refuses it.
        val (bad, actual) = http { input, _ -> assertTrue(input.path.endsWith("/identity")); json(identity()) }
        assertTrue(rejected { bad.session(invalid) { it.roundActive() } } is IOException)
        assertEquals(1, actual.requests.size); assertNull(actual.requests.single().headers["authorization"])
    }

    @Test fun concurrent401RequestsReuseOneRefreshAndRetainCapturedTuple() = runBlocking<Unit> {
        val context = capture(); val refreshing = AtomicInteger(); val expired = CountDownLatch(2)
        val (http, server) = http { input, _ -> when (input.path) {
            "/api/v2/system/identity" -> json(identity())
            "/api/v2/auth/refresh" -> { refreshing.incrementAndGet(); json(refreshReply()) }
            else -> if (input.headers["authorization"] == "Bearer fresh-access") {
                headers(input, "fresh-access"); json(status())
            } else { headers(input); expired.countDown(); check(expired.await(5, TimeUnit.SECONDS)); json("{}", 401) }
        } }
        supervisorScope {
            val one = async(Dispatchers.IO) { http.session(context) { it.roundActive() } }
            val two = async(Dispatchers.IO) { http.session(context) { it.roundStatus(id(10)) } }
            try { assertNotNull(one.await()!!.session); assertNotNull(two.await()!!.session) }
            finally { withContext(NonCancellable) { one.cancelAndJoin(); two.cancelAndJoin() } }
        }
        assertEquals(1, refreshing.get()); assertEquals(7, server.requests.size); assertEquals(context, capture())
    }

    @Test fun revocationBeforeRefreshRegistrationPreventsCredentialTransmissionAndReplay() = runBlocking<Unit> {
        val oldest = java.util.concurrent.atomic.AtomicReference<okhttp3.Call?>()
        val revoke = java.util.concurrent.atomic.AtomicBoolean(true)
        client = client.newBuilder().addNetworkInterceptor { chain ->
            val response = chain.proceed(chain.request())
            if (response.code == 401 && revoke.get()) {
                val group = requireNotNull(chain.request().tag(MaterialCallCancellation::class.java))
                // Logical revocation is complete while this real 401 is still deliverable to the
                // production authenticator. Deliberately leave the original socket uncancelled.
                val original = group.revoke().single()
                check(original === chain.call() && !original.isCanceled() && oldest.compareAndSet(null, original))
            }
            response
        }.build()
        val access = capture()
        val (channel, server) = http { input, _ -> when {
            input.path.endsWith("/identity") -> json(identity())
            input.path == "/api/v2/auth/refresh" -> json(refreshReply())
            input.headers["authorization"] == "Bearer fresh-access" -> { headers(input, "fresh-access"); json(status()) }
            else -> { headers(input); json("{}", 401) }
        } }
        val before = data.data.first()
        val rejected = runCatching { channel.session(access) { it.roundActive() } }.exceptionOrNull()
        assertTrue(rejected is NextSyncHttpFailure && rejected.status == 401)
        assertFalse(requireNotNull(oldest.get()).isCanceled())
        fun paths() = server.requests.map { it.path.substringBefore('?') }
        val probe = MaterialHttpRoute.IDENTITY_PATH
        val active = "/api/v2/timers/rounds/active"
        assertEquals(listOf(probe, active), paths())
        assertEquals(before, data.data.first())
        // The same credentials, peer and real authenticator when eligible do refresh and replay.
        revoke.set(false)
        assertNotNull(channel.session(access) { it.roundActive() }?.session)
        assertEquals(listOf(probe, active, probe, active, "/api/v2/auth/refresh", active), paths())
    }

    @Test fun late401CannotResendOriginalCallWithConcurrentlyRotatedCredentialsAfterRevocation() = runBlocking<Unit> {
        val originalClient = client
        for (revoke in listOf(true, false)) {
            login()
            val access = capture()
            val rotated = AtomicInteger()
            lateinit var peer: MaterialSocketServer
            val revokedExchange = java.util.concurrent.atomic.AtomicReference<Pair<okhttp3.Call, Socket>?>()
            val emptyClose = java.util.concurrent.atomic.AtomicReference<Deferred<Unit>?>()
            client = originalClient.newBuilder().addNetworkInterceptor { chain ->
                revokedExchange.get()?.let { (original, firstSocket) ->
                    assertSame(original, chain.call())
                    assertEquals("Bearer rotated-access", chain.request().header("Authorization"))
                    val retrySocket = requireNotNull(chain.connection()).socket()
                    // A network interceptor runs after connect. Only a genuinely new TLS socket
                    // on this rejected replay may reach the peer and close without HTTP bytes.
                    if (retrySocket !== firstSocket)
                        check(emptyClose.compareAndSet(null, peer.expectOneCloseBeforeHttp(retrySocket)))
                }
                val response = chain.proceed(chain.request())
                if (response.code == 401) {
                    val group = requireNotNull(chain.request().tag(MaterialCallCancellation::class.java))
                    if (revoke) {
                        assertSame(chain.call(), group.revoke().single())
                        assertFalse(chain.call().isCanceled())
                        check(revokedExchange.compareAndSet(null, chain.call() to requireNotNull(chain.connection()).socket()))
                    }
                    // Same authorized session; another request finished refreshing before the
                    // production authenticator sees this real 401. No refresh Call is needed.
                    runBlocking {
                        val previous = requireNotNull(tokens.syncAuthenticationSnapshot(access))
                        assertTrue(tokens.saveRefreshedSyncTokens(previous, access, "rotated-access", "rotated-refresh",
                            "member", id(1), false))
                    }
                    assertEquals(1, rotated.incrementAndGet())
                }
                response
            }.build()
            val (channel, server) = http { input, _ -> when {
                input.path.endsWith("/identity") -> json(identity())
                input.headers["authorization"] == "Bearer rotated-access" -> { headers(input, "rotated-access"); json(status()) }
                else -> { headers(input); json("{}", 401) }
            } }
            peer = server
            val result = runCatching { channel.session(access) { it.roundActive() } }
            if (revoke) {
                val error = result.exceptionOrNull()
                assertTrue(error is CancellationException && error.message == "HTTP_CALL_CANCELLED")
                emptyClose.get()?.let { withTimeout(5000) { it.await() } }
            } else assertNotNull(result.getOrThrow()?.session)
            val active = "/api/v2/timers/rounds/active"
            val expected = listOf(MaterialHttpRoute.IDENTITY_PATH, active) + if (revoke) emptyList() else listOf(active)
            assertEquals(expected, server.requests.map { it.path.substringBefore('?') })
            assertEquals(1, rotated.get())
            assertEquals(access, capture())
            assertEquals("rotated-access", tokens.authenticationSnapshot()!!.accessToken)
        }
    }

    @Test fun cancelledOwnerCannotStartAnUnclaimedPasswordCall() = runBlocking<Unit> {
        val (_, server) = http { _, _ -> error("No password request may be sent") }
        val owner = Job()
        val pending = MaterialCallCancellation(owner)
        val request = Request.Builder().url(requireNotNull(server.origin.resolve(LOGIN_PATH)))
            .post("synthetic input".toRequestBody()).build()
        val call = OkHttpClient().newCall(request)
        owner.cancel() // The caller's dispatcher has not run its cleanup yet.
        val error = withContext(Dispatchers.IO) { runCatching { pending.execute(call).use {} }.exceptionOrNull() }
        assertTrue(error is CancellationException)
        assertFalse(call.isExecuted())
        assertTrue(pending.revoke().isEmpty())
        assertTrue(server.requests.isEmpty())
    }

    @Test fun cancellingMainAndRefreshCallsClosesActualSocketsAndJoinsIo() = runBlocking<Unit> {
        for (refresh in listOf(false, true)) {
            login(); val context = capture(); val sent = CountDownLatch(1); val closed = CountDownLatch(1)
            val (http, server) = http { input, socket -> when {
                input.path.endsWith("/identity") -> json(identity())
                refresh && input.path != "/api/v2/auth/refresh" -> json("{}", 401)
                else -> {
                    if (!refresh) socket.getOutputStream().apply {
                        write("HTTP/1.1 200 Fixture\r\nContent-Type: application/json\r\nContent-Length: 1024\r\n\r\n".toByteArray()); flush()
                    }
                    sent.countDown(); assertEquals(-1, socket.getInputStream().read()); closed.countDown(); null
                }
            } }
            val task = async(Dispatchers.IO) { http.session(context) { it.roundActive() } }
            try {
                assertTrue(sent.await(5, TimeUnit.SECONDS)); withTimeout(5000) { task.cancelAndJoin() }
                assertTrue(closed.await(5, TimeUnit.SECONDS)); assertTrue(task.isCompleted)
            } finally { withContext(NonCancellable) { task.cancelAndJoin() } }
            assertEquals(if (refresh) 3 else 2, server.requests.size)
            assertEquals(context, capture()); assertEquals("synthetic-access", tokens.authenticationSnapshot()!!.accessToken)
        }
    }

    private fun roundRecords(): List<ChallengeRoundRecord> {
        val initial = initialChallengeRoundHead(id(11))
        val intent = ChallengeRestartIntent(id(11), id(30), initial.roundUuid, 0, 3)
        return listOf(ChallengeRoundRecord(initial, null, null, null),
            ChallengeRoundRecord(initial.copy(roundUuid = id(30), generation = 1), id(4), id(12), intent))
    }
    private fun roundMetadata(births: List<ChallengeBirth> = emptyList()) = ChallengeMetadata(1,
        listOf(ChallengeCheckpoint(roundRecords().last().head, roundRecords())), births)
    private fun withRoundMetadata(body: JsonObject, births: List<ChallengeBirth> = emptyList()) =
        JsonObject(body + Json.encodeToJsonElement(roundMetadata(births)).jsonObject)

    private fun roundCommands() = RoundTimerCommandBatchRequest(1, id(4),
        listOf(TimerCommandRequest(id(12), id(10), 1, "start", time, 0, activityUuid = id(11),
            timezone = "Asia/Shanghai", startPolicy = TimerStartPolicy(60, true, 60))),
        listOf(ChallengeSourceContext(id(12), roundRecords().last().head)))
    private fun roundCommandReply() = withRoundMetadata(Json.parseToJsonElement(
        """{"results":[{"command_id":"${id(12)}","session_id":"${id(10)}","status":"applied","error_code":null,"message":null,"session":${timer(maximum = 60)}}],"server_time":"$time"}"""
    ).jsonObject, listOf(ChallengeBirth("timer_session", id(10), roundRecords().last().head)))
    private fun roundStatusReply() = Json.parseToJsonElement(status(timer(maximum = 60))).jsonObject
    private fun roundBootstrapReply() = withRoundMetadata(fixture.getValue("bootstrap").jsonObject)
    private fun roundPullReply(): JsonObject {
        val record = roundRecords().last()
        val change = SyncV2Change(8, "challenge_round", id(30), "upsert", 1,
            Json.encodeToJsonElement(record).jsonObject, time, id(4))
        return withRoundMetadata(buildJsonObject {
            put("changes", Json.encodeToJsonElement(listOf(change))); put("next_cursor", 8)
            put("has_more", false); put("server_time", time)
        })
    }
    private fun normalRound(input: MaterialSocketServer.Input): MaterialSocketServer.Reply {
        headers(input)
        return when (input.path) {
            "/api/v2/system/identity" -> json(identity())
            "/api/v2/sync/rounds/push" -> json(pushReply())
            "/api/v2/sync/rounds/bootstrap" -> json(roundBootstrapReply().toString())
            "/api/v2/sync/rounds/changes" -> json(roundPullReply().toString())
            "/api/v2/timers/rounds/commands" -> json(roundCommandReply().toString())
            "/api/v2/timers/rounds/active", "/api/v2/timers/rounds/session/${id(10)}" -> json(roundStatusReply().toString())
            else -> error("Unexpected profile path ${input.path}")
        }
    }

    @Test fun sixChallengePathsUseExplicitProfileOriginalReplicaAndNeverPublishCursor() = runBlocking<Unit> {
        val context = capture(); val (http, server) = http { input, _ -> normalRound(input) }
        http.session(context) { session ->
            assertEquals("INVALID_PAYLOAD", session.roundPush(metricPush()).results.single().errorCode)
            assertEquals(1, session.roundBootstrap().oneTimeCheckpoints.single().state.version)
            assertEquals("challenge_round", session.roundPull(7, 1000).changes.single().entityType)
            assertEquals(60, session.roundCommands(roundCommands()).results.single().session!!.maxDurationSeconds)
            assertEquals(id(30), session.roundActive().births.single().head.roundUuid)
            assertEquals(id(10), session.roundStatus(id(10)).session!!.sessionId)
        }
        assertEquals(7, server.requests.size)
        val private = server.requests.filterNot { it.path.endsWith("/identity") }
        assertEquals(6, private.map { it.path }.distinct().size)
        private.filter { it.method == "GET" }.forEach { input ->
            val url = server.origin.resolve(input.target)!!
            assertEquals(listOf("1"), url.queryParameterValues("challenge_contract"))
            assertEquals(listOf(id(4)), url.queryParameterValues("device_id"))
        }
        private.filter { it.method == "POST" }.forEach { assertEquals(1, parsed(it).getValue("challenge_contract").jsonPrimitive.int) }
        assertEquals(context, capture()); assertEquals(0L, tokens.syncCursor.first())
    }

    @Test fun challengeLostResponsesReplayOriginalEnvelopeBytesAndContextWithoutChangingIds() = runBlocking<Unit> {
        val context = capture(); var drop = true
        val (http, server) = http { input, _ ->
            headers(input)
            if (!input.path.endsWith("/identity") && drop) null else normalRound(input)
        }
        val operation = originalPushBytes().toString(Charsets.UTF_8).replace(
            """"head":null""", """"head":null,"legacy_initial":false,"affected_heads":[]"""
        ).toByteArray()
        val command = encodeSyncRequest(RoundTimerCommandBatchRequest.serializer(), roundCommands())
            .toString(Charsets.UTF_8).replaceFirst("{", "{\n  ").toByteArray()
        for ((body, timer) in listOf(operation to false, command to true)) {
            val before = body.copyOf(); drop = true
            assertTrue(rejected { http.session(context) { if (timer) it.roundCommandsFrozen(body) else it.roundPushFrozen(body) } } is IOException)
            drop = false
            http.session(context) { if (timer) it.roundCommandsFrozen(body) else it.roundPushFrozen(body) }
            val sent = server.requests.filter { it.path.endsWith(if (timer) "/commands" else "/push") }
            assertEquals(2, sent.size); sent.forEach { assertArrayEquals(before, it.body) }
            assertArrayEquals(before, body); assertEquals(context, capture()); assertEquals(0L, tokens.syncCursor.first())
        }
        assertEquals("1.2300e-2", parsed(server.requests.first { it.path.endsWith("/push") }).getValue("operations")
            .jsonArray.single().jsonObject.getValue("payload").jsonObject.getValue("decimal").jsonPrimitive.content)
    }

    @Test fun invalidChallengeRequestsFailBeforePrivateTrafficAndDoNotTouchFrozenBytes() = runBlocking<Unit> {
        val context = capture(); val (http, server) = http { input, _ ->
            assertTrue(input.path.endsWith("/identity")); headers(input); json(identity())
        }
        val push = encodeSyncRequest(RoundSyncPushRequest.serializer(), metricPush()).toString(Charsets.UTF_8)
        val command = encodeSyncRequest(RoundTimerCommandBatchRequest.serializer(), roundCommands()).toString(Charsets.UTF_8)
        for ((raw, timer) in listOf(push to false, command to true)) {
            val bad = listOf(raw.replace("\"challenge_contract\":1", "\"challenge_contract\":\"1\""),
                raw.replace("\"challenge_contract\":1", "\"challenge_contract\":1.0"),
                raw.replaceFirst("{", "{\"challenge_contract\":1,"), raw.replace(id(4), id(40)),
                raw.replace("\"contexts\":", "\"unknown\":"),
                raw.replace("\"source_uuid\":\"${if (timer) id(12) else id(20)}\"", "\"source_uuid\":\"${id(40)}\""))
            bad.forEach { text ->
                val bytes = text.toByteArray(); val before = bytes.copyOf()
                assertTrue(rejected { http.session(context) { if (timer) it.roundCommandsFrozen(bytes) else it.roundPushFrozen(bytes) } }
                    is IllegalArgumentException)
                assertArrayEquals(before, bytes); assertEquals(context, capture())
            }
        }
        assertEquals(12, server.requests.size); assertEquals(0L, tokens.syncCursor.first())
    }

    @Test fun challengeResponsesRejectMissingBrokenOrCoercedProofAndNeverFallBackToOldRoutes() = runBlocking<Unit> {
        val context = capture(); var response = roundStatusReply()
        val (http, server) = http { input, _ ->
            headers(input)
            if (input.path.endsWith("/identity")) json(identity()) else {
                assertEquals("/api/v2/timers/rounds/active", input.path); json(response.toString())
            }
        }
        val correct = roundStatusReply()
        val bad = listOf(JsonObject(correct - "challenge_contract"), JsonObject(correct + ("challenge_contract" to JsonPrimitive("1"))),
            JsonObject(correct - "checkpoints"), JsonObject(correct + ("births" to JsonArray(emptyList()))),
            JsonObject(correct + ("checkpoints" to JsonArray(emptyList()))),
            JsonObject(correct + ("births" to JsonArray(correct.getValue("births").jsonArray + correct.getValue("births").jsonArray))),
            JsonObject(correct + ("checkpoints" to JsonArray(listOf(buildJsonObject {
                put("head", Json.encodeToJsonElement(roundRecords().last().head))
                put("records", Json.encodeToJsonElement(listOf(roundRecords().last())))
            })))), JsonObject(correct + ("extra" to JsonPrimitive(true))))
        for (body in bad) {
            response = body; assertTrue(rejected { http.session(context) { it.roundActive() } } is NextSyncReplyInvalid)
            assertEquals(context, capture()); assertEquals(0L, tokens.syncCursor.first())
        }
        assertEquals(bad.size * 2, server.requests.size)
    }

    @Test fun challengeMetadataCannotChangeTheOriginalAcceptedTimerBirthOrCommandIdentity() = runBlocking<Unit> {
        val context = capture(); var response = roundCommandReply()
        val (http, _) = http { input, _ ->
            headers(input)
            if (input.path.endsWith("/identity")) json(identity()) else json(response.toString())
        }
        val body = roundCommands()
        val before = response
        val raw = before.getValue("births").jsonArray.single().jsonObject
        response = JsonObject(before + ("births" to JsonArray(listOf(JsonObject(raw +
            ("head" to Json.encodeToJsonElement(roundRecords().first().head)))))))
        assertTrue(rejected { http.session(context) { it.roundCommands(body) } } is NextSyncReplyInvalid)
        response = Json.parseToJsonElement(before.toString().replace(id(12), id(40))).jsonObject
        assertTrue(rejected { http.session(context) { it.roundCommands(body) } } is NextSyncReplyInvalid)
        assertEquals(context, capture()); assertEquals(0L, tokens.syncCursor.first())
    }

    @Test fun challengeProfileUnsupportedServerAndWrongReplicaSendZeroPersonalRequests() = runBlocking<Unit> {
        val context = capture(); var reply = identity(4)
        val (http, server) = http { input, _ ->
            assertTrue(input.path.endsWith("/identity")); headers(input); json(reply)
        }
        assertNull(http.session(context) { it.roundPush(metricPush()) })
        reply = identity().replace(id(3), id(40))
        val failure = rejected { http.session(context) { it.roundCommands(roundCommands()) } }
        assertEquals("SYNC_EPOCH_MISMATCH", (failure as NextSyncHttpFailure).code)
        assertEquals(2, server.requests.size); assertEquals(context, capture()); assertEquals(0L, tokens.syncCursor.first())
    }

    @Test fun challengeCancellationClosesAndJoinsTheActualSocketWithoutMovingState() = runBlocking<Unit> {
        val context = capture(); val sent = CountDownLatch(1); val closed = CountDownLatch(1)
        val (http, _) = http { input, socket ->
            headers(input)
            if (input.path.endsWith("/identity")) json(identity()) else {
                assertEquals("/api/v2/timers/rounds/active", input.path)
                socket.getOutputStream().apply {
                    write("HTTP/1.1 200 Fixture\r\nContent-Type: application/json\r\nContent-Length: 1024\r\n\r\n".toByteArray()); flush()
                }
                sent.countDown(); assertEquals(-1, socket.getInputStream().read()); closed.countDown(); null
            }
        }
        val task = async(Dispatchers.IO) { http.session(context) { it.roundActive() } }
        try {
            assertTrue(sent.await(5, TimeUnit.SECONDS)); withTimeout(5000) { task.cancelAndJoin() }
            assertTrue(closed.await(5, TimeUnit.SECONDS)); assertTrue(task.isCompleted)
        } finally { withContext(NonCancellable) { task.cancelAndJoin() } }
        assertEquals(context, capture()); assertEquals(0L, tokens.syncCursor.first())
    }
}
