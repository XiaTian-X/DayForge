package com.dayforge.ui.screens.settings.companion

import android.content.res.Configuration
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.dayforge.R
import com.dayforge.data.companion.CompanionMode
import com.dayforge.data.companion.CompanionCandidate
import com.dayforge.ui.companion.CompanionArt
import java.util.Locale

/** Finite fictional scenes. This component has no business repositories, personal rows or write callbacks. */
private enum class Moment(val fact: Int, val pose: String, val voice: String? = null,
    val saved: Boolean = false, val milestone: Boolean = false) {
    READY(R.string.trial_ready, "idle"),
    ACCEPTED(R.string.trial_accepted, "writing", "received"),
    WRITING(R.string.trial_writing, "writing", "writing"),
    CHECK(R.string.trial_check_done, "celebrate", saved = true),
    UNDO(R.string.trial_undo, "idle"),
    COUNT(R.string.trial_count_one, "count_mark", saved = true),
    TWO(R.string.trial_count_two, "count_mark", saved = true),
    COUNTDOWN(R.string.trial_count_down, "count_mark", saved = true),
    NO_CHANGE(R.string.trial_no_change, "idle"),
    RUN(R.string.trial_timer_run, "timer_focus"),
    PAUSE(R.string.trial_timer_pause, "timer_pause"),
    RESUME(R.string.trial_timer_resume, "timer_focus"),
    WATER(R.string.trial_timer_water, "count_mark", saved = true),
    STOP(R.string.trial_timer_stop, "celebrate", saved = true),
    DISCARD(R.string.trial_timer_discard, "idle"),
    MILESTONE(R.string.trial_milestone, "celebrate", saved = true, milestone = true),
    PROMPT(R.string.trial_prompt, "idle"),
    FILLED(R.string.trial_filled, "idle"),
    FAILURE(R.string.trial_failure, "concerned", "rolled_back"),
    UNKNOWN(R.string.trial_unknown, "concerned", "unknown"),
    REFRESH(R.string.trial_refresh, "concerned", "refresh_failed")
}
private enum class Scene(val label: Int, val activity: String, val moments: List<Moment>) {
    READING(R.string.trial_reading, "check_saved", listOf(Moment.READY, Moment.ACCEPTED, Moment.WRITING, Moment.CHECK, Moment.UNDO)),
    WATER(R.string.trial_water, "count_saved", listOf(Moment.READY, Moment.COUNT, Moment.TWO, Moment.COUNTDOWN, Moment.NO_CHANGE)),
    FOCUS(R.string.trial_focus, "timer_saved", listOf(Moment.READY, Moment.RUN, Moment.PAUSE, Moment.RESUME, Moment.WATER, Moment.STOP, Moment.DISCARD))
}
private val common = listOf(Moment.MILESTONE, Moment.PROMPT, Moment.FAILURE, Moment.UNKNOWN, Moment.REFRESH)

@Composable
internal fun CompanionTrial(image: CompanionCandidate?, personality: CompanionCandidate?, mode: CompanionMode) {
    val initialLanguage = LocalConfiguration.current.locales[0].language
    val initialDark = isSystemInDarkTheme()
    var language by remember { mutableStateOf(if (initialLanguage == "zh") "zh" else "en") }
    var dark by remember { mutableStateOf(initialDark) }
    var scene by remember { mutableStateOf(Scene.READING) }
    var moment by remember { mutableStateOf(Moment.READY) }
    var options by remember { mutableStateOf(false) }
    val context = LocalContext.current
    val resources = remember(context, language) {
        context.createConfigurationContext(Configuration(context.resources.configuration).apply { setLocale(Locale.forLanguageTag(language)) }).resources
    }
    val saveActivity = if (moment == Moment.WATER) "count_saved" else scene.activity
    val phrase = remember(personality, saveActivity, moment, language) {
        if (moment.saved) personality?.line(saveActivity, language, moment.milestone) ?: resources.getString(
            if (moment.milestone) R.string.trial_milestone_line else R.string.trial_saved_line)
        else when (moment.voice?.let { personality?.voice(it) }) {
            "brisk" -> resources.getString(R.string.trial_brisk)
            "focused" -> resources.getString(R.string.trial_focused)
            "gentle" -> resources.getString(R.string.trial_gentle)
            else -> null
        }
    }
    Text(stringResource(R.string.companion_preview), style = MaterialTheme.typography.titleMedium)
    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        Scene.entries.forEach { item -> FilterChip(scene == item, { scene = item; moment = Moment.READY },
            label = { Text(resources.getString(item.label)) }, modifier = Modifier.testTag("trial-scene-${item.name}")) }
    }
    Surface(Modifier.fillMaxWidth(), color = if (dark) Color(0xff242525) else Color(0xfff4f1e8),
        contentColor = if (dark) Color.White else Color(0xff262724), shape = MaterialTheme.shapes.medium) {
        Column(Modifier.padding(12.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            if (mode == CompanionMode.FULL) CompanionArt(pose = moment.pose, appearance = image, size = 78.dp, dark = dark)
            Text(resources.getString(moment.fact), modifier = Modifier.testTag("companion-trial-fact"))
            if (mode == CompanionMode.FULL && phrase != null) Text(phrase, style = MaterialTheme.typography.bodySmall)
        }
    }
    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        TextButton({ dark = !dark }) { Text(stringResource(if (dark) R.string.trial_light else R.string.trial_dark)) }
        TextButton({ language = if (language == "zh") "en" else "zh" }) { Text(if (language == "zh") "English" else "中文") }
        Box {
            TextButton({ options = true }) { Text(stringResource(R.string.trial_choose)) }
            DropdownMenu(options, { options = false }) {
                (scene.moments + common).forEach { option -> DropdownMenuItem(text = { Text(resources.getString(option.fact)) },
                    onClick = { moment = option; options = false }) }
            }
        }
    }
    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Button({
            val at = scene.moments.indexOf(moment)
            moment = scene.moments[(at + 1) % scene.moments.size]
        }, modifier = Modifier.testTag("companion-trial-next")) { Text(stringResource(R.string.trial_next)) }
        when (moment) {
            Moment.PROMPT -> TextButton({ moment = Moment.FILLED }) { Text(resources.getString(R.string.trial_fill)) }
            Moment.FAILURE -> TextButton({ moment = Moment.ACCEPTED }) { Text(resources.getString(R.string.companion_retry)) }
            Moment.UNKNOWN, Moment.REFRESH -> TextButton({ moment = Moment.READY }) { Text(resources.getString(R.string.trial_review)) }
            else -> Unit
        }
    }
}
