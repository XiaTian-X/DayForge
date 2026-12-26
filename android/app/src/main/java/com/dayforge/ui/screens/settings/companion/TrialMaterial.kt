package com.dayforge.ui.screens.settings.companion

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.produceState
import com.dayforge.data.companion.CompanionCandidate
import com.dayforge.data.companion.CompanionKind
import com.dayforge.data.companion.CompanionLibraryAccess
import kotlinx.coroutines.CancellationException

/** An empty slot is a real built-in choice. A pending or failed read is not. */
internal sealed interface TrialMaterial {
    data object Builtin : TrialMaterial
    data object Loading : TrialMaterial
    data object Unsupported : TrialMaterial
    data object Unavailable : TrialMaterial
    data object Damaged : TrialMaterial
    data class Ready(val candidate: CompanionCandidate) : TrialMaterial

    val available get() = this == Builtin || this is Ready
}

/** Reset just this slot when a document changes. Keep the selected scene and the other slot. */
@Composable
internal fun trialMaterial(form: CompanionForm, kind: CompanionKind,
    load: suspend (CompanionLibraryAccess, CompanionSlot) -> CompanionCandidate?): TrialMaterial {
    val access = form.access
    val slot = form.slot(kind)
    if (!access.isLive()) return TrialMaterial.Unavailable
    slot.frozen?.let {
        return if (it.access === access && it.kind == kind) TrialMaterial.Ready(it) else TrialMaterial.Unavailable
    }
    val entry = slot.entry
    if (entry == null) {
        val supported = if (kind == CompanionKind.APPEARANCE) form.cast.actor != null else form.cast.temperament != null
        return if (supported) TrialMaterial.Builtin else TrialMaterial.Unsupported
    }
    if (entry in form.catalog.damaged) return TrialMaterial.Damaged
    return key(access, entry) {
        val result by produceState<TrialMaterial>(TrialMaterial.Loading, access, entry) {
            val material = try {
                val item = load(access, slot)
                if (item != null && item.access === access && item.kind == kind && item.digest == entry.digest)
                    TrialMaterial.Ready(item) else TrialMaterial.Unavailable
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                if (error.message == "COMPANION_DAMAGED") TrialMaterial.Damaged else TrialMaterial.Unavailable
            }
            if (access.isLive()) value = material
        }
        result
    }
}
