package com.dayforge.data.repository

import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.dayforge.data.appearance.MaterialSocketServer
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.*
import okhttp3.Call
import okhttp3.Connection
import okhttp3.EventListener
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
open class G0ShortCountBacklogSafetyTest:G0SendAttributionFixture() {
    private suspend fun failed(worker:G0ShortCountSyncWorker):Exception =
        requireNotNull(try {worker.finish();null} catch(e:Exception) {e})

    @Test fun pushResponseAndNextCountWaitForTheCommittedWriterToPublishItsProof()=runBlocking<Unit> {
        seedAccepted(1)
        val store=openCount()
        val first=store.increase()
        val pushed=CompletableDeferred<Unit>()
        val reply=CountDownLatch(1)
        val (http,server)=channel { input ->
            if(input.path.endsWith("/push")) {
                pushed.complete(Unit)
                check(reply.await(20,TimeUnit.SECONDS))
            }
            successReply(input)
        }
        val send=G0PhaseTrace(driverTiming=false)
        val write=G0PhaseTrace(driverTiming=false)
        val entered=CompletableDeferred<Unit>()
        val release=CountDownLatch(1)
        domainGate.beforeOwnerPromotionForTest(write) {
            assertFalse(db.inTransaction())
            entered.complete(Unit)
            check(release.await(20,TimeUnit.SECONDS))
        }.use {
            Executors.newSingleThreadExecutor().asCoroutineDispatcher().use { lane ->
                val sent=async(lane) {send.run {requireNotNull(store.send(http,first.requestId))}}
                try {
                    withTimeout(15_000) {pushed.await()}
                    val old=view(store)
                    val second=async(Dispatchers.IO) {write.run {store.increase()}}
                    withTimeout(15_000) {entered.await()}
                    val committed=pageNativeState()
                    assertEquals(3,pageRowCount("completions"))
                    assertEquals(2,pageRowCount("sync_outbox"))
                    assertFalse(old.valid())
                    assertEquals("G0_COUNT_UNOBSERVED_COMMIT",
                        runCatching {store.probeUncoordinatedCurrentForTest()}.exceptionOrNull()?.message)

                    reply.countDown()
                    withTimeout(15_000) {
                        while(synchronized(send.spans) {send.count("count_send_push")==0})delay(1)
                        // Run behind the response continuation on its own lane. It must
                        // have yielded at the busy account before it can authenticate.
                        withContext(lane) {assertFalse(sent.isCompleted)}
                    }
                    val nextTrace=G0PhaseTrace(driverTiming=false)
                    val next=async(start=CoroutineStart.UNDISPATCHED) {nextTrace.run {store.increase()}}
                    assertFalse(next.isCompleted)
                    assertEquals(0,nextTrace.count("decrypt_access"))
                    assertEquals(committed,pageNativeState())
                    val releasedAt=send.now()
                    release.countDown()
                    val b=second.await()
                    val delivery=sent.await()
                    val c=next.await()
                    assertEquals(first.requestId,delivery.requestId)
                    val response=send.spans.single {it.phase=="count_send_after_response"}
                    val wait=send.spans.single {it.phase=="count_account_wait" && it.start>=response.start}
                    assertTrue(wait.start<=releasedAt && releasedAt<=wait.end)
                    fun fresh(trace:G0PhaseTrace,from:Long,to:Long) {
                        val checks=trace.spans.filter {it.phase.startsWith("decrypt_") &&
                            it.start>=from && it.end<=to}
                        assertEquals(if(jointCountAuthority) 1 else 2,checks.size)
                        assertTrue(checks.all {it.ok && it.phase=="decrypt_access"})
                    }
                    fresh(send,wait.end,response.end)
                    for(trace in listOf(send,write,nextTrace)) {
                        val entry=trace.spans.first {it.phase=="count_account_hold"}
                        val finalCheck=trace.spans.single {it.phase=="domain_final_auth"}
                        assertTrue(entry.ok && finalCheck.ok && entry.end<=finalCheck.start)
                        fresh(trace,entry.start,entry.end)
                        fresh(trace,finalCheck.start,finalCheck.end)
                    }
                    assertEquals(NextOperationAcceptance.COMMITTED,store.acknowledge(delivery))
                    val deliveries=listOf(delivery)+listOf(b,c).map {saved ->
                        val later=requireNotNull(store.send(http,saved.requestId))
                        assertEquals(NextOperationAcceptance.COMMITTED,store.acknowledge(later))
                        later
                    }
                    assertEquals(listOf(first,b,c).map {it.requestId},
                        server.requests.filter {it.path.endsWith("/push")}.map {wireOrIdentity(it)})
                    assertEquals(0,pageRowCount("sync_outbox"))
                    for(table in listOf("completions","next_request_origins","next_acceptances"))
                        assertEquals(table,4,pageRowCount(table))
                    val current=view(store,c.factId)
                    val native=pageNativeState()
                    reopenReference()
                    sameAsOriginal(current)
                    deliveries.forEach {assertEquals(NextOperationAcceptance.REPLAYED,sender(http).acceptOperation(it))}
                    assertEquals(native,pageNativeState())
                } finally {
                    reply.countDown()
                    release.countDown()
                    withContext(NonCancellable) {sent.join()}
                }
            }
        }
    }
    @Test fun cancelledBeforeStartLeavesExactDurableQueueAndCannotClaimDrain()=runBlocking<Unit> {
        seedAccepted(1);val store=openCount();val saved=store.increase();val (http,server)=channel {successReply(it)}
        val worker=G0ShortCountSyncWorker(store,http,this);worker.offer(saved.requestId);val before=pageNativeState()
        worker.cancel();assertTrue(failed(worker) is CancellationException);assertTrue(worker.attempts.isEmpty())
        assertFalse(worker.offer(saved.requestId));assertEquals(before,pageNativeState());assertTrue(server.requests.isEmpty())
    }
    @Test fun capacityDuplicatesAndFreedSlotsNeverLoseDurableSources()=runBlocking<Unit> {
        seedAccepted(1);val store=openCount();val facts=List(3) {store.increase()};val (http,_)=channel {successReply(it)}
        val worker=G0ShortCountSyncWorker(store,http,this,2)
        assertTrue(worker.offer(facts[0].requestId));assertTrue(worker.offer(facts[0].requestId))
        assertTrue(worker.offer(facts[1].requestId));assertFalse(worker.offer(facts[2].requestId));worker.start()
        withTimeout(20_000) {while(worker.depths.last().outstanding==2) {worker.failure?.let {throw it};delay(10)}}
        assertTrue(worker.offer(facts[0].requestId));assertTrue(worker.offer(facts[2].requestId));worker.finish()
        assertEquals(facts.map {it.requestId},worker.attempts.map {it.requestId});assertEquals(0,worker.depths.last().outstanding)
        assertEquals(0,pageRowCount("sync_outbox"));assertEquals(4,pageRowCount("completions"));assertEquals(4,pageRowCount("next_acceptances"))
        val result=view(store,facts.last().factId);val before=pageNativeState()
        for(a in worker.attempts)assertEquals(NextOperationAcceptance.REPLAYED,store.acknowledge(requireNotNull(a.delivery)))
        assertEquals(before,pageNativeState());reopenReference();sameAsOriginal(result)
    }
    @Test fun blockedNetworkAllowsThreeCommitsAndSharedReadsThenFifoDrain()=runBlocking<Unit> {
        seedAccepted(1);val store=openCount();val first=store.increase()
        val entered=CountDownLatch(1);val release=CountDownLatch(1)
        val (http,_)=channel {input->
            if(input.path.endsWith("/push") && entered.count>0) {entered.countDown();check(release.await(30,TimeUnit.SECONDS))}
            successReply(input)
        }
        val worker=G0ShortCountSyncWorker(store,http,this);worker.offer(first.requestId);worker.start()
        try {
            assertTrue(withContext(Dispatchers.IO) {entered.await(8,TimeUnit.SECONDS)})
            repeat(3) {i->val fact=store.increase();assertTrue(worker.offer(fact.requestId))
                val read=view(store,fact.factId);assertEquals((i+3).toLong(),read.history.todayQuantity)
                assertEquals(fact.factUuid,read.followUp.claim.completionUuid)}
            assertEquals(4,pageRowCount("sync_outbox"));assertEquals(1,pageRowCount("next_acceptances"))
            release.countDown();worker.finish();assertEquals(4,worker.attempts.size)
            assertEquals(0,pageRowCount("sync_outbox"));assertEquals(5,pageRowCount("completions"))
            // Candidate still decrypts at TWO independent boundaries; its original
            // arm performs two decryptions per boundary. This is not a cached grant.
            assertTrue(worker.attempts.all {it.accepted==NextOperationAcceptance.COMMITTED &&
                it.ack.count("decrypt_access")>=if(jointCountAuthority)2 else 4})
            val result=view(store);reopenReference();sameAsOriginal(result)
        } finally {release.countDown();worker.shutdown()}
    }
    @Test fun cancellationInFlightRetainsExactOutboxForSameRequestRecovery()=runBlocking<Unit> {
        seedAccepted(1);val store=openCount();val fact=store.increase()
        val entered=CountDownLatch(1);val release=CountDownLatch(1)
        val (http,_)=channel {input->
            if(input.path.endsWith("/push") && entered.count>0) {entered.countDown();check(release.await(15,TimeUnit.SECONDS))}
            successReply(input).copy(allowClientClose=true)
        }
        val worker=G0ShortCountSyncWorker(store,http,this);worker.offer(fact.requestId);worker.start()
        try {assertTrue(withContext(Dispatchers.IO) {entered.await(8,TimeUnit.SECONDS)});worker.cancel()}
        finally {release.countDown();worker.shutdown()}
        assertTrue(failed(worker) is CancellationException);assertEquals(1,pageRowCount("sync_outbox"));assertEquals(2,pageRowCount("completions"))
        val next=G0ShortCountSyncWorker(store,http,this);next.offer(fact.requestId);next.finish()
        assertEquals(0,pageRowCount("sync_outbox"));assertEquals(2,pageRowCount("completions"))
    }
    @Test fun revokedAccountAndUnknownHintCannotSendOrPublish()=runBlocking<Unit> {
        seedAccepted(1);val store=openCount();val fact=store.increase();val (http,server)=channel {successReply(it)}
        val bad=G0ShortCountSyncWorker(store,http,this);bad.offer(id(2901));val before=pageNativeState();failed(bad)
        assertTrue(server.requests.none {it.path.endsWith("/push")});assertEquals(before,pageNativeState())
        val old=G0ShortCountSyncWorker(store,http,this);old.offer(fact.requestId)
        tokens.saveLoginSession("synthetic-other","synthetic-refresh","member",id(2902),false)
        failed(old);assertEquals(before,pageNativeState());assertTrue(server.requests.none {it.path.endsWith("/push")})
        var published=false;assertTrue(runCatching {store.readAndPublish {published=true}}.isFailure);assertFalse(published)
    }
    @Test fun permissionRevokedAfterTlsStopsCapturedPushBeforeItsFirstHttpByte() = runBlocking<Unit> {
        seedAccepted(1)
        val store = openCount()
        val fact = store.increase()
        val connected = CompletableDeferred<Deferred<Unit>>()
        val release = CountDownLatch(1)
        lateinit var peer: MaterialSocketServer
        client = client.newBuilder().eventListener(object : EventListener() {
            override fun connectionAcquired(call: Call, connection: Connection) {
                if (call.request().url.encodedPath != "/g0/reference/push") return
                check(connected.complete(peer.expectOneCloseBeforeHttp(connection.socket())))
                check(release.await(5, TimeUnit.SECONDS)) { "G0_REFERENCE_REVOKE_TIMEOUT" }
            }
        }).build()
        val (http, server) = channel { successReply(it) }
        peer = server
        MaterialSocketServer(tls = true) { _, _ -> error("Unregistered peer received a request") }.use { other ->
            assertEquals("G0_REFERENCE_PEER_ALREADY_REGISTERED", rejected {
                G0HistoricalPush.register(http, other, client.eventListenerFactory, tokens)
            }.message)
            assertEquals("G0_REFERENCE_PEER_REQUIRED", rejected {
                G0HistoricalPush.requireListener(http, other.origin.toString())
            }.message)
        }
        val worker = G0ShortCountSyncWorker(store, http, this)
        assertTrue(worker.offer(fact.requestId))
        worker.start()
        try {
            val closedBeforeHttp = withTimeout(8_000) { connected.await() }
            val transmitted = pageNativeState()
            assertEquals(2, transmitted.getValue("next_transmissions").size)
            // Keep the same valid account and device. Resolving a new current access here
            // would mask that the prepared operation no longer owns its append capability.
            tokens.saveDeviceRegistration(id(4), caps - "facts.append", true, 2)
            release.countDown()
            val failure = failed(worker)
            assertTrue(failure is IOException)
            assertEquals("SYNC_SESSION_CHANGED", failure.message)
            withTimeout(5_000) { closedBeforeHttp.await() }
            assertTrue(server.requests.single().path.endsWith("/identity"))
            assertNull(worker.attempts.single().delivery)
            assertNull(worker.attempts.single().accepted)
            assertEquals(transmitted, pageNativeState())
            assertEquals(1, pageRowCount("sync_outbox"))
            assertEquals(1, pageRowCount("next_acceptances"))
        } finally { release.countDown(); worker.shutdown() }
    }
    @Test fun freshFinalAckFailureRollsBackAndStopsLaterQueueEntries()=runBlocking<Unit> {
        seedAccepted(1);val store=openCount();val facts=List(2) {store.increase()};val (http,_)=channel {successReply(it)}
        val worker=G0ShortCountSyncWorker(store,http,this);facts.forEach {worker.offer(it.requestId)}
        worker.beforeAcceptForTest={store.beforeFinalForTest={failDecrypt=true}}
        try {failed(worker);assertEquals(1,worker.attempts.size);assertNull(worker.attempts.single().accepted)
            assertEquals(2,pageRowCount("sync_outbox"));assertEquals(1,pageRowCount("next_acceptances"));assertEquals(3,pageRowCount("completions"))
            assertFalse(worker.offer(facts.last().requestId))} finally {failDecrypt=false;store.beforeFinalForTest={}}
    }
    @Test fun unknownAckCommitStopsWithoutRetryAndExactOriginalReplayRecovers()=runBlocking<Unit> {
        seedAccepted(1);val store=openCount();val facts=List(2) {store.increase()};val (http,_)=channel {successReply(it)}
        val worker=G0ShortCountSyncWorker(store,http,this);facts.forEach {worker.offer(it.requestId)}
        worker.beforeAcceptForTest={endFaults.failAfterNextEndIn(it.ack)}
        assertEquals("G0_COMMIT_RESULT_LOST",failed(worker).message);assertEquals(1,worker.attempts.size)
        assertEquals(1,pageRowCount("sync_outbox"));assertEquals(2,pageRowCount("next_acceptances"));assertEquals(3,pageRowCount("completions"))
        assertTrue(runCatching {view(store)}.isFailure);reopenReference()
        val before=pageNativeState();assertEquals(NextOperationAcceptance.REPLAYED,sender(http).acceptOperation(requireNotNull(worker.attempts.single().delivery)))
        assertEquals(before,pageNativeState())
    }
    @Test fun unknownTransmissionCommitStopsBeforeNetworkAndNeverAddsAnotherFact()=runBlocking<Unit> {
        seedAccepted(1);val store=openCount();val facts=List(2) {store.increase()};val (http,server)=channel {successReply(it)}
        val worker=G0ShortCountSyncWorker(store,http,this);facts.forEach {worker.offer(it.requestId)}
        worker.beforeSendForTest={endFaults.failAfterNextEndIn(it.send)}
        assertEquals("G0_COMMIT_RESULT_LOST",failed(worker).message);assertEquals(1,worker.attempts.size)
        assertNull(worker.attempts.single().delivery);assertEquals(2,pageRowCount("sync_outbox"));assertEquals(3,pageRowCount("completions"))
        assertTrue(server.requests.none {it.path.endsWith("/push")});assertTrue(runCatching {view(store)}.isFailure)
    }
    @Test fun sendPreparationConflictReauthenticatesAndSendsExactRequestOnlyOnce()=runBlocking<Unit> {
        seedAccepted(1)
        val store = openCount()
        val first = store.increase()
        val received = AtomicLong()
        val (http, server) = channel { input ->
            if (input.path == "/g0/reference/push") received.set(SystemClock.elapsedRealtimeNanos())
            successReply(input)
        }
        var prepared = 0
        var second: G0ShortCountStore.Saved? = null
        val entries = mutableListOf<Long>()
        store.afterEntryAuthenticationForTest = { entries += SystemClock.elapsedRealtimeNanos() }
        store.afterSendPrepareForTest = { if (prepared++ == 0) second = store.increase() }
        val worker = G0ShortCountSyncWorker(store, http, this)
        worker.beforeAcceptForTest = {
            store.afterEntryAuthenticationForTest = {}
            store.afterSendPrepareForTest = {}
        }
        assertTrue(worker.offer(first.requestId))
        val before = decryptCount.get()
        sendTrace.capture { worker.finish() }
        assertEquals(2, prepared)
        val push = server.requests.single { it.path.endsWith("/push") }
        assertEquals("/g0/reference/push", push.target)
        assertEquals(first.requestId, wireOrIdentity(push))
        assertFalse("authorization" in push.headers || "proxy-authorization" in push.headers)
        val attempt = worker.attempts.single()
        assertEquals(NextOperationAcceptance.COMMITTED, attempt.accepted)
        val sample = sendTrace.snapshot()
        assertTrue(sample.complete && sample.returned && sample.events.all { it.ok })
        assertEquals(decryptCount.get() - before, sample.events.count { it.kind.startsWith("decrypt_") })
        assertEquals(0, sample.events.count { it.kind == "decrypt_unclassified" })
        assertSendAuthority(attempt.send, entries, sample.events, received.get())
        assertEquals(3,pageRowCount("completions"));assertEquals(1,pageRowCount("sync_outbox"))
        val next=G0ShortCountSyncWorker(store,http,this);next.offer(requireNotNull(second).requestId);next.finish()
        assertEquals(0,pageRowCount("sync_outbox"));val result=view(store,second!!.factId);reopenReference();sameAsOriginal(result)
    }
    private fun assertSendAuthority(trace: G0PhaseTrace, entries: List<Long>,
        events: List<G0SendWindowTrace.Event>, received: Long) {
        fun phase(name: String) = trace.spans.single { it.phase == name }.also { assertTrue(name, it.ok) }
        fun credentials(from: Long, to: Long) = events.filter { it.start >= from && it.end <= to &&
            (it.kind == "datastore_first" || it.kind.startsWith("decrypt_")) }.map { it.kind }
        val fresh = listOf("datastore_first", "decrypt_access")
        val local = if (jointCountAuthority) fresh else fresh + fresh
        val identity = events.single { it.kind == "http_identity" }
        val ready = phase("count_send_session_ready")
        // The identity exchange includes detached OkHttp work. Prove a fresh access
        // snapshot on each side of the socket, without inferring it from a grand total.
        for (part in listOf(ready.start to identity.start, identity.start to identity.end,
            identity.end to ready.end)) {
            assertTrue("Missing fresh identity check in $part", credentials(part.first, part.second)
                .windowed(fresh.size).contains(fresh))
        }
        val prepare = phase("count_send_prepare_commit")
        val finals = trace.spans.filter { it.phase == "domain_final_auth" }
        assertEquals(3, entries.size) // Initial send, competing increase, retried send.
        assertEquals(2, finals.size) // Only the increase and successful retry enter SQL.
        assertTrue(finals.all { it.ok })
        assertEquals("Initial send entry", local, credentials(prepare.start, entries[0]))
        assertEquals("Competing increase entry", local, credentials(entries[0], entries[1]))
        assertEquals("Competing increase final", local, credentials(finals[0].start, finals[0].end))
        assertEquals("Retried send entry", local, credentials(finals[0].end, entries[2]))
        assertEquals("Retried send final", local, credentials(finals[1].start, finals[1].end))
        val push = events.single { it.kind == "http_push" }
        val network = phase("count_send_push")
        val response = phase("count_send_after_response")
        assertTrue(entries[1] <= finals[0].start && entries[2] <= finals[1].start && finals[1].end <= prepare.end)
        assertTrue(prepare.end <= network.start && network.start <= push.start && push.start < received &&
            received <= push.end && push.end <= network.end && network.end <= response.start)
        // The exchange checks the pending-replica fence before authenticating captured access.
        assertEquals("Before HTTP bytes", listOf("datastore_first") + fresh, credentials(push.start, received))
        assertEquals("After the bound response", local, credentials(response.start, response.end))
    }

