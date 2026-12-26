package com.dayforge.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import com.dayforge.R
import com.dayforge.data.local.DatabaseObjectSelection

/** A click belongs to the current visible visit. Only an admitted operation may replace its feedback. */
internal class CountCompanionPage {
    private var visit: Any? = null
    private val savedCommands = com.dayforge.ui.companion.CompanionReplayGuard()
    var current by mutableStateOf<CountCompanionAttempt?>(null)
        private set

    @Synchronized fun enter() {
        current = null
        savedCommands.clear()
        visit = Any()
    }

    @Synchronized fun leave() {
        visit = null
        current = null
        savedCommands.clear()
    }

    @Synchronized fun request(selection: DatabaseObjectSelection): CountCompanionAttempt? =
        visit?.let { CountCompanionAttempt(selection, this, it) }

    @Synchronized fun admit(attempt: CountCompanionAttempt) {
        if (attempt.visit === visit) current = attempt
    }

    @Synchronized fun firstSaved(attempt: CountCompanionAttempt, commandId: String): Boolean =
        attempt === current && attempt.visit === visit && attempt.origin?.matches(commandId) != false &&
            savedCommands.remember(commandId, attempt.origin != null)
}

/** One dashboard click. The existing button result supplies the only evidence of a saved addition. */
internal class CountCompanionAttempt(internal val selection: DatabaseObjectSelection,
    private val page: CountCompanionPage, val visit: Any) {
    internal var origin: com.dayforge.domain.service.CompletionReceiptOrigin? = null
    private var recording by mutableStateOf(false)
    private var savedCommandId by mutableStateOf<String?>(null)

    fun admitted() {
        recording = true
        page.admit(this)
    }
    fun committed(model: CountButtonModel) {
        if (!recording || origin?.matches(model.commandId) == false) return
        recording = false
        if (model.kind == CountButtonModel.Kind.SAVED_ADD && page.firstSaved(this, model.commandId)) {
            savedCommandId = model.commandId
        }
    }
    fun finished() { recording = false }

    fun drawable(habitUuid: String, result: CountButtonModel?): Int? {
        if (page.current !== this || habitUuid != selection.uuid || !selection.publication.isCurrentInMemory()) return null
        return when {
            recording -> R.drawable.count_companion_recording
            result?.kind == CountButtonModel.Kind.SAVED_ADD && result.commandId == savedCommandId ->
                R.drawable.count_companion_saved
            else -> null
        }
    }
}

internal val LocalCountCompanion = compositionLocalOf<CountCompanionAttempt?> { null }

@Composable
internal fun CountCompanionImage(drawable: Int) {
    // The real button already exposes the status to accessibility. This drawing is decorative.
    Image(painterResource(drawable), contentDescription = null, modifier = Modifier.size(40.dp)
        .testTag(if (drawable == R.drawable.count_companion_saved) "count-companion-saved" else "count-companion-recording"))
}
