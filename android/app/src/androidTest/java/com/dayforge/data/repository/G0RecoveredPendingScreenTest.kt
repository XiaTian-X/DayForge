package com.dayforge.data.repository

import android.os.SystemClock
import android.util.Log
import com.dayforge.data.api.decodeFrozenSyncRequest
import com.dayforge.data.api.encodeSyncRequest
import com.dayforge.data.api.dto.NextSyncOperationResult
import com.dayforge.data.api.dto.NextSyncPushResponse
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.test.ext.junit.rules.ActivityScenarioRule
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

/** One real reopen -> open -> sync journey without an artificial no-op save. */
class G0RecoveredPendingScreenTest : G0InteractionFixture() {
    @get:Rule val activity=ActivityScenarioRule(ComponentActivity::class.java)
    override fun installScreen() {
        activity.scenario.onActivity { owner ->
            owner.setContent { G0InteractionScreen(interaction, observation, originWindow = owner.window) }
        }
    }
    @Test fun pendingSavedContentCanSyncDirectlyAfterColdReopen()=runBlocking<Unit> {
        register();val original=editMetric("Saved before connection close")
        val expectedOrigin = originalIntent(original)
        assertEquals(NextRequestSql.sourceHash(original),expectedOrigin.sourceHash)
        val wire = CompletableDeferred<Pair<ByteArray, ByteArray>>()
        val setup=SystemClock.elapsedRealtimeNanos();val previous=db
        freshGateForColdOpen();storage.reopen();assertFalse(previous.isOpen);assertFalse(db.isOpen)
        setupInteraction { body, reply -> check(wire.complete(body.copyOf() to reply.copyOf())) };observation.await(interaction.state.value.version)
        val open=observation.tap("open");val ready=phase(G0InteractionSession.Phase.EDITING)
        val content=observation.await(ready.version);interaction.awaitSettled()
        assertTrue(ready.canSync());assertEquals(1,ready.publication!!.value.pending)
        val sync=observation.tap("sync");val synced=phase(G0InteractionSession.Phase.SYNCED)
        val done=observation.await(synced.version);interaction.awaitSettled()
        assertTrue(synced.renderable());assertEquals(0,synced.publication!!.value.pending)
        assertTrue(interaction.events.none { it.kind=="committed" });assertTrue(adapter.spans.none { it.stage=="edit" })
        assertEquals(1,adapter.spans.count { it.stage=="ack" && it.completed })
        Log.i("G0RecoveredScreen","{\"setup_to_editable_ns\":${content.observed-setup},\"open_to_editable_ns\":${content.observed-open},\"sync_to_observed_ns\":${done.observed-sync},\"new_business_writes\":0,\"exact_first_presentation\":false}")
        closeForTerminalInspection()
        assertEquals(1, terminalCount("next_request_origins"))
        assertEquals(1, terminalCount("next_transmissions"))
        assertEquals(1, terminalCount("next_acceptances"))
        assertEquals(0, terminalCount("sync_outbox"))
        val receipt = requireNotNull(terminalAcceptance(original.operationId))
        val (sent, response) = withTimeout(5_000) { wire.await() }
        val result = decodeFrozenSyncRequest(response, NextSyncPushResponse.serializer()).results.single()
        assertEquals(original.operationId, result.operationId)
        assertEquals(original.entityUuid, result.entityUuid)
        assertEquals("applied", result.status)
        val canonical = encodeSyncRequest(NextSyncOperationResult.serializer(), result)
        assertEquals(canonical.toString(Charsets.UTF_8), receipt.resultJson)
        assertEquals(nextRequestHash(canonical), receipt.resultHash)
        assertRecoveredRequest(expectedOrigin, sent, receipt)
        assertEquals("Saved before connection close", terminalMetricName(metric.id))
        assertG0CopyRejectedByProduction()
    }
}
