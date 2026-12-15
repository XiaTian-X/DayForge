package com.dayforge.data.repository

import android.app.KeyguardManager
import android.graphics.Bitmap
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import android.view.Display
import android.view.FrameMetrics
import android.view.PixelCopy
import android.view.View
import android.view.ViewTreeObserver
import android.view.Window
import androidx.activity.ComponentActivity
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.findViewTreeLifecycleOwner
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withContext

/** Per-page diagnostic observer. Only an actually drawn, current command's anonymous
 * busy marker is recorded. Generic loading and saved/result frames use other observers.
 */
internal class G0HouseholdFeedbackObservation {
    data class Draw(val version:Long,val commandVersion:Long,val phase:G0HouseholdCountPage.Phase,
        val at:Long,val knownCommitAt:Long)
    val pixels=G0ScreenObservation()
    val draws=java.util.concurrent.CopyOnWriteArrayList<Draw>()
    internal fun drawn(state:G0HouseholdCountPage.State,timing:G0HouseholdCountPage.CommandTiming) {
        if(draws.none {it.version==state.version}) {
            pixels.drawn(state.version)
            val frame=pixels.draws.single {it.version==state.version}
            draws+=Draw(state.version,timing.firstStateVersion,state.phase,frame.at,timing.knownCommitAt)
        }
    }
}

/** Pixel witnesses for semantic feedback, never its authorization. Each draw binds
 * the current state and the independently identified accepted or refused command. */
internal class G0HouseholdCommandFeedbackObservation {
    enum class Kind { NOTICE, ATTEMPT }
    data class Draw(val kind:Kind,val stateVersion:Long,val firstStateVersion:Long,val requestId:String,
        val firstSequence:Long?,val attemptSequence:Long?,val count:Long?,val requestedHabitUuid:String?,val at:Long)
    val noticePixels=G0ScreenObservation()
    val attemptPixels=G0ScreenObservation()
    val draws=java.util.concurrent.CopyOnWriteArrayList<Draw>()
    fun noticeTarget(runtime:G0HouseholdCountRuntime,outer:G0HouseholdCountRuntime.State,
        state:G0HouseholdCountPage.State):G0ScreenObservation.Target? {
        val notice=state.commitNotice ?: return null
        return G0ScreenObservation.Target(noticePixels,state.version) {
            state.commitNotice===notice && runtime.commandFeedbackRenderable(outer,state)
        }
    }
    fun attemptTarget(runtime:G0HouseholdCountRuntime,outer:G0HouseholdCountRuntime.State,
        state:G0HouseholdCountPage.State):G0ScreenObservation.Target? {
        val attempt=state.attemptReceipt ?: return null
        return G0ScreenObservation.Target(attemptPixels,state.version) {
            state.attemptReceipt===attempt && runtime.commandFeedbackRenderable(outer,state)
        }
    }
    /** Strengthen the existing terminal pixel check. All required markers must
     * come from the same actual screenshot and still-authorized page revision. */
    suspend fun awaitResult(runtime:G0HouseholdCountRuntime,page:G0HouseholdCountPage,
        seen:G0ScreenObservation,requireNotice:Boolean):G0ScreenObservation.Seen =
        G0ScreenObservation.awaitTogether {
            val outer=runtime.state.value;val state=page.state.value;val view=state.view
            if(outer.page!==page || outer.phase!=G0HouseholdCountRuntime.Phase.OPEN ||
                !page.live() || state.phase!=G0HouseholdCountPage.Phase.RESULT || view==null || !view.valid())
                return@awaitTogether null
            val targets=mutableListOf(G0ScreenObservation.Target(seen,state.version) {
                runtime.state.value===outer && runtime.renderable() && page.live() && page.state.value===state && view.valid()
            })
            if(requireNotice)targets+=requireNotNull(noticeTarget(runtime,outer,state))
            if(state.attemptReceipt!=null)targets+=requireNotNull(attemptTarget(runtime,outer,state))
            targets
        }

