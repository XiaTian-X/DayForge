package com.dayforge.ui.companion

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import com.dayforge.data.local.DatabaseObjectSelection

/** Only acknowledge results after this same foreground destination actually observes its new rows. */
@Composable
internal fun <T> ObserveCompanionProgressRead(visit: CompanionVisit?, rows: T,
    observe: (T, (Long, DatabaseObjectSelection?) -> Unit) -> Unit) {
    if (visit == null || visit.problems.isEmpty()) return
    val focused = LocalWindowInfo.current.isWindowFocused
    val resumed = LocalLifecycleOwner.current.lifecycle.currentStateAsState().value == Lifecycle.State.RESUMED
    LaunchedEffect(visit, rows, focused, resumed) {
        if (focused && resumed) observe(rows, visit::progressObserved)
    }
}
