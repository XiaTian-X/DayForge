package com.dayforge.ui.screens.settings.companion

import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.dayforge.data.companion.*
import com.dayforge.data.local.DatabaseRuntimeHost
import com.dayforge.data.local.DatabaseEpochValue
import com.dayforge.data.local.LocalDataSession
import com.dayforge.data.local.PersonalDataDisplayMemory
import com.dayforge.data.local.PreferencesManager
import com.dayforge.data.local.TokenManager
import com.dayforge.domain.service.ReplicaDisplayPermit
import dagger.hilt.android.lifecycle.HiltViewModel
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

internal data class CompanionSlot(val entry: CompanionEntry? = null, val frozen: CompanionCandidate? = null)
internal class CompanionPicker(val kind: CompanionKind) {
    var launched = false
}
internal data class CompanionForm(
    val access: CompanionLibraryAccess, val catalog: CompanionCatalog, val legacyCount: Boolean,
    val appearance: CompanionSlot = CompanionSlot(catalog.selection?.appearance),
    val personality: CompanionSlot = CompanionSlot(catalog.selection?.personality),
    val mode: CompanionMode = catalog.selection?.mode ?: CompanionMode.FULL,
    val autonomousMotion: Boolean = catalog.selection?.autonomousMotion ?: false,
    val cast: CompanionCast = catalog.selection?.cast ?: CompanionCast(),
    val generation: Long = catalog.generation,
    val picker: CompanionPicker? = null, val busy: Boolean = false, val notice: Notice? = null
) {
    enum class Notice { INSTALLED, APPLIED, REMOVED, FAILED, RECHECK, DISABLED, VERSION, CONFLICT, DAMAGED, LIMIT }
    val canChooseMotion get() = mode == CompanionMode.FULL && cast.actor != null &&
        appearance.entry == null && appearance.frozen == null
    val canApply get() = appearance.frozen == null && personality.frozen == null &&
        (appearance.entry != null || cast.actor != null) && (personality.entry != null || cast.temperament != null) &&
        listOfNotNull(appearance.entry, personality.entry).none { it in catalog.damaged }
    fun slot(kind: CompanionKind) = if (kind == CompanionKind.APPEARANCE) appearance else personality
    fun withSlot(kind: CompanionKind, slot: CompanionSlot) =
        if (kind == CompanionKind.APPEARANCE) copy(appearance = slot) else copy(personality = slot)
}
internal sealed interface CompanionSettingsState {
    class Loading : CompanionSettingsState
    data object Unavailable : CompanionSettingsState
    data class Editing(val form: CompanionForm) : CompanionSettingsState
}

