package com.dayforge.data.repository

import com.dayforge.data.api.dto.LoginRequest
import com.dayforge.data.api.dto.RefreshRequest
import com.dayforge.data.api.dto.TokenResponse
import com.dayforge.data.appearance.MaterialSocketServer
import java.net.Socket
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull

/** Synthetic TLS peer for real login and sync calls on the isolated device.
 * The account, instance and epoch below are owned by the test before any request. */
internal interface FirstReleaseJourneyPeer {
    val server: MaterialSocketServer
    fun id(n: Int): String

    fun freshLoginServer(
        respond: (MaterialSocketServer.Input, Socket) -> MaterialSocketServer.Reply?
    ): MaterialSocketServer = MaterialSocketServer(tls = true) { input, socket ->
        when (input.path) {
            "/health" -> {
                assertEquals("GET", input.method)
                assertNull(input.headers["authorization"])
                MaterialSocketServer.Reply("""{"status":"ok"}""".toByteArray())
            }
            "/api/v2/auth/login", "/api/v2/auth/refresh" -> {
                assertEquals("POST", input.method)
                assertNull(input.headers["authorization"])
                val content = input.body.toString(Charsets.UTF_8)
                if (input.path.endsWith("/login")) {
                    assertEquals(LoginRequest("member", "TestPassword123!"), Json.decodeFromString<LoginRequest>(content))
                } else {
                    assertEquals(RefreshRequest("synthetic-epoch-refresh"), Json.decodeFromString<RefreshRequest>(content))
                }
                val token = TokenResponse(
                    accessToken = "synthetic-epoch-access", refreshToken = "synthetic-epoch-refresh",
                    userId = ACCOUNT, username = "member", isAdmin = false
                )
                MaterialSocketServer.Reply(Json.encodeToString(token).toByteArray())
            }
            else -> respond(input, socket)
        }
    }

    companion object {
        const val ACCOUNT = "ac490000-0000-4000-8000-000000000001"
    }
}
