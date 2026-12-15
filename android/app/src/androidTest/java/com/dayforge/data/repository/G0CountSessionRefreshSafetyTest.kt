package com.dayforge.data.repository

import android.os.SystemClock
import android.util.Log
import android.view.View
import android.view.ViewTreeObserver
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** The original window must receive this exact DOWN/UP pair. Never inject a retry. */
internal fun G0CountLoadingFixture.tapSessionWindow(screen:G0ScreenObservation,key:String):Long {
    lateinit var unbind:()->Unit
    activity.scenario.onActivity {host->
        unbind=screen.bindInteractionWindow(host.window.decorView,host.window)
    }
    return try {screen.tap(key)} finally {unbind()}
}

/** Real ACK invalidation must naturally hide old content and fresh state must
 * naturally redraw it. The test never invalidates or relayouts the host view. */
@RunWith(AndroidJUnit4::class)
class G0CountSessionRefreshSafetyTest:G0CountSessionRuntimeFixture() {
    private data class HostDraw(val at:Long,val runtimeVersion:Long,val runtimePhase:String,
        val pageVersion:Long?,val pagePhase:String?,val live:Boolean,val valid:Boolean)

    /** Read the live accessibility tree including descendants of hidden nodes. An
     * empty tree, a different foreground window or a blank screen cannot pass. */
    private suspend fun requireRedactedPage() {
        val automation=InstrumentationRegistry.getInstrumentation().uiAutomation
        withTimeout(5_000) {
            while(true) {
                val root=automation.rootInActiveWindow
                if(root!=null && root.packageName?.toString()==app.packageName) {
                    val visible=mutableSetOf<String>()
                    val all=mutableSetOf<String>()
                    fun visit(node:android.view.accessibility.AccessibilityNodeInfo) {
                        for(value in listOfNotNull(node.text,node.contentDescription)) {
                            all.add(value.toString())
                            if(node.isVisibleToUser)visible.add(value.toString())
                        }
                        for(i in 0 until node.childCount)node.getChild(i)?.let(::visit)
                    }
                    visit(root)
                    if("正在核验页面，请稍候" in visible && "记录一次" in visible &&
                        all.none {it.contains("卡片：") || it.contains("首页：") || it.contains(habit.name)})break
                }
                delay(16)
            }
        }
    }

