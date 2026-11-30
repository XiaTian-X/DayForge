package com.dayforge.domain.service

import android.content.Context
import android.net.Uri
import com.dayforge.data.appearance.*
import com.dayforge.data.local.AccountIconMemory
import com.dayforge.data.local.TokenManager
import com.dayforge.domain.appearance.ThemeVersionRef
import com.dayforge.domain.model.IconReference
import java.lang.ref.WeakReference
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.withContext

internal sealed interface IconImageState {
    data object Loading : IconImageState
    data object Empty : IconImageState
    data class Ready(val raster: IconRaster) : IconImageState
    data class Failed(val error: Exception) : IconImageState
}

/** Consumer owns this reference; invalidation drops pixels immediately, without recycling them. */
internal class IconImageHandle(val displayKey: IconDisplayKey? = null) : AccountIconMemory.Cache {
    private val monitor = Any()
    private var generation = Any()
    private var blocked = false
    private var closed = false
    private var namespace: AccountIconNamespace? = null
    private val mutable = MutableStateFlow<IconImageState>(IconImageState.Loading)
    private val reload = MutableStateFlow<Any?>(generation)
    val state = mutable.asStateFlow()
    internal val requests = reload.asStateFlow()
    override fun authenticationTransition(blocked: Boolean) = synchronized(monitor) {
        generation = Any(); this.blocked = blocked; mutable.value = IconImageState.Empty
        reload.value = if (blocked || closed) null else generation
    }
    fun close() = synchronized(monitor) {
        closed = true; generation = Any(); mutable.value = IconImageState.Empty; reload.value = null
    }
    internal fun begin(expected: Any? = null): Any? = synchronized(monitor) {
        if (closed || blocked) return@synchronized null
        if (expected != null && expected !== generation) return@synchronized null
        if (expected == null) generation = Any()
        if (displayKey == null || mutable.value !is IconImageState.Ready) mutable.value = IconImageState.Loading
        generation
    }
    internal fun restore(value: AccountIconNamespace, raster: IconRaster) = synchronized(monitor) {
        if (!closed && !blocked && namespace == null && !raster.bitmap.isRecycled) {
            namespace = value; mutable.value = IconImageState.Ready(raster)
        }
    }
    /** A surviving object consumer may reauthenticate, but never rebind to a different replica. */
    internal fun bind(stamp: Any, value: AccountIconNamespace): Boolean = synchronized(monitor) {
        if (closed || blocked || generation !== stamp || (namespace != null && namespace != value)) false
        else { namespace = value; true }
    }
    internal fun refresh(value: AccountIconNamespace) = synchronized(monitor) {
        if (!closed && !blocked && (namespace == null || namespace == value)) {
            generation = Any(); mutable.value = IconImageState.Empty; reload.value = generation
        }
    }
    internal fun publish(stamp: Any, state: IconImageState) = synchronized(monitor) {
        if (!closed && !blocked && generation === stamp) { mutable.value = state; true } else false
    }
}

internal data class IconPackSource(val context: AccountIconContext, val pack: com.dayforge.domain.model.IconPack,
    val preview: AccountIconPackPreview? = null)

internal enum class IconMaterialOutcome { COMPLETE, RETRY, ATTENTION, UNSUPPORTED, INACTIVE }

