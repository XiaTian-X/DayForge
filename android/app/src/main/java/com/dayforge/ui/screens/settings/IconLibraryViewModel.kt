package com.dayforge.ui.screens.settings

import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.dayforge.data.appearance.AccountIconCatalog
import com.dayforge.data.appearance.AccountIconContext
import com.dayforge.data.appearance.IconPackVersion
import com.dayforge.data.local.AccountIconMemory
import com.dayforge.domain.model.IconPack
import com.dayforge.domain.service.AccountIconController
import com.dayforge.domain.service.IconPackSource
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

internal data class IconLibraryState(
    val context: AccountIconContext? = null,
    val catalog: AccountIconCatalog? = null,
    val source: IconPackSource? = null,
    val loading: Boolean = false,
    val busy: Boolean = false,
    val picking: Boolean = false,
    val error: String? = null,
    val installConfirmed: Boolean = false
) {
    val installed: Boolean get() {
        val pack = source?.preview?.manifest ?: return false
        return installConfirmed && IconPackVersion(pack.packId, pack.revision) in catalog?.readyVersions.orEmpty()
    }
}

/** Page state is deliberately not restored from a Bundle: previews and picker authority expire. */
@HiltViewModel
class IconLibraryViewModel @Inject constructor(internal val icons: AccountIconController) : ViewModel() {
    private val monitor = Any()
    private var open = false
    private var blocked = false
    private var stamp = Any()
    private var page = Any()
    private var failure: Pair<com.dayforge.data.local.LocalIconAccess, String>? = null
    private var pickerNotice: String? = null
    private data class Picker(val context: AccountIconContext, val stamp: Any)
    // Keep an invalidated outstanding request until its result arrives; never rebind that URI.
    private var picker: Picker? = null
    private var operation: Job? = null
    private val reload = MutableStateFlow(stamp)
    private val mutable = MutableStateFlow(IconLibraryState())
    internal val state = mutable.asStateFlow()
    private val invalidator = object : AccountIconMemory.Cache {
        override fun authenticationTransition(blocked: Boolean) = synchronized(monitor) {
            this@IconLibraryViewModel.blocked = blocked
            invalidate()
        }
    }

    init {
        icons.registerConsumer(invalidator)
        viewModelScope.launch {
            reload.collectLatest { request ->
                if (!synchronized(monitor) { open && !blocked && stamp === request }) return@collectLatest
                put(request) { IconLibraryState(loading = true, picking = picker != null, error = pickerNotice) }
                try {
                    val context = icons.capture()
                    icons.observeLibrary(context).collect { catalog ->
                        icons.publish(context) { put(request) { current ->
                            current.copy(context = context, catalog = catalog, loading = false,
                                source = current.source?.takeIf { it.preview != null || it.pack in catalog.packs },
                                picking = picker != null,
                                error = failure?.takeIf { it.first == context.access }?.second ?: pickerNotice)
                        } }
                    }
                } catch (error: Exception) {
                    if (error is CancellationException) throw error
                    put(request) { IconLibraryState(error = error.code(), picking = picker != null) }
                }
            }
        }
    }

    private fun invalidate(keepPickerNotice: Boolean = false) {
        stamp = Any()
        failure = null
        if (!keepPickerNotice) pickerNotice = null
        mutable.value = IconLibraryState(loading = open && !blocked)
        reload.value = stamp
    }
    internal fun openPage() = synchronized(monitor) { open = true; page = Any(); invalidate(keepPickerNotice = true) }
    internal fun closePage() {
        synchronized(monitor) { open = false; page = Any(); invalidate() }
        operation?.cancel()
    }
    internal fun refresh() = synchronized(monitor) {
        if (open && !blocked && !mutable.value.loading && operation?.isActive != true && picker == null) {
            icons.requestMaterialSync()
            invalidate()
        }
    }
    private fun put(request: Any, update: (IconLibraryState) -> IconLibraryState) = synchronized(monitor) {
        if (open && !blocked && stamp === request) mutable.value = update(mutable.value)
    }
    private fun Exception.code() = message?.takeIf { Regex("ICON_[A-Z_]{1,64}").matches(it) } ?: "ICON_LIBRARY_FAILED"

