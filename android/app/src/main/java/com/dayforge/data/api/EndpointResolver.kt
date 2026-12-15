package com.dayforge.data.api

import android.net.Network
import com.dayforge.data.api.dto.FIRST_RELEASE_CAPABILITY
import com.dayforge.data.api.dto.ServerIdentityResponse
import com.dayforge.data.local.PreferencesManager
import com.dayforge.data.local.TokenManager
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.Json
import okhttp3.HttpUrl
import okhttp3.OkHttpClient

/** The submitted origins and independently supplied UUID must agree before credentials are sent. */
@Singleton
class EndpointResolver internal constructor(
    private val networks: NetworkMonitor,
    private val preferences: PreferencesManager,
    private val tokens: TokenManager,
    private val json: Json,
    private val selectedTransport: SelectedNetworkTransport,
    private val client: OkHttpClient
) {
    @Inject constructor(networks: NetworkMonitor, preferences: PreferencesManager, tokens: TokenManager,
        json: Json, selectedTransport: SelectedNetworkTransport) :
        this(networks, preferences, tokens, json, selectedTransport, OkHttpClient())

    internal suspend fun loginAtVerifiedOrigin(settings: TrustedServer, username: String, password: String): VerifiedLogin {
        val pinned = preferences.trustedServer.first()
        val constraints = tokens.loginRouteConstraints(username)
        val pending = constraints.pending
        val recorded = constraints.recordedServer
        if (pinned == null && (recorded != null || pending != null)) throw IllegalStateException("FORMAL_LOCAL_DATA_REQUIRES_ISOLATION")
        if ((pinned != null && pinned.serverId != settings.serverId) || (recorded != null && recorded != settings.serverId))
            throw EndpointIdentityMismatchException("SERVER_IDENTITY_MISMATCH")
        // A previously established replica that advertises a new epoch can only use explicit recovery.
        val allowed = if (pending == null) settings else {
            check(pending.serverInstanceId == settings.serverId &&
                (constraints.recordedEpoch == null || constraints.recordedEpoch == pending.syncEpoch) &&
                listOfNotNull(pinned?.local, pinned?.remote).any { it.toString() == pending.origin }) { "SYNC_REGISTRATION_TARGET_CHANGED" }
            exactOrigin(settings, pending.origin)
        }
        val endpoint = find(allowed, pending?.syncEpoch ?: constraints.recordedEpoch)
        // The actual password exchange uses the frozen origin and Network. A later default-route or
        // DataStore change cannot retarget it. A login failure is returned without trying other origins.
        val response = ReplicaRecoveryHttp(client, endpoint.route).use { http ->
            http.requireHealthy()
            val current = http.identity()
            check(current.matchesFirstRelease(settings.serverId, endpoint.identity.syncEpoch)) { "FORMAL_SERVER_CHANGED" }
            check(preferences.trustedServer.first() == pinned && tokens.loginRouteConstraints(username) == constraints) {
                "FORMAL_SERVER_CONFIGURATION_CHANGED"
            }
            val result = http.login(username, password, json)
            check(result.username == username && (pending == null || result.userId == pending.accountId)) { "FORMAL_LOGIN_ACCOUNT_CHANGED" }
            check(http.identity().matchesFirstRelease(settings.serverId, endpoint.identity.syncEpoch) &&
                tokens.loginRouteConstraints(username) == constraints && preferences.trustedServer.first() == pinned) { "FORMAL_SERVER_CHANGED" }
            result
        }
        return VerifiedLogin(settings, endpoint, response)
    }

    /** Explicit confirmation may arrive well after the password response. Recheck the same route. */
    internal suspend fun revalidateLoginOrigin(login: VerifiedLogin) {
        val current = ReplicaRecoveryHttp(client, login.endpoint.route).use { it.identity() }
        check(current.matchesFirstRelease(login.settings.serverId, login.endpoint.identity.syncEpoch)) { "FORMAL_SERVER_CHANGED" }
    }

    internal suspend fun publishLoginOrigin(login: VerifiedLogin) {
        preferences.bindTrustedServer(login.settings, login.endpoint.route.origin)
        login.endpoint.route.select(selectedTransport)
    }

    suspend fun resolve(): ServerIdentityResponse? {
        val settings = preferences.trustedServer.first() ?: throw IOException("FORMAL_SERVER_CONFIGURATION_REQUIRED")
        val known = tokens.serverInstanceId.first()
        if (known != null && known != settings.serverId) throw EndpointIdentityMismatchException("SERVER_IDENTITY_MISMATCH")
        val endpoint = find(settings)
        // A changed epoch must be presented to the existing recovery coordinator. It does not grant
        // authority to publish a new writable route.
        val epoch = tokens.syncEpoch.first()
        if (epoch == null || epoch == endpoint.identity.syncEpoch) {
            preferences.selectTrustedServer(settings, endpoint.route.origin)
            endpoint.route.select(selectedTransport)
        }
        return endpoint.identity
    }

    /** A user's registration choice may retry the same HTTPS origin on another available network. */
    internal suspend fun resolveRegistrationOrigin(expectedInstance: String, epoch: String, origin: String): ServerIdentityResponse {
        val settings = preferences.trustedServer.first() ?: throw IOException("FORMAL_SERVER_CONFIGURATION_REQUIRED")
        if (settings.serverId != expectedInstance) throw EndpointIdentityMismatchException("SERVER_IDENTITY_MISMATCH")
        val exact = exactOrigin(settings, origin)
        val endpoint = find(exact, epoch, mismatchMessage = "SYNC_REGISTRATION_TARGET_CHANGED")
        preferences.selectTrustedServer(settings, endpoint.route.origin)
        endpoint.route.select(selectedTransport)
        return endpoint.identity
    }

    private fun exactOrigin(settings: TrustedServer, origin: String) = when (origin) {
        settings.local?.toString() -> settings.copy(remote = null)
        settings.remote?.toString() -> settings.copy(local = null)
        else -> throw EndpointIdentityMismatchException("FORMAL_SERVER_CONFIGURATION_CHANGED")
    }

    internal suspend fun resolveReplicaRecovery(expectedServer: String, expectedEpoch: String?): ReplicaRecoveryEndpoint {
        val settings = preferences.trustedServer.first() ?: throw IOException("FORMAL_SERVER_CONFIGURATION_REQUIRED")
        if (settings.serverId != expectedServer) throw EndpointIdentityMismatchException("SYNC_RECOVERY_ENDPOINT_MISMATCH")
        return find(settings, expectedEpoch)
    }

    private suspend fun find(settings: TrustedServer, expectedEpoch: String? = null,
        mismatchMessage: String = "SYNC_RECOVERY_ENDPOINT_MISMATCH"): ReplicaRecoveryEndpoint {
        val candidates = buildList<Pair<HttpUrl, Network?>> {
            settings.local?.let { origin -> networks.localNetworks().forEach { add(origin to it) } }
            fun addDefault(origin: HttpUrl) {
                if (origin.host in setOf("localhost", "127.0.0.1", "::1")) add(origin to null)
                else networks.state.value.defaultNetwork?.let { add(origin to it) }
            }
            settings.remote?.let(::addDefault)
            settings.local?.let(::addDefault)
        }
        var mismatch = false
        var lastFailure: Exception? = null
        for ((origin, network) in candidates.distinct()) {
            coroutineContext.ensureActive()
            try {
                val route = MaterialHttpRoute(origin, network)
                val identity = ReplicaRecoveryHttp(client, route).use { it.identity() }
                if (identity.matchesFirstRelease(settings.serverId, expectedEpoch)) return ReplicaRecoveryEndpoint(route, identity)
                mismatch = true
            } catch (error: CancellationException) {
                throw error
            } catch (error: IOException) {
                lastFailure = error
            }
        }
        if (mismatch) throw EndpointIdentityMismatchException(mismatchMessage)
        throw IOException("FORMAL_SERVER_UNAVAILABLE", lastFailure)
    }
}

internal fun ServerIdentityResponse.matchesFirstRelease(expectedInstance: String, expectedEpoch: String?) =
    serverInstanceId == expectedInstance && (expectedEpoch == null || syncEpoch == expectedEpoch) &&
        protocolVersion == 5 && FIRST_RELEASE_CAPABILITY in capabilities

/** Transport witness only, not a confirmation or writable destination lease. */
internal class ReplicaRecoveryEndpoint(val route: MaterialHttpRoute, val identity: ServerIdentityResponse)

class EndpointIdentityMismatchException(message: String) : IllegalStateException(message)