    /** Supplemental sampling for short-lived results between whole-screen polls.
     * A frame commit only starts a copy. Only actual versioned pixels in the
     * focused, visible window are evidence. No callback changes page state. */
    suspend fun watchResults(host:ComponentActivity,runtime:G0HouseholdCountRuntime,page:G0HouseholdCountPage,
        seen:G0ScreenObservation,requireNotice:Boolean,
        observed:(G0HouseholdCountPage.State,Long,Long)->Unit)=withContext(Dispatchers.Main.immediate) {
        val window=host.window;val decor=window.decorView;val tree=decor.viewTreeObserver
        val handler=Handler(Looper.getMainLooper())
        val power=requireNotNull(host.getSystemService(PowerManager::class.java))
        val keyguard=requireNotNull(host.getSystemService(KeyguardManager::class.java))
        val commits=Channel<Long>(Channel.CONFLATED)
        var focusEpoch=0L
        val focus=ViewTreeObserver.OnWindowFocusChangeListener {focusEpoch++}
        // ViewRoot takes the frame-commit callbacks before dispatching onDraw.
        // Register during pre-draw so an isolated single frame is enough.
        val draw=ViewTreeObserver.OnPreDrawListener {
            val state=page.state.value
            if(state.phase==G0HouseholdCountPage.Phase.RESULT && decor.hasWindowFocus()) {
                val signal=Runnable {commits.trySend(state.version)}
                if(Build.VERSION.SDK_INT>=29 && decor.isHardwareAccelerated)tree.registerFrameCommitCallback(signal)
                else decor.post(signal)
            }
            true
        }
        fun visible():Boolean {
            if(host.lifecycle.currentState!=Lifecycle.State.RESUMED || host.window!==window ||
                !decor.isAttachedToWindow || !decor.isShown || !decor.hasWindowFocus() ||
                decor.windowVisibility!=View.VISIBLE || decor.alpha!=1f || decor.display?.state!=Display.STATE_ON ||
                !power.isInteractive || keyguard.isKeyguardLocked)return false
            if(Build.VERSION.SDK_INT>=29 && android.view.inspector.WindowInspector.getGlobalWindowViews().any {
                it!==decor && it.isAttachedToWindow && it.isShown && it.windowVisibility==View.VISIBLE
            })return false
            val viewport=android.graphics.Rect().also(decor::getWindowVisibleDisplayFrame)
            val location=IntArray(2).also(decor::getLocationOnScreen)
            val home=seen.bounds["viewport:home"] ?: return false
            val marker=seen.bounds["viewport:marker"] ?: return false
            return viewport.contains(location[0]+marker.left.toInt(),location[1]+marker.top.toInt(),
                location[0]+home.right.toInt(),location[1]+home.bottom.toInt())
        }
        tree.addOnWindowFocusChangeListener(focus);tree.addOnPreDrawListener(draw)
        var matchedVersion=-1L
        try {
            for(version in commits) {
                val state=page.state.value;val outer=runtime.state.value
                if(version==matchedVersion || version!=state.version || outer.page!==page ||
                    state.phase!=G0HouseholdCountPage.Phase.RESULT || state.view==null || !visible())continue
                val epoch=focusEpoch
                val targets=mutableListOf(G0ScreenObservation.Target(seen,version) {
                    runtime.state.value===outer && runtime.renderable() && page.live() &&
                        page.state.value===state && state.view.valid()
                })
                if(requireNotice)targets+=requireNotNull(noticeTarget(runtime,outer,state))
                if(state.attemptReceipt!=null)targets+=requireNotNull(attemptTarget(runtime,outer,state))
                if(targets.any {!it.valid()})continue
                // The feedback strips lie above the page marker. Preserve window
                // coordinates for the original exact pixel matcher, omit the rest.
                val marker=seen.bounds["viewport:marker"] ?: continue
                val strip=android.graphics.Rect(0,0,decor.width,kotlin.math.ceil(marker.bottom).toInt())
                if(strip.isEmpty || strip.bottom>decor.height)continue
                val image=Bitmap.createBitmap(strip.width(),strip.height(),Bitmap.Config.ARGB_8888)
                val result=CompletableDeferred<Int>()
                val start=SystemClock.elapsedRealtimeNanos()
                try {
                    PixelCopy.request(window,strip,image,{result.complete(it)},handler)
                } catch(problem:Throwable) {
                    image.recycle();throw problem
                }
                try {
                    val status=result.await();val end=SystemClock.elapsedRealtimeNanos()
                    val matched=status==PixelCopy.SUCCESS && focusEpoch==epoch && visible() &&
                        seen.bounds["viewport:marker"]==marker && G0ScreenObservation.matchesTogether(image,targets)
                    Log.i("G0WindowPixels","version=$version after=${page.state.value.version} status=$status " +
                        "start_ns=$start end_ns=$end matched=$matched")
                    if(matched) {matchedVersion=version;observed(state,start,end)}
                } finally {
                    // On cancellation the platform may still be writing the bitmap.
                    result.invokeOnCompletion {image.recycle()}
                }
            }
        } finally {
            if(tree.isAlive) {tree.removeOnPreDrawListener(draw);tree.removeOnWindowFocusChangeListener(focus)}
            commits.close()
        }
    }
    internal fun drawn(kind:Kind,state:G0HouseholdCountPage.State) {
        if(draws.any {it.kind==kind && it.stateVersion==state.version})return
        val pixels=if(kind==Kind.NOTICE)noticePixels else attemptPixels
        pixels.drawn(state.version)
        val at=pixels.draws.single {it.version==state.version}.at
        val active=requireNotNull(state.intent)
        val attempt=state.attemptReceipt.takeIf {kind==Kind.ATTEMPT}
        draws+=Draw(kind,state.version,active.firstStateVersion,active.command.requestId,
            attempt?.firstSequence,attempt?.sequence,attempt?.count,attempt?.requestedHabitUuid,at)
    }
}