    /** Must succeed BEFORE launch. Callback without this live ticket fails closed, including death. */
    internal fun beginPicker(): Boolean = synchronized(monitor) {
        val context = mutable.value.context
        if (!open || blocked || context == null || picker != null || operation?.isActive == true) false
        else {
            picker = Picker(context, stamp)
            pickerNotice = null
            mutable.value = mutable.value.copy(picking = true, error = null)
            true
        }
    }
    internal fun pickerResult(uri: Uri?) {
        val ticket = synchronized(monitor) {
            val current = picker
            picker = null
            mutable.value = mutable.value.copy(picking = false)
            current
        }
        if (ticket == null) {
            pickerError("ICON_PICKER_EXPIRED")
            return
        }
        if (!synchronized(monitor) { open && !blocked && stamp === ticket.stamp }) {
            pickerError("ICON_PICKER_EXPIRED")
            return
        }
        if (uri == null) {
            return
        }
        act(ticket.context, ticket.stamp) {
            val preview = icons.preview(ticket.context, uri)
            icons.publish(ticket.context) { put(ticket.stamp) {
                it.copy(source = IconPackSource(ticket.context, preview.manifest, preview), installConfirmed = false)
            } }
        }
    }
    internal fun pickerUnavailable() {
        pickerResult(null)
        pickerError("ICON_PICKER_UNAVAILABLE")
    }
    private fun pickerError(code: String) = synchronized(monitor) {
        if (!blocked) {
            pickerNotice = code
            if (open) mutable.value = mutable.value.copy(error = code)
        }
    }
    internal fun inspect(pack: IconPack) = synchronized(monitor) {
        val current = mutable.value
        if (!open || blocked || current.busy || current.picking) return@synchronized
        if (current.catalog?.packs?.contains(pack) == true && current.context != null)
            mutable.value = current.copy(source = IconPackSource(current.context, pack), installConfirmed = false, error = null)
    }
    internal fun dismissPreview() = synchronized(monitor) {
        if (!mutable.value.busy) mutable.value = mutable.value.copy(source = null, error = null, installConfirmed = false)
    }
    internal fun install() {
        val (request, current) = synchronized(monitor) { stamp to mutable.value }
        val preview = current.source?.preview ?: return
        act(preview.context, request) {
            icons.install(preview)
            icons.publish(preview.context) { put(request) { it.copy(installConfirmed = true) } }
        }
    }
    internal fun select(version: IconPackVersion?, displayed: IconLibraryState = state.value) = withChoice(displayed) { context, catalog ->
        icons.select(context, catalog.selection.generation, version)
    }
    internal fun followAccount(displayed: IconLibraryState) = withChoice(displayed) { context, catalog ->
        icons.followAccount(context, catalog.selection.generation)
    }
    internal fun selectAccountDefault(version: IconPackVersion?, displayed: IconLibraryState) = withChoice(displayed) { context, catalog ->
        icons.selectAccountDefault(context, catalog.selection.generation, version, requireNotNull(catalog.defaultVersion))
    }
    private fun withChoice(displayed: IconLibraryState, action: suspend (AccountIconContext, AccountIconCatalog) -> Unit) {
        val context = displayed.context ?: return
        val catalog = displayed.catalog ?: return
        val request = synchronized(monitor) {
            if (mutable.value.context !== context || picker != null) return
            stamp
        }
        act(context, request) { action(context, catalog) }
    }
    private fun act(context: AccountIconContext, request: Any, action: suspend () -> Unit) {
        synchronized(monitor) {
            if (!open || blocked || stamp !== request || operation?.isActive == true) return
            val ownerPage = page
            failure = null
            mutable.value = mutable.value.copy(busy = true, error = null)
            operation = viewModelScope.launch {
                try { action() }
                catch (error: Exception) {
                    if (error is CancellationException) throw error
                    // A selection transition can change the page stamp without changing ownership.
                    // Reauthorize, then attach failure only to the same current account's fresh state.
                    try { icons.publish(context) { synchronized(monitor) {
                        if (open && !blocked && page === ownerPage) {
                            failure = context.access to error.code()
                            mutable.value = mutable.value.copy(error = error.code())
                        }
                    } } } catch (authorization: Exception) {
                        if (authorization is CancellationException) throw authorization
                    }
                } finally { put(request) { it.copy(busy = false) } }
            }
        }
    }
    override fun onCleared() { closePage() }
}
