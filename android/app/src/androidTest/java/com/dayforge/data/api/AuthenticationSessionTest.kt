package com.dayforge.data.api

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.runner.RunWith
import com.dayforge.data.api.authenticator.TokenAuthenticator
import com.dayforge.data.api.interceptor.AuthInterceptor
import com.dayforge.data.local.AuthenticationSession
import com.dayforge.data.local.AuthenticationSnapshot
import com.dayforge.data.local.TokenManager
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import java.io.IOException
import com.dayforge.data.local.PreferencesManager
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Interceptor
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.junit.Assert.*
import org.junit.Test
import org.junit.Before

@RunWith(AndroidJUnit4::class)
class AuthenticationSessionTest {
    private val session = AuthenticationSession("account-a", "login-1")
    private val manager = mockk<TokenManager>()
    private val preferences = mockk<PreferencesManager>()
    private val authenticator = TokenAuthenticator(manager, preferences, SelectedNetworkTransport())

    @Before fun ordinaryReplicaFixture() {
        coEvery { manager.replicaSwitchPending() } returns false
        coEvery { preferences.trustedActiveOrigin() } returns "https://example.invalid/".toHttpUrl()
    }

    @Test fun recovery_fence_never_refreshes_or_reuses_a_token_for_an_old_request() {
        coEvery { manager.replicaSwitchPending() } returns true
        assertNull(authenticator.authenticate(null, unauthorized(request(session))))
        coVerify(exactly = 0) { manager.authenticationSnapshot() }
    }

    @Test fun recovery_fence_rejects_current_and_untagged_sync_before_any_transmission() {
        coEvery { manager.replicaSwitchPending() } returns true
        for (scope in listOf(session, null)) {
            val chain = mockk<Interceptor.Chain>()
            every { chain.request() } returns request(scope)
            val error = assertThrows(IOException::class.java) { AuthInterceptor(manager).intercept(chain) }
            assertEquals(com.dayforge.data.local.ReplicaSwitchGuard.PENDING, error.message)
            verify(exactly = 0) { chain.proceed(any()) }
        }
        coVerify(exactly = 0) { manager.authenticationSnapshot() }
    }

    @Test
    fun old_request_cannot_retry_under_another_account_or_new_login() {
        for (currentSession in listOf(AuthenticationSession("account-b", "login-2"), session.copy(generation = "login-2"))) {
            coEvery { manager.authenticationSnapshot() } returns AuthenticationSnapshot(currentSession, "new", "refresh")
            assertNull(authenticator.authenticate(null, unauthorized(request(session))))
        }
    }

    @Test
    fun concurrent_refresh_in_the_same_session_reuses_new_access_token() {
        coEvery { manager.authenticationSnapshot() } returns AuthenticationSnapshot(session, "new", "refresh")
        val retry = authenticator.authenticate(null, unauthorized(request(session)))!!
        assertEquals("Bearer new", retry.header("Authorization"))
        assertEquals(session, retry.tag(AuthenticationSession::class.java))
    }

    @Test
    fun late401AfterOriginChangeCannotReattachARotatedAccessToken() {
        coEvery { manager.authenticationSnapshot() } returns AuthenticationSnapshot(session, "new", "refresh")
        coEvery { preferences.trustedActiveOrigin() } returns "https://new.example.invalid/".toHttpUrl()
        assertNull(authenticator.authenticate(null, unauthorized(request(session))))
    }

    @Test
    fun logout_and_untagged_requests_cannot_be_refreshed() {
        coEvery { manager.authenticationSnapshot() } returns null
        assertNull(authenticator.authenticate(null, unauthorized(request(session))))
        assertNull(authenticator.authenticate(null, unauthorized(request(null))))
    }

    @Test
    fun interceptor_attaches_the_same_snapshot_account_as_the_bearer_token() {
        coEvery { manager.authenticationSnapshot() } returns AuthenticationSnapshot(session, "new", "refresh")
        val chain = mockk<Interceptor.Chain>()
        every { chain.request() } returns request(null)
        every { chain.proceed(any()) } answers {
            val outgoing = firstArg<Request>()
            assertEquals(listOf("Bearer new"), outgoing.headers.values("Authorization"))
            assertEquals(session, outgoing.tag(AuthenticationSession::class.java))
            unauthorized(outgoing)
        }
        AuthInterceptor(manager).intercept(chain)
    }

    @Test
    fun interceptor_cannot_replace_explicit_request_account_or_login_and_never_sends_after_logout() {
        for (current in listOf(AuthenticationSnapshot(AuthenticationSession("account-b", "login-2"), "private-new", "refresh"),
                AuthenticationSnapshot(session.copy(generation = "login-2"), "private-new", "refresh"), null)) {
            coEvery { manager.authenticationSnapshot() } returns current
            val chain = mockk<Interceptor.Chain>()
            every { chain.request() } returns request(session)
            val error = assertThrows(IOException::class.java) { AuthInterceptor(manager).intercept(chain) }
            assertEquals("AUTHENTICATION_SESSION_CHANGED", error.message)
            verify(exactly = 0) { chain.proceed(any()) }
        }
    }