private class ResultFrame {
    var traversal:Long?=null
    var drawn:Long?=null
    var delivered=false
}

/** Draw records which traversal included this result. Only a subsequent
 * window frame commit can free the slot. The sampler has no role here. */
@Composable
private fun resultFrame(page:G0HouseholdCountPage,state:G0HouseholdCountPage.State,
    inputAllowed:()->Boolean):ResultFrame {
    val view=LocalView.current
    val frame=remember(view,page,state.version) {ResultFrame()}
    val allowed by rememberUpdatedState(inputAllowed)
    DisposableEffect(frame) {
        val tree=view.viewTreeObserver
        var active=true
        fun delivered(traversal:Long) {
            // The required metric dialog may take focus during this frame. A committed
            // page remains committed behind it. Focus is checked for input and sampling,
            // and a frame callback alone never proves visibility.
            if(!active || frame.delivered || frame.drawn!=traversal || !view.isAttachedToWindow ||
                !view.isShown || view.display?.state!=Display.STATE_ON ||
                page.state.value!==state || state.view?.valid()!=true || !allowed())return
            page.resultFrameCommitted(state)
            frame.delivered=true
            Log.i("G0HouseholdFrame","version=${state.version} committed_ns=${SystemClock.elapsedRealtimeNanos()}")
        }
        val listener=ViewTreeObserver.OnPreDrawListener {
            if(!frame.delivered) {
                val traversal=System.nanoTime()
                frame.traversal=traversal
                if(Build.VERSION.SDK_INT>=29 && view.isHardwareAccelerated)
                    tree.registerFrameCommitCallback {delivered(traversal)}
            }
            true
        }
        // API 26–28 report completed hardware frames via the original window.
        val legacy=if(Build.VERSION.SDK_INT<29) (view.findViewTreeLifecycleOwner() as ComponentActivity).window else null
        val metrics=Window.OnFrameMetricsAvailableListener {_,data,_->
            val started=data.getMetric(FrameMetrics.VSYNC_TIMESTAMP)
            val duration=data.getMetric(FrameMetrics.TOTAL_DURATION)
            frame.drawn?.let {at->if(started>0 && duration>0 && at in started..(started+duration))delivered(at)}
        }
        legacy?.addOnFrameMetricsAvailableListener(metrics,Handler(Looper.getMainLooper()))
        tree.addOnPreDrawListener(listener)
        onDispose {
            active=false
            if(tree.isAlive)tree.removeOnPreDrawListener(listener)
            legacy?.removeOnFrameMetricsAvailableListener(metrics)
        }
    }
    return frame
}

private class CountPress {var downUptimeMs:Long?=null}

/** Explicit G0 household view: two cards and the home summary share one verified
 * version. Generic progress has a fixed slot; it never claims a successful save. */
