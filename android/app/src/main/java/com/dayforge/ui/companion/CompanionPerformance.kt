package com.dayforge.ui.companion

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.unit.Dp
import com.dayforge.data.companion.CompanionActor
import com.dayforge.data.companion.CompanionTemperament

internal val LocalInquiryCast = compositionLocalOf<CompanionDisplay?> { null }

/** Only the original pack vocabulary is legal for installed images. */
internal fun importedPose(pose: String, operationPose: String? = null): String = when (pose) {
    "writing", "counting", "removing" -> "writing"
    "count_mark", "timer_focus", "timer_pause", "concerned", "celebrate" -> pose
    "timer_saved", "metric_saved" -> "celebrate"
    "listening" -> when (operationPose) {
        "timer_pause", "timer_focus" -> operationPose
        "writing", "counting" -> "writing"
        else -> "idle"
    }
    else -> "idle"
}

internal val CompanionAttempt.operationPose: String? get() = when (phase) {
    CompanionPhase.REMOVING, CompanionPhase.CHECK_UNDO_READING, CompanionPhase.COUNT_UNDO_READING,
    CompanionPhase.UNDONE, CompanionPhase.UNDO_REFRESH_FAILED -> "removing"
    CompanionPhase.CHECK_UNCHANGED_READING, CompanionPhase.NO_CHANGE,
    CompanionPhase.ALREADY_RECORDED, CompanionPhase.UNCHANGED_REFRESH_FAILED -> null
    else -> when {
        phase == CompanionPhase.WRITING && intent == CompanionIntent.REMOVE -> "removing"
        activity == CompanionActivity.CHECK -> "writing"
        activity == CompanionActivity.COUNT -> "counting"
        else -> null
    }
}

internal val CompanionSubject.operationPose: String? get() = when {
    attempt != null -> attempt.operationPose
    verifyingTimer || endedElsewhere -> null
    paused -> "timer_pause"
    else -> "timer_focus"
}

/** The business result, not the icon, decides whether a mark may appear. */
internal fun CompanionAttempt.performancePose(): String = when (phase) {
    CompanionPhase.WRITING -> operationPose ?: "idle"
    CompanionPhase.REMOVING -> "removing"
    CompanionPhase.SAVED -> when (activity) {
        CompanionActivity.CHECK -> if (hasSavedReceipt) "celebrate" else "idle"
        CompanionActivity.COUNT -> "idle"
        CompanionActivity.TIMER -> if (durationSeconds != null && hasSavedReceipt) "timer_saved" else "idle"
        CompanionActivity.METRIC -> "metric_saved"
    }
    CompanionPhase.COUNT_SAVED -> if (activity == CompanionActivity.COUNT && hasSavedReceipt) "count_mark" else "idle"
    CompanionPhase.UNDONE -> "undone"
    CompanionPhase.ALREADY_RECORDED, CompanionPhase.NO_CHANGE -> "unchanged"
    CompanionPhase.ABANDONED -> "abandoned"
    CompanionPhase.CHECK_ADD_READING, CompanionPhase.CHECK_UNDO_READING,
    CompanionPhase.CHECK_UNCHANGED_READING, CompanionPhase.COUNT_ADD_READING,
    CompanionPhase.COUNT_UNDO_READING -> "waiting"
    else -> phase.pose
}

internal val CompanionTemperament.beatMillis: Int get() = when (this) {
    CompanionTemperament.CALM -> 520
    CompanionTemperament.HURRIED -> 350
    CompanionTemperament.PLAYFUL -> 460
    CompanionTemperament.GENTLE -> 600
    CompanionTemperament.TACITURN -> 300
    CompanionTemperament.SHY -> 620
    CompanionTemperament.QUIET -> 360
}

/** Both the fictional stage and the real host share the same motion, props and resting frame.
 * A null event means hold the current pose, including when the host lost its safe placement. */
@Composable
internal fun CompanionActorArt(
    actor: CompanionActor, temperament: CompanionTemperament, pose: String, size: Dp,
    modifier: Modifier = Modifier, busy: Boolean = false, timerPose: String? = null,
    operationPose: String? = null, motion: Float = 0f, event: Any? = null,
    leaf: Boolean = false, stage: GrowthStage? = null
) {
    val scale = rememberCoroutineScope().coroutineContext[MotionDurationScale]
    val animate = (scale?.scaleFactor ?: 1f) > 0f
    val beat = remember(actor, temperament, pose, event) {
        Animatable(if (animate && event != null) 0f else 1f)
    }
    LaunchedEffect(beat, animate) {
        if (!animate) beat.snapTo(1f)
        else if (beat.value < 1f) beat.animateTo(1f, tween(temperament.beatMillis, easing = LinearEasing))
    }
    CompanionPerformer(actor, temperament, pose, modifier.size(size), busy, timerPose, operationPose,
        if (animate) motion else 0f, if (animate) beat.value else 1f, leaf, stage)
}
