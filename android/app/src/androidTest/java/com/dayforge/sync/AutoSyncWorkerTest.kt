package com.dayforge.sync

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.work.ListenableWorker.Result
import androidx.work.WorkerParameters
import com.dayforge.data.api.NextSyncHttp
import com.dayforge.data.api.dto.RoundSyncBootstrapResponse
import com.dayforge.data.api.dto.SyncV2Change
import com.dayforge.data.api.NextSyncHttpFailure
import com.dayforge.data.api.NextSyncReplyInvalid
import com.dayforge.data.appearance.MaterialSocketServer
import com.dayforge.data.repository.*
import com.dayforge.data.local.entity.SyncOutboxEntity
import io.mockk.*
import java.io.IOException
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.*
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import retrofit2.HttpException
import retrofit2.Response

/** Actual CoroutineWorker adapter, physical authenticated DataStore/Room and real HTTP.
 * The shared entry is bridged to the runtime in adapter-only socket cases;
 * actual production routing is covered separately by BusinessSyncRepositoryTest.
 */
@RunWith(AndroidJUnit4::class)
class AutoSyncWorkerTest : NextCoreRequestFixture() {
    private fun worker(synchronize: suspend () -> Unit): AutoSyncWorker {
        val repository = mockk<BusinessSyncRepository>()
        coEvery { repository.sync(any(), any()) } coAnswers { synchronize() }
        val dependencies = mockk<AutoSyncWorker.AutoSyncWorkerEntryPoint>()
        every { dependencies.tokenManager() } returns tokens
        every { dependencies.businessSyncRepository() } returns repository
        return AutoSyncWorker(app, mockk<WorkerParameters>(relaxed = true)) { dependencies }
    }

    private fun legacyHttp(status: Int) = HttpException(Response.error<Unit>(status,
        "{}".toResponseBody()))

    @Test fun materialWaitingRetriesButMaterialBlockNeverReportsSuccess() = runBlocking<Unit> {
        assertEquals(Result.retry(), worker { throw NextMaterialPending() }.doWork())
        assertEquals(Result.failure(), worker { throw NextMaterialAttention() }.doWork())
    }

    @Test fun authenticatedAttemptCallsTheRepositoryExactlyOnceAndReturnsSuccess() = runBlocking<Unit> {
        var calls = 0
        assertEquals(Result.success(), worker { calls++ }.doWork())
        assertEquals(1, calls)
    }

    @Test fun signedOutAndUnboundAccountsNeverStartAnAttempt() = runBlocking<Unit> {
        var calls = 0
        // Retain login credentials but explicitly remove the replica binding.
        tokens.clearSyncState()
        assertEquals(Result.success(), worker { calls++ }.doWork())
        tokens.clearTokens()
        assertEquals(Result.success(), worker { calls++ }.doWork())
        assertEquals(0, calls)
    }

    @Test fun directCancellationEscapesWithItsOriginalIdentityAndIsNotAWorkResult() = runBlocking<Unit> {
        val original = CancellationException("owned stop")
        try { worker { throw original }.doWork(); fail("Must cancel") }
        catch (error: CancellationException) { assertSame(original, error) }
    }

    @Test fun cancelledRunningOwnerCannotContinueOrReportACompletedAttempt() = runBlocking<Unit> {
        val entered = CompletableDeferred<Unit>()
        var continued = false
        val attempt = async {
            worker { entered.complete(Unit); CompletableDeferred<Unit>().await(); continued = true }.doWork()
        }
        withTimeout(5_000) { entered.await() }
        attempt.cancelAndJoin()
        assertTrue(attempt.isCancelled)
        assertFalse(continued)
    }

    @Test fun dependencyInitializationFailureIsNotInventedAsSuccessOrNetworkRetry() = runBlocking<Unit> {
        val original = IllegalStateException("dependency unavailable")
        try {
            AutoSyncWorker(app, mockk<WorkerParameters>(relaxed = true)) { throw original }.doWork()
            fail("Must expose initialization failure")
        } catch (error: IllegalStateException) { assertSame(original, error) }
    }