@Composable
internal fun G0HouseholdCountScreen(page:G0HouseholdCountPage,seen:G0ScreenObservation,
    arrival:G0HouseholdArrivalObservation?=null,commandFeedback:Boolean=false,
    reportBusy:Boolean=commandFeedback,
    inputAllowed:()->Boolean={false},countAction:((String,Boolean)->Boolean)?=null) {
    key(page) {
        val hostView=LocalView.current
        val state=page.state.collectAsState().value
        val frame=if(reportBusy && state.phase==G0HouseholdCountPage.Phase.RESULT)
            resultFrame(page,state,inputAllowed) else null
        DisposableEffect(page) {onDispose {page.detach()}}
        fun current()=page.live() && page.state.value.version==state.version &&
            (state.view==null || state.view.valid())
        Column(Modifier.fillMaxWidth().padding(12.dp)) {
            HouseholdMarker(seen,state.version,::current)
            Text("家庭计数 · G0隔离验证")
            val view=state.view?.takeIf {current()}
            state.members.forEachIndexed {index,id->
                val card=view?.cards?.get(id)
                Box(Modifier.fillMaxWidth().height(40.dp).drawWithContent {if(current())drawContent()}) {
                    Text(card?.let {"${it.habit.name}：${it.history.todayQuantity} / ${it.history.todayPolicy!!.targetValue}"}
                        ?: "计数${index+1}核验中")
                }
                // Keep the same click target across SAVING -> SAVED -> RESULT.
                // A transient disabled recomposition can cancel a delivered DOWN.
                val busyPhases=setOf(G0HouseholdCountPage.Phase.VERIFYING,G0HouseholdCountPage.Phase.SAVING,
                    G0HouseholdCountPage.Phase.SAVED)
                val enabled=page.live() && (state.phase in setOf(G0HouseholdCountPage.Phase.READY,G0HouseholdCountPage.Phase.RESULT) ||
                    (reportBusy && state.phase in busyPhases))
                val press=remember(page,id) {CountPress()}
                Button(onClick={
                    seen.clicked("increment:$id")
                    if(!reportBusy || (hostView.hasWindowFocus() && inputAllowed())) {
                        val down=press.downUptimeMs
                        if(reportBusy && down!=null && page.refuseEarlierPress(id,down))return@Button
                        if(countAction==null)page.increment(id,reportBusy=reportBusy) else countAction(id,reportBusy)
                    }
                },enabled=enabled,
                    modifier=Modifier.then(if(!reportBusy)Modifier else Modifier.pointerInput(press) {
                        awaitEachGesture {
                            val down=awaitFirstDown(requireUnconsumed=false,pass=PointerEventPass.Initial)
                            press.downUptimeMs=down.uptimeMillis
                            try {
                                while(awaitPointerEvent(PointerEventPass.Final).changes.any {it.pressed}) { /* observe only */ }
                            } finally {press.downUptimeMs=null}
                        }
                    }).onGloballyPositioned {
                        seen.bounds["increment:$id"]=it.boundsInWindow()
                        seen.bounds["viewport:increment:$id"]=Rect(it.positionInWindow(),Size(it.size.width.toFloat(),it.size.height.toFloat()))
                    }
                        .then(if(arrival==null)Modifier else Modifier.drawWithContent {
                            drawContent()
                            arrival.buttonDrawn(id,state,page.commandTiming?.firstStateVersion,enabled,current())
                        })) {
                    Text("记录${index+1}一次")
                }
            }
            Box(Modifier.fillMaxWidth().height(40.dp).onGloballyPositioned {
                    seen.bounds["viewport:home"]=Rect(it.positionInWindow(),Size(it.size.width.toFloat(),it.size.height.toFloat()))
                }
                .drawWithContent {if(current()) {
                    drawContent()
                    if(frame!=null && current())frame.drawn=frame.traversal
                }}) {
                Text(view?.let {v->"首页："+state.members.joinToString("，") {id->
                    v.cards.getValue(id).let {"${it.habit.name}=${it.history.todayQuantity}"}
                }} ?: "首页核验中")
            }
            Box(Modifier.fillMaxWidth().height(32.dp)) {
                Text(when(state.phase) {
                    G0HouseholdCountPage.Phase.SAVED,G0HouseholdCountPage.Phase.RESULT->if(commandFeedback)" " else "已保存"
                    G0HouseholdCountPage.Phase.RECOVERY->"需要核验结果，请勿重复记录"
                    else->" "
                })
            }
        }
    }
}