    /** Keep the old observer paused until the new command has independently
     * authenticated and read. No second touch or direct page action is allowed. */
    private suspend fun submitOnce(runtime:G0CountSessionRuntime,page:G0ShortCountPage,
        screen:G0ScreenObservation,prior:G0ShortCountStore.View,refreshRelease:CompletableDeferred<Unit>):G0ShortCountStore.View {
        withTimeout(15_000) {runtime.awaitSynced()}
        val before=pageNativeState()
        assertEquals(9,before.getValue("completions").size)
        assertEquals(9,before.getValue("next_acceptances").size)
        assertTrue(before.getValue("sync_outbox").isEmpty())
        val trace=G0PhaseTrace(driverTiming=false)
        val checked=CompletableDeferred<Int>()
        val allowWrite=CompletableDeferred<Unit>()
        val committed=CompletableDeferred<Int>()
        val queued=CompletableDeferred<String>()
        val allowSend=CompletableDeferred<Unit>()
        page.trace=trace
        page.afterAdmissionReadForTest={checked.complete(trace.count("decrypt_access"));allowWrite.await()}
        page.afterCommitForTest={committed.complete(trace.count("decrypt_access"))}
        runtime.beforeSendForTest={queued.complete(it.requestId);allowSend.await()}
        try {
            assertFalse(prior.valid());assertFalse(runtime.renderable())
            val started=tapSessionWindow(screen,"increment")
            val readChecks=withTimeout(15_000) {checked.await()}
            assertTrue("The fresh admission read must authenticate at entry and publication",readChecks>=2)
            val verifying=page.state.value
            val admission=requireNotNull(page.commandTiming)
            val command=admission.command
            val click=screen.clicks.single()
            val touch=screen.inputs.single()
            assertEquals(started,touch.started);assertEquals("increment",touch.key);assertEquals(touch.key,click.key)
            assertTrue(touch.started<=touch.downReturned && touch.downReturned<=touch.upStarted &&
                touch.upStarted<=touch.upReturned)
            assertTrue(touch.upStarted<=click.at && click.at<=verifying.publishedAt &&
                verifying.publishedAt<=admission.ioStartedAt)
            assertEquals(verifying.version,admission.firstStateVersion)
            assertEquals(G0ShortCountPage.Phase.VERIFYING,verifying.phase)
            assertFalse(runtime.acceptsInput(runtime.state.value,page))
            assertNull(verifying.view);assertNull(page.saved);assertEquals(0L,admission.knownCommitAt)
            assertEquals(prior.habit.uuid,command.habitUuid)
            assertEquals(requireNotNull(prior.history.actionIdentity).session,command.session)
            screen.await(verifying.version)
            requireVisiblePageText(setOf("正在核验，请稍候"))
            assertEquals(before,pageNativeState())

            refreshRelease.complete(Unit)
            allowWrite.complete(Unit)
            val writeChecks=withTimeout(15_000) {committed.await()}
            assertTrue("The write must authenticate independently of its admission read",writeChecks>=readChecks+2)
            assertEquals(command.requestId,withTimeout(15_000) {queued.await()})
            phase(page,G0ShortCountPage.Phase.RESULT)
            withTimeout(15_000) {page.settled()}
            val saved=requireNotNull(page.saved)
            assertSame(command,page.command);assertSame(command,requireNotNull(page.commandTiming).command)
            assertEquals(command.requestId,saved.requestId);assertEquals(command.factUuid,saved.factUuid)
            assertTrue(page.committedAt>=admission.ioStartedAt)
            assertEquals(page.committedAt,requireNotNull(page.commandTiming).knownCommitAt)
            assertEquals(setOf(saved.requestId),runtime.knownPending)
            val pending=pageNativeState()
            assertEquals(10,pending.getValue("completions").size)
            assertEquals(9,pending.getValue("next_acceptances").size)
            assertEquals(1,pending.getValue("sync_outbox").size)
            allowSend.complete(Unit)
            withTimeout(15_000) {runtime.awaitSynced()}
            val result=withTimeout(15_000) {page.state.first {
                it.phase==G0ShortCountPage.Phase.RESULT && it.view?.valid()==true
            }}
            screen.await(result.version)
            requireVisiblePageText(setOf("卡片：10","首页：10 / 1000000","已保存"))
            val fresh=requireNotNull(result.view)
            assertTrue(fresh.valid());assertFalse(prior.valid());assertTrue(runtime.renderable())
            assertEquals(10L,fresh.history.todayQuantity)
            assertEquals(saved.factUuid,fresh.followUp.claim.completionUuid)
            assertEquals(1,screen.inputs.size);assertEquals(1,screen.clicks.size)
            for(step in listOf(G0ShortCountPage.Phase.VERIFYING,G0ShortCountPage.Phase.SAVING,
                G0ShortCountPage.Phase.SAVED))assertEquals(1,page.events.count {it.phase==step})
            assertEquals(1,runtime.coldStarts);assertEquals(0,runtime.pendingCount)
            assertNull(page.error);assertNull(runtime.error)
            val terminal=pageNativeState()
            assertEquals(10,terminal.getValue("completions").size)
            assertEquals(10,terminal.getValue("next_acceptances").size)
            assertTrue(terminal.getValue("sync_outbox").isEmpty())
            return fresh
        } finally {
            allowWrite.cancel();allowSend.cancel()
        }
    }

    @Test fun warmReadyPageNaturallyReappearsAfterAnAckInvalidFrame()=runBlocking<Unit> {
        invalidationJourney(touchWhileInvalid=false)
    }

    @Test fun oneWindowTapAfterAckInvalidationRevalidatesBeforeOneCommitAndReplay()=runBlocking<Unit> {
        invalidationJourney(touchWhileInvalid=true)
    }