    @Test fun threeSendPreparationConflictsStopBeforeTransmissionOrNetwork()=runBlocking<Unit> {
        seedAccepted(1);val store=openCount();val first=store.increase();val (http,server)=channel {successReply(it)}
        var prepared=0;store.afterSendPrepareForTest={prepared++;store.increase()}
        val worker=G0ShortCountSyncWorker(store,http,this);worker.offer(first.requestId)
        assertEquals("G0_COUNT_PREPARATION_CHANGED",failed(worker).message);assertEquals(3,prepared)
        assertTrue(server.requests.none {it.path.endsWith("/push")});assertEquals(1,pageRowCount("next_transmissions"))
        assertEquals(5,pageRowCount("completions"));assertEquals(4,pageRowCount("sync_outbox"));assertFalse(worker.offer(first.requestId))
        store.afterSendPrepareForTest={};assertEquals(5L,view(store).history.todayQuantity)
    }
    @Test fun finalSendAuthenticationFailureAfterReprepareIsNotRetried()=runBlocking<Unit> {
        seedAccepted(1);val store=openCount();val first=store.increase();val (http,server)=channel {successReply(it)}
        var prepared=0;store.afterSendPrepareForTest={if(prepared++==0)store.increase() else store.beforeFinalForTest={failDecrypt=true}}
        val worker=G0ShortCountSyncWorker(store,http,this);worker.offer(first.requestId)
        try {
            failed(worker);assertEquals(2,prepared);assertTrue(server.requests.none {it.path.endsWith("/push")})
            assertEquals(1,pageRowCount("next_transmissions"));assertEquals(3,pageRowCount("completions"));assertEquals(2,pageRowCount("sync_outbox"))
            assertTrue(runCatching {view(store)}.isFailure)
        } finally {failDecrypt=false;store.beforeFinalForTest={}}
    }
}