@Composable
internal fun G0HouseholdCountRuntimeScreen(runtime:G0HouseholdCountRuntime,seen:G0ScreenObservation,
    pageSeen:(G0HouseholdCountPage)->G0ScreenObservation,
    feedbackSeen:((G0HouseholdCountPage)->G0HouseholdFeedbackObservation)?=null,
    arrivalSeen:((G0HouseholdCountPage)->G0HouseholdArrivalObservation)?=null,
    commandFeedback:Boolean=false,commandSeen:((G0HouseholdCountPage)->G0HouseholdCommandFeedbackObservation)?=null,
    countAction:((G0HouseholdCountPage,String,Boolean)->Boolean)?=null,
    reportBusy:Boolean=commandFeedback) {
    val state=runtime.state.collectAsState().value
    val page=state.page
    G0VisibleTestWindow()
    val pageState=page?.let {key(it) {it.state.collectAsState().value}}
    val changes=page?.let {runtime.displayChanges()}
    val observedChange=changes?.let {key(page) {it.collectAsState().value}}
    val feedback=page?.let {key(it) {remember(it,feedbackSeen) {feedbackSeen?.invoke(it) ?: G0HouseholdFeedbackObservation()}}}
    val arrival=page?.let {key(it) {remember(it,arrivalSeen) {arrivalSeen?.invoke(it)}}}
    val commandObservation=page?.let {key(it) {remember(it,commandSeen) {
        commandSeen?.invoke(it) ?: G0HouseholdCommandFeedbackObservation()
    }}}
    fun currentFrame():Boolean = page!=null && pageState!=null &&
        runtime.state.value.version==state.version && runtime.state.value.page===page &&
        page.state.value.version==pageState.version && changes?.value==observedChange && runtime.renderable()
    DisposableEffect(runtime) {onDispose {runtime.leavePage()}}
    // In edge-to-edge windows the first visible frame marker must clear system bars and the cutout.
    MaterialTheme {Surface(Modifier.fillMaxSize()) {Column(Modifier.safeDrawingPadding().padding(16.dp)) {
        HouseholdMarker(seen,state.version) {state.phase!=G0HouseholdCountRuntime.Phase.OPEN || currentFrame()}
        when(state.phase) {
            G0HouseholdCountRuntime.Phase.NEW,G0HouseholdCountRuntime.Phase.BUSY->{
                if(state.phase==G0HouseholdCountRuntime.Phase.BUSY)Text("正在结束上一次准备")
                HouseholdButton("open","打开家庭页面",seen) {runtime.openPage()}
            }
            G0HouseholdCountRuntime.Phase.LOADING->{
                Text("正在准备家庭页面")
                HouseholdButton("leave","取消",seen) {runtime.leavePage()}
            }
            G0HouseholdCountRuntime.Phase.OPEN->{
                HouseholdButton("leave","返回",seen) {runtime.leavePage()}
                // This fixed, anonymous slot is outside every private-content guard.
                // Its own draw check retains runtime/page/command identity and the
                // continuous authority lifetime; no gate hint authorizes it.
                // Precommit busy and postcommit notice are mutually exclusive and
                // share one slot. The separate refusal slot never implies a save.
                Box(Modifier.fillMaxWidth().height(44.dp)) {
                    HouseholdBusyFeedback(runtime,state,pageState,feedback)
                    HouseholdCommandFeedback(runtime,state,pageState,commandObservation,commandFeedback,
                        G0HouseholdCommandFeedbackObservation.Kind.NOTICE)
                }
                // Refusal is independent from whether successful saves have a dedicated notice.
                HouseholdCommandFeedback(runtime,state,pageState,commandObservation,reportBusy,
                    G0HouseholdCommandFeedbackObservation.Kind.ATTEMPT)
                Box(Modifier.fillMaxWidth().height(24.dp)) {if(!currentFrame())Text("正在核验页面")}
                page?.let {currentPage->
                    // Keep the page composed while invalid, so its owned observer
                    // can publish a new version. The gate flow only wakes drawing.
                    Box(Modifier.drawWithContent {
                        val allowed=currentFrame()
                        pageState?.let {arrival?.privateDrawn(state.version,it,currentPage.commandTiming?.firstStateVersion,allowed)}
                        if(allowed)drawContent()
                    }) {
                        G0HouseholdCountScreen(currentPage,pageSeen(currentPage),arrival,commandFeedback,reportBusy,
                            inputAllowed={runtime.acceptsInput(state,currentPage)},
                            countAction=countAction?.let {action->{id,reportBusy->action(currentPage,id,reportBusy)}})
                    }
                }
            }
            G0HouseholdCountRuntime.Phase.LEAVING,G0HouseholdCountRuntime.Phase.AWAY->{
                Text(if(state.phase==G0HouseholdCountRuntime.Phase.LEAVING)"正在结束页面操作" else "已离开家庭页面")
                HouseholdButton("reopen","重新打开",seen) {runtime.openPage()}
            }
            G0HouseholdCountRuntime.Phase.RECOVERY->Text("需要核验结果，请勿重复记录")
            G0HouseholdCountRuntime.Phase.CLOSED->Text("已关闭家庭会话")
        }
    }}}
}

