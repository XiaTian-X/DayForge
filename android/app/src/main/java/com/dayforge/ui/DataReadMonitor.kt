package com.dayforge.ui

import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.retryWhen
import kotlinx.coroutines.flow.onEach
import com.dayforge.data.repository.HabitReadSnapshotChanged

/** Read errors remain recoverable; no stale account content is kept as a fallback. */
internal class DataReadMonitor(private val tag: String) {
    private companion object { val nextRetry = java.util.concurrent.atomic.AtomicLong() }
    private val failed = MutableStateFlow(false)
    val error = failed.asStateFlow()
    private val retries = MutableStateFlow(0L)
    private var requestedProgress: ProgressReadRequest? = null

    // A read may have overlapped the owner's first drain check. After an explicit retry,
    // allow one more wake when the failed read has unwound. This never retries a write,
    // changes eligibility, or makes a stale selection current.
    private val afterFailedRetry = java.util.concurrent.atomic.AtomicReference<(() -> Unit)?>(null)

    @Synchronized fun retry(onFailure: (() -> Unit)? = null) {
        afterFailedRetry.set(onFailure)
        requestedProgress = null
        retries.value = nextRetry.incrementAndGet()
    }

    @Synchronized fun retryProgress(owner: Any?, source: ProgressReadSource?): ProgressReadRequest? {
        if (source != null && (owner == null || !source.belongsTo(owner))) return null
        if (owner == null || source == null) {
            retry()
            return null
        }
        val next = nextRetry.incrementAndGet()
        val request = ProgressReadRequest(source, owner, next) { retries.value == next }
        requestedProgress = request
        retries.value = next
        return request
    }

    /** Only the page's fresh habit projection consumes this request, before attempting its read. */
    @Synchronized fun takeProgressRead(generation: Long): ProgressReadRequest? =
        requestedProgress?.takeIf { it.generation == generation }?.also { requestedProgress = null }

    /** Called inside a verified memory-only publication, before exposing its successful data. */
    fun publicationSucceeded() {
        afterFailedRetry.set(null)
        failed.value = false
    }

    private fun readFailed() {
        failed.value = true
        afterFailedRetry.getAndSet(null)?.invoke()
    }
    /** Includes exceptions thrown by DAO/DataStore sources, not just projection calculations. */
    fun <T> recover(fallback: T, source: () -> Flow<T>): Flow<T> = recoverForGeneration(fallback) { source() }

    @OptIn(ExperimentalCoroutinesApi::class)
    fun <T> recoverForGeneration(fallback: T, source: (Long) -> Flow<T>): Flow<T> = retries.flatMapLatest { generation ->
        flow { emitAll(source(generation)) }.retryChangedHabitSnapshot().catch { error ->
            if (error is CancellationException) throw error
            Log.e(tag, "Read source failed; explicit retry restarts the subscription", error)
            readFailed()
            emit(fallback)
        }
    }
    suspend fun <T> read(fallback: T, block: suspend () -> T): T = try {
        block().also { publicationSucceeded() }
    } catch (error: Exception) {
        if (error is CancellationException) throw error
        if (error is HabitReadSnapshotChanged) throw error
        Log.e(tag, "Cannot read personal data; retry remains available", error)
        readFailed()
        fallback
    }
}

/** Reopen the entire read, never substitute a fresh row into an old projection or retry a write. */
internal fun <T> Flow<T>.retryChangedHabitSnapshot(): Flow<T> = flow {
    var consecutiveFailures = 0
    emitAll(this@retryChangedHabitSnapshot.onEach { consecutiveFailures = 0 }
        .retryWhen { error, _ ->
            if (error is HabitReadSnapshotChanged && consecutiveFailures++ < 3) {
                kotlinx.coroutines.yield()
                true
            } else false
        })
}
