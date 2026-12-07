package com.dayforge.data.api

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.dayforge.data.api.authenticator.TokenAuthenticator
import com.dayforge.data.api.dto.LoginRequest
import com.dayforge.data.api.dto.RefreshRequest
import com.dayforge.data.appearance.MaterialSocketServer
import com.dayforge.data.appearance.MaterialSocketServer.Reply
import com.dayforge.data.local.AuthenticationSession
import com.dayforge.data.local.AuthenticationSnapshot
import com.dayforge.data.local.PreferencesManager
import com.dayforge.data.local.TokenManager
import com.dayforge.di.NetworkModule
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import java.io.IOException
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import retrofit2.HttpException

@RunWith(AndroidJUnit4::class)
class CredentialTransportTest {
    private val login = LoginRequest("test-user", "test-password")
    private val refresh = RefreshRequest("test-refresh")
    private val loginJson = """{"username":"test-user","password":"test-password"}"""
    private val refreshJson = """{"refresh_token":"test-refresh"}"""

    private fun preferences(origin: HttpUrl): PreferencesManager = mockk {
        coEvery { trustedActiveOrigin() } returns origin
    }

    private suspend fun verifySinglePost(
        path: String, json: String, call: suspend (origin: HttpUrl, status: Int?) -> Unit
    ) {
        MaterialSocketServer(tls = true) { _, _ -> Reply("{}".toByteArray()) }.use { other ->
            for (status in listOf(307, 308, 503, null)) {
                MaterialSocketServer(tls = true) { _, _ ->
                    when (status) {
                        307, 308 -> Reply("{}".toByteArray(), status,
                            headers = mapOf("Location" to other.origin.resolve(path)!!.toString()))
                        503 -> Reply("{}".toByteArray(), status, headers = mapOf("Retry-After" to "0"))
                        else -> null // Close the connection after receiving the complete request.
                    }
                }.use { origin ->
                    call(origin.origin, status)
                    assertEquals("HTTP $status $path origin exchanges", 1, origin.requests.size)
                    val sent = origin.requests.single()
                    assertEquals("POST", sent.method)
                    assertEquals(path, sent.target)
                    assertEquals(Json.parseToJsonElement(json), Json.parseToJsonElement(sent.body.decodeToString()))
                    assertNull(sent.headers["authorization"])
                    assertTrue("HTTP $status $path changed destination", other.requests.isEmpty())
                }
            }
        }
    }

    @Test fun loginAndExplicitRefreshUseOneExchangeAtTheSelectedOrigin() = runBlocking {
        for (isLogin in listOf(true, false)) {
            verifySinglePost(if (isLogin) "/api/v2/auth/login" else "/api/v2/auth/refresh",
                if (isLogin) loginJson else refreshJson) { origin, status ->
                val api = NetworkModule.provideAuthApi(NetworkModule.provideJson(), preferences(origin), SelectedNetworkTransport())
                val failure = runCatching {
                    if (isLogin) ReplicaRecoveryHttp(OkHttpClient(), MaterialHttpRoute(origin, null)).use { it.login(login.username, login.password) }
                    else api.refreshToken(refresh)
                }.exceptionOrNull()
                if (status == null) assertTrue(failure is IOException)
                else assertEquals(status, if (isLogin) (failure as? NextSyncHttpFailure)?.status else (failure as? HttpException)?.code())
            }
        }
    }

    @Test fun ordinaryAndMaterial401RefreshUseOneExchangeAndKeepTheOriginalSession() = runBlocking {
        val session = AuthenticationSession("test-account", "test-login")
        val auth = AuthenticationSnapshot(session, "old", refresh.refreshToken)
        val tokens = mockk<TokenManager> {
            coEvery { replicaSwitchPending() } returns false
            coEvery { authenticationSnapshot() } returns auth
        }
        for (material in listOf(false, true)) {
            verifySinglePost("/api/v2/auth/refresh", refreshJson) { origin, _ ->
                val req = Request.Builder().url(origin.resolve("/api/v2/me")!!)
                    .tag(AuthenticationSession::class.java, session)
                    .header("Authorization", "Bearer old")
                if (material) req.tag(MaterialHttpRoute::class.java, MaterialHttpRoute(origin, null))
                val denied = Response.Builder().request(req.build()).protocol(Protocol.HTTP_1_1).code(401)
                    .message("Unauthorized").build()
                assertNull(TokenAuthenticator(tokens, preferences(origin), SelectedNetworkTransport()).authenticate(null, denied))
            }
        }
        coVerify(exactly = 0) { tokens.clearRejectedRefresh(any()) }
    }

    @Test fun recoveryLoginUsesOneExchangeAtTheFrozenOrigin() = runBlocking {
        verifySinglePost("/api/v2/auth/login", loginJson) { origin, status ->
            ReplicaRecoveryHttp(OkHttpClient(), MaterialHttpRoute(origin, null).forReplicaRecovery()).use { api ->
                val failure = runCatching { api.login(login.username, login.password) }.exceptionOrNull()
                if (status == null) assertTrue(failure is IOException)
                else assertEquals(status, (failure as? NextSyncHttpFailure)?.status)
            }
        }
    }
}
