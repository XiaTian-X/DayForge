package com.dayforge.data.repository

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.dayforge.data.appearance.MaterialSocketServer
import com.dayforge.data.local.PhysicalDatabaseRule
import java.net.Socket
import javax.net.ssl.SSLException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class NextCoreSocketCleanupTest {
    @get:Rule val storage = PhysicalDatabaseRule()

    private fun rejectPlainHttp(server: MaterialSocketServer): SSLException {
        assertTrue(server.origin.isHttps)
        assertEquals("127.0.0.1", server.origin.host)
        return Socket(server.origin.host, server.origin.port).use { peer ->
            peer.getOutputStream().write("GET / HTTP/1.1\r\nHost: localhost\r\n\r\n".toByteArray())
            runBlocking { withTimeout(5_000) { server.rejectedHandshake.await() } }
        }
    }

    @Test fun handshakeErrorFailsTheCaseButVerifiedDrainAllowsDatabaseClosure() {
        val core = object : NextCoreRequestFixture(storage) {}
        val server = MaterialSocketServer(tls = true) { _, _ -> error("HTTP must not be reached") }
        core.servers.add(server)
        val original = try {
            core.setup()
            rejectPlainHttp(server)
        } catch (error: Throwable) {
            try { core.cleanup() } catch (cleanup: Throwable) { error.addSuppressed(cleanup) }
            throw error
        }
        val cleanup = runCatching { core.cleanup() }.exceptionOrNull()
        assertTrue(cleanup is AssertionError)
        assertSame(original, cleanup?.cause)
        assertTrue(server.requests.isEmpty())
        assertFalse(core.directory.exists())
        PhysicalDatabaseRule.requireProcessCleanupClear()
    }

    @Test fun ordinaryCloseStillPropagatesTheOriginalTlsError() {
        var original: SSLException? = null
        val failure = runCatching {
            MaterialSocketServer(tls = true) { _, _ -> error("HTTP must not be reached") }.use {
                original = rejectPlainHttp(it)
            }
        }.exceptionOrNull()
        assertTrue(failure is AssertionError)
        assertSame(requireNotNull(original), failure?.cause)
    }
}
