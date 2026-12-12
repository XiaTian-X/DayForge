package com.dayforge.data.repository

import com.dayforge.data.api.NextSyncHttp
import com.dayforge.data.api.MaterialCallCancellation
import com.dayforge.data.api.awaitHttpResult
import com.dayforge.data.api.decodeFrozenSyncRequest
import com.dayforge.data.api.dto.NextSyncPushRequest
import com.dayforge.data.api.dto.NextSyncPushResponse
import com.dayforge.data.api.dto.validateTaskResultBinding
import com.dayforge.data.appearance.MaterialSocketServer
import com.dayforge.data.local.LocalSyncAccess
import com.dayforge.data.local.ReplicaSwitchGuard
import com.dayforge.data.local.TokenManager
import java.io.IOException
import java.net.Proxy
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withContext
import okhttp3.ConnectionPool
import okhttp3.EventListener
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/** One synthetic push for historical G0 storage comparisons. Only a registered test listener can receive it. */
internal object G0HistoricalPush {
    private class Peer(val origin: okhttp3.HttpUrl, val transport: OkHttpClient, val tokens: TokenManager)
    private val peers = Collections.synchronizedMap(WeakHashMap<NextSyncHttp, Peer>())
    // Release even a connected TLS socket denied before writing its first HTTP byte.
    private val client = OkHttpClient.Builder().proxy(Proxy.NO_PROXY).connectionPool(ConnectionPool(0, 1, TimeUnit.MINUTES))
        .followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false).build()

    fun register(http: NextSyncHttp, server: MaterialSocketServer, observer: EventListener.Factory, tokens: TokenManager) {
        require(server.origin.isHttps && server.origin.host == "127.0.0.1")
        // Observe the real socket without copying credential interceptors or proxy settings.
        synchronized(peers) {
            check(http !in peers) { "G0_REFERENCE_PEER_ALREADY_REGISTERED" }
            peers[http] = Peer(server.origin, client.newBuilder().eventListenerFactory(observer).build(), tokens)
        }
    }

    fun requireListener(http: NextSyncHttp, origin: String) {
        check(peers[http]?.origin?.toString() == origin) { "G0_REFERENCE_PEER_REQUIRED" }
    }

    suspend fun send(http: NextSyncHttp, origin: String, access: LocalSyncAccess, bytes: ByteArray): NextSyncPushResponse {
        val peer = requireNotNull(peers[http])
        require(peer.origin.toString() == origin)
        val expected = access.copy(capabilities = access.capabilities.toSet())
        val wire = bytes.copyOf()
        val request = decodeFrozenSyncRequest(wire, NextSyncPushRequest.serializer())
        require(request.deviceId == requireNotNull(expected.deviceId))
        val op = request.operations.single()
        val url = peer.origin.newBuilder().encodedPath("/g0/reference/push").build()
        val call = Request.Builder().url(url)
            .header("X-DayForge-Protocol", "5")
            .header("X-DayForge-Server-Instance", requireNotNull(expected.session.serverInstanceId))
            .header("X-DayForge-Sync-Epoch", requireNotNull(expected.session.syncEpoch))
            .post(wire.toRequestBody("application/json".toMediaType())).build()
        return supervisorScope {
            val cancellation = MaterialCallCancellation(requireNotNull(currentCoroutineContext()[Job]))
            // The original store owns transmission commit and post-response validation.
            // Revalidate the same captured authority after TLS, before any HTTP bytes.
            val transport = peer.transport.newBuilder().addNetworkInterceptor { chain ->
                val outbound = chain.request()
                val socket = requireNotNull(chain.connection()).socket()
                if (outbound.url != url || outbound.method != "POST" || socket !is javax.net.ssl.SSLSocket ||
                    socket.inetAddress.hostAddress != peer.origin.host || socket.port != peer.origin.port ||
                    outbound.header("Authorization") != null || outbound.header("Proxy-Authorization") != null)
                    throw IOException("G0_REFERENCE_REQUEST_CHANGED")
                runBlocking {
                    if (peer.tokens.replicaSwitchPending()) throw IOException(ReplicaSwitchGuard.PENDING)
                    if (!peer.tokens.isCurrentSyncAuthorityForValidation(expected)) throw IOException("SYNC_SESSION_CHANGED")
                }
                cancellation.requireExchange(chain.call())
                chain.proceed(outbound)
            }.build()
            val worker = async(Dispatchers.IO) {
                withContext(NonCancellable) {
                    cancellation.execute(transport.newCall(call)).use { response ->
                        check(response.code == 200)
                        val result = decodeFrozenSyncRequest(requireNotNull(response.body).bytes(), NextSyncPushResponse.serializer())
                        validateTaskResultBinding(op, result.results.single())
                        result
                    }
                }
            }
            worker.awaitHttpResult(cancellation)
        }
    }
}
