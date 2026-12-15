package com.dayforge.data.repository

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.dayforge.data.api.EndpointResolver
import com.dayforge.data.api.NetworkMonitor
import com.dayforge.data.api.NextSyncHttp
import com.dayforge.data.api.SelectedNetworkTransport
import com.dayforge.data.local.entity.SyncOutboxEntity
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Old queued requests are evidence, including after a lost response and a process re-open. */
@RunWith(AndroidJUnit4::class)
class SyncDurabilityTest : NextCoreRequestFixture() {
    private fun service(http: NextSyncHttp): BusinessSyncRepository {
        val networks = mockk<NetworkMonitor>()
        coEvery { networks.localNetworks() } returns emptyList()
        return BusinessSyncRepository(EndpointResolver(networks, preferences, tokens, Json, SelectedNetworkTransport()),
            db, tokens, sessions, http, NextSyncRuntime(db, tokens, sessions, http, preferences))
    }

    private suspend fun checkQueue(kind: String) {
        register()
        db.clearAllData()
        val outbox = db.syncOutboxDao()
        val rowId = outbox.insert(SyncOutboxEntity(operationId = id(40), recordType = "habit", entityUuid = id(41),
            wireEntityUuid = id(41), action = "upsert"))
        if (kind != "unsent") {
            outbox.markPrepared(rowId, id(41), "upsert", """{"node_kind":"goal","title":"original"}""", 7,
                """{"node_kind":"goal","title":"base"}""", millis)
        }
        if (kind == "rejected") outbox.markDeadLetter(rowId, "REVISION_CONFLICT", "original rejection", millis + 1)
        val original = requireNotNull(outbox.getById(rowId))
        val originalAccess = access()
        val originalCursor = tokens.syncCursor.first()
        val (http, server) = channel { request ->
            assertEquals("/api/v2/system/identity", request.path)
            assertNull(request.headers["authorization"])
            reply(request)
        }
        for (retry in listOf(false, true)) {
            storage.reopen()
            val sync = service(http)
            val failure = rejected { if (retry) sync.retrySync() else sync.sync() }
            assertEquals("SYNC_CONTROLLED_REBUILD_REQUIRED", failure.message)
            assertEquals(original, db.syncOutboxDao().getById(rowId))
            assertEquals(originalAccess, access())
            assertEquals(originalCursor, tokens.syncCursor.first())
            assertTrue(db.nextSyncStateDao().rows().isEmpty())
            assertEquals(0, count("next_request_origins"))
            assertEquals(0, count("next_acceptances"))
            assertEquals(0, count("next_transmissions"))
            assertEquals(0, count("next_rejections"))
            assertNull(preferences.lastSyncTimestamp.first())
        }
        assertEquals(List(2) { "/api/v2/system/identity" }, server.requests.map { it.path })
    }

    @Test fun neverSentHistoricalRowCannotRegisterOrUpload() = runBlocking<Unit> { checkQueue("unsent") }
    @Test fun frozenHistoricalRequestStaysByteIdenticalAfterColdSyncAndRetry() = runBlocking<Unit> { checkQueue("unknown") }
    @Test fun permanentHistoricalRejectionCannotBeRekeyedOrReportedAsAnAcceptance() = runBlocking<Unit> { checkQueue("rejected") }
}
