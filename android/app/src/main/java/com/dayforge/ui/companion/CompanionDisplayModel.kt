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
    val loadingAppearance: Boolean = false, val loadingPersonality: Boolean = false,
    val builtinAppearance: Boolean = appearance == null && !loadingAppearance,
    val autonomousMotion: Boolean = false,
    val builtinPersonality: Boolean = personality == null && !loadingPersonality,
    val cast: CompanionCast = CompanionCast(), val appearanceUnavailable: Boolean = false,
    val leaf: (() -> Boolean)? = null) {
    fun wearsLeaf() = mode == CompanionMode.FULL && knownCast && actor != null && live() && leaf?.invoke() == true
    val actor get() = cast.actor.takeIf { builtinAppearance && appearance == null }
    val temperament get() = cast.temperament.takeIf { builtinPersonality && personality == null }
    val knownCast get() = (!builtinAppearance || cast.actor != null) && (!builtinPersonality || cast.temperament != null)
}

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
    fun bindSession(access: CompanionLibraryAccess?) {
        session = access?.session
    }
    fun resolve(mode: CompanionMode?) {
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
                            // A StateFlow collector may resume immediately. Bind the
                            // session before exposing the mode, and wake deferred
                            // invitation consumers only after leaving the stamp fence.
                            read.bindSession(state.access)
                            mutable.value = state
                            true
                        }
                    }
                    if (accepted) read.resolve(state.mode)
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
                                modeRead = read, loadingAppearance = full && pick.appearance != null,
                                loadingPersonality = full && pick.personality != null,
                                builtinAppearance = full && pick.appearance == null,
                                autonomousMotion = full && pick.autonomousMotion,
                                builtinPersonality = full && pick.personality == null,
                                cast = pick?.cast ?: CompanionCast())
                            if (!publish(state)) return@collectLatest
                            var appearanceUnavailable = false
                            suspend fun load(entry: CompanionEntry): CompanionCandidate? =
                                try { library.read(access, entry) } catch (error: Exception) {
                                    if (error is CancellationException) throw error
                                    if (entry.kind == CompanionKind.APPEARANCE && error.message != "COMPANION_DAMAGED") {
                                        appearanceUnavailable = true
                                    }
                                    null
                                }
                            if (state.loadingAppearance) {
                                val image = load(requireNotNull(pick?.appearance))
                                state = state.copy(appearance = image, loadingAppearance = false,
                                    appearanceUnavailable = appearanceUnavailable)
                                if (!publish(state)) return@collectLatest
                            }
                            if (state.loadingPersonality) {
                                state = state.copy(personality = load(requireNotNull(pick?.personality)), loadingPersonality = false)
                                if (!publish(state)) return@collectLatest
                            }
                            // A worn leaf still needs qualification when the actor is hidden.
                            // No marker means no history subscription. Hidden modes publish
                            // neither history nor a new frame when the qualification changes.
                            library.memories?.pages(access, onlyIfWorn = true)?.collect { page ->
                                if (full && state.actor != null && access.isLive()) {
                                    publish(state.copy(leaf = page?.let { it::wearing }))
                                }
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