    @Test fun legacyProtocolReplicaAndExplicitAttentionFailuresNeverRequestBackgroundRetry() = runBlocking<Unit> {
        for (failure in listOf(ServerIdentityMismatchException("changed"), SyncEpochChangedException("changed"),
            SyncProtocolException("upgrade"), SyncRequiresAttentionException("decision"),
            ProtocolNextDataRequiresUpgradeException(), IllegalStateException("local validation"))) {
            assertEquals(failure.javaClass.name, Result.failure(), worker { throw failure }.doWork())
        }
    }

    @Test fun actualTransportAndWrappedIoFailuresStillRequestBackoff() = runBlocking<Unit> {
        for (failure in listOf(IOException("offline"), IllegalStateException("wrapped", IOException("lost"))))
            assertEquals(Result.retry(), worker { throw failure }.doWork())
    }

    @Test fun legacyHttpRetryAndPermanentCodesRetainTheirExistingPolicy() = runBlocking<Unit> {
        for (status in listOf(408, 409, 425, 429, 500, 502, 503, 504))
            assertEquals("HTTP $status", Result.retry(), worker { throw legacyHttp(status) }.doWork())
        for (status in listOf(400, 403, 404, 410, 422))
            assertEquals("HTTP $status", Result.failure(), worker { throw legacyHttp(status) }.doWork())
    }

    @Test fun unauthorizedResponseRetriesOnlyWhileBothCredentialsWereRetained() = runBlocking<Unit> {
        for (next in listOf(false, true)) {
            assertEquals(Result.retry(), worker {
                if (next) throw NextSyncHttpFailure(401, null) else throw legacyHttp(401)
            }.doWork())
        }
        assertEquals(Result.failure(), worker { tokens.clearTokens(); throw legacyHttp(401) }.doWork())
        tokens.saveLoginSession("synthetic-first", "synthetic-refresh", "member", id(1), false)
        register()
        assertEquals(Result.failure(), worker { tokens.clearTokens(); throw NextSyncHttpFailure(401, null) }.doWork())
    }

    @Test fun nextPermanentHttpAndInvalidReceivedReplyAreNotMisclassifiedAsTransportLoss() = runBlocking<Unit> {
        for (failure in listOf(NextSyncHttpFailure(403, "FORBIDDEN"), NextSyncHttpFailure(422, "INVALID_PAYLOAD"),
            NextSyncHttpFailure(409, "SERVER_IDENTITY_MISMATCH"), NextSyncHttpFailure(409, "SYNC_EPOCH_MISMATCH"),
            NextSyncHttpFailure(409, "TASK_STATE_CONFLICT"), NextSyncHttpFailure(409, null),
            NextSyncReplyInvalid(), NextSyncAttention(setOf(id(50)))))
            assertEquals(failure.message, Result.failure(), worker { throw failure }.doWork())
    }

    @Test fun nextExplicitTransientConflictsAndUnfinishedDurableWorkRequestBackoff() = runBlocking<Unit> {
        for (failure in listOf(NextSyncHttpFailure(409, "OPERATION_IN_PROGRESS"),
            NextSyncHttpFailure(409, "MISSING_PREDECESSOR"), NextSyncHttpFailure(503, null),
            NextSyncHttpFailure(429, null), NextSyncRetryRequired()))
            assertEquals(failure.message, Result.retry(), worker { throw failure }.doWork())
    }

    private suspend fun editRoundMetric(http: NextSyncHttp, name: String): SyncOutboxEntity {
        db.clearAllData()
        register()
        val snapshot = SyncV2Change(0, "metric", metric.uuid, "upsert", 1,
            JsonObject(NextStructureMapper.writeMetric(metric) + mapOf("public_id" to JsonPrimitive(metric.uuid),
                "revision" to JsonPrimitive(1), "created_at" to JsonPrimitive(time), "updated_at" to JsonPrimitive(time),
                "deleted_at" to JsonNull)), time)
        val timers = NextTimerRequestStore(db, tokens, sessions, sender(http))
        val facts = OneTimeAcceptedEventStore(db, tokens, sessions, OneTimeLocalIntentStore(db, tokens, sessions, preferences),
            timerRequests = timers)
        NextSyncMergeStore(db, tokens, sessions, facts, timers).bootstrap(access(), null,
            RoundSyncBootstrapResponse(listOf(snapshot), 20, time, emptyList(), 1, emptyList(), emptyList()))
        producer().writeRounds(producer().captureRounds()) {
            val original = requireNotNull(db.metricDao().getMetricByUuid(metric.uuid))
            db.metricDao().update(original.copy(name = name))
        }
        return db.syncOutboxDao().getAll().single()
    }

