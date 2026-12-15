package com.dayforge.data.repository

import com.dayforge.data.api.dto.DeviceRegisterRequest
import com.dayforge.data.api.dto.DeviceResponse
import com.dayforge.data.api.dto.FIRST_RELEASE_CAPABILITY
import com.dayforge.data.api.dto.LoginRequest
import com.dayforge.data.api.dto.RefreshRequest
import com.dayforge.data.api.dto.RoundSyncBootstrapResponse
import com.dayforge.data.api.dto.RoundSyncPullResponse
import com.dayforge.data.api.dto.ServerIdentityResponse
import com.dayforge.data.api.dto.TokenResponse
import com.dayforge.data.appearance.MaterialSocketServer
import java.net.Socket
import java.time.Instant
import java.util.UUID
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull

/** Synthetic TLS peer for real login and sync calls on the isolated device.
 * The account, instance and epoch below are owned by the test before any request. */
internal interface FirstReleaseJourneyPeer {
    val accountId: String get() = ACCOUNT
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
                    userId = accountId, username = "member", isAdmin = false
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

/** Enrolls a fresh device in an empty replica before the test takes the peer offline. */
internal class EmptyFirstReleaseJourneyPeer(
    override val accountId: String,
    private val instance: String,
    private val epoch: String
) : FirstReleaseJourneyPeer {
    private val device = UUID.randomUUID().toString()
    private val now = Instant.now().toString()
    private val permissions = listOf("sync.read", "structure.write", "facts.append", "timer.control")
    private val json = Json { encodeDefaults = true }

    override fun id(n: Int): String = when (n) {
        2 -> instance
        3 -> epoch
        else -> error("Unknown fixture identity $n")
    }

    override val server = freshLoginServer { input, _ ->
        val response = if (input.path == "/api/v2/system/identity") {
            assertEquals("GET", input.method)
            assertNull(input.headers["authorization"])
            json.encodeToString(ServerIdentityResponse(instance, epoch, 5,
                listOf("sync.read", FIRST_RELEASE_CAPABILITY), now))
        } else {
            assertEquals("Bearer synthetic-epoch-access", input.headers["authorization"])
            assertEquals("5", input.headers["x-dayforge-protocol"])
            assertEquals(instance, input.headers["x-dayforge-server-instance"])
            assertEquals(epoch, input.headers["x-dayforge-sync-epoch"])
            when (input.path) {
                "/api/v2/devices/register" -> {
                    assertEquals("POST", input.method)
                    val request = json.decodeFromString<DeviceRegisterRequest>(input.body.toString(Charsets.UTF_8))
                    assertEquals(5, request.protocolVersion)
                    assertEquals(1, request.challengeContract)
                    json.encodeToString(DeviceResponse(device, request.installationId, "android", isPrimaryEditor = true,
                        structuralEditEnabled = true, capabilityRevision = 1, capabilities = permissions, lastSeenAt = now))
                }
                "/api/v2/sync/rounds/bootstrap" -> {
                    assertEquals("GET", input.method)
                    check(input.target.contains("challenge_contract=1"))
                    json.encodeToString(RoundSyncBootstrapResponse(emptyList(), 0, now, emptyList(), 1, emptyList(), emptyList()))
                }
                "/api/v2/sync/rounds/changes" -> {
                    assertEquals("GET", input.method)
                    check(input.target.contains("challenge_contract=1"))
                    json.encodeToString(RoundSyncPullResponse(emptyList(), 0, false, now, 1, emptyList(), emptyList()))
                }
                else -> error("Unexpected request while enrolling an empty replica: ${input.path}")
            }
        }
        MaterialSocketServer.Reply(response.toByteArray())
    }
}
