package com.dayforge.data.repository

import com.dayforge.data.api.NextSyncHttp
import com.dayforge.data.api.decodeFrozenSyncRequest
import com.dayforge.data.api.dto.NextSyncPushRequest
import com.dayforge.data.api.dto.NextSyncPushResponse
import com.dayforge.data.api.dto.validateTaskResultBinding
import com.dayforge.data.appearance.MaterialSocketServer
import com.dayforge.data.local.LocalSyncAccess
import java.net.Proxy
import java.util.Collections
import java.util.WeakHashMap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/** One synthetic push for historical G0 storage comparisons. Only a registered test listener can receive it. */
internal object G0HistoricalPush {
    private val peers = Collections.synchronizedMap(WeakHashMap<NextSyncHttp, MaterialSocketServer>())
    private val client = OkHttpClient.Builder().proxy(Proxy.NO_PROXY)
        .followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false).build()

    fun register(http: NextSyncHttp, server: MaterialSocketServer) {
        require(server.origin.isHttps && server.origin.host == "127.0.0.1")
        peers[http] = server
    }

    suspend fun send(http: NextSyncHttp, origin: String, access: LocalSyncAccess, bytes: ByteArray): NextSyncPushResponse {
        val peer = requireNotNull(peers[http])
        require(peer.origin.toString() == origin)
        val request = decodeFrozenSyncRequest(bytes, NextSyncPushRequest.serializer())
        require(request.deviceId == access.deviceId)
        val op = request.operations.single()
        val url = peer.origin.newBuilder().encodedPath("/g0/reference/push").build()
        val call = Request.Builder().url(url)
            .header("X-DayForge-Protocol", "5")
            .header("X-DayForge-Server-Instance", requireNotNull(access.session.serverInstanceId))
            .header("X-DayForge-Sync-Epoch", requireNotNull(access.session.syncEpoch))
            .post(bytes.toRequestBody("application/json".toMediaType())).build()
        return withContext(Dispatchers.IO) {
            client.newCall(call).execute().use { response ->
                check(response.isSuccessful)
                val result = decodeFrozenSyncRequest(requireNotNull(response.body).bytes(), NextSyncPushResponse.serializer())
                validateTaskResultBinding(op, result.results.single())
                result
            }
        }
    }
}
