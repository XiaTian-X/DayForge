package com.dayforge.data.repository

import android.os.SystemClock
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.dayforge.data.local.entity.SyncOutboxEntity
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TestName
import org.junit.runner.RunWith
import org.junit.runners.model.MultipleFailureException

/** Original service baseline with real Keystore, facts and loopback ACKs. No screen or sealed
 * incremental writer is claimed. All history is created by the original command service.
 */
@RunWith(AndroidJUnit4::class)
class G0RecurringActionCostTest {
    // Compose the existing physical fixture so an unconfirmed drain can block key,
    // database and client cleanup. JUnit continues invoking inherited @Afters after a failure.
    private val journey = OriginalActionJourney()
    @get:Rule(order = -2) val widgets = journey.widgetRefresh
    @get:Rule val storage = journey.storage
    @get:Rule(order = 1) val method = TestName()
    private var history: G0ActionHistoryStages? = null
    @Volatile private var verified = false

    @Before fun setUpOriginalJourney() {
        val started = SystemClock.elapsedRealtime()
        journey.setup()
        val stages = G0ActionHistoryStages(journey, started)
        history = stages
        stages.register()
        if (method.methodName == "eightyAcceptedFactsThenTwentyOriginalIncrements") {
            stages.prepare { first, last -> journey.prepareHistory(first, last) }
        }
    }

    @Test(timeout=900_000) fun eightAcceptedFactsThenTwentyOriginalIncrements() =
        runBlocking<Unit>(requireNotNull(history).owner) {
            ensureActive()
            journey.measure(8)
        }

    // Preparation is independently time-bounded and reported. This original JUnit
    // deadline still covers all 20 measured writes, their ACKs/replays and the cold reopen.
    @Test(timeout=900_000) fun eightyAcceptedFactsThenTwentyOriginalIncrements() =
        runBlocking<Unit>(requireNotNull(history).owner) {
            ensureActive()
            journey.measure(80)
            verified = true
        }

    @After fun closeOriginalJourney() {
        val terminal = SystemClock.elapsedRealtime()
        try {
            history?.drain()
            val errors = mutableListOf<Throwable>()
            try { journey.closeActionIcons() } catch (failure: Throwable) { errors += failure }
            try { journey.removeSealedKey() } catch (failure: Throwable) { errors += failure }
            try { journey.cleanup() } catch (failure: Throwable) { errors += failure }
            MultipleFailureException.assertEmpty(errors)
        } finally {
            if (method.methodName == "eightyAcceptedFactsThenTwentyOriginalIncrements") history?.report(terminal, verified)
        }
    }
}

private class OriginalActionJourney : G0RecurringActionFixture() {
    init { installCommandOwner() }
    private lateinit var original: Actions
    private lateinit var requests: NextCoreRequestStore
    private lateinit var prefix: G0ActionHistoryPrefix

    private fun spans(trace:G0PhaseTrace)=synchronized(trace.spans) { trace.spans.toList() }
    private fun transactionMax(trace:G0PhaseTrace):Long {
        val all=spans(trace);val starts=all.filter { it.phase=="tx_begin_outer" }
        val ends=all.filter { it.phase=="tx_end_outer" }
        assertTrue("Expected a measured Room transaction",starts.isNotEmpty())
        assertEquals(starts.size,ends.size)
        return starts.zip(ends).maxOfOrNull { (start,end)->
            assertTrue(end.end>=start.start);end.end-start.start
        } ?: 0L
    }
    private fun p95(values:List<Long>)=values.sorted()[kotlin.math.ceil(values.size*.95).toInt()-1]
    private suspend fun start() {
        configureAction(target=1_000_000)
        val http = startCommandRounds()
        original = actions()
        requests = sender(http)
    }

    private suspend fun accept(trace:G0PhaseTrace?=null, retain: ((SyncOutboxEntity) -> Unit)? = null):List<Long> {
        val row=db.syncOutboxDao().getAll().single()
        assertEquals("completion",row.recordType)
        val sendAt=android.os.SystemClock.elapsedRealtimeNanos()
        val delivery=requireNotNull(requests.sendOperation(access(),row.operationId))
        val sent=android.os.SystemClock.elapsedRealtimeNanos()
        val started=android.os.SystemClock.elapsedRealtimeNanos()
        val accepted=if(trace==null) requests.acceptOperation(delivery) else trace.run { requests.acceptOperation(delivery) }
        val elapsed=android.os.SystemClock.elapsedRealtimeNanos()-started
        assertEquals(NextOperationAcceptance.COMMITTED,accepted)
        val replayAt=android.os.SystemClock.elapsedRealtimeNanos()
        assertEquals(NextOperationAcceptance.REPLAYED,requests.acceptOperation(delivery))
        val replayNanos=android.os.SystemClock.elapsedRealtimeNanos()-replayAt
        assertTrue(db.syncOutboxDao().getAll().isEmpty())
        retain?.invoke(row)
        return listOf(sent-sendAt,elapsed,replayNanos)
    }

