package com.dayforge.ui.companion

import android.content.res.Resources
import com.dayforge.R
import com.dayforge.data.companion.CompanionActor
import com.dayforge.data.companion.CompanionTemperament

/** Shared presentation decisions only. A trial has no access to a visit or to real receipts. */
internal const val RESULT_BEAT_MS = 750L
internal const val WRITING_LEAD_MS = 150L
internal const val SIMPLE_READING_MS = 4_000L
internal const val PAIR_READING_MS = 1_600L
internal const val MIN_OPEN_MS = 1_200L

internal fun answerPose(response: String?, hear: Boolean, waiting: String?, timer: String?) = when {
    response == "concerned" -> "concerned"
    hear && response == "listening" -> "listening"
    else -> timer ?: waiting ?: "idle"
}

internal fun pendingSpeech(sources: Int, writingPair: Boolean) = when {
    sources >= 3 -> CompanionSpeech.PENDING_COUNT
    writingPair -> CompanionSpeech.PAIR_WRITING
    else -> CompanionSpeech.SINGLE
}

internal fun Resources.groupFact(speech: CompanionSpeech, names: List<String>): String = when (speech) {
    CompanionSpeech.PAIR_WRITING -> getString(R.string.companion_pair_writing, names[0], names[1])
    CompanionSpeech.PAIR_SAVED -> getString(R.string.companion_pair_saved, names[0], names[1])
    CompanionSpeech.PENDING_COUNT -> getQuantityString(R.plurals.companion_pending_sources, names.size, names.size)
    CompanionSpeech.SINGLE -> error("A single receipt must supply its own fact")
}

internal fun allowsStageLine(authored: Boolean, operation: String?, pending: Boolean, savedAddition: Boolean,
    summary: Int = 0, speech: CompanionSpeech = CompanionSpeech.SINGLE, unchanged: Boolean = false) =
    summary <= 1 && speech != CompanionSpeech.PENDING_COUNT && operation != "removing" && !unchanged &&
        (!authored || pending || savedAddition)

/** A deliberate silence from a built-in personality is final. Legacy and installed voices use
 * only translated tones before a save, and the original author's eligible language afterwards. */
internal fun stageLine(resources: Resources, actor: CompanionActor?, temperament: CompanionTemperament?,
    pose: String, busy: Boolean, operation: String?, tone: String?, saving: Boolean, savedActivity: String?,
    saved: () -> String?): String? {
    if (temperament != null && temperament != CompanionTemperament.QUIET)
        return companionLine(resources, actor, temperament, pose, busy, operation)
    val key = when (tone) {
        "brisk" -> R.string.trial_brisk
        "focused" -> R.string.trial_focused
        "gentle" -> R.string.trial_gentle
        else -> null
    }
    if (key != null) return resources.getString(key)
    if (saving) return resources.getString(R.string.companion_working)
    if (savedActivity == null) return null
    saved()?.let { return it }
    return when (savedActivity) {
        CompanionActivity.CHECK.savedLine -> resources.getString(R.string.companion_check_saved)
        CompanionActivity.COUNT.savedLine -> resources.getString(R.string.companion_count_saved)
        CompanionActivity.TIMER.savedLine -> resources.getString(R.string.companion_time_saved)
        else -> null
    }
}
