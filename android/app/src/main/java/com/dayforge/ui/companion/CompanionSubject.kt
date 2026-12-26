package com.dayforge.ui.companion

import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import com.dayforge.data.local.DatabaseEpochPublication

internal val LocalCompanionInquiry = compositionLocalOf<CompanionVisit?> { null }

@Composable
internal fun currentInquiryVisit(): CompanionVisit? {
    if (!isCompanionEntry()) return null
    return LocalCompanionInquiry.current?.takeIf { it.mayDraw() }
}

/** Stable across elapsed-second updates. A different session is a different subject. */
internal data class CompanionTimer(
    val uuid: String,
    val session: String,
    val name: String?,
    val paused: Boolean,
    val publication: DatabaseEpochPublication
) {
    fun subject(window: InquiryPanel) = CompanionSubject(uuid, name, null, paused, session, window, publication)
}

/** The key belongs to a single input or timer session, never to a list position or display name. */
internal data class CompanionSubject(
    val uuid: String,
    val name: String?,
    val attempt: CompanionAttempt?,
    val paused: Boolean,
    val key: Any,
    val window: InquiryPanel,
    val timerPublication: DatabaseEpochPublication? = null,
    val verifyingTimer: Boolean = false,
    val endedElsewhere: Boolean = false
)

internal fun CompanionAttempt.subject(window: InquiryPanel, key: Any = this) =
    CompanionSubject(selection.uuid, name, this, false, key, window)

internal data class CompanionQuestion(val subject: CompanionSubject, val owner: Any, val input: Long)