    private suspend fun invalidationJourney(touchWhileInvalid:Boolean) {
        seedAccepted(8);val (http,server)=channel {successReply(it)}
        val job=SupervisorJob();val control=CoroutineScope(job+Dispatchers.IO)
        val connection=G0CountConnectionOwner {db.close()}
        val runtime=G0CountSessionRuntime(control,connection,authority,tokens,{domainGate.changeSequence},http) {coldCount(http)}
        val seen=G0ScreenObservation();val pageSeen=ConcurrentHashMap<G0ShortCountPage,G0ScreenObservation>()
        fun observe(page:G0ShortCountPage)=pageSeen.computeIfAbsent(page) {G0ScreenObservation()}
        val ackEntered=CompletableDeferred<Unit>();val ackRelease=CompletableDeferred<Unit>()
        val refreshEntered=CompletableDeferred<Unit>();val refreshRelease=CompletableDeferred<Unit>()
        val hostDraws=CopyOnWriteArrayList<HostDraw>()
        var host:View?=null;var watched:G0ShortCountPage?=null;var stage="setup";var failure:Throwable?=null
        val listener=ViewTreeObserver.OnDrawListener {
            val state=runtime.state.value;val page=state.page;val content=page?.state?.value
            hostDraws+=HostDraw(SystemClock.elapsedRealtimeNanos(),state.version,state.phase.name,
                content?.version,content?.phase?.name,page?.live()==true,content?.view?.valid()==true)
        }
        runtime.beforeAcceptForTest={ackEntered.complete(Unit);ackRelease.await()}
        try {
            activity.scenario.onActivity {
                host=it.window.decorView;it.window.decorView.viewTreeObserver.addOnDrawListener(listener)
            }
            installRuntime(runtime,seen,::observe);seen.await(runtime.state.value.version)
            stage="cold_open";tapSessionWindow(seen,"open")
            val first=runtimePage(runtime);watched=first
            observe(first).awaitAny {listOf(first.state.value.version)}
            stage="save_before_ack";tapSessionWindow(observe(first),"increment")
            phase(first,G0ShortCountPage.Phase.RESULT);first.settled();assertNull(first.error)
            withTimeout(15_000) {ackEntered.await()}
            withTimeout(15_000) {first.state.first {it.view?.valid()==true}}
            val saved=requireNotNull(first.saved)
            assertEquals(9,pageRowCount("completions"));assertEquals(1,pageRowCount("sync_outbox"))
            stage="leave_and_warm_reopen";tapSessionWindow(seen,"leave");runtime.awaitPageTransition()
            val away=runtimePhase(runtime,G0CountSessionRuntime.Phase.AWAY);seen.await(away.version)
            tapSessionWindow(seen,"reopen")
            val warm=runtimePage(runtime);watched=warm;assertNotSame(first,warm)
            observe(warm).awaitAny {listOf(warm.state.value.version)}
            val prior=warm.state.value;val priorView=requireNotNull(prior.view)
            val oldMarker=observe(warm).frozenMarker(prior.version)
            val opened=runtime.state.value
            val target=requireNotNull(observe(warm).bounds["increment"])
            assertTrue(runtime.acceptsInput(opened,warm))
            assertFalse(runtime.acceptsInput(opened,first))
            assertEquals(G0ShortCountPage.Phase.READY,prior.phase);assertTrue(priorView.valid())
            requireVisiblePageText(setOf("卡片：9","首页：9 / 1000000"))
            warm.beforeRefreshForTest={refreshEntered.complete(Unit);refreshRelease.await()}
            stage="ack_invalidates_ready"
            val ackReleasedAt=SystemClock.elapsedRealtimeNanos();ackRelease.complete(Unit)
            withTimeout(15_000) {refreshEntered.await()}
            assertFalse(priorView.valid());assertEquals(prior.version,warm.state.value.version)
            assertEquals(G0CountSessionRuntime.Phase.OPEN,runtime.state.value.phase)
            assertFalse(runtime.renderable());assertTrue(warm.live())

            // No invalidate, requestLayout or extra input: the real change hint
            // must wake the guard independently of the paused business refresh.
            stage="natural_invalid_draw"
            withTimeout(15_000) {while(hostDraws.none {
                it.at>=ackReleasedAt && it.pageVersion==prior.version && it.live && !it.valid
            })delay(16)}
            val automation=InstrumentationRegistry.getInstrumentation().uiAutomation
            withTimeout(15_000) {
                while(true) {
                    val bitmap=automation.takeScreenshot()
                    if(bitmap!=null) {
                        // The default Target predicate is TRUE. This must inspect actual
                        // pixels, not pass merely because the model's valid() is false.
                        val containsPersonalMarker=try {oldMarker(bitmap) || G0ScreenObservation.matchesTogether(bitmap,
                            listOf(G0ScreenObservation.Target(observe(warm),prior.version)))} finally {bitmap.recycle()}
                        if(!containsPersonalMarker)break
                    }
                    delay(16)
                }
            }
            stage="invalid_accessibility_tree"
            requireRedactedPage()
            assertFalse(priorView.valid());assertEquals(prior.version,warm.state.value.version)
            // Only the anonymous input slot survives. No stale pixels, synthetic
            // gesture, or new command can come from the ACK wake-up itself.
            assertEquals(target,observe(warm).bounds["increment"])
            assertTrue(runtime.acceptsInput(opened,warm));assertFalse(runtime.renderable())
            assertTrue(observe(warm).inputs.isEmpty());assertTrue(observe(warm).clicks.isEmpty());assertNull(warm.commandTiming)
            if(touchWhileInvalid) {
                stage="one_touch_after_ack"
                val fresh=submitOnce(runtime,warm,observe(warm),priorView,refreshRelease)
                val second=requireNotNull(warm.saved)
                assertNotEquals(saved.requestId,second.requestId);assertNotEquals(saved.factUuid,second.factUuid)
                val attempts=runtime.workerAttempts
                assertEquals(listOf(saved.requestId,second.requestId),attempts.map {it.requestId})
                assertTrue(attempts.all {it.accepted==NextOperationAcceptance.COMMITTED})
                assertEquals(2,server.requests.count {it.path.endsWith("/push")})
                stage="reopen_and_replay_both"
                val terminal=pageNativeState()
                assertTrue(runtime.shutdown());reopenReference();sameAsOriginal(fresh)
                for(attempt in attempts) {
                    assertEquals(NextOperationAcceptance.REPLAYED,
                        sender(http).acceptOperation(requireNotNull(attempt.delivery)))
                    assertEquals(terminal,pageNativeState())
                }
                assertEquals(2,server.requests.count {it.path.endsWith("/push")})
                return
            }
            stage="natural_refresh_after_release";refreshRelease.complete(Unit)
            val refreshed=withTimeout(15_000) {warm.state.first {
                it.version>prior.version && it.phase==G0ShortCountPage.Phase.READY && it.view?.valid()==true
            }}
            // await only observes screenshots; it cannot schedule a Compose draw.
            observe(warm).await(refreshed.version)
            assertEquals(target,observe(warm).bounds["increment"])
            assertTrue(runtime.acceptsInput(opened,warm));assertNull(warm.commandTiming)
            assertTrue(observe(warm).inputs.isEmpty());assertTrue(observe(warm).clicks.isEmpty())
            assertTrue(runtime.renderable());assertTrue(warm.live());assertNull(warm.error);assertNull(runtime.error)
            assertTrue(observe(warm).draws.any {it.version==refreshed.version})
            requireVisiblePageText(setOf("卡片：9","首页：9 / 1000000"))
            stage="terminal";withTimeout(15_000) {runtime.awaitSynced()}
            assertEquals(1,runtime.coldStarts);assertEquals(0,runtime.pendingCount)
            assertEquals(9,pageRowCount("completions"));assertEquals(9,pageRowCount("next_acceptances"))
            assertEquals(0,pageRowCount("sync_outbox"))
            assertEquals(listOf(saved.requestId),runtime.workerAttempts.map {it.requestId})
            assertEquals(1,server.requests.count {it.path.endsWith("/push")})
            val terminal=pageNativeState();val delivery=requireNotNull(runtime.workerAttempts.single().delivery)
            assertTrue(runtime.shutdown());reopenReference();sameAsOriginal(refreshed.view!!)
            assertEquals(NextOperationAcceptance.REPLAYED,sender(http).acceptOperation(delivery))
            assertEquals(terminal,pageNativeState())
        } catch(error:Throwable) {
            failure=error
            val page=watched;val current=page?.state?.value;val runtimeState=runtime.state.value
            Log.i("G0SessionFailure",buildJsonObject {
                put("kind","refresh_draw_regression");put("stage",stage);put("touch_while_invalid",touchWhileInvalid)
                put("runtime_phase",runtimeState.phase.name);put("runtime_version",runtimeState.version)
                put("runtime_current",runtimeState.page===page);put("runtime_renderable",runtime.renderable())
                put("phase",current?.phase?.name);put("version",current?.version)
                put("live",page?.live()==true);put("valid",current?.view?.valid()==true)
                put("error_type",error.javaClass.name);put("page_error",page?.error?.javaClass?.name)
                put("runtime_error",runtime.error?.javaClass?.name)
                put("event_count",page?.events?.size ?: 0);put("draw_count",page?.let(::observe)?.draws?.size ?: 0)
                put("events",JsonArray(page?.events?.takeLast(12)?.map {buildJsonObject {
                    put("version",it.version);put("phase",it.phase.name);put("published_ns",it.publishedAt)
                }} ?: emptyList()))
                put("draws",JsonArray(page?.let(::observe)?.draws?.takeLast(12)?.map {buildJsonObject {
                    put("version",it.version);put("at_ns",it.at)
                }} ?: emptyList()))
                put("host_draw_count",hostDraws.size)
                put("host_invalid_draw_count",hostDraws.count {it.live && !it.valid})
                put("host_draws",JsonArray(hostDraws.takeLast(8).map {buildJsonObject {
                    put("at_ns",it.at);put("runtime_version",it.runtimeVersion);put("runtime_phase",it.runtimePhase)
                    put("page_version",it.pageVersion);put("phase",it.pagePhase);put("live",it.live);put("valid",it.valid)
                }}))
            }.toString())
            throw error
        } finally {
            ackRelease.complete(Unit);refreshRelease.complete(Unit)
            val cleanup=runCatching {withContext(NonCancellable) {
                runtime.shutdown();job.cancelAndJoin()
                activity.scenario.onActivity {host?.viewTreeObserver?.takeIf {it.isAlive}?.removeOnDrawListener(listener)}
            }}.exceptionOrNull()
            if(cleanup!=null) {failure?.let {it.addSuppressed(cleanup)} ?: throw cleanup}
        }
    }
}
