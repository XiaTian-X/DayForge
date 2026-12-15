package com.dayforge.data.repository

import com.dayforge.data.local.LocalSyncAccess
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** One authenticated dataset/metric owner; sharing proof state never shares read authorization.
 * Cold work exists only for current callers. A partial/undelivered last cold result is not reusable.
 */
internal class G0DeviceBoundMetricRuntime(
    access:LocalSyncAccess,
    private val owner:CoroutineScope,
    private val beforeColdAdmissionForTest:suspend ()->Unit = {},
    private val initialize:suspend ()->G0ShortMetricStore
) {
    private val binding=access.copy(capabilities=access.capabilities.toSet())
    private val mutex=Mutex()
    private var ready:G0ShortMetricStore?=null
    private var cold:Deferred<G0ShortMetricStore>?=null
    private class Subscriber(val job:Job)
    private val waiters=mutableSetOf<Subscriber>()
    private var failed=false
    suspend fun acquire(access:LocalSyncAccess):G0ShortMetricStore {
        check(access==binding) { "G0_RUNTIME_BINDING_MISMATCH" }
        owner.coroutineContext.ensureActive()
        val caller=Subscriber(currentCoroutineContext().job)
        val pending=mutex.withLock {
            caller.job.ensureActive()
            check(!failed) { "G0_RUNTIME_RECOVERY_REQUIRED" }
            ready?.let { return it }
            // A new caller must not resurrect an orphaned task in the interval
            // between cancellation of its last subscriber and that caller's finally.
            if(cold!=null && waiters.none { it.job.isActive }) {
                failed=true
                cold?.cancel()
                error("G0_RUNTIME_RECOVERY_REQUIRED")
            }
            val task=cold ?: owner.async(Dispatchers.IO,start=CoroutineStart.LAZY) {
                beforeColdAdmissionForTest()
                // The owner and its subscribers have different Jobs. A cancelled
                // caller may still be counted until its IO finally block runs.
                // Keep the shared task only while a live subscriber needs it.
                mutex.withLock {
                    currentCoroutineContext().ensureActive()
                    if (waiters.none { it.job.isActive }) {
                        failed=true
                        throw CancellationException("G0_NO_LIVE_COLD_SUBSCRIBER")
                    }
                }
                initialize()
            }.also { cold=it }
            check(waiters.add(caller));task
        }
        pending.start()
        try {
            val result=pending.await()
            owner.coroutineContext.ensureActive()
            mutex.withLock {
                check(!failed) { "G0_RUNTIME_RECOVERY_REQUIRED" }
                caller.job.ensureActive()
                ready=result
            }
            return result
        } catch(failure:Throwable) {
            // A cancelled subscriber does not poison a job still needed by another subscriber.
            if(pending.isCancelled) withContext(NonCancellable) { mutex.withLock { failed=true } }
            throw failure
        } finally {
            withContext(NonCancellable) {
                val abandoned=mutex.withLock {
                    check(waiters.remove(caller))
                    if(waiters.isEmpty() && ready==null) {
                        failed=true;pending.cancel();pending
                    } else null
                }
                abandoned?.join() // Do not report cleanup while Room is still unwinding.
            }
        }
    }
    suspend fun waitersForTest():Int=mutex.withLock { waiters.size }
}