internal class AccountIconRuntime(
    val metadata: AccountIconRepository, val store: AccountIconStore, val renderer: AccountIconRenderer,
    val imports: AccountIconImport, val documents: AccountIconDocuments, val close: () -> Unit,
    private val maximumRoundMillis: Long = 240_000
) {
    val transfers get() = imports.transfers
    init {
        require(store.usesMetadata(metadata) && transfers.usesStores(metadata, store)) { "ICON_TRANSFER_STORE_MISMATCH" }
        require(maximumRoundMillis in 1..240_000)
    }
    private val materialOwner = kotlinx.coroutines.sync.Mutex()
    val catalog by lazy { metadata.remoteCatalog(transfers) }
    val processor by lazy { com.dayforge.data.appearance.AccountIconTransferProcessor(metadata, store, transfers, materialOwner) }
    val catalogProcessor by lazy { com.dayforge.data.appearance.AccountIconCatalogProcessor(metadata, catalog, materialOwner) }

    suspend fun install(preview: AccountIconPackPreview) = materialOwner.withLock { imports.confirm(preview) }

    suspend fun installConfiguration(context: AccountIconContext, plan: com.dayforge.data.export.NextConfigImportPlan) =
        materialOwner.withLock { imports.confirmConfiguration(context, plan) }

    /** One captured session/route and sole owner, including the real file recovery and all phases. */
    suspend fun synchronize(context: AccountIconContext, http: AccountIconHttp,
        dependenciesChanged: () -> Unit = {}): IconMaterialOutcome = materialOwner.withLock {
        synchronizeOwned(context, http, dependenciesChanged)
    }

    /** Fresh remote admission and full verification share the SAME canonical owner. The callback
     * is never ordinary publication; its recovery lease only restores the archived exact choice.
     */
    internal suspend fun <T : Any> recoverAndInspect(context: AccountIconContext, http: AccountIconHttp,
        inspect: suspend () -> T): Pair<IconMaterialOutcome, T?> = materialOwner.withLock {
        requireNotNull(context.recovery)
        val outcome = synchronizeOwned(context, http) {}
        outcome to if (outcome == IconMaterialOutcome.COMPLETE) inspect() else null
    }

    /** Keeps the canonical material owner across verification leases AND final publication.
     * This mutex is not access authority: every scoped operation still requires its verified
     * recovery context. The supplied owned round cannot escape its job or this callback.
     */
    internal suspend fun <T> coordinateReplicaCompletion(block: suspend (
        suspend (AccountIconContext, AccountIconHttp) -> IconMaterialOutcome) -> T): T = materialOwner.withLock {
        val job = requireNotNull(kotlinx.coroutines.currentCoroutineContext()[kotlinx.coroutines.Job])
        var open = true
        try {
            block { context, http ->
                check(open && job.isActive && kotlinx.coroutines.currentCoroutineContext()[kotlinx.coroutines.Job] === job) {
                    "ICON_RECOVERY_OWNER_CLOSED"
                }
                requireNotNull(context.recovery)
                synchronizeOwned(context, http) {}
            }
        } finally { open = false }
    }

    private suspend fun synchronizeOwned(context: AccountIconContext, http: AccountIconHttp,
        dependenciesChanged: () -> Unit): IconMaterialOutcome =
        withTimeoutOrNull(maximumRoundMillis) {
            http.session(context) { session ->
                session.authorize(context)
                // Audit both durable journals BEFORE deleting even an exact owned temporary file.
                transfers.work(context)
                catalog.next(context)
                try { store.recoverDownloads(context) }
                catch (error: Exception) {
                    if (error is CancellationException) throw error
                    // A local file failure is not a transient remote/network failure.
                    throw IllegalStateException("ICON_RECOVERY_REQUIRED", error)
                }
                val transferred = processor.admitted(context, session)
                if (transferred.completed > 0) dependenciesChanged()
                val directory = catalogProcessor.admitted(context, session)
                if (directory.batch.entries > 0) dependenciesChanged()
                val defaultOutcome = when {
                    context.recovery != null -> IconMaterialOutcome.COMPLETE
                    session.supportsDefaultPack -> synchronizeDefault(context, session)
                    else -> {
                        metadata.defaultUnavailable(context)
                        IconMaterialOutcome.COMPLETE
                    }
                }
                val work = transfers.work(context)
                when {
                    directory.retryable || directory.batch.limited || work.pending -> IconMaterialOutcome.RETRY
                    directory.batch.stopped || work.blocked -> IconMaterialOutcome.ATTENTION
                    else -> defaultOutcome
                }
            } ?: run {
                if (context.recovery == null) metadata.defaultUnavailable(context)
                IconMaterialOutcome.UNSUPPORTED
            }
        } ?: IconMaterialOutcome.RETRY // Only our deadline; parent cancellation still propagates after IO joins.

    private suspend fun synchronizeDefault(context: AccountIconContext, session: AccountIconHttp.Session): IconMaterialOutcome {
        return try {
            var preference = metadata.observeDefault(context, session.defaultPack())
            val change = preference.pending
            if (change != null) {
                store.verifyDefaultPublication(context, change)
                if (metadata.preference(context) != preference) return IconMaterialOutcome.RETRY
                session.authorize(context)
                val reply = try {
                    session.setDefaultPack(change)
                } catch (error: MaterialHttpFailure) {
                    if (error.status != 409 || error.code != "DEFAULT_PACK_VERSION_CONFLICT") throw error
                    session.defaultPack()
                }
                preference = metadata.observeDefault(context, reply)
            }
            if (store.applyDefaultIfReady(context, preference)) IconMaterialOutcome.COMPLETE else IconMaterialOutcome.RETRY
        } catch (error: MaterialHttpFailure) {
            metadata.reauthorize(context)
            if (error.code in setOf("SERVER_IDENTITY_MISMATCH", "SYNC_EPOCH_MISMATCH"))
                throw IllegalStateException("ICON_SERVER_IDENTITY_CHANGED")
            if (error.code in setOf("PACK_NOT_FOUND", "ASSET_CONTENT_PENDING") || materialRetryable(error))
                IconMaterialOutcome.RETRY else IconMaterialOutcome.ATTENTION
        } catch (error: java.io.IOException) {
            metadata.reauthorize(context)
            if (materialRetryable(error)) IconMaterialOutcome.RETRY else IconMaterialOutcome.ATTENTION
        } catch (error: IllegalStateException) {
            if (error.message in setOf("ICON_DEFAULT_CHANGED", "ICON_SELECTION_CHANGED")) IconMaterialOutcome.RETRY else throw error
        }
    }

}