@HiltViewModel
internal class CompanionSettingsViewModel(
    private val library: CompanionLibrary, tokens: TokenManager, private val preferences: PreferencesManager,
    private val source: suspend () -> DatabaseEpochValue<LocalDataSession>
) : ViewModel() {
    @Inject constructor(library: CompanionLibrary, tokens: TokenManager, preferences: PreferencesManager,
        host: DatabaseRuntimeHost) : this(library, tokens, preferences, {
        host.snapshot { checkNotNull(tokens.localFactAccess()).session }
    }) {
        graphRegistration = host.observeMemory(object : DatabaseRuntimeHost.MemoryListener {
            override fun transition(blocked: Boolean) { if (blocked) expire() }
        })
    }
    private var graphRegistration: Any? = null
    private val state = MutableStateFlow<CompanionSettingsState>(CompanionSettingsState.Loading())
    val screen = state.asStateFlow()
    private val lifetime = AtomicLong()
    @Volatile private var permit: ReplicaDisplayPermit? = null
    private val invalidator = object : PersonalDataDisplayMemory.Listener {
        override fun transition(blocked: Boolean) {
            if (blocked) expire()
        }
    }
    init { tokens.registerPersonalDisplay(invalidator) }

    private fun expire() {
        lifetime.incrementAndGet()
        state.value = CompanionSettingsState.Unavailable
    }
    fun leave() { permit = null; expire() }
    fun enter(pagePermit: ReplicaDisplayPermit, force: Boolean = false) {
        if (!force && permit === pagePermit && state.value != CompanionSettingsState.Unavailable) return
        permit = pagePermit
        val version = lifetime.incrementAndGet()
        val loading = CompanionSettingsState.Loading()
        state.value = loading
        viewModelScope.launch {
            fun current() = lifetime.get() == version && permit === pagePermit && pagePermit.canRender()
            try {
                val origin = source()
                val access = library.capture(origin.value) { current() && origin.publication.isCurrentInMemory() }
                val catalog = library.catalog(access)
                val legacy = preferences.countCompanionEnabled.first()
                if (access.isLive()) state.compareAndSet(loading,
                    CompanionSettingsState.Editing(CompanionForm(access, catalog, legacy)))
            } catch (failure: Exception) {
                if (failure is CancellationException) throw failure
                if (lifetime.get() == version) state.value = CompanionSettingsState.Unavailable
            }
        }
    }
    private fun current(form: CompanionForm) =
        form.access.isLive() && (state.value as? CompanionSettingsState.Editing)?.form === form

    private fun replace(original: CompanionForm, next: CompanionForm): Boolean = current(original) &&
        state.compareAndSet(CompanionSettingsState.Editing(original), CompanionSettingsState.Editing(next))

    fun pick(form: CompanionForm, kind: CompanionKind) {
        if (!form.busy && form.picker == null) replace(form, form.copy(picker = CompanionPicker(kind), notice = null))
    }
    fun choose(form: CompanionForm, kind: CompanionKind, entry: CompanionEntry?) {
        if (form.busy || form.picker != null || (entry != null && (entry.kind != kind || entry !in form.catalog.entries))) return
        replace(form, form.withSlot(kind, CompanionSlot(entry)).copy(notice = null))
    }
    fun chooseActor(form: CompanionForm, actor: CompanionActor) {
        if (!form.busy && form.picker == null)
            replace(form, form.copy(appearance = CompanionSlot(), cast = form.cast.withActor(actor), notice = null))
    }
    fun chooseTemperament(form: CompanionForm, temperament: CompanionTemperament) {
        if (!form.busy && form.picker == null)
            replace(form, form.copy(personality = CompanionSlot(), cast = form.cast.withTemperament(temperament), notice = null))
    }
    fun mode(form: CompanionForm, mode: CompanionMode) {
        if (!form.busy && form.picker == null) replace(form, form.copy(mode = mode, notice = null))
    }
    fun motion(form: CompanionForm, enabled: Boolean) {
        if (!form.busy && form.picker == null && form.canChooseMotion)
            replace(form, form.copy(autonomousMotion = enabled, notice = null))
    }
    fun receive(ticket: CompanionPicker, uri: Uri?, failed: Boolean = false) {
        val form = (state.value as? CompanionSettingsState.Editing)?.form ?: return
        if (form.picker !== ticket || form.busy) return
        if (uri == null) {
            replace(form, form.copy(picker = null, notice = CompanionForm.Notice.FAILED.takeIf { failed }))
            return
        }
        launch(form) { pending ->
            val frozen = library.preview(form.access, ticket.kind, uri) { current(pending) && pending.picker === ticket }
            pending.withSlot(ticket.kind, CompanionSlot(frozen = frozen))
        }
    }

    val hasJournal get() = library.memories != null

    // Keep the database observer in the model. Only publish results for the
    // original screen on the main dispatcher, outside Compose's frame clock.
    fun openJournal(access: CompanionLibraryAccess,
        update: (MemoryPage?) -> Unit): kotlinx.coroutines.Job = viewModelScope.launch {
        val feed = requireNotNull(library.memories)
        feed.pages(access, onlyIfWorn = false).collect { page ->
            if (access.isLive() && (state.value as? CompanionSettingsState.Editing)?.form?.access === access)
                update(page?.takeIf { it.readable() })
        }
    }

    fun wear(form: CompanionForm, page: com.dayforge.data.companion.MemoryPage, on: Boolean) {
        if (page.access !== form.access || !page.live()) return
        launch(form) {
            requireNotNull(library.memories).choose(page, on)
            it
        }
    }

    fun install(form: CompanionForm, kind: CompanionKind) {
        val frozen = form.slot(kind).frozen ?: return
        launch(form) {
            val entry = library.install(form.access, frozen)
            it.withSlot(kind, CompanionSlot(entry)).copy(catalog = library.catalog(form.access), notice = CompanionForm.Notice.INSTALLED)
        }
    }
    fun apply(form: CompanionForm) {
        if (!form.canApply) return
        launch(form) {
            library.apply(form.access, form.generation, form.appearance.entry, form.personality.entry, form.mode,
                autonomousMotion = form.autonomousMotion.takeIf { form.canChooseMotion }, cast = form.cast)
            CompanionForm(form.access, library.catalog(form.access), form.legacyCount, notice = CompanionForm.Notice.APPLIED)
        }
    }
    fun disable(form: CompanionForm) = launch(form) {
        library.disable(form.access, form.generation)
        CompanionForm(form.access, library.catalog(form.access), form.legacyCount, notice = CompanionForm.Notice.DISABLED)
    }
    fun delete(form: CompanionForm, entry: CompanionEntry) = launch(form) {
        library.delete(form.access, entry)
        val draft = if (form.slot(entry.kind).entry == entry) it.withSlot(entry.kind, CompanionSlot()) else it
        draft.copy(catalog = library.catalog(form.access), notice = CompanionForm.Notice.REMOVED)
    }
    private fun launch(form: CompanionForm, action: suspend (CompanionForm) -> CompanionForm) {
        if (form.busy) return
        val pending = form.copy(busy = true, notice = null)
        if (!replace(form, pending)) return
        viewModelScope.launch {
            try {
                val updated = action(pending)
                replace(pending, updated.copy(busy = false, picker = null))
            } catch (failure: Exception) {
                if (failure is CancellationException) throw failure
                val stale = failure.message in setOf("COMPANION_STALE_INSTANCE", "COMPANION_SELECTION_CHANGED")
                if (stale && current(pending)) {
                    try {
                        val latest = library.catalog(form.access)
                        replace(pending, CompanionForm(form.access, latest, form.legacyCount, notice = CompanionForm.Notice.RECHECK))
                    } catch (e: Exception) {
                        if (e is CancellationException) throw e
                        if (current(pending)) state.value = CompanionSettingsState.Unavailable
                    }
                } else {
                    val notice = when (failure.message) {
                        "COMPANION_FORMAT_VERSION" -> CompanionForm.Notice.VERSION
                        "COMPANION_VERSION_CONFLICT" -> CompanionForm.Notice.CONFLICT
                        "COMPANION_DAMAGED" -> CompanionForm.Notice.DAMAGED
                        "COMPANION_LIMIT" -> CompanionForm.Notice.LIMIT
                        else -> CompanionForm.Notice.FAILED
                    }
                    replace(pending, form.copy(busy = false, picker = null, notice = notice))
                }
            }
        }
    }

    suspend fun material(access: CompanionLibraryAccess, slot: CompanionSlot): CompanionCandidate? {
        access.checkLive()
        return slot.frozen ?: slot.entry?.let { library.read(access, it) }
    }
    override fun onCleared() { leave(); super.onCleared() }
}
