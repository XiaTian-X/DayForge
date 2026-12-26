package com.dayforge.ui.companion

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.unit.dp
import com.dayforge.data.companion.CompanionMode
import com.dayforge.data.companion.CompanionTemperament
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive

internal const val WRITE_QUIET_MS = 12_000L
internal const val TIMER_QUIET_MS = 75_000L

/** Identity is the admitted operation or active timer session, never an elapsed second. */
internal data class QuietTarget(val source: Any, val pose: String, val revision: Long) {
    val intervalMillis: Long get() = if (source is CompanionAttempt) WRITE_QUIET_MS else TIMER_QUIET_MS
}

/** This subtree alone reads animation frames. No effect runs on a hidden or unplaced stage. */
@Composable
internal fun CompanionStageArt(visit: CompanionVisit, display: CompanionDisplay, frame: CompanionStageFrame,
    interrupted: Boolean, modifier: Modifier) {
    if (!display.knownCast || display.loadingAppearance) return
    val actor = display.actor
    if (actor == null) {
        CompanionArt(importedPose(frame.pose, frame.operationPose), display.appearance, 64.dp, modifier)
        return
    }
    val scale = rememberCoroutineScope().coroutineContext[MotionDurationScale]
    val amount = quietMotion(visit, display, frame.pose, interrupted, scale?.scaleFactor ?: 1f, frame.quiet)
    CompanionActorArt(actor, display.temperament ?: CompanionTemperament.QUIET, frame.pose, 64.dp,
        modifier, frame.busy, frame.timerPose, frame.operationPose, amount, frame.event,
        leaf = display.wearsLeaf(), stage = frame.node)
}

@Composable
internal fun quietMotion(visit: CompanionVisit, display: CompanionDisplay, pose: String,
    interrupted: Boolean, durationScale: Float, origin: QuietTarget? = visit.quietTarget(pose)): Float {
    if (!display.autonomousMotion || display.mode != CompanionMode.FULL || !display.builtinAppearance ||
        display.appearance != null || display.loadingAppearance || interrupted || durationScale <= 0f ||
        !display.live()) return 0f
    val target = origin ?: return 0f
    val role = display.modeRead ?: display
    return quietPulse(Triple(visit, role, target), target.intervalMillis) {
        display.live() && visit.quietTarget(pose) == target
    }
}

@Composable
internal fun quietPulse(identity: Any, intervalMillis: Long, current: () -> Boolean): Float {
    val position = remember(identity) { Animatable(0f) }
    LaunchedEffect(position) {
        while (isActive) {
            delay(intervalMillis)
            // Re-check a source that can expire outside the Compose snapshot.
            if (!current()) break
            position.animateTo(1f, tween(440))
            position.animateTo(0f, tween(640))
        }
    }
    return position.value
}
