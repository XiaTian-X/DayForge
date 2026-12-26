package com.dayforge.ui.companion

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import com.dayforge.R
import com.dayforge.data.local.DatabaseEpochPublication
import com.dayforge.data.local.entity.HabitEntity
import com.dayforge.data.model.CheckFactChange
import com.dayforge.data.model.HabitType
import com.dayforge.domain.service.CommittedActionRefreshFailed
import com.dayforge.domain.service.isLegacyTemporaryTask
import com.dayforge.ui.actionFailureMessage

/** Whether the originating business page may still publish personal feedback. Independent
 * of package selection, optional metric routing, drawing and short-lived window focus. */
internal class CompletionFeedbackPage(private val visible: () -> Boolean) {
    @Volatile private var left = false
    fun current() = !left && visible()
    fun leave() { left = true }
    companion object {
        val Standalone = CompletionFeedbackPage { true }
        val Outgoing = CompletionFeedbackPage { false }
    }
}

internal val LocalCompletionFeedbackPage = compositionLocalOf { CompletionFeedbackPage.Standalone }

@Composable
internal fun currentCompletionFeedbackPage(): CompletionFeedbackPage =
    if (isCompanionEntry()) LocalCompletionFeedbackPage.current else CompletionFeedbackPage.Outgoing

/** Captured by the initiating CHECK or COUNT control. The original write path marks admission.
 * A temporary loss of focus only dismisses presentation; leaving this page or owner retires it. */
internal class CompletionFailureFeedback(
    private val page: CompletionFeedbackPage,
    publication: DatabaseEpochPublication?,
    private val attempt: CompanionAttempt?
) {
    private val source = publication ?: attempt?.selection?.publication
    private var admitted = false
    private var localCheck: CheckFactChange? = null
    private var checkSource: (() -> Boolean)? = null

    // A filtered-out row can still be inspected. A row from another round, device or
    // account cannot inherit this result, even when its local id and UUID are unchanged.
    fun bindCheck(matches: () -> Boolean) {
        var expired = false
        val current = {
            if (!expired && !matches()) expired = true
            !expired
        }
        checkSource = current
        attempt?.bindCheck(current)
    }

    // Keep the original direction even when the companion is off or temporarily obscured.
    // Only the originating page can publish it, and only a verified projection supplies progress.
    fun checkReturned(change: CheckFactChange) {
        if (!admitted) return
        localCheck = change
        if (page.current()) attempt?.localCheck(change)
    }

    fun forRecurring(habit: HabitEntity?): CompletionFailureFeedback? =
        takeUnless { habit?.habitType == HabitType.GOAL || habit?.completionPolicy == "one_and_done" || habit?.isLegacyTemporaryTask() == true }

    fun admit() { admitted = true; attempt?.admitted() }

    fun publish(action: () -> Unit) {
        // A busy refusal can precede the operation and its finally block.
        // Release only the layout hint, even if the old page can no longer speak.
        if (!admitted) attempt?.endSourceCheck()
        // Original UI callbacks, including a platform Toast, run outside the database
        // publication monitor. Check both lifetimes in the same non-suspending UI turn.
        if (page.current() && source?.isCurrentInMemory() != false && checkSource?.invoke() != false) action()
    }

    fun alreadyRecorded(context: Context, fallback: (String) -> Unit) = publish {
        if (attempt?.alreadyRecorded() != true) fallback(context.getString(R.string.companion_check_already_recorded))
    }

    fun rejected(context: Context, fallback: (String) -> Unit) = publish {
        if (attempt?.rejectBeforeWrite() != true) fallback(context.getString(R.string.companion_not_recorded))
    }

    fun failed(context: Context, error: Exception, fallback: (String) -> Unit) = publish {
        val check = localCheck ?: (error as? CommittedActionRefreshFailed)?.checkChange
        if (attempt?.failed(error, check) == true) return@publish
        val fact = check?.refreshFailure ?: attempt?.failurePhase(error)
        val message = when {
            !admitted || (source == null && attempt == null) -> actionFailureMessage(context, error)
            fact == CompanionPhase.UNDO_REFRESH_FAILED -> context.getString(R.string.companion_undo_refresh)
            fact == CompanionPhase.UNCHANGED_REFRESH_FAILED -> context.getString(R.string.companion_unchanged_refresh)
            fact == CompanionPhase.NO_CHANGE -> context.getString(R.string.companion_no_change)
            fact == CompanionPhase.REFRESH_FAILED || fact == null && error is CommittedActionRefreshFailed ->
                context.getString(R.string.record_saved_refresh_failed)
            else -> context.getString(R.string.companion_verify)
        }
        fallback(message)
    }
}