@Composable
private fun HouseholdCommandFeedback(runtime:G0HouseholdCountRuntime,outer:G0HouseholdCountRuntime.State,
    state:G0HouseholdCountPage.State?,seen:G0HouseholdCommandFeedbackObservation?,enabled:Boolean,
    kind:G0HouseholdCommandFeedbackObservation.Kind) {
            val target=if(!enabled || state==null || seen==null)null else when(kind) {
                G0HouseholdCommandFeedbackObservation.Kind.NOTICE->seen.noticeTarget(runtime,outer,state)
                G0HouseholdCommandFeedbackObservation.Kind.ATTEMPT->seen.attemptTarget(runtime,outer,state)
            }
            fun allowed()=target?.valid?.invoke()==true
            Column(Modifier.fillMaxWidth().height(44.dp).drawWithContent {if(allowed())drawContent()}) {
                val pixels=target?.observation
                Box(Modifier.fillMaxWidth().height(12.dp).onGloballyPositioned {pixels?.placed(it.boundsInWindow())}
                    .drawWithContent {
                        if(allowed()) {
                            val current=requireNotNull(state);val observation=requireNotNull(seen);val marker=requireNotNull(pixels)
                            observation.drawn(kind,current);val width=size.width/26
                            for(i in 0 until 26)drawRect(when(i) {0->Color.Magenta;25->Color.Cyan
                                else->if((marker.encodedVersion(current.version) shr(i-1)) and 1L==1L)Color.White else Color.Black},
                                Offset(i*width,0f),Size(width+0.1f,size.height))
                        }
                    })
                Text(if(!allowed())" " else when(kind) {
                    G0HouseholdCommandFeedbackObservation.Kind.NOTICE->if(state?.phase==G0HouseholdCountPage.Phase.SAVED)
                        "上一笔已保存在此设备，正在更新" else "上一笔已保存在此设备"
                    G0HouseholdCommandFeedbackObservation.Kind.ATTEMPT->state?.attemptReceipt?.let {
                        if(it.count==1L)"本次点击未记录，请稍后再试" else "刚才${it.count}次点击未记录，请稍后再试"
                    } ?: " "
                })
            }
}

@Composable
private fun HouseholdBusyFeedback(runtime:G0HouseholdCountRuntime,outer:G0HouseholdCountRuntime.State,
    state:G0HouseholdCountPage.State?,seen:G0HouseholdFeedbackObservation?) {
    val timing=outer.page?.commandTiming
    fun allowed()=state!=null && timing!=null && seen!=null && runtime.feedbackRenderable(outer,state,timing)
    Column(Modifier.fillMaxWidth().height(44.dp).drawWithContent {if(allowed())drawContent()}) {
        Box(Modifier.fillMaxWidth().height(12.dp).onGloballyPositioned {seen?.pixels?.placed(it.boundsInWindow())}.drawWithContent {
            if(allowed()) {
                val current=requireNotNull(state);val observation=requireNotNull(seen)
                observation.drawn(current,requireNotNull(timing));val width=size.width/26
                for(i in 0 until 26)drawRect(when(i) {0->Color.Magenta;25->Color.Cyan
                    else->if((observation.pixels.encodedVersion(current.version) shr(i-1)) and 1L==1L)Color.White else Color.Black},
                    Offset(i*width,0f),Size(width+0.1f,size.height))
            }
        })
        Text(if(allowed())when(state?.phase) {
            G0HouseholdCountPage.Phase.VERIFYING->"正在核验，请稍候"
            G0HouseholdCountPage.Phase.SAVING->"正在保存"
            else->" "
        } else " ")
    }
}

@Composable
private fun HouseholdButton(key:String,label:String,seen:G0ScreenObservation,action:()->Unit) {
    Button(onClick={seen.clicked(key);action()},modifier=Modifier.onGloballyPositioned {
        seen.bounds[key]=it.boundsInWindow()
    }) {Text(label)}
}

@Composable
private fun HouseholdMarker(seen:G0ScreenObservation,version:Long,allowed:()->Boolean) {
    Box(Modifier.fillMaxWidth().height(12.dp).onGloballyPositioned {
        val bounds=it.boundsInWindow();seen.placed(bounds);seen.bounds["viewport:marker"]=bounds
    }.drawWithContent {
        if(allowed()) {
            seen.drawn(version);val width=size.width/26
            for(i in 0 until 26)drawRect(when(i) {0->Color.Magenta;25->Color.Cyan
                else->if((seen.encodedVersion(version) shr(i-1)) and 1L==1L)Color.White else Color.Black},
                Offset(i*width,0f),Size(width+0.1f,size.height))
        }
    })
}