    @Test fun realNextHttpPermanentFailureKeepsOriginalQueueBytesAndCannotAdvanceSuccessMetadata() = runBlocking<Unit> {
        val (http, server) = channel { input ->
            if (input.path.endsWith("/identity")) reply(input)
            else MaterialSocketServer.Reply("{\"detail\":{\"code\":\"FORBIDDEN\"}}".toByteArray(), status = 403)
        }
        val row = editRoundMetric(http, "Permanent HTTP failure")
        val origin = originalIntent(row)
        assertEquals(Result.failure(), worker { NextSyncRuntime(db, tokens, sessions, http, preferences).syncRounds() }.doWork())
        val firstBytes = transmission(NEXT_OPERATION, row.operationId).wireBytes.copyOf()
        storage.reopen()
        assertEquals(Result.failure(), worker { NextSyncRuntime(db, tokens, sessions, http, preferences).syncRounds() }.doWork())
        assertEquals(row, db.syncOutboxDao().getById(row.id))
        assertEquals(origin, originalIntent(row))
        assertArrayEquals(firstBytes, transmission(NEXT_OPERATION, row.operationId).wireBytes)
        assertEquals(2, server.requests.count { it.path == "/api/v2/sync/rounds/push" })
        assertNull(db.nextRequestDao().acceptance(NEXT_OPERATION, row.operationId))
        assertEquals(20L, db.nextSyncStateDao().rows().single().cursor)
        assertNull(preferences.lastSyncTimestamp.first())
    }

    @Test fun realNextPeerDisconnectRetriesTheExactOriginalRequestAfterColdReopen() = runBlocking<Unit> {
        val (http, server) = channel { input -> if (input.path.endsWith("/identity")) reply(input) else null }
        val row = editRoundMetric(http, "Dropped response")
        val origin = originalIntent(row)
        assertEquals(Result.retry(), worker { NextSyncRuntime(db, tokens, sessions, http, preferences).syncRounds() }.doWork())
        val firstBytes = transmission(NEXT_OPERATION, row.operationId).wireBytes.copyOf()
        storage.reopen()
        assertEquals(Result.retry(), worker { NextSyncRuntime(db, tokens, sessions, http, preferences).syncRounds() }.doWork())
        val uploads = server.requests.filter { it.path == "/api/v2/sync/rounds/push" }
        assertEquals(2, uploads.size)
        assertArrayEquals(uploads[0].body, uploads[1].body)
        assertArrayEquals(firstBytes, uploads[1].body)
        assertEquals(origin, originalIntent(row))
        assertEquals(row, db.syncOutboxDao().getById(row.id))
        assertNull(db.nextRequestDao().acceptance(NEXT_OPERATION, row.operationId))
        assertNull(preferences.lastSyncTimestamp.first())
    }

    @Test fun realNextInvalidReplyIsFiniteFailureWithoutAnAckOrAutomaticRekey() = runBlocking<Unit> {
        val (http, server) = channel { input -> if (input.path.endsWith("/identity")) reply(input)
            else MaterialSocketServer.Reply("{\"results\":[]}".toByteArray()) }
        val row = editRoundMetric(http, "Malformed response")
        val origin = originalIntent(row)
        assertEquals(Result.failure(), worker { NextSyncRuntime(db, tokens, sessions, http, preferences).syncRounds() }.doWork())
        storage.reopen()
        assertEquals(row, db.syncOutboxDao().getById(row.id))
        assertEquals(origin, originalIntent(row))
        assertEquals(1, server.requests.count { it.path == "/api/v2/sync/rounds/push" })
        assertNotNull(db.nextRequestDao().transmission(NEXT_OPERATION, row.operationId))
        assertNull(db.nextRequestDao().acceptance(NEXT_OPERATION, row.operationId))
        assertEquals(20L, db.nextSyncStateDao().rows().single().cursor)
        assertNull(preferences.lastSyncTimestamp.first())
    }
}