    @Test
    fun interceptor_preserves_explicit_session_and_uses_current_token_after_same_session_refresh() {
        coEvery { manager.authenticationSnapshot() } returns AuthenticationSnapshot(session, "new", "refresh")
        val chain = mockk<Interceptor.Chain>()
        every { chain.request() } returns request(session)
        every { chain.proceed(any()) } answers {
            val outgoing = firstArg<Request>()
            assertEquals(session, outgoing.tag(AuthenticationSession::class.java))
            assertEquals(listOf("Bearer new"), outgoing.headers.values("Authorization"))
            unauthorized(outgoing)
        }
        AuthInterceptor(manager).intercept(chain)
    }

    @Test fun onlyDocumentedCredentialPostsOmitTheBearerAndNeverRefreshOn401() {
        for (name in listOf("login", "refresh")) {
            val incoming = request(session).newBuilder()
                .url("https://example.invalid/api/v2/auth/$name").post("{}".toRequestBody()).build()
            val chain = mockk<Interceptor.Chain>()
            every { chain.request() } returns incoming
            every { chain.proceed(any()) } answers {
                val sent = firstArg<Request>()
                assertNull(sent.header("Authorization"))
                assertEquals(incoming.url, sent.url)
                assertSame(incoming.body, sent.body)
                unauthorized(sent)
            }
            val response = AuthInterceptor(manager).intercept(chain)
            assertNull(authenticator.authenticate(null, response))
        }
        coVerify(exactly = 0) { manager.authenticationSnapshot() }
        coVerify(exactly = 0) { manager.replicaSwitchPending() }
    }

    @Test fun invalidMethodOrQueryOnCredentialPathIsRejectedBeforeTransmissionOrRefresh() {
        for (name in listOf("login", "refresh")) {
            val path = "https://example.invalid/api/v2/auth/$name"
            val incoming = request(session).newBuilder()
            for (call in listOf(incoming.url(path).get().build(),
                    incoming.url("$path?unused=1").post("{}".toRequestBody()).build())) {
                val chain = mockk<Interceptor.Chain>()
                every { chain.request() } returns call
                val error = assertThrows(IOException::class.java) { AuthInterceptor(manager).intercept(chain) }
                assertEquals("AUTHENTICATION_ROUTE_INVALID", error.message)
                verify(exactly = 0) { chain.proceed(any()) }
                val failure = assertThrows(IOException::class.java) { authenticator.authenticate(null, unauthorized(call)) }
                assertEquals("AUTHENTICATION_ROUTE_INVALID", failure.message)
            }
        }
        coVerify(exactly = 0) { manager.authenticationSnapshot() }
    }

    @Test fun protectedQueriesContainingLoginOrRefreshStillUseCurrentSessionAndReplicaFence() {
        coEvery { manager.authenticationSnapshot() } returns AuthenticationSnapshot(session, "new", "refresh")
        for (text in listOf("auth/login", "auth/refresh")) {
            val incoming = request(session).newBuilder()
                .url("https://example.invalid/api/v2/sync/changes?cursor=$text").build()
            val chain = mockk<Interceptor.Chain>()
            every { chain.request() } returns incoming
            every { chain.proceed(any()) } answers {
                val sent = firstArg<Request>()
                assertEquals("Bearer new", sent.header("Authorization"))
                assertEquals(session, sent.tag(AuthenticationSession::class.java))
                unauthorized(sent)
            }
            coEvery { manager.replicaSwitchPending() } returns false
            AuthInterceptor(manager).intercept(chain)
            assertEquals("Bearer new", authenticator.authenticate(null, unauthorized(incoming))?.header("Authorization"))
            coEvery { manager.replicaSwitchPending() } returns true
            val failure = assertThrows(IOException::class.java) { AuthInterceptor(manager).intercept(chain) }
            assertEquals(com.dayforge.data.local.ReplicaSwitchGuard.PENDING, failure.message)
            verify(exactly = 1) { chain.proceed(any()) }
        }
    }

    private fun request(session: AuthenticationSession?) = Request.Builder()
        .url("https://example.invalid/api/v2/sync/push")
        .header("Authorization", "Bearer old")
        .tag(AuthenticationSession::class.java, session)
        .build()

    private fun unauthorized(request: Request) = Response.Builder()
        .request(request).protocol(Protocol.HTTP_1_1).code(401).message("Unauthorized").build()
}
