package com.dayforge.data.api

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import okhttp3.Call
import okhttp3.Response

/** One material request owns both its original call and any synchronous 401 refresh call. */
internal class MaterialCallCancellation(private val owner: Job? = null) {
    private val calls = mutableSetOf<Call>()
    private var cancelled = false
    private fun open() = !cancelled && owner?.isActive != false
    private fun admit(call: Call): Boolean = synchronized(this) {
        if (!open()) return false
        calls.add(call)
        true
    }
    /** OkHttp may reuse one Call for a second HTTP exchange after a concurrent token refresh. */
    @Synchronized fun requireExchange(call: Call) {
        if (!open() || call !in calls) throw CancellationException("HTTP_CALL_CANCELLED")
    }
    /** A cancelled owner cannot start a queued password or business request. Once admitted,
     * the remote outcome may be unknown even if its caller cancels before delivery. */
    fun execute(call: Call): Response {
        if (!admit(call)) throw CancellationException("HTTP_CALL_CANCELLED")
        return call.execute()
    }
    // A refresh registers at OkHttp callStart, before it can connect or write credentials.
    fun register(call: Call) { if (!admit(call)) call.cancel() }
    fun unregister(call: Call) = synchronized(this) { calls.remove(call); Unit }
    fun revoke(): List<Call> = synchronized(this) {
        cancelled = true
        calls.toList().also { calls.clear() }
    }
    fun cancel() { revoke().forEach(Call::cancel) }
}
