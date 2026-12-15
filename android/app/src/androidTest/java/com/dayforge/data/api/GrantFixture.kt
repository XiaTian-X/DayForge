package com.dayforge.data.api

import io.mockk.*
import com.dayforge.data.api.dto.ApiTokenCreateRequest
import com.dayforge.data.api.dto.ApiTokenListResponse
import com.dayforge.data.api.dto.ApiTokenResponse

/** Synthetic seven-day grant. Keep the wire sample independent of the Android serializers. */
internal object GrantFixture {
    const val member = "00000000-0000-4000-8000-000000000007"
    const val other = "00000000-0000-4000-8000-000000000008"
    val access = com.dayforge.data.local.LocalSyncAccess(com.dayforge.data.local.LocalDataSession(
        com.dayforge.data.local.AuthenticationSession(member, other), member, other), other, 1, setOf("sync.read"))
    val targets get() = com.dayforge.data.api.dto.TokenTargets(
        listOf(com.dayforge.data.api.dto.TokenDevice(device, "device", "automation")),
        listOf(com.dayforge.data.api.dto.TokenMetric(metric, "metric", "unit")))
    class Authority {
        val memory = com.dayforge.data.local.PersonalDataDisplayMemory()
        val tokens = mockk<com.dayforge.data.local.TokenManager> {
            every { capturePersonalDisplayStamp() } answers { memory.capture() }
            every { registerPersonalDisplay(any()) } answers { memory.register(firstArg()) }
            every { isCurrentPersonalDisplayStamp(any()) } answers { memory.isCurrent(firstArg()) }
            every { publishPersonalDisplayStamp(any(), any()) } answers { memory.publish(firstArg(), secondArg()) }
            coEvery { localSyncAccess() } returns access
            coEvery { isCurrentSyncAuthority(access) } returns true
            coEvery { requireOrdinaryReplicaAccess() } returns Unit
        }
    }
    private const val device = "00000000-0000-4000-8000-000000000001"
    private const val metric = "00000000-0000-4000-8000-000000000002"
    private const val created = "2026-12-05T00:00:00Z"
    private const val expires = "2026-12-12T00:00:00Z"
    val secret = "df_" + "b".repeat(64)
    val revocationId = "a".repeat(64)
    val request = ApiTokenCreateRequest("fixture", 7, device, metric, "automation")

    fun issuedJson(createdAt: String = created, expiresAt: String = expires) = """
        {"id":1,"name":"fixture","prefix":"${secret.take(11)}","token":"$secret",
         "created_at":"$createdAt","last_used_at":null,"expires_at":"$expiresAt",
         "active":true,"revocation_id":"$revocationId","scope":"metric_observation.append",
         "device_id":"$device","metric_uuid":"$metric","source_type":"automation"}
    """.trimIndent()

    fun listed(id: Int) = ApiTokenListResponse(
        id, request.name, secret.take(11), created_at = created, expires_at = expires,
        active = true, revocation_id = revocationId, scope = "metric_observation.append",
        device_id = device, metric_uuid = metric, source_type = request.source_type
    )

    fun issued() = ApiTokenResponse(
        1, request.name, secret.take(11), secret, created_at = created, expires_at = expires,
        active = true, revocation_id = revocationId, scope = "metric_observation.append",
        device_id = device, metric_uuid = metric, source_type = request.source_type
    )
}
