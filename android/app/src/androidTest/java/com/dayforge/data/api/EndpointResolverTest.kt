package com.dayforge.data.api

import android.content.Context
import android.net.Network
import android.os.Looper
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.dayforge.data.api.dto.FIRST_RELEASE_CAPABILITY
import com.dayforge.data.api.dto.LoginRequest
import com.dayforge.data.appearance.MaterialSocketServer
import com.dayforge.data.local.PendingDeviceRegistration
import com.dayforge.data.local.PreferencesManager
import com.dayforge.data.local.TokenManager
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class EndpointResolverTest {
    private val storeJob = SupervisorJob()
    private lateinit var file: File
    private lateinit var preferences: PreferencesManager
    private lateinit var tokens: TokenManager
    private val selected = SelectedNetworkTransport()
    private val networks = mockk<NetworkMonitor>()
    private lateinit var resolver: EndpointResolver
    private val probes = AtomicInteger()

    @Before
    fun setup() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        file = File(context.cacheDir, "endpoint-resolver-${UUID.randomUUID()}.preferences_pb")
        val store = PreferenceDataStoreFactory.create(scope = CoroutineScope(storeJob + Dispatchers.IO), produceFile = { file })
        preferences = PreferencesManager(store)
        tokens = TokenManager(store)
        coEvery { networks.localNetworks() } returns emptyList()
        every { networks.state } returns MutableStateFlow(NetworkMonitor.Snapshot())
        resolver = EndpointResolver(networks, preferences, tokens, Json, selected)
    }

    @After
    fun tearDown() {
        runBlocking { storeJob.cancelAndJoin() }
        assertTrue(file.delete() || !file.exists())
    }

    private fun peer(
        account: String = USER,
        username: String = "member",
        firstIdentityClosed: CountDownLatch? = null,
        identityAt: (Int) -> String = { identity() }
    ) = MaterialSocketServer(tls = true) { request, socket ->
        val body = when (request.path) {
            MaterialHttpRoute.IDENTITY_PATH -> identityAt(probes.incrementAndGet())
            "/health" -> """{"status":"ok"}"""
            LOGIN_PATH -> """{"access_token":"access","refresh_token":"refresh","token_type":"bearer","user_id":"$account","username":"$username","is_admin":false}"""
            else -> error("Unexpected path ${request.path}")
        }
        val bytes = body.toByteArray()
        if (firstIdentityClosed != null && request.path == MaterialHttpRoute.IDENTITY_PATH && probes.get() == 1) {
            // The real service keeps HTTP/1.1 connections open. This first client owns
            // only the identity probe and must close it before returning from discovery.
            socket.soTimeout = 15_000
            val output = socket.getOutputStream()
            output.write(("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\n" +
                "Content-Length: ${bytes.size}\r\nConnection: keep-alive\r\n\r\n").toByteArray(Charsets.US_ASCII))
            output.write(bytes)
            output.flush()
            check(socket.getInputStream().read() == -1) { "Identity probe connection was reused" }
            firstIdentityClosed.countDown()
            null
        } else {
            MaterialSocketServer.Reply(bytes)
        }
    }

    @Test
    fun firstLoginFromMainClosesPooledTlsProbeAndVerifiesThePasswordExchange() = runBlocking {
        val closed = CountDownLatch(1)
        peer(firstIdentityClosed = closed).use { server ->
            val settings = TrustedServer.from(server.origin.toString(), null, SERVER)
            val login = try {
                withContext(Dispatchers.Main.immediate) {
                    assertSame(Looper.getMainLooper(), Looper.myLooper())
                    resolver.loginAtVerifiedOrigin(settings, "member", "fixture-password")
                }
            } catch (error: Exception) {
                throw AssertionError("Main-thread login stopped after ${server.requests.map { it.path }}", error)
            }
            assertTrue("Identity probe TLS connection stayed open", closed.await(15, TimeUnit.SECONDS))
            assertEquals(server.origin, login.endpoint.route.origin)
            assertEquals(SERVER, login.endpoint.identity.serverInstanceId)
            assertEquals(EPOCH, login.endpoint.identity.syncEpoch)
            assertEquals(USER, login.response.userId)
            val identity = MaterialHttpRoute.IDENTITY_PATH
            assertEquals(listOf("GET" to identity, "GET" to "/health", "GET" to identity,
                "POST" to LOGIN_PATH, "GET" to identity), server.requests.map { it.method to it.path })
            assertTrue(server.requests.all { "authorization" !in it.headers })
            assertTrue(server.requests.filter { it.method == "GET" }.all { it.body.isEmpty() })
            val password = server.requests.single { it.method == "POST" }
            assertEquals(LoginRequest("member", "fixture-password"), Json.decodeFromString<LoginRequest>(password.body.decodeToString()))
            assertNull(preferences.trustedServer.first())
            assertNull(preferences.activeServerUrl.first())
        }
    }

    @Test
    fun onlyVerifiedOriginReceivesOnePasswordAndPublicationRequiresSeparateAction() = runBlocking {
        peer { identity(server = USER) }.use { wrong ->
            peer().use { right ->
                coEvery { networks.localNetworks() } returns listOf(route())
                val settings = TrustedServer.from(wrong.origin.toString(), right.origin.toString(), SERVER)
                val result = resolver.loginAtVerifiedOrigin(settings, "member", "example-test-password")
                assertEquals(USER, result.response.userId)
                assertNull(preferences.trustedServer.first())
                assertNull(preferences.activeServerUrl.first())
                assertTrue(wrong.requests.isNotEmpty())
                assertTrue(wrong.requests.all { it.path == MaterialHttpRoute.IDENTITY_PATH && it.body.isEmpty() })
                val received = right.requests.single { it.method == "POST" }
                assertEquals(LOGIN_PATH, received.path)
                assertTrue(received.body.toString(Charsets.UTF_8).contains("example-test-password"))
                assertTrue((wrong.requests + right.requests).all { "authorization" !in it.headers })
                resolver.publishLoginOrigin(result)
                assertEquals(right.origin.toString(), preferences.activeServerUrl.first())
                assertEquals(settings, preferences.trustedServer.first())
            }
        }
    }

    @Test fun malformedPreferredPublicIdentityAllowsOnlyTheVerifiedSecondOriginToReceiveThePassword() = runBlocking {
        val malformed = AtomicReference<String>()
        coEvery { networks.localNetworks() } returns listOf(route())
        peer { requireNotNull(malformed.get()) }.use { preferred ->
            peer().use { alternate ->
                val settings = TrustedServer.from(preferred.origin.toString(), alternate.origin.toString(), SERVER)
                for (bad in listOf(identity(server = "invalid"), identity(epoch = "invalid"), identity(version = 0),
                    identity(capability = " "), identity().replace("2026-12-06T00:00:00Z", "not-a-date"),
                    identity().replace("[\"$FIRST_RELEASE_CAPABILITY\"]", "[\"$FIRST_RELEASE_CAPABILITY\",\"$FIRST_RELEASE_CAPABILITY\"]"),
                    identity().replace("\"protocol_version\":5", "\"protocol_version\":\"5\""))) {
                    malformed.set(bad)
                    val preferredCalls = preferred.requests.size
                    val alternateCalls = alternate.requests.size
                    val login = resolver.loginAtVerifiedOrigin(settings, "member", "fixture-password")
                    assertEquals(alternate.origin, login.endpoint.route.origin)
                    assertEquals(USER, login.response.userId)
                    val invalidProbe = preferred.requests.drop(preferredCalls).single()
                    assertEquals(MaterialHttpRoute.IDENTITY_PATH, invalidProbe.path)
                    assertEquals("GET", invalidProbe.method)
                    assertTrue(invalidProbe.body.isEmpty())
                    assertNull(invalidProbe.headers["authorization"])
                    val traffic = alternate.requests.drop(alternateCalls)
                    assertEquals(listOf(MaterialHttpRoute.IDENTITY_PATH, "/health", MaterialHttpRoute.IDENTITY_PATH,
                        LOGIN_PATH, MaterialHttpRoute.IDENTITY_PATH), traffic.map { it.path })
                    val post = traffic.single { it.method == "POST" }
                    assertEquals(LoginRequest("member", "fixture-password"),
                        Json.decodeFromString<LoginRequest>(post.body.toString(Charsets.UTF_8)))
                    assertTrue(traffic.all { "authorization" !in it.headers })
                    assertNull(preferences.trustedServer.first())
                    assertNull(preferences.activeServerUrl.first())
                }
            }
        }
    }

    private suspend fun unresolvedRegistration(settings: TrustedServer, origin: okhttp3.HttpUrl): PendingDeviceRegistration {
        preferences.bindTrustedServer(settings, origin)
        tokens.saveLoginSession("existing", "refresh", "member", USER, false)
        val witness = PendingDeviceRegistration(USER, tokens.getOrCreateInstallationId(), SERVER, EPOCH, origin.toString())
        // Mutable display metadata has no authority to redirect a login. Only the authenticated name is recorded.
        tokens.saveUserEmail("other display name")
        tokens.recordPendingRegistration(requireNotNull(tokens.localCoreWriteAccess()), witness)
        tokens.clearAuthenticationTokens()
        assertNull(tokens.userEmail.first())
        assertNull(tokens.syncDeviceId.first())
        assertNull(tokens.syncEpoch.first())
        return witness
    }

    @Test fun unresolvedRegistrationAfterLogoutPinsTheOriginalPasswordButKeepsAnIndependentAccountUsable() = runBlocking {
        peer().use { original ->
            val child = "00000000-0000-4000-8000-000000000008"
            peer(account = child, username = "child").use { alternate ->
                val both = TrustedServer(SERVER, alternate.origin, original.origin)
                val alternateOnly = TrustedServer(SERVER, alternate.origin, null)
                val witness = unresolvedRegistration(both, original.origin)
                coEvery { networks.localNetworks() } returns listOf(route())
                assertTrue(runCatching { resolver.loginAtVerifiedOrigin(alternateOnly, "member", "member-password") }.isFailure)
                assertTrue(original.requests.isEmpty())
                assertTrue(alternate.requests.isEmpty())

                assertEquals(USER, resolver.loginAtVerifiedOrigin(both, "member", "member-password").response.userId)
                assertEquals(1, original.requests.count { it.method == "POST" })
                assertTrue(alternate.requests.isEmpty())

                val childLogin = resolver.loginAtVerifiedOrigin(both, "child", "child-password")
                assertEquals(child, childLogin.response.userId)
                val childPost = alternate.requests.single { it.method == "POST" }
                assertTrue(childPost.body.decodeToString().contains("child-password"))
                assertFalse(childPost.body.decodeToString().contains("member-password"))
                resolver.publishLoginOrigin(childLogin)
                val actor = childLogin.response
                tokens.saveLoginSession(actor.accessToken, actor.refreshToken, actor.username, actor.userId, actor.isAdmin)
                val childWitness = witness.copy(accountId = child, origin = alternate.origin.toString())
                val childCore = requireNotNull(tokens.localCoreWriteAccess())
                tokens.recordPendingRegistration(childCore, childWitness)
                assertEquals(witness, tokens.loginRouteConstraints("member").pending)
                assertEquals(childWitness, tokens.loginRouteConstraints("child").pending)
                tokens.saveNextRegistration(childCore, null, witness.installationId, SERVER, EPOCH,
                    "00000000-0000-4000-8000-000000000009", setOf("sync.read"), false, 1, childWitness)
                assertNull(tokens.pendingRegistration(child))
                assertNull(tokens.loginRouteConstraints("child").pending)
                assertEquals(witness, tokens.pendingRegistration(USER))
                assertEquals(witness, tokens.loginRouteConstraints("member").pending)
            }
        }
    }

    @Test fun unresolvedRegistrationRejectsChangedEpochBeforePasswordAndDoesNotFailOver() = runBlocking {
        peer { identity(epoch = USER) }.use { replaced ->
            peer().use { other ->
                val both = TrustedServer(SERVER, replaced.origin, other.origin)
                val witness = unresolvedRegistration(both, replaced.origin)
                assertTrue(runCatching { resolver.loginAtVerifiedOrigin(both, "member", "member-password") }.isFailure)
                assertTrue(replaced.requests.isNotEmpty())
                assertTrue(replaced.requests.all { it.path == MaterialHttpRoute.IDENTITY_PATH && it.body.isEmpty() })
                assertEquals(0, replaced.requests.count { it.method == "POST" })
                assertTrue(other.requests.isEmpty())
                assertEquals(witness, tokens.pendingRegistration(USER))
            }
        }
    }

    @Test fun registrationBecomingUncertainDuringThePublicProbeStopsThePasswordExchange() = runBlocking {
        peer().use { original ->
            tokens.saveLoginSession("existing", "refresh", "member", USER, false)
            val witness = PendingDeviceRegistration(USER, tokens.getOrCreateInstallationId(), SERVER, EPOCH, original.origin.toString())
            val core = requireNotNull(tokens.localCoreWriteAccess())
            peer { call ->
                if (call == 2) runBlocking { tokens.recordPendingRegistration(core, witness) }
                identity()
            }.use { firstCandidate ->
                val settings = TrustedServer(SERVER, firstCandidate.origin, original.origin)
                preferences.bindTrustedServer(settings, original.origin)
                coEvery { networks.localNetworks() } returns listOf(route())
                assertTrue(runCatching { resolver.loginAtVerifiedOrigin(settings, "member", "member-password") }.isFailure)
                assertTrue(firstCandidate.requests.any { it.path == "/health" })
                assertEquals(0, firstCandidate.requests.count { it.method == "POST" })
                assertTrue(original.requests.isEmpty())
                assertEquals(witness, tokens.pendingRegistration(USER))
            }
        }
    }

    @Test
    fun versionCapabilityAndInstanceMustAllMatchBeforePassword() = runBlocking {
        for (answer in listOf(identity(version = 4), identity(capability = "rounds"), identity(server = USER))) {
            peer { answer }.use { server ->
                val settings = TrustedServer.from(server.origin.toString(), null, SERVER)
                assertTrue(runCatching { resolver.loginAtVerifiedOrigin(settings, "member", "pw") }
                    .exceptionOrNull() is EndpointIdentityMismatchException)
                assertTrue(server.requests.all { it.path == MaterialHttpRoute.IDENTITY_PATH })
                assertNull(preferences.trustedServer.first())
            }
        }
    }

    @Test
    fun changedEpochBetweenDiscoveryAndLoginNeverReceivesPassword() = runBlocking {
        peer { call -> if (call == 1) identity() else identity(epoch = USER) }.use { server ->
            val settings = TrustedServer.from(server.origin.toString(), null, SERVER)
            assertTrue(runCatching { resolver.loginAtVerifiedOrigin(settings, "member", "pw") }.isFailure)
            assertEquals(listOf(MaterialHttpRoute.IDENTITY_PATH, "/health", MaterialHttpRoute.IDENTITY_PATH),
                server.requests.map { it.path })
            assertNull(preferences.trustedServer.first())
        }
    }

    @Test
    fun serverReplacedDuringThePasswordResponseOrWhileAwaitingConsentCannotPublish() = runBlocking {
        peer { call -> if (call <= 2) identity() else identity(epoch = USER) }.use { server ->
            val settings = TrustedServer.from(server.origin.toString(), null, SERVER)
            assertTrue(runCatching { resolver.loginAtVerifiedOrigin(settings, "member", "pw") }.isFailure)
            assertEquals(1, server.requests.count { it.method == "POST" })
            assertNull(preferences.trustedServer.first())
        }
        probes.set(0)
        peer { call -> if (call <= 3) identity() else identity(epoch = USER) }.use { server ->
            val settings = TrustedServer.from(server.origin.toString(), null, SERVER)
            val login = resolver.loginAtVerifiedOrigin(settings, "member", "pw")
            assertTrue(runCatching { resolver.revalidateLoginOrigin(login) }.isFailure)
            assertEquals(1, server.requests.count { it.method == "POST" })
            assertNull(preferences.trustedServer.first())
        }
    }

    @Test
    fun establishedInstanceCannotBeReplacedAndAnEpochChangeDoesNotPublishARoute() = runBlocking {
        peer().use { original ->
            peer { identity(epoch = USER) }.use { replacement ->
                val settings = TrustedServer.from(replacement.origin.toString(), original.origin.toString(), SERVER)
                preferences.bindTrustedServer(settings, original.origin)
                tokens.saveServerIdentity(SERVER, EPOCH)
                coEvery { networks.localNetworks() } returns listOf(route())
                assertEquals(USER, resolver.resolve()?.syncEpoch)
                assertNull(selected.currentNetwork())
                assertEquals(original.origin.toString(), preferences.activeServerUrl.first())
                assertEquals(replacement.origin, resolver.resolveReplicaRecovery(SERVER, USER).route.origin)
                assertTrue(runCatching { resolver.resolveReplicaRecovery(USER, USER) }.isFailure)
                val count = replacement.requests.size
                assertTrue(runCatching {
                    resolver.loginAtVerifiedOrigin(TrustedServer.from(replacement.origin.toString(), null, USER), "u", "p")
                }.isFailure)
                assertEquals(count, replacement.requests.size)
            }
        }
    }

    @Test fun registeredDeviceMayPublishACorrectedOriginAfterFreshLoginToItsOwnInstanceAndEpoch() = runBlocking {
        peer().use { previous -> peer().use { corrected ->
            val original = TrustedServer.from(previous.origin.toString(), null, SERVER)
            preferences.bindTrustedServer(original, previous.origin)
            tokens.saveLoginSession("old-access", "old-refresh", "member", USER, false)
            tokens.getOrCreateInstallationId()
            tokens.saveServerIdentity(SERVER, EPOCH)
            tokens.saveDeviceRegistration("00000000-0000-4000-8000-000000000004", setOf("sync.read"), false, 1)
            val authority = requireNotNull(tokens.localSyncAccess())
            val target = TrustedServer.from(corrected.origin.toString(), null, SERVER)
            val login = resolver.loginAtVerifiedOrigin(target, "member", "fixture-password")
            assertEquals(original, preferences.trustedServer.first())
            assertEquals(previous.origin, preferences.trustedActiveOrigin(SERVER))
            assertTrue(previous.requests.isEmpty())
            assertEquals(listOf(MaterialHttpRoute.IDENTITY_PATH, "/health", MaterialHttpRoute.IDENTITY_PATH, LOGIN_PATH,
                MaterialHttpRoute.IDENTITY_PATH), corrected.requests.map { it.path })
            assertEquals(LoginRequest("member", "fixture-password"),
                Json.decodeFromString<LoginRequest>(corrected.requests.single { it.method == "POST" }.body.toString(Charsets.UTF_8)))
            resolver.publishLoginOrigin(login)
            assertEquals(target, preferences.trustedServer.first())
            assertEquals(corrected.origin, preferences.trustedActiveOrigin(SERVER))
            assertEquals(authority, tokens.localSyncAccess())
            assertTrue(previous.requests.isEmpty())
        } }
    }

    @Test
    fun changedEpochCannotReceiveAnOrdinaryReloginPassword() = runBlocking {
        peer { identity(epoch = USER) }.use { server ->
            val settings = TrustedServer.from(server.origin.toString(), null, SERVER)
            preferences.bindTrustedServer(settings, server.origin)
            tokens.saveServerIdentity(SERVER, EPOCH)
            assertTrue(runCatching { resolver.loginAtVerifiedOrigin(settings, "member", "pw") }.isFailure)
            assertTrue(server.requests.isNotEmpty())
            assertTrue(server.requests.all { it.path == MaterialHttpRoute.IDENTITY_PATH && it.headers["authorization"] == null })
        }
    }

    @Test
    fun registrationRetriesOnlyTheOriginalApprovedOriginAndEpoch() = runBlocking {
        peer { identity(epoch = USER) }.use { original ->
            peer().use { other ->
                val settings = TrustedServer.from(original.origin.toString(), other.origin.toString(), SERVER)
                preferences.bindTrustedServer(settings, other.origin)
                assertTrue(runCatching { resolver.resolveRegistrationOrigin(SERVER, EPOCH, original.origin.toString()) }.isFailure)
                assertTrue(other.requests.isEmpty())
                assertEquals(other.origin, preferences.trustedActiveOrigin(SERVER))
                assertEquals(USER, resolver.resolveRegistrationOrigin(SERVER, USER, original.origin.toString()).syncEpoch)
                assertEquals(original.origin, preferences.trustedActiveOrigin(SERVER))
                assertTrue(other.requests.isEmpty())
            }
        }
    }

    @Test
    fun failedWifiCanUseEthernetButCancellationCannotPublishAnyAlternative() = runBlocking {
        peer().use { server ->
            val settings = TrustedServer.from(server.origin.toString(), null, SERVER)
            preferences.bindTrustedServer(settings, server.origin)
            val broken = mockk<Network>()
            every { broken.socketFactory } throws IOException("network disappeared")
            val ethernet = route()
            coEvery { networks.localNetworks() } returns listOf(broken, ethernet)
            assertEquals(SERVER, resolver.resolve()?.serverInstanceId)
            assertEquals(ethernet, selected.currentNetwork())
            selected.select(null)
            val cancelled = mockk<Network>()
            every { cancelled.socketFactory } throws CancellationException()
            coEvery { networks.localNetworks() } returns listOf(cancelled, ethernet)
            val before = server.requests.size
            assertTrue(runCatching { resolver.resolve() }.exceptionOrNull() is CancellationException)
            assertEquals(before, server.requests.size)
            assertNull(selected.currentNetwork())
        }
    }

    @Test
    fun unapprovedLegacyUrlOrCleartextNeverDiscoversOrPublishes() = runBlocking {
        preferences.setServerUrl("http://127.0.0.1:8080")
        assertTrue(runCatching { resolver.resolve() }.isFailure)
        coVerify(exactly = 0) { networks.localNetworks() }
        for (origin in listOf("http://127.0.0.1", "https://user@official.test", "https://official.test/path",
                "https://official.test/path/..", "https://official.test/?q=1", "https://official.test/#frag")) {
            assertTrue(origin, runCatching { TrustedServer.from(origin, null, SERVER) }.isFailure)
        }
        assertNull(preferences.trustedServer.first())
        assertNull(preferences.activeServerUrl.first())
    }

    private fun route(): Network = mockk<Network>().also { network ->
        every { network.socketFactory } returns javax.net.SocketFactory.getDefault()
        every { network.getAllByName(any()) } answers { InetAddress.getAllByName(firstArg()) }
    }

    private companion object {
        const val SERVER = "00000000-0000-4000-8000-000000000001"
        const val EPOCH = "00000000-0000-4000-8000-000000000002"
        const val USER = "00000000-0000-4000-8000-000000000003"

        fun identity(server: String = SERVER, epoch: String = EPOCH, version: Int = 5, capability: String = FIRST_RELEASE_CAPABILITY) =
            """{"server_instance_id":"$server","sync_epoch":"$epoch","protocol_version":$version,"capabilities":["$capability"],"server_time":"2026-12-06T00:00:00Z"}"""
    }
}
