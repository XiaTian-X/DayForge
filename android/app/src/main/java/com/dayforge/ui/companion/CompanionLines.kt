package com.dayforge.ui.companion

import android.content.res.Resources
import androidx.annotation.StringRes
import com.dayforge.R
import com.dayforge.data.companion.CompanionActor
import com.dayforge.data.companion.CompanionTemperament

/**
 * Optional asides for the verified pose. The card owns the fact, name, unit and announcement.
 * A null actor means a loaded pack with unknown props. A null line is intentional silence.
 */
internal fun companionLine(
    resources: Resources,
    actor: CompanionActor?,
    temperament: CompanionTemperament,
    pose: String,
    busy: Boolean = false,
    operationPose: String? = null
): String? {
    // A capped reversal uses only the original card's directional wording.
    if (operationPose == "removing" && (pose == "waiting" || pose == "listening")) return null
    val cue = when (pose) {
        "writing" -> if (busy) Cue.BUSY_WRITE else Cue.WRITE
        "counting" -> if (busy) Cue.BUSY_COUNT else Cue.COUNT
        "listening" -> when (operationPose) {
            "writing" -> Cue.ASK_WRITE
            "counting" -> Cue.ASK_COUNT
            "timer_focus" -> Cue.ASK_FOCUS
            "timer_pause" -> Cue.ASK_PAUSE
            else -> Cue.ASK
        }
        "waiting" -> Cue.WAITING
        "concerned" -> Cue.CONCERN
        // These cues refer to one confirmed addition, even during an overlap.
        "celebrate" -> Cue.CHECK
        "count_mark" -> Cue.MARK
        "timer_saved" -> Cue.STOP
        "relief" -> if (busy) return null else Cue.RELIEF
        // A timer at rest, cancellation, reversal, metric or unknown pose needs no aside.
        else -> return null
    }
    val line = when (temperament) {
        CompanionTemperament.CALM -> cue.calm
        CompanionTemperament.HURRIED -> cue.hurried
        CompanionTemperament.PLAYFUL -> cue.playful
        CompanionTemperament.GENTLE -> cue.gentle
        CompanionTemperament.SHY -> cue.shy ?: return null
        CompanionTemperament.QUIET, CompanionTemperament.TACITURN -> return null
    }
    return resources.getString(when (actor) {
        CompanionActor.CAT -> line.cat
        CompanionActor.PANDA -> line.panda
        null -> line.plain
    })
}

private class Line(@param:StringRes val cat: Int, @param:StringRes val panda: Int, @param:StringRes val plain: Int)