    suspend fun prepareHistory(first: Int, last: Int) {
        if (first == 1) {
            start()
            prefix = G0ActionHistoryPrefix(this, requests)
            prefix.open()
        }
        prefix.requireContinuation(first - 1)
        for (index in first..last) {
            val result = commandIncrement(original)
            assertTrue(result.recorded)
            val uuid = requireNotNull(result.followUp).claim.completionUuid
            accept { row ->
                assertEquals(uuid, row.entityUuid)
                prefix.append(index, row)
            }
        }
        prefix.seal(last)
    }

    suspend fun measure(history:Int) {
        if (history == 8) {
            start()
            repeat(history) { commandIncrement(original); accept() }
        } else {
            check(history == 80)
            prefix.requireContinuation(history)
        }
        val actions = original
        assertEquals(history,count("completions"));assertEquals(history,count("next_acceptances"))
        val actionTimes=mutableListOf<Long>();val ackTimes=mutableListOf<Long>();val holds=mutableListOf<Long>()
        repeat(20) { sample ->
            val action=G0PhaseTrace(driverTiming=false);val ack=G0PhaseTrace(driverTiming=false)
            val started=android.os.SystemClock.elapsedRealtimeNanos()
            val result=action.run { commandIncrement(actions) }
            val returned=android.os.SystemClock.elapsedRealtimeNanos()
            assertTrue(result.recorded);assertFalse(result.completed);assertFalse(result.goalReached)
            val fact=db.completionDao().getByHabitOnce(habit.id).maxBy { it.id }
            assertEquals(fact.uuid,requireNotNull(result.followUp).claim.completionUuid)
            assertEquals(history+sample+1,count("completions"))
            val deliveryTimes=accept(ack);val ackNanos=deliveryTimes[1]
            val terminalAt=android.os.SystemClock.elapsedRealtimeNanos()
            val actionHold=transactionMax(action);val ackHold=transactionMax(ack)
            actionTimes+=returned-started;ackTimes+=ackNanos;holds+=maxOf(actionHold,ackHold)
            Log.i("G0FactActionCost",buildJsonObject {
                put("history",history);put("sample",sample);put("accepted_before",history+sample)
                put("original_reference",true);put("sealed_candidate",false);put("screen_observation",false)
                put("command_to_verified_result_ns",returned-started);put("ack_ns",ackNanos)
                put("send_ns",deliveryTimes[0]);put("replay_ns",deliveryTimes[2]);put("command_to_ack_terminal_ns",terminalAt-started)
                put("command_tx_max_ns",actionHold);put("ack_tx_max_ns",ackHold)
                put("command_access_decryptions",action.count("decrypt_access"));put("command_refresh_decryptions",action.count("decrypt_refresh"))
                put("ack_access_decryptions",ack.count("decrypt_access"));put("ack_refresh_decryptions",ack.count("decrypt_refresh"))
                put("command_outer_transactions",action.count("tx_begin_outer"));put("ack_outer_transactions",ack.count("tx_begin_outer"))
                put("send_and_replay_included_in_ack",false)
            }.toString())
        }
        storage.reopen();val restored=actions()
        assertEquals((history+20).toLong(),currentCount(restored))
        assertEquals(history+20,count("completions"));assertEquals(history+20,count("next_request_origins"))
        assertEquals(history+20,count("next_acceptances"));assertEquals(0,count("sync_outbox"))
        Log.i("G0FactActionDurable","{\"history\":$history,\"facts\":${history+20},\"origins\":${history+20},\"acceptances\":${history+20},\"outbox\":0}")
        val failures=buildList {
            if(p95(actionTimes)>700_000_000L) add("original command/result P95 >700ms (no pixels)")
            if(p95(ackTimes)>500_000_000L) add("original ACK P95 >500ms")
            if(holds.max()>150_000_000L) add("original transaction max >150ms")
        }
        recordLatencyBaseline("G0RecurringActionCostTest: " + failures.joinToString(";"),failures.isEmpty())
    }
}
