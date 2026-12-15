package com.dayforge.data.api

import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import okhttp3.ConnectionPool

// Blocked execute() calls consume ordinary IO permits. Cancellation must have an
// independent IO view so those calls cannot occupy every permit needed to close them.
private val socketCleanup = Dispatchers.IO.limitedParallelism(4)

/** End the caller's session immediately. Closing pooled TLS sockets may perform network I/O. */
internal suspend fun <T> withPrivateHttpPool(
    pool: ConnectionPool,
    invalidate: () -> Unit,
    block: suspend () -> T
): T = withHttpCleanup(
    cleanup = {
        invalidate()
        withContext(NonCancellable + socketCleanup) { pool.evictAll() }
    },
    block = block
)

/** Cancel in-flight sockets and join the actual blocking worker even if its caller was cancelled. */
internal suspend fun <T> Deferred<T>.awaitHttpResult(cancellation: MaterialCallCancellation): T =
    withHttpCleanup(cleanup = {
        val calls = cancellation.revoke()
        withContext(NonCancellable + socketCleanup) {
            try {
                var primary: Throwable? = null
                for (call in calls) {
                    try { call.cancel() } catch (failure: Throwable) {
                        val previous = primary
                        if (previous == null) primary = failure
                        else if (previous !== failure) previous.addSuppressed(failure)
                    }
                }
                primary?.let { throw it }
            } finally { join() }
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
