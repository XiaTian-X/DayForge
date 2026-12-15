package com.dayforge.data.appearance

import androidx.test.platform.app.InstrumentationRegistry
import java.security.KeyFactory
import java.security.KeyStore
import java.security.cert.CertificateFactory
import java.security.spec.PKCS8EncodedKeySpec
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import java.io.Closeable
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import okhttp3.HttpUrl.Companion.toHttpUrl

/** Real loopback HTTP/1.1 framing; no fake OkHttp chain or MockWebServer dependency. */
internal class MaterialSocketServer(
    tls: Boolean = false,
    private val respond: (Input, Socket) -> Reply?
) : Closeable {
    data class Input(val method: String, val target: String, val headers: Map<String, String>, val body: ByteArray) {
        val path get() = target.substringBefore('?')
    }
    data class Reply(val bytes: ByteArray, val status: Int = 200, val type: String = "application/json",
        val headers: Map<String, String> = emptyMap(), val length: Int = bytes.size,
        val allowClientClose: Boolean = false, val chunked: Boolean = false)
    private val loopback = InetAddress.getByName("127.0.0.1")
    private val listener = if (tls) tlsContext.serverSocketFactory.createServerSocket(0, 16, loopback)
        else ServerSocket(0, 16, loopback)
    private val scheme = if (tls) "https" else "http"
    val origin = "$scheme://127.0.0.1:${listener.localPort}/".toHttpUrl()
    companion object {
        fun newUnboundTlsListener(): ServerSocket = tlsContext.serverSocketFactory.createServerSocket()

        private val tlsContext by lazy {
            val assets = InstrumentationRegistry.getInstrumentation().context.assets
            val certificate = assets.open("dayforge-loopback.der").use {
                CertificateFactory.getInstance("X.509").generateCertificate(it)
            }
            val bytes = assets.open("dayforge-loopback-key.der").use { it.readBytes() }
            val key = KeyFactory.getInstance("RSA").generatePrivate(PKCS8EncodedKeySpec(bytes))
            val password = CharArray(0)
            val store = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
                load(null); setKeyEntry("loopback", key, password, arrayOf(certificate))
            }
            val keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply {
                init(store, password)
            }
            SSLContext.getInstance("TLS").apply { init(keys.keyManagers, null, null) }
        }
    }
    val requests = CopyOnWriteArrayList<Input>()
    private val sockets = ConcurrentHashMap.newKeySet<Socket>()
    private val workers = Executors.newFixedThreadPool(4)
    private val failure = AtomicReference<Throwable?>(null)
    private val handshakeErrors = CopyOnWriteArrayList<javax.net.ssl.SSLException>()
    private val firstHandshakeError = CompletableDeferred<javax.net.ssl.SSLException>()
    internal val rejectedHandshake: Deferred<javax.net.ssl.SSLException> get() = firstHandshakeError
    @Volatile private var closing = false
    private data class EmptyTlsClose(val clientPort: Int, val observed: CompletableDeferred<Unit>)
    private val expectedEmptyClose = AtomicReference<EmptyTlsClose?>()

    /** Only an already-connected client of this exact TLS peer can identify one connection. */
    fun expectOneCloseBeforeHttp(clientSocket: Socket): Deferred<Unit> {
        check(clientSocket is SSLSocket && clientSocket.isConnected && !clientSocket.isClosed &&
            clientSocket.inetAddress == loopback && clientSocket.port == listener.localPort &&
            clientSocket.localPort > 0 && clientSocket.session.protocol.startsWith("TLS"))
        val witness = EmptyTlsClose(clientSocket.localPort, CompletableDeferred())
        check(expectedEmptyClose.compareAndSet(null, witness))
        return witness.observed
    }
    private val acceptor = Thread({
        try {
            while (!closing) {
                val socket = listener.accept(); sockets.add(socket)
                workers.submit { serve(socket) }
            }
        } catch (error: IOException) { if (!closing) failure.compareAndSet(null, error) }
    }, "material-http-fixture").apply { start() }

    private fun serve(socket: Socket) {
        try {
            socket.soTimeout = 5000
            socket.use {
                // Identify failures before any HTTP byte or fixture callback. Resource
                // closure is checked independently, including for a rejected peer.
                if (socket is SSLSocket) {
                    try {
                        socket.startHandshake()
                    } catch (error: javax.net.ssl.SSLException) {
                        if (closing) throw error
                        handshakeErrors.add(error)
                        firstHandshakeError.complete(error)
                        return
                    }
                }
                val input = socket.getInputStream()
                fun line(firstByte: Int? = null): String {
                    val out = java.io.ByteArrayOutputStream()
                    var leading = firstByte
                    while (out.size() <= 16_384) {
                        val byte = leading ?: input.read()
                        leading = null
                        check(byte >= 0)
                        if (byte == 10) return out.toString(Charsets.US_ASCII.name()).removeSuffix("\r")
                        out.write(byte)
                    }
                    error("Oversized fixture request")
                }
                val first = input.read()
                val expected = expectedEmptyClose.get()?.takeIf { it.clientPort == socket.port }
                if (expected != null) {
                    check(first == -1 && !closing && socket is SSLSocket) {
                        "Expected client EOF before the first HTTP byte on the identified TLS connection"
                    }
                    check(expected.observed.complete(Unit))
                    return
                }
                val start = line(first).split(' '); check(start.size == 3 && start[2] == "HTTP/1.1")
                val headers = linkedMapOf<String, String>()
                while (true) {
                    val line = line(); if (line.isEmpty()) break
                    val parts = line.split(':', limit = 2); check(parts.size == 2)
                    check(headers.put(parts[0].lowercase(java.util.Locale.ROOT), parts[1].trim()) == null)
                }
                check("transfer-encoding" !in headers)
                val length = headers["content-length"]?.toInt() ?: 0; check(length in 0..2_097_152)
                val body = ByteArray(length); var offset = 0
                while (offset < length) { val count = input.read(body, offset, length - offset); check(count > 0); offset += count }
                val request = Input(start[0], start[1], headers, body); requests.add(request)
                val reply = respond(request, socket) ?: return
                try {
                    val output = socket.getOutputStream()
                    output.write(("HTTP/1.1 ${reply.status} Fixture\r\nContent-Type: ${reply.type}\r\n" +
                        (if (reply.chunked) "Transfer-Encoding: chunked\r\n" else "Content-Length: ${reply.length}\r\n") + "Connection: close\r\n" +
                        reply.headers.entries.joinToString("") { "${it.key}: ${it.value}\r\n" } + "\r\n").toByteArray(Charsets.US_ASCII))
                    if (reply.chunked) {
                        output.write((reply.bytes.size.toString(16) + "\r\n").toByteArray())
                        output.write(reply.bytes); output.write("\r\n0\r\n\r\n".toByteArray())
                    } else output.write(reply.bytes)
                    output.flush()
                } catch (error: IOException) { if (!reply.allowClientClose) throw error }
            }
        } catch (error: Throwable) {
            expectedEmptyClose.get()?.takeIf { it.clientPort == socket.port }?.observed?.completeExceptionally(error)
            if (!closing || (error !is IOException && error !is InterruptedException)) failure.compareAndSet(null, error)
        }
        finally { sockets.remove(socket) }
    }

    override fun close() {
        closeAndCheckDrain()?.let { throw it }
    }

    /** Consumers with a cleanup fence must propagate this result as a test failure.
     * Any callback or shutdown failure still throws here and blocks database reuse. */
    internal fun closeAndCheckDrain(): AssertionError? {
        try {
            closing = true
            listener.close()
            // No new socket can join the set after this barrier.
            acceptor.join(5000)
            check(!acceptor.isAlive && listener.isClosed)
            sockets.forEach(Socket::close)
            workers.shutdownNow()
            check(workers.awaitTermination(5, TimeUnit.SECONDS))
            check(sockets.isEmpty())
            failure.get()?.let { throw AssertionError("Real HTTP fixture failed", it) }
        } catch (error: Throwable) {
            handshakeErrors.forEach { error.addSuppressed(it) }
            throw error
        }
        return handshakeErrors.firstOrNull()?.let { first ->
            AssertionError("Loopback TLS handshake failed before HTTP", first).also { error ->
                handshakeErrors.drop(1).forEach { error.addSuppressed(it) }
            }
        }
    }
}
