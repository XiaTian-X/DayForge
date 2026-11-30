package com.dayforge.ui.companion

import androidx.compose.runtime.compositionLocalOf
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.dayforge.data.companion.*
import com.dayforge.data.local.PersonalDataDisplayMemory
import com.dayforge.data.local.TokenManager
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch

/** Standalone screens still use the original device flag. The signed-in navigation host resolves account overrides. */
internal val LocalLegacyCountCompanion = compositionLocalOf { true }

internal data class CompanionDisplay(val legacyAllowed: Boolean, val live: () -> Boolean,
    val access: CompanionLibraryAccess? = null, val mode: CompanionMode? = null,
    val appearance: CompanionCandidate? = null, val personality: CompanionCandidate? = null)

@HiltViewModel
internal class CompanionDisplayModel @Inject constructor(private val tokens: TokenManager,
    internal val library: CompanionLibrary) : ViewModel() {
    private val mutable = MutableStateFlow<CompanionDisplay?>(null)
    val display = mutable.asStateFlow()
    private val revision = MutableStateFlow(0L)
    private val invalidator = object : PersonalDataDisplayMemory.Listener {
        override fun transition(blocked: Boolean) {
            mutable.value = null
            revision.update { it + 1L }
        }
    }
    init {
        tokens.registerPersonalDisplay(invalidator)
        viewModelScope.launch {
            combine(tokens.ordinaryDisplaySessions.catch { emit(null) }, library.selectionChanges, revision) {
                session, _, _ -> session
            }.collectLatest { session ->
                mutable.value = null
                if (session == null) return@collectLatest
                val stamp = tokens.capturePersonalDisplayStamp() ?: return@collectLatest
                val live = { tokens.isCurrentPersonalDisplayStamp(stamp) }
                try {
                    val binding = session.companionBinding() ?: return@collectLatest
                    val state = if (binding == CompanionBinding.DEVICE_ONLY) {
                        if (tokens.currentOrdinaryDisplaySession() != session) return@collectLatest
                        CompanionDisplay(true, live)
                    } else {
                        val access = library.capture(session, live)
                        val catalog = library.catalog(access)
                        val pick = catalog.selection
                        suspend fun load(entry: CompanionEntry?): CompanionCandidate? {
                            if (entry == null || entry in catalog.damaged || pick?.mode != CompanionMode.FULL) return null
                            return try { library.read(access, entry) } catch (error: Exception) {
                                if (error is CancellationException) throw error
                                null
                            }
                        }
                        CompanionDisplay(pick == null, access::isLive, access, pick?.mode,
                            load(pick?.appearance), load(pick?.personality))
                    }
                    tokens.publishPersonalDisplayStamp(stamp) { mutable.value = state; true }
                } catch (error: Exception) {
                    if (error is CancellationException) throw error
                    // Reading a damaged preference must never resurrect a legacy device choice.
                    mutable.value = null
                }
            }
        }
    }
}
