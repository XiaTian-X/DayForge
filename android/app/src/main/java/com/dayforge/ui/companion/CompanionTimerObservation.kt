package com.dayforge.ui.companion

import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import com.dayforge.data.local.DatabaseEpochValue
import com.dayforge.data.local.DatabaseObjectSelection
import com.dayforge.data.repository.TimerTerminalFeedback
import com.dayforge.domain.model.ActiveTimerState
import kotlinx.coroutines.flow.Flow

private class WatchedTimer(val active: ActiveTimerState, val selection: DatabaseObjectSelection, val name: String,
    val inspect: () -> Unit) {
    var requested = false
}

/** Keep the old session across the active-card removal/switch. A terminal notification has no replay. */
@Composable
internal fun rememberTimerCompanion(visit: CompanionVisit?, active: ActiveTimerState?, selection: DatabaseObjectSelection?,
    name: String?, results: Flow<DatabaseEpochValue<TimerTerminalFeedback>>, inspect: () -> Unit): () -> Unit {
    val watched = remember(visit) { linkedMapOf<String, WatchedTimer>() }
    var pending by remember(visit) { mutableStateOf<Pair<WatchedTimer, TimerTerminalFeedback>?>(null) }
    val session = active?.authority?.sessionUuid ?: active?.legacyClaim?.sessionUuid
    val sequence = active?.authority?.nextSequence ?: active?.legacyClaim?.nextSequence
    val originalInspect by rememberUpdatedState(inspect)
    if (visit != null && active != null && selection != null && name != null && session != null && sequence != null &&
        selection.uuid == (active.authority?.habitUuid ?: active.legacyClaim?.identity?.habitUuid)) {
        DisposableEffect(visit, session, sequence, selection.uuid) {
            val callback = originalInspect
            watched[session] = WatchedTimer(active, selection, name, callback)
            if (watched.size > 2) watched.remove(watched.keys.first())
            onDispose { }
        }
    }
    val focused = LocalWindowInfo.current.isWindowFocused
    val lifecycle by LocalLifecycleOwner.current.lifecycle.currentStateAsState()
    val visible by rememberUpdatedState(focused && lifecycle == Lifecycle.State.RESUMED)
    LaunchedEffect(visit, results) {
        if (visit != null) results.collect { frame ->
            val value = frame.value
            val tracked = watched[value.sessionUuid]
            if (tracked != null && value.matches(tracked.active) && tracked.selection.publication.isCurrentInMemory() &&
                frame.publication.isCurrentInMemory()) {
                if (value.outcome != TimerTerminalFeedback.Unknown) watched.remove(value.sessionUuid)
                if (visible || tracked.requested) pending = tracked to value
            }
        }
    }
    LaunchedEffect(visit, pending, focused, lifecycle) {
        val (tracked, result) = pending ?: return@LaunchedEffect
        if (focused && lifecycle == Lifecycle.State.RESUMED) {
            pending = null
            visit?.request(tracked.selection, tracked.name, CompanionActivity.TIMER, inspect = tracked.inspect)?.terminal(result)
        }
    }
    return { session?.let { watched[it]?.requested = true } }
}
