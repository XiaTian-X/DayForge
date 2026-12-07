package com.dayforge.data.api

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.dayforge.data.appearance.MaterialSocketServer
import com.dayforge.data.appearance.MaterialSocketServer.Reply
import com.dayforge.di.NetworkModule
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith

/** Exercise the production Retrofit factory and actual OkHttp follow-up handling on loopback. */
@RunWith(AndroidJUnit4::class)
class GrantTransportTest {
    private val grant = GrantFixture.revocationId
    private val create = GrantFixture.request
    private val issued = GrantFixture.issuedJson().toByteArray()
    private val empty = ByteArray(0)
    private val refreshes = AtomicInteger()

    private fun withServer(
        reply: (MaterialSocketServer.Input) -> Reply?,
        verify: suspend (TokenApi, AdminApi, MaterialSocketServer) -> Unit
    ) {
        MaterialSocketServer(tls = true) { request, _ -> reply(request) }.use { server ->
            val shared = OkHttpClient.Builder().authenticator { _, response ->
                if (response.request.header("Authorization") != null) null else {
                    refreshes.incrementAndGet()
                    response.request.newBuilder().header("Authorization", "Bearer fixture-only").build()
                }
            }.build()
            try {
                val retrofit = NetworkModule.provideRetrofit(shared, NetworkModule.provideJson())
                    .newBuilder().baseUrl(server.origin).build()
                runBlocking {
                    verify(NetworkModule.provideTokenApi(retrofit), NetworkModule.provideAdminApi(retrofit), server)
                }
            } finally {
                shared.connectionPool.evictAll()
                shared.dispatcher.executorService.shutdown()
            }
        }
    }

    private suspend fun unconfirmed(write: suspend () -> Unit) {
        try {
            write()
            fail("Unexpected grant acknowledgement")
        } catch (_: IOException) {
            // The caller must reconcile the list even when the connection closes after submission.
        }
    }

    @Test fun revocationRequiresDirect204ForOwnerAndAdmin() {
        val replies = listOf(
            Reply(empty, 303, headers = mapOf("Location" to "/login")),
            Reply("<html>login</html>".toByteArray(), 200, "text/html"),
            Reply(empty, 202),
            Reply(empty, 204)
        )
        val index = AtomicInteger()
        withServer({ request ->
            if (request.path == "/login") Reply(empty)
            else replies[index.getAndIncrement() / 2]
        }) { owner, admin, server ->
            repeat(3) {
                unconfirmed { owner.deleteToken(GrantFixture.access, 1, grant) }
                unconfirmed { admin.deleteUserToken(GrantFixture.access, GrantFixture.member, 1, grant) }
            }
            owner.deleteToken(GrantFixture.access, 1, grant)
            admin.deleteUserToken(GrantFixture.access, GrantFixture.member, 1, grant)
            assertEquals(8, server.requests.size)
            server.requests.forEachIndexed { i, request ->
                val prefix = if (i % 2 == 0) "/api/v2" else "/api/v2/admin/users/${GrantFixture.member}"
                assertEquals("$prefix/grants/1", request.path)
                assertEquals("DELETE", request.method)
                assertEquals(grant, request.headers["x-dayforge-grant-id"])
            }
        }
    }

    @Test fun issuanceNeverResendsAfterAnUncertainResponse() {
        val replies = listOf(
            Reply(empty, 307, headers = mapOf("Location" to "/api/v2/grants")),
            Reply(empty, 503, headers = mapOf("Retry-After" to "0")),
            Reply(empty, 401),
            Reply(issued, 200),
            null, // Drop the connection after receiving the complete request.
            Reply(issued, 201)
        )
        val index = AtomicInteger()
        withServer({ replies[index.getAndIncrement()] }) { owner, _, server ->
            repeat(replies.size - 1) { i ->
                unconfirmed { owner.createToken(GrantFixture.access, create) }
                assertEquals(i + 1, server.requests.size)
            }
            assertEquals(GrantFixture.secret, owner.createToken(GrantFixture.access, create).token)
            assertEquals(0, refreshes.get())
            assertEquals(replies.size, server.requests.size)
            server.requests.forEach {
                assertEquals("POST", it.method)
                assertEquals("/api/v2/grants", it.path)
            }
        }
    }

    @Test fun listCanRefreshAndOrdinaryAdminCallsKeepTheirTransport() {
        withServer({ request ->
            when {
                request.headers["authorization"] == null -> Reply(empty, 401)
                request.path == "/api/v2/admin/users" -> Reply(empty, 303, headers = mapOf("Location" to "/users"))
                else -> Reply("[]".toByteArray())
            }
        }) { owner, admin, server ->
            assertEquals(0, owner.listTokens(GrantFixture.access).size)
            assertEquals(0, admin.listUserTokens(GrantFixture.access, GrantFixture.member).size)
            assertEquals(0, admin.listUsers(GrantFixture.access).size)
            assertEquals(3, refreshes.get())
            assertEquals("/users", server.requests.last().path)
        }
    }
}
