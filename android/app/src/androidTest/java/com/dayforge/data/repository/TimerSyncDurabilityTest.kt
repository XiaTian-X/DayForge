package com.dayforge.data.repository

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.dayforge.data.api.EndpointResolver
import com.dayforge.data.api.NetworkMonitor
import com.dayforge.data.api.NextSyncHttp
import com.dayforge.data.api.SelectedNetworkTransport
import com.dayforge.data.local.entity.TimeLogEntity
import com.dayforge.data.local.entity.TimerCommandEntity
import com.dayforge.data.local.entity.TimerSegmentEntity
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class TimerSyncDurabilityTest : NextCoreRequestFixture() {
    private fun repository(http: NextSyncHttp): BusinessSyncRepository {
        val networks = mockk<NetworkMonitor>()
        coEvery { networks.localNetworks() } returns emptyList()
        val endpoints = EndpointResolver(networks, preferences, tokens, Json, SelectedNetworkTransport())
        return BusinessSyncRepository(endpoints, db, tokens, sessions, http,
            NextSyncRuntime(db, tokens, sessions, http, preferences))
    }

    private suspend fun checkIsolation(command: TimerCommandEntity) {
        val (http, server) = channel { input ->
            assertEquals("GET", input.method)
            assertEquals("/api/v2/system/identity", input.path)
            assertNull(input.headers["authorization"])
            reply(input)
        }
        val expectedAccess = access()
        val log = db.timeLogDao().getTimeLogByUuid(command.sessionUuid)
        val segments = db.timeLogDao().getTimerSegments(command.sessionUuid)
        val allocations = db.timeLogDao().getDayAllocations(command.sessionUuid)
        for (retry in listOf(false, true)) {
            storage.reopen()
            val service = repository(http)
            val failure = rejected { if (retry) service.retrySync() else service.sync() }
            assertEquals("SYNC_CONTROLLED_REBUILD_REQUIRED", failure.message)
            assertEquals(expectedAccess, access())
            assertEquals(command, db.timeLogDao().getTimerCommand(command.id))
            assertEquals(log, db.timeLogDao().getTimeLogByUuid(command.sessionUuid))
            assertEquals(segments, db.timeLogDao().getTimerSegments(command.sessionUuid))
            assertEquals(allocations, db.timeLogDao().getDayAllocations(command.sessionUuid))
            assertEquals(0, count("next_request_origins"))
            assertEquals(0, count("next_transmissions"))
            assertEquals(0, count("next_acceptances"))
            assertEquals(0, count("next_rejections"))
            assertEquals(0, count("next_challenge_births"))
            assertTrue(db.nextSyncStateDao().rows().isEmpty())
            assertNull(preferences.lastSyncTimestamp.first())
        }
        assertEquals(List(2) { "/api/v2/system/identity" }, server.requests.map { it.path })
    }

    @Test fun oldCompletedStopWithUnknownResultRemainsIntactAfterColdSyncAndRetry() = runBlocking<Unit> {
        register()
        val timer = db.timeLogDao()
        val logId = timer.insertSyncedTimer(
            TimeLogEntity(habitId = timerHabit.id, startTime = millis, endTime = null, durationSeconds = 0,
                date = millis, uuid = id(20), timerNextCommandSequence = 2, timerControlGeneration = 1,
                timerLastCommandAt = millis, timerTimezone = "Asia/Shanghai"),
            TimerCommandEntity(commandId = id(21), sessionUuid = id(20), sequence = 1,
                commandType = "start", occurredAt = millis, expectedControlGeneration = 0,
                activityUuid = timerHabit.uuid, timezone = "Asia/Shanghai"),
            TimerSegmentEntity(sessionUuid = id(20), sequence = 1, startedAt = millis)
        )
        // The legacy queue has already consumed start. A zero-attempt stop has no delivery proof.
        timer.deleteTimerCommand(timer.getPendingTimerCommands().single().id)
        timer.finishTimerAndQueue(logId, millis + 60_000, 60, 0, 3, 60_000,
            TimerCommandEntity(commandId = id(22), sessionUuid = id(20), sequence = 2,
                commandType = "stop", occurredAt = millis + 60_000, expectedControlGeneration = 1,
                expectedRevision = 1, activeElapsedMillis = 60_000), false)
        val stop = timer.getPendingTimerCommands().single()
        assertEquals(0, stop.attemptCount)
        assertEquals(60, requireNotNull(timer.getById(logId)).durationSeconds)
        assertEquals(millis + 60_000, timer.getTimerSegments(id(20)).single().endedAt)
        checkIsolation(stop)
    }

    @Test fun rejectedCommandAloneCannotBeReidentifiedOrCancelAnAuthoritativeSession() = runBlocking<Unit> {
        register()
        db.clearAllData()
        val timer = db.timeLogDao()
        val key = timer.insertTimerCommand(TimerCommandEntity(commandId = id(22), sessionUuid = id(20),
            sequence = 2, commandType = "stop", occurredAt = millis + 60_000, expectedControlGeneration = 1,
            activeElapsedMillis = 60_000, errorCode = "CONTROL_LOST", attemptCount = 1,
            lastError = "previous controller", deadLetteredAt = millis + 60_001))
        assertNull(timer.getTimeLogByUuid(id(20)))
        assertTrue(timer.getPendingTimerCommands().isEmpty())
        checkIsolation(requireNotNull(timer.getRejectedTimerCommand(key)))
    }
}
