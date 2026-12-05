package com.dayforge.ui.companion

import androidx.compose.runtime.compositionLocalOf
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.dayforge.data.companion.*
import com.dayforge.data.local.PersonalDataDisplayMemory
import com.dayforge.data.local.TokenManager
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch

/** Standalone screens still use the original device flag. The signed-in navigation host resolves account overrides. */
internal val LocalLegacyCountCompanion = compositionLocalOf { true }

internal data class CompanionDisplay(val legacyAllowed: Boolean, val live: () -> Boolean,
    val access: CompanionLibraryAccess? = null, val mode: CompanionMode? = null,
    val appearance: CompanionCandidate? = null, val personality: CompanionCandidate? = null,
    val modeRead: CompanionModeRead? = null, val readingMode: Boolean = false,
    val loadingAppearance: Boolean = false, val loadingPersonality: Boolean = false)

/** One account/selection lifetime. Only optional UI waits for the authenticated index read. */
internal class CompanionModeRead(val revision: Long, private val currentRevision: () -> Long) {
    private val answer = CompletableDeferred<Boolean?>()
    @Volatile private var retired = false
    @Volatile var session: com.dayforge.data.local.LocalDataSession? = null
        private set

    fun current() = !retired && currentRevision() == revision
    fun reading() = current() && !answer.isCompleted
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    fun explicitCompanion(): Boolean = current() && answer.isCompleted && answer.getCompleted() == true
    suspend fun invitations(): Boolean? = if (current()) answer.await().takeIf { current() } else null
    fun resolve(access: CompanionLibraryAccess?, mode: CompanionMode?) {
        session = access?.session
        answer.complete(mode == CompanionMode.FULL || mode == CompanionMode.COMPACT)
    }
    fun retire() {
        retired = true
        answer.complete(null)
    }
}

@HiltViewModel
internal class CompanionDisplayModel @Inject constructor(private val tokens: TokenManager,
    internal val library: CompanionLibrary) : ViewModel() {
    private fun pending(): CompanionDisplay {
        val read = CompanionModeRead(library.selectionChanges.value) { library.selectionChanges.value }
        return CompanionDisplay(false, { false }, modeRead = read, readingMode = true)
    }
    private val mutable = MutableStateFlow<CompanionDisplay?>(pending())
    val display = mutable.asStateFlow()
    private val revision = MutableStateFlow(0L)
    private val invalidator = object : PersonalDataDisplayMemory.Listener {
        override fun transition(blocked: Boolean) {
            mutable.value?.modeRead?.retire()
            mutable.value = if (blocked) null else pending()
            revision.update { it + 1L }
        }
    }
    init {
        tokens.registerPersonalDisplay(invalidator)
        viewModelScope.launch {
            combine(tokens.ordinaryDisplaySessions.catch { emit(null) }, library.selectionChanges, revision) {
                session, _, _ -> session
            }.collectLatest { session ->
                val stamp = tokens.capturePersonalDisplayStamp() ?: return@collectLatest
                var original: CompanionModeRead? = null
                tokens.publishPersonalDisplayStamp(stamp) {
                    val old = mutable.value
                    if (session == null) {
                        old?.modeRead?.retire()
                        mutable.value = null
                    } else {
                        val next = old?.takeIf { it.readingMode && it.modeRead?.current() == true }
                            ?: pending().also { old?.modeRead?.retire(); mutable.value = it }
                        original = next.modeRead
                    }
                    true
                }
                val read = original ?: return@collectLatest
                val authenticated = session ?: return@collectLatest
                val live = { read.current() && tokens.isCurrentPersonalDisplayStamp(stamp) }
                fun publish(state: CompanionDisplay): Boolean {
                    val accepted = tokens.publishPersonalDisplayStamp(stamp) {
                        if (mutable.value?.modeRead !== read || !read.current()) false else {
                            mutable.value = state
                            true
                        }
                    }
                    if (accepted) read.resolve(state.access, state.mode)
                    return accepted
                }
                try {
                    when (authenticated.companionBinding()) {
                        CompanionBinding.DEVICE_ONLY -> {
                            check(tokens.currentOrdinaryDisplaySession() == authenticated)
                            publish(CompanionDisplay(true, live, modeRead = read))
                        }
                        CompanionBinding.ACCOUNT -> {
                            val access = library.capture(authenticated, live)
                            val pick = library.selection(access)
                            val full = pick?.mode == CompanionMode.FULL
                            var state = CompanionDisplay(pick == null, access::isLive, access, pick?.mode,
                                modeRead = read, loadingAppearance = full && pick?.appearance != null,
                                loadingPersonality = full && pick?.personality != null)
                            if (!publish(state)) return@collectLatest
                            suspend fun load(entry: CompanionEntry): CompanionCandidate? =
                                try { library.read(access, entry) } catch (error: Exception) {
                                    if (error is CancellationException) throw error
                                    null
                                }
                            if (state.loadingAppearance) {
                                state = state.copy(appearance = load(requireNotNull(pick?.appearance)), loadingAppearance = false)
                                if (!publish(state)) return@collectLatest
                            }
                            if (state.loadingPersonality) {
                                publish(state.copy(personality = load(requireNotNull(pick?.personality)), loadingPersonality = false))
                            }
                        }
                        null -> throw IllegalStateException("COMPANION_BINDING_REQUIRED")
                    }
                } catch (error: Exception) {
                    if (error is CancellationException) throw error
                    tokens.publishPersonalDisplayStamp(stamp) {
                        if (mutable.value?.modeRead === read) { read.retire(); mutable.value = null }
                        true
                    }
                }
            }
        }
    }
    override fun onCleared() {
        mutable.value?.modeRead?.retire()
    }
}
