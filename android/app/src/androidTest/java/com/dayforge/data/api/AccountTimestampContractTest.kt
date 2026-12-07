package com.dayforge.data.api

import com.dayforge.data.api.dto.AdminUserCreate
import com.dayforge.data.api.dto.UserStatusUpdate
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import java.util.concurrent.CopyOnWriteArrayList
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized
import retrofit2.Retrofit
import retrofit2.converter.kotlinx.serialization.asConverterFactory

/** Preserve timestamp text, including historical offsets and precision, in current response shapes. */
@RunWith(Parameterized::class)
class AccountTimestampContractTest(private val timestamp: String, private val expiry: String) {
    private val json = Json { ignoreUnknownKeys = true }
    private val clients = CopyOnWriteArrayList<OkHttpClient>()

    @After fun closeClients() {
        clients.forEach { client ->
            client.dispatcher.executorService.shutdown()
            client.connectionPool.evictAll()
        }
    }

    @Test
    fun user_token_creation_and_listing_preserve_timestamps_and_nullable_fields() = runBlocking {
        val api = retrofit().create(TokenApi::class.java)
        val created = api.createToken(GrantFixture.access, GrantFixture.request)
        assertEquals(timestamp, created.created_at)
        assertEquals(expiry, created.expires_at)
        assertNull(created.last_used_at)
        assertEquals(GrantFixture.secret, created.token)
        assertEquals(true, created.active)
        assertEquals(GrantFixture.revocationId, created.revocation_id)
        assertEquals("metric_observation.append", created.scope)
        assertEquals(GrantFixture.request.device_id, created.device_id)
        assertEquals(GrantFixture.request.metric_uuid, created.metric_uuid)
        assertEquals(GrantFixture.request.source_type, created.source_type)
        val listed = api.listTokens(GrantFixture.access)
        assertEquals(1, listed.size)
        assertEquals(timestamp, listed.single().created_at)
        assertEquals(timestamp, listed.single().last_used_at)
        assertNull(listed.single().expires_at)
        assertEquals(false, listed.single().active)
    }

    @Test
    fun admin_token_list_preserves_historical_timestamps_and_nullable_expiry() = runBlocking {
        val api = retrofit().create(AdminApi::class.java)
        // Admins may inspect and revoke grants but cannot mint one for another account.
        assertEquals(false, AdminApi::class.java.methods.any { it.name == "createUserToken" })
        val listed = api.listUserTokens(GrantFixture.access, GrantFixture.member).single()
        assertEquals(timestamp, listed.created_at)
        assertEquals(timestamp, listed.last_used_at)
        assertNull(listed.expires_at)
        assertEquals(false, listed.active)
    }

    @Test
    fun admin_account_create_list_and_update_preserve_timestamp_precision() = runBlocking {
        val api = retrofit().create(AdminApi::class.java)
        val created = api.createUser(GrantFixture.access, AdminUserCreate("fixture", "test-password"))
        val listed = api.listUsers(GrantFixture.access).single()
        val updated = api.updateUserStatus(GrantFixture.access, GrantFixture.member, UserStatusUpdate(false))
        for (user in listOf(created, listed, updated)) {
            assertEquals(timestamp, user.createdAt)
            assertEquals(timestamp, user.updatedAt)
            assertEquals("00000000-0000-4000-8000-000000000007", user.publicId)
        }
    }

    private fun retrofit(): Retrofit {
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val path = request.url.encodedPath
            val user = """{"public_id":"00000000-0000-4000-8000-000000000007","username":"fixture","is_active":false,"is_verified":false,"is_admin":false,"status":"disabled","created_at":"$timestamp","updated_at":"$timestamp"}"""
            val response = when (request.method to path) {
                "POST" to "/api/v2/grants" -> GrantFixture.issuedJson(timestamp, expiry)
                "GET" to "/api/v2/grants",
                "GET" to "/api/v2/admin/users/${GrantFixture.member}/grants" -> """
                    [{"id":2,"active":false,"revocation_id":"${"c".repeat(64)}","name":"historical",
                      "prefix":"df_cccccccc","created_at":"$timestamp","last_used_at":"$timestamp","expires_at":null}]
                """.trimIndent()
                "GET" to "/api/v2/admin/users" -> "[$user]"
                "POST" to "/api/v2/admin/users",
                "PUT" to "/api/v2/admin/users/${GrantFixture.member}/status" -> user
                else -> error("Unexpected request: ${request.method} $path")
            }
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
                .code(if (request.method == "POST") 201 else 200).message("fixture")
                .body(response.toResponseBody("application/json".toMediaType())).build()
        }.build()
        clients += client
        return Retrofit.Builder().baseUrl("https://example.invalid/").client(client)
            .addConverterFactory(json.asConverterFactory("application/json".toMediaType()))
            .build()
    }

    companion object {
        @JvmStatic
        @Parameterized.Parameters(name = "timestamp={0}")
        fun timestamps(): Collection<Array<String>> = listOf(
            arrayOf("2026-09-13T23:59:59Z", "2026-09-20T23:59:59Z"),
            arrayOf("2026-09-13T23:59:59.123456Z", "2026-09-20T23:59:59.123456Z"),
            arrayOf("2026-09-13T23:59:59.123456", "2026-09-20T23:59:59.123456"),
            arrayOf("2026-09-13T23:59:59.123456+08:00", "2026-09-20T23:59:59.123456+08:00")
        )
    }
}