// Keep complete utterances in the locale resources. Nothing depends on enum ordinals.
private enum class Cue(
    val calm: Line,
    val hurried: Line,
    val playful: Line,
    val gentle: Line,
    val shy: Line? = null
) {
    WRITE(
        Line(R.string.cast_write_calm_cat, R.string.cast_write_calm_panda, R.string.cast_write_calm_plain),
        Line(R.string.cast_write_hurried_cat, R.string.cast_write_hurried_panda, R.string.cast_write_hurried_plain),
        Line(R.string.cast_write_playful_cat, R.string.cast_write_playful_panda, R.string.cast_write_playful_plain),
        Line(R.string.cast_write_gentle_cat, R.string.cast_write_gentle_panda, R.string.cast_write_gentle_plain),
        Line(R.string.cast_write_shy_cat, R.string.cast_write_shy_panda, R.string.cast_write_shy_plain)
    ),
    COUNT(
        Line(R.string.cast_count_calm_cat, R.string.cast_count_calm_panda, R.string.cast_count_calm_plain),
        Line(R.string.cast_count_hurried_cat, R.string.cast_count_hurried_panda, R.string.cast_count_hurried_plain),
        Line(R.string.cast_count_playful_cat, R.string.cast_count_playful_panda, R.string.cast_count_playful_plain),
        Line(R.string.cast_count_gentle_cat, R.string.cast_count_gentle_panda, R.string.cast_count_gentle_plain),
        Line(R.string.cast_count_shy_cat, R.string.cast_count_shy_panda, R.string.cast_count_shy_plain)
    ),
    BUSY_WRITE(
        Line(R.string.cast_busy_write_calm_cat, R.string.cast_busy_write_calm_panda, R.string.cast_busy_write_calm_plain),
        Line(R.string.cast_busy_write_hurried_cat, R.string.cast_busy_write_hurried_panda, R.string.cast_busy_write_hurried_plain),
        Line(R.string.cast_busy_write_playful_cat, R.string.cast_busy_write_playful_panda, R.string.cast_busy_write_playful_plain),
        Line(R.string.cast_busy_write_gentle_cat, R.string.cast_busy_write_gentle_panda, R.string.cast_busy_write_gentle_plain)
    ),
    BUSY_COUNT(
        Line(R.string.cast_busy_count_calm_cat, R.string.cast_busy_count_calm_panda, R.string.cast_busy_count_calm_plain),
        Line(R.string.cast_busy_count_hurried_cat, R.string.cast_busy_count_hurried_panda, R.string.cast_busy_count_hurried_plain),
        Line(R.string.cast_busy_count_playful_cat, R.string.cast_busy_count_playful_panda, R.string.cast_busy_count_playful_plain),
        Line(R.string.cast_busy_count_gentle_cat, R.string.cast_busy_count_gentle_panda, R.string.cast_busy_count_gentle_plain)
    ),
    ASK_WRITE(
        Line(R.string.cast_ask_write_calm_cat, R.string.cast_ask_write_calm_panda, R.string.cast_ask_write_calm_plain),
        Line(R.string.cast_ask_write_hurried_cat, R.string.cast_ask_write_hurried_panda, R.string.cast_ask_write_hurried_plain),
        Line(R.string.cast_ask_write_playful_cat, R.string.cast_ask_write_playful_panda, R.string.cast_ask_write_playful_plain),
        Line(R.string.cast_ask_write_gentle_cat, R.string.cast_ask_write_gentle_panda, R.string.cast_ask_write_gentle_plain),
        Line(R.string.cast_ask_write_shy_cat, R.string.cast_ask_write_shy_panda, R.string.cast_ask_write_shy_plain)
    ),
    ASK_COUNT(
        Line(R.string.cast_ask_count_calm_cat, R.string.cast_ask_count_calm_panda, R.string.cast_ask_count_calm_plain),
        Line(R.string.cast_ask_count_hurried_cat, R.string.cast_ask_count_hurried_panda, R.string.cast_ask_count_hurried_plain),
        Line(R.string.cast_ask_count_playful_cat, R.string.cast_ask_count_playful_panda, R.string.cast_ask_count_playful_plain),
        Line(R.string.cast_ask_count_gentle_cat, R.string.cast_ask_count_gentle_panda, R.string.cast_ask_count_gentle_plain),
        Line(R.string.cast_ask_count_shy_cat, R.string.cast_ask_count_shy_panda, R.string.cast_ask_count_shy_plain)
    ),
    ASK_FOCUS(
        Line(R.string.cast_ask_focus_calm_cat, R.string.cast_ask_focus_calm_panda, R.string.cast_ask_focus_calm_plain),
        Line(R.string.cast_ask_focus_hurried_cat, R.string.cast_ask_focus_hurried_panda, R.string.cast_ask_focus_hurried_plain),
        Line(R.string.cast_ask_focus_playful_cat, R.string.cast_ask_focus_playful_panda, R.string.cast_ask_focus_playful_plain),
        Line(R.string.cast_ask_focus_gentle_cat, R.string.cast_ask_focus_gentle_panda, R.string.cast_ask_focus_gentle_plain),
        Line(R.string.cast_ask_focus_shy_cat, R.string.cast_ask_focus_shy_panda, R.string.cast_ask_focus_shy_plain)
    ),
    ASK_PAUSE(
        Line(R.string.cast_ask_pause_calm_cat, R.string.cast_ask_pause_calm_panda, R.string.cast_ask_pause_calm_plain),
        Line(R.string.cast_ask_pause_hurried_cat, R.string.cast_ask_pause_hurried_panda, R.string.cast_ask_pause_hurried_plain),
        Line(R.string.cast_ask_pause_playful_cat, R.string.cast_ask_pause_playful_panda, R.string.cast_ask_pause_playful_plain),
        Line(R.string.cast_ask_pause_gentle_cat, R.string.cast_ask_pause_gentle_panda, R.string.cast_ask_pause_gentle_plain),
        Line(R.string.cast_ask_pause_shy_cat, R.string.cast_ask_pause_shy_panda, R.string.cast_ask_pause_shy_plain)
    ),
    ASK(
        Line(R.string.cast_ask_calm_cat, R.string.cast_ask_calm_panda, R.string.cast_ask_calm_plain),
        Line(R.string.cast_ask_hurried_cat, R.string.cast_ask_hurried_panda, R.string.cast_ask_hurried_plain),
        Line(R.string.cast_ask_playful_cat, R.string.cast_ask_playful_panda, R.string.cast_ask_playful_plain),
        Line(R.string.cast_ask_gentle_cat, R.string.cast_ask_gentle_panda, R.string.cast_ask_gentle_plain)
    ),
    WAITING(
        Line(R.string.cast_waiting_calm_cat, R.string.cast_waiting_calm_panda, R.string.cast_waiting_calm_plain),
        Line(R.string.cast_waiting_hurried_cat, R.string.cast_waiting_hurried_panda, R.string.cast_waiting_hurried_plain),
        Line(R.string.cast_waiting_playful_cat, R.string.cast_waiting_playful_panda, R.string.cast_waiting_playful_plain),
        Line(R.string.cast_waiting_gentle_cat, R.string.cast_waiting_gentle_panda, R.string.cast_waiting_gentle_plain)
    ),
    CHECK(
        Line(R.string.cast_check_calm_cat, R.string.cast_check_calm_panda, R.string.cast_check_calm_plain),
        Line(R.string.cast_check_hurried_cat, R.string.cast_check_hurried_panda, R.string.cast_check_hurried_plain),
        Line(R.string.cast_check_playful_cat, R.string.cast_check_playful_panda, R.string.cast_check_playful_plain),
        Line(R.string.cast_check_gentle_cat, R.string.cast_check_gentle_panda, R.string.cast_check_gentle_plain),
        Line(R.string.cast_check_shy_cat, R.string.cast_check_shy_panda, R.string.cast_check_shy_plain)
    ),
    MARK(
        Line(R.string.cast_mark_calm_cat, R.string.cast_mark_calm_panda, R.string.cast_mark_calm_plain),
        Line(R.string.cast_mark_hurried_cat, R.string.cast_mark_hurried_panda, R.string.cast_mark_hurried_plain),
        Line(R.string.cast_mark_playful_cat, R.string.cast_mark_playful_panda, R.string.cast_mark_playful_plain),
        Line(R.string.cast_mark_gentle_cat, R.string.cast_mark_gentle_panda, R.string.cast_mark_gentle_plain),
        Line(R.string.cast_mark_shy_cat, R.string.cast_mark_shy_panda, R.string.cast_mark_shy_plain)
    ),
    RELIEF(
        Line(R.string.cast_relief_calm_cat, R.string.cast_relief_calm_panda, R.string.cast_relief_calm_plain),
        Line(R.string.cast_relief_hurried_cat, R.string.cast_relief_hurried_panda, R.string.cast_relief_hurried_plain),
        Line(R.string.cast_relief_playful_cat, R.string.cast_relief_playful_panda, R.string.cast_relief_playful_plain),
        Line(R.string.cast_relief_gentle_cat, R.string.cast_relief_gentle_panda, R.string.cast_relief_gentle_plain)
    ),
    CONCERN(
        Line(R.string.cast_concern_calm_cat, R.string.cast_concern_calm_panda, R.string.cast_concern_calm_plain),
        Line(R.string.cast_concern_hurried_cat, R.string.cast_concern_hurried_panda, R.string.cast_concern_hurried_plain),
        Line(R.string.cast_concern_playful_cat, R.string.cast_concern_playful_panda, R.string.cast_concern_playful_plain),
        Line(R.string.cast_concern_gentle_cat, R.string.cast_concern_gentle_panda, R.string.cast_concern_gentle_plain)
    ),
    STOP(
        Line(R.string.cast_stop_calm_cat, R.string.cast_stop_calm_panda, R.string.cast_stop_calm_plain),
        Line(R.string.cast_stop_hurried_cat, R.string.cast_stop_hurried_panda, R.string.cast_stop_hurried_plain),
        Line(R.string.cast_stop_playful_cat, R.string.cast_stop_playful_panda, R.string.cast_stop_playful_plain),
        Line(R.string.cast_stop_gentle_cat, R.string.cast_stop_gentle_panda, R.string.cast_stop_gentle_plain)
    )
}
