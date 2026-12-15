package com.dayforge.data.repository

import android.net.Network
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.test.platform.app.InstrumentationRegistry
import com.dayforge.data.api.AuthApi
import com.dayforge.data.api.EndpointResolver
import com.dayforge.data.api.SelectedNetworkTransport
import com.dayforge.data.api.TrustedServer
import com.dayforge.data.api.dto.RefreshRequest
import com.dayforge.data.local.PreferencesManager
import com.dayforge.data.local.TokenManager
import com.dayforge.domain.service.AccountSessionCoordinator
import com.dayforge.domain.service.SyncManager
import okhttp3.HttpUrl
import javax.inject.Inject
import kotlinx.coroutines.flow.first
import okhttp3.HttpUrl.Companion.toHttpUrl

/** Out-of-band identity comes from this run's initializer, independently of the TLS peer. */
internal class FirstReleaseJointLogin @Inject constructor(
    private val resolver: EndpointResolver, private val auth: AuthApi,
    private val settings: PreferencesManager, private val tokens: TokenManager,
    private val sessions: AccountSessionCoordinator, private val data: DataStore<Preferences>,
    private val transport: SelectedNetworkTransport
) {
    private lateinit var consent: DeviceRegistrationConsent
    private var previousNetwork: Network? = null
    private var previousRoutes: Map<Preferences.Key<String>, String?>? = null

    suspend fun login(username: String, recovery: Boolean = false): String {
        val args = InstrumentationRegistry.getArguments()
        val port = requireNotNull(args.getString(if (recovery) "dayforgeRecoverySourcePort" else "dayforgeJointPort")).toInt()
        require(port in 1024..65535)
        val instance = requireNotNull(args.getString(if (recovery) "dayforgeRecoveryInstance" else "dayforgeJointInstance"))
        val epoch = requireNotNull(args.getString(if (recovery) "dayforgeRecoverySourceEpoch" else "dayforgeJointEpoch"))
        return loginAt("https://127.0.0.1:$port/".toHttpUrl(), instance, epoch, username)
    }

    private suspend fun captureRoutes() {
        check(InstrumentationRegistry.getInstrumentation().targetContext.packageName == "com.dayforge.testbed")
        if (previousRoutes == null) {
            val before = data.data.first()
            previousNetwork = transport.currentNetwork()
            previousRoutes = listOf("server_url", "remote_server_url", "active_server_url", "formal_expected_server_uuid")
                .map(::stringPreferencesKey).associateWith { before[it] }
        }
    }

    suspend fun loginAt(origin: HttpUrl, instance: String, epoch: String, username: String): String {
        captureRoutes()
        val login = resolver.loginAtVerifiedOrigin(TrustedServer(instance, origin, null), username, "TestPassword123!")
        check(login.endpoint.identity.syncEpoch == epoch)
        resolver.publishLoginOrigin(login)
        val refreshed = auth.refreshToken(RefreshRequest(login.response.refreshToken))
        check(refreshed.userId == login.response.userId)
        sessions.exclusive {
            tokens.saveLoginSession(refreshed.accessToken, refreshed.refreshToken, username, refreshed.userId, refreshed.isAdmin)
            consent = DeviceRegistrationConsent(requireNotNull(tokens.authenticationSnapshot()).session,
                instance, epoch, tokens.getOrCreateInstallationId(), login.endpoint.route.origin.toString())
        }
        return refreshed.userId
    }

    suspend fun confirm(repository: BusinessSyncRepository) = repository.confirmDeviceAndSync(consent) {}

    suspend fun confirm(sync: SyncManager) = sync.confirmDeviceAndSync(consent.authentication,
        consent.serverInstanceId, consent.syncEpoch, consent.installationId, consent.origin).getOrThrow()

    suspend fun bindRetainedPeer(origin: HttpUrl, instance: String) {
        captureRoutes()
        settings.bindTrustedServer(TrustedServer(instance, origin, null), origin)
    }

    suspend fun selectRecoveryPeer(url: String) {
        val origin = url.toHttpUrl()
        settings.bindTrustedServer(TrustedServer(consent.serverInstanceId, origin, null), origin)
    }

    suspend fun restoreRoutes() {
        val previous = previousRoutes ?: return
        data.edit { current ->
            for ((key, value) in previous) if (value == null) current.remove(key) else current[key] = value
        }
        transport.select(previousNetwork)
        previousNetwork = null
        previousRoutes = null
    }
}
