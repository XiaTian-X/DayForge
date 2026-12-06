package com.dayforge.data.api

import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import okhttp3.ConnectionPool

/** End the caller's session immediately. Closing pooled TLS sockets may perform network I/O. */
internal suspend fun <T> withPrivateHttpPool(
    pool: ConnectionPool,
    invalidate: () -> Unit,
    block: suspend () -> T
): T = withHttpCleanup(
    cleanup = {
        invalidate()
        withContext(NonCancellable + Dispatchers.IO) { pool.evictAll() }
    },
    block = block
)

/** Cancel in-flight sockets and join the actual blocking worker even if its caller was cancelled. */
internal suspend fun <T> Deferred<T>.awaitHttpResult(cancelCalls: () -> Unit): T =
    withHttpCleanup(cleanup = {
        withContext(NonCancellable + Dispatchers.IO) {
            try { cancelCalls() } finally { join() }
        }
    }) { await() }

private suspend fun <T> withHttpCleanup(cleanup: suspend () -> Unit, block: suspend () -> T): T {
    val result = try {
        block()
    } catch (primary: Throwable) {
        try {
            cleanup()
        } catch (closing: Throwable) {
            if (closing !== primary) primary.addSuppressed(closing)
        }
        throw primary
    }
    cleanup()
    return result
}