/** Lazy process-singleton storage, using the same authoritative credentials/coordinator as login. */
@Singleton
class AccountIconController internal constructor(
    private val factory: () -> AccountIconRuntime,
    private val tokens: TokenManager
) {
    @Inject constructor(@ApplicationContext context: Context, tokens: TokenManager, sessions: AccountSessionCoordinator) : this({
        val db = AccountIconDatabase.open(context)
        val metadata = AccountIconRepository(db, tokens, sessions)
        val store = AccountIconStore(metadata, AccountIconFiles(context.filesDir))
        val imports = AccountIconImport(metadata, store, AccountIconTransfers(db, metadata, store))
        AccountIconRuntime(metadata, store, AccountIconRenderer(metadata, store), imports,
            AccountIconDocuments(imports, context.contentResolver), db::close)
    }, tokens)

    private val runtime = lazy(factory)
    private val snapshots = IconDisplaySnapshots().also(tokens::registerIconCache)
    private val materialWakeups = MutableSharedFlow<Unit>(extraBufferCapacity = 1,
        onBufferOverflow = BufferOverflow.DROP_OLDEST)
    internal val workRequests = materialWakeups.asSharedFlow()
    private val businessWakeups = MutableSharedFlow<Unit>(extraBufferCapacity = 1,
        onBufferOverflow = BufferOverflow.DROP_OLDEST)
    internal val businessRequests = businessWakeups.asSharedFlow()
    internal fun requestMaterialSync() { materialWakeups.tryEmit(Unit) }
    private val references = mutableListOf<WeakReference<IconImageHandle>>()
    private val imageMonitor = Any()
    private var imageCalls = 0
    private var imagesIdle = CompletableDeferred<Unit>().apply { complete(Unit) }
    private suspend fun <T> io(block: suspend (AccountIconRuntime) -> T): T =
        withContext(Dispatchers.IO) { block(runtime.value) }
    internal fun registerConsumer(cache: AccountIconMemory.Cache) = tokens.registerIconCache(cache)
    internal suspend fun capture() = io { it.metadata.capture() }

    /** Explicit recovery owner reuses the ONE lazy runtime. Unknown authentication must not
     * initialize storage. Establish normal owned Room baseline before archive schema reads;
     * scoped workflow proofs, not this callback, authorize any frozen/destination mutations.
     */
    internal suspend fun <T> withReplicaRuntime(block: suspend (AccountIconRuntime) -> T): T = withContext(Dispatchers.IO) {
        val access = requireNotNull(tokens.localIconAccess()) { "ICON_ACCESS_DENIED" }
        val storage = runtime.value
        val context = storage.metadata.capture()
        check(context.access == access) { "ICON_SESSION_CHANGED" }
        storage.metadata.recoveryMetadata(context)
        block(storage)
    }
    internal suspend fun prepareConfigExport(context: AccountIconContext, uses: List<ConfigIconUse>,
        manifest: (com.dayforge.domain.model.IconPack?, List<String>) -> com.dayforge.domain.model.ConfigBundle) =
        io { AccountConfigExport(it.metadata, it.store).prepare(context, uses, manifest) }
    internal suspend fun <T> publishConfigExport(preview: AccountConfigExportPreview,
        block: (ValidatedConfigBundle) -> T): T =
        io { AccountConfigExport(it.metadata, it.store).publish(preview, block) }
    internal suspend fun transferJobs(context: AccountIconContext) = io { it.transfers.jobs(context) }
    internal suspend fun dependencies(context: AccountIconContext, declarations: Set<String>, content: Set<String>) =
        io { it.catalog.dependencies(context, declarations, content) }
    internal suspend fun synchronize(http: AccountIconHttp): IconMaterialOutcome = withContext(Dispatchers.IO) {
        // Incomplete/unknown authority never initializes the material DB/runtime or sends HTTP.
        val access = tokens.localIconAccess() ?: return@withContext IconMaterialOutcome.INACTIVE
        val storage = runtime.value
        val context = storage.metadata.capture()
        check(context.access == access) { "ICON_SESSION_CHANGED" }
        var changed = false
        try {
            storage.synchronize(context, http) { changed = true; businessWakeups.tryEmit(Unit) }
        } finally {
            // Empty/retry rounds are not content changes. Include committed partial progress,
            // but never publish under authority lost while the round was running.
            if (changed) storage.metadata.authorized(context) { refreshReferences(context.namespace) }
        }
    }
    internal suspend fun refreshCatalog(http: com.dayforge.data.appearance.AccountIconHttp) = io {
        val context = it.metadata.capture()
        val result = it.catalogProcessor.run(context, http)
        if (result.entries > 0) it.metadata.authorized(context) { refreshReferences(context.namespace) }
        result
    }
    internal suspend fun transfer(http: com.dayforge.data.appearance.AccountIconHttp) = io {
        val context = it.metadata.capture()
        val result = it.processor.run(context, http)
        if (result.downloaded) it.metadata.authorized(context) { refreshReferences(context.namespace) }
        result
    }
    internal suspend fun library(context: AccountIconContext) = io {
        it.metadata.library(context)
    }
    internal fun observeLibrary(context: AccountIconContext) = kotlinx.coroutines.flow.flow {
        emitAll(io { it.metadata.observeLibrary(context) })
    }.flowOn(Dispatchers.IO)

    /** New fixed references require owned immutable metadata; an unchanged missing reference is retained. */
    internal suspend fun authorizeEditReference(session: com.dayforge.data.local.LocalDataSession,
        reference: IconReference, previous: IconReference, oneTime: Boolean) {
        if (reference is IconReference.Role) {
            require(com.dayforge.domain.model.iconAllowed(reference, oneTime)) { "ICON_PURPOSE_MISMATCH" }
            return
        }
        val access = tokens.localIconAccess()
        if (access == null) {
            check(reference == previous) { "ICON_ACCESS_DENIED" }
            return
        }
        check(access.session == session) { "ICON_SESSION_CHANGED" }
        io {
            val context = it.metadata.capture()
            check(context.access == access) { "ICON_SESSION_CHANGED" }
            val asset = it.metadata.asset(context, (reference as IconReference.Asset).assetId)
            if (asset == null) check(reference == previous) { "ICON_ASSET_NOT_OWNED" }
            else require(com.dayforge.domain.model.iconAllowed(reference, oneTime, asset)) { "ICON_PURPOSE_MISMATCH" }
            it.metadata.reauthorize(context)
        }
    }

    /** New graph references have no old asset to retain. Validate the complete set before
     * the business writer acquires its lock; it still checks the original creation session.
     */
    internal suspend fun authorizeCreationReferences(session: com.dayforge.data.local.LocalDataSession,
        references: List<Pair<IconReference, Boolean>>) {
        val fixed = references.filter { (reference, oneTime) ->
            if (reference is IconReference.Role) {
                require(com.dayforge.domain.model.iconAllowed(reference, oneTime)) { "ICON_PURPOSE_MISMATCH" }
                false
            } else true
        }
        if (fixed.isEmpty()) return
        val access = requireNotNull(tokens.localIconAccess()) { "ICON_ACCESS_DENIED" }
        check(access.session == session) { "ICON_SESSION_CHANGED" }
        io {
            val context = it.metadata.capture()
            check(context.access == access) { "ICON_SESSION_CHANGED" }
            val assets = it.metadata.assets(context, fixed.map { (reference, _) ->
                (reference as IconReference.Asset).assetId
            }.toSet())
            fixed.forEach { (reference, oneTime) ->
                val asset = checkNotNull(assets[(reference as IconReference.Asset).assetId]) { "ICON_ASSET_NOT_OWNED" }
                require(com.dayforge.domain.model.iconAllowed(reference, oneTime, asset)) { "ICON_PURPOSE_MISMATCH" }
            }
            it.metadata.reauthorize(context)
        }
    }
    // Publication has no payload queued back to Main; guards + short state update share authority.
    internal suspend fun publish(context: AccountIconContext, block: () -> Unit) = io { it.metadata.authorized(context, block) }
    internal suspend fun preview(context: AccountIconContext, uri: Uri): AccountIconPackPreview = io { storage ->
        storage.metadata.reauthorize(context)
        val value = storage.documents.preview(uri)
        check(value.context.access == context.access) { "ICON_SESSION_CHANGED" }
        storage.metadata.reauthorize(context)
        value
    }
    internal suspend fun install(preview: AccountIconPackPreview) = try {
        io {
            val receipt = it.install(preview)
            it.metadata.authorized(preview.context) { refreshReferences(preview.context.namespace) }
            receipt
        }
    } finally {
        // Includes file-phase failure/cancellation after durable queue commit; never emits per tick/page.
        materialWakeups.tryEmit(Unit)
    }
    internal suspend fun installConfiguration(context: AccountIconContext, plan: com.dayforge.data.export.NextConfigImportPlan) = try {
        io {
            val receipt = it.installConfiguration(context, plan)
            it.metadata.authorized(context) { refreshReferences(context.namespace) }
            receipt
        }
    } finally { materialWakeups.tryEmit(Unit) }
    internal suspend fun select(context: AccountIconContext, expected: Long, version: IconPackVersion?) =
        io { it.store.select(context, expected, version) }
    internal suspend fun followAccount(context: AccountIconContext, expectedGeneration: Long) =
        io { it.store.followAccount(context, expectedGeneration) }.also { requestMaterialSync() }
    internal suspend fun selectAccountDefault(context: AccountIconContext, expectedGeneration: Long,
        version: IconPackVersion?, expectedDefaultVersion: Long) = try {
        io { it.store.selectAccountDefault(context, expectedGeneration, version, expectedDefaultVersion) }
    } finally { requestMaterialSync() }

    internal fun image(): IconImageHandle = IconImageHandle().also(::registerConsumer)
    internal fun referenceImage(key: IconDisplayKey? = null): IconImageHandle =
        IconImageHandle(key).also { handle ->
            registerConsumer(handle)
            snapshots.restore(handle)
            synchronized(references) {
                references.removeAll { it.get() == null }
                references.add(WeakReference(handle))
            }
        }
    private fun refreshReferences(namespace: AccountIconNamespace) = synchronized(references) {
        snapshots.invalidate()
        val iterator = references.iterator()
        while (iterator.hasNext()) {
            val handle = iterator.next().get()
            if (handle == null) iterator.remove() else handle.refresh(namespace)
        }
    }
    internal suspend fun load(handle: IconImageHandle, source: IconPackSource, assetId: String,
        theme: ThemeVersionRef, dark: Boolean, size: IconRasterSize, tint: Int) =
        imageWork(handle) { storage, stamp ->
            val image = source.preview?.let {
                check(it.context.access == source.context.access && it.manifest == source.pack) { "ICON_SESSION_CHANGED" }
                storage.renderer.renderPreview(it, assetId, dark, size, tint)
            } ?: run {
                check(storage.metadata.pack(source.context, source.pack.packId, source.pack.revision) == source.pack) { "ICON_PACK_NOT_OWNED" }
                check(source.pack.assets.any { it.assetId == assetId }) { "ICON_ASSET_NOT_OWNED" }
                storage.renderer.render(source.context, assetId, theme, dark, size, tint)
            }
            storage.metadata.authorized(source.context) { handle.publish(stamp, IconImageState.Ready(image)) }
        }
    internal suspend fun loadReference(handle: IconImageHandle, request: Any, reference: IconReference,
        oneTime: Boolean, theme: ThemeVersionRef, dark: Boolean, size: IconRasterSize, tint: Int) =
        imageWork(handle, request) { storage, stamp ->
            check(handle.displayKey == null || handle.displayKey ==
                IconDisplayKey(reference, oneTime, theme, dark, size, tint)) { "ICON_DISPLAY_REQUEST_CHANGED" }
            val snapshotTicket = snapshots.ticket()
            val context = storage.metadata.capture()
            check(storage.metadata.authorized(context) { handle.bind(stamp, context.namespace) }) { "ICON_IMAGE_NAMESPACE_CHANGED" }
            val rendered = storage.renderer.renderReference(context, reference, oneTime, theme, dark, size, tint)
            storage.metadata.withSelection(context, rendered.resolution.selection) {
                snapshots.publish(handle, stamp, snapshotTicket, context.namespace,
                    rendered.raster?.let(IconImageState::Ready) ?: IconImageState.Empty)
            }
        }
    private suspend fun imageWork(handle: IconImageHandle, request: Any? = null,
        block: suspend (AccountIconRuntime, Any) -> Unit) {
        val stamp = handle.begin(request) ?: return
        synchronized(imageMonitor) {
            if (imageCalls++ == 0) imagesIdle = CompletableDeferred()
        }
        try {
            io { block(it, stamp) }
        } catch (error: Exception) {
            if (error is CancellationException) throw error
            // A stale handle is already empty; it cannot display a new owner's result/error.
            snapshots.fail(handle, stamp, IconImageState.Failed(error))
        } finally {
            synchronized(imageMonitor) { if (--imageCalls == 0) imagesIdle.complete(Unit) }
        }
    }
    /** After disposing consumers; completion means real image I/O and drawing have joined. */
    internal suspend fun awaitImages() {
        while (true) {
            val pending = synchronized(imageMonitor) { if (imageCalls == 0) null else imagesIdle } ?: return
            pending.await()
        }
    }
    /** Only an explicit process/test owner may close after joining all its callers. */
    internal fun close() { snapshots.invalidate(); if (runtime.isInitialized()) runtime.value.close() }
}
