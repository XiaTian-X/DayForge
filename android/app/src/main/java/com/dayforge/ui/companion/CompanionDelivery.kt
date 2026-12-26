package com.dayforge.ui.companion

import com.dayforge.data.local.DatabaseObjectSelection
import com.dayforge.domain.service.CompletionReceiptOrigin
import com.dayforge.ui.CountCompanionAttempt
import kotlinx.coroutines.withContext

/**
 * Only a direct action receives its own observer. Install it before entering the
 * original coordinator. A late callback cannot acquire another invocation's origin.
 */
internal suspend fun withCompletionOrigin(
    input: CompanionAttempt?, legacy: CountCompanionAttempt?, block: suspend () -> Unit
) {
    val source = input?.selection ?: legacy?.selection ?: return block()
    val origin = CompletionReceiptOrigin(source.id, source.uuid)
    input?.origin = origin
    legacy?.origin = origin
    try {
        withContext(origin) { block() }
    } finally {
        input?.origin = null
        legacy?.origin = null
    }
}

/** Non-evicting safety net for unbound callbacks. Saturation cannot re-enable
 * a replay. Live writers and watched timers use their own one-shot identities. */
internal class CompanionReplayGuard {
    private val keys = mutableSetOf<String>()
    val size get() = keys.size
    fun remember(key: String, observed: Boolean = false): Boolean {
        if (key in keys) return false
        return if (keys.size < CAPACITY) keys.add(key) else observed
    }
    operator fun contains(key: String) = key in keys
    fun clear() = keys.clear()

    companion object {
        const val CAPACITY = CompanionReceiptLedger.MAX_SOURCES * 2
    }
}

/** One visible submit (or the first verified recovery of the same pending request).
 * A duplicate callback never gains a new turn when the dialog or keyboard closes. */
internal class MetricPresentation(val source: DatabaseObjectSelection) {
    private var fact: String? = null
    private var consumed = false

    fun confirm(uuid: String): Boolean {
        if (fact != null || uuid.isBlank() || !source.publication.isCurrentInMemory()) return false
        fact = uuid
        return true
    }

    fun take(selection: DatabaseObjectSelection): String? {
        if (consumed || source !== selection || !source.publication.isCurrentInMemory()) return null
        val value = fact ?: return null
        consumed = true
        return value
    }
}
