package com.dayforge.data.companion

import android.content.ContentResolver
import android.content.Context
import android.content.res.AssetFileDescriptor
import android.net.Uri
import android.os.CancellationSignal
import com.dayforge.data.appearance.AccountIconNamespace
import com.dayforge.data.appearance.AppearanceDocuments
import com.dayforge.data.local.LocalDataSession
import com.dayforge.data.local.TokenManager
import com.dayforge.domain.model.isContractUuid
import com.dayforge.domain.service.AccountSessionCoordinator
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal enum class CompanionBinding { DEVICE_ONLY, ACCOUNT }

/** Classify an already authenticated ordinary session. Opaque v4 labels never name private files. */
internal fun LocalDataSession.companionBinding(): CompanionBinding? {
    val account = authentication.userId
    if (account.isBlank() || authentication.generation.isBlank()) return null
    if (serverInstanceId == null && syncEpoch == null) return CompanionBinding.DEVICE_ONLY
    if (serverInstanceId.isNullOrBlank() || syncEpoch.isNullOrBlank()) return null
    return if (listOf(account, serverInstanceId, syncEpoch).all(::isContractUuid))
        CompanionBinding.ACCOUNT else CompanionBinding.DEVICE_ONLY
}

/** Bound to the original login lifetime and caller's display/request lifetime. */
internal class CompanionLibraryAccess(
    internal val session: LocalDataSession, private val current: () -> Boolean
) {
    internal val owner: String = with(AccountIconNamespace(session.authentication.userId,
        requireNotNull(session.serverInstanceId), requireNotNull(session.syncEpoch))) {
        companionHash("$accountId/$serverInstanceId/$syncEpoch".toByteArray(Charsets.US_ASCII))
    }
    fun isLive(): Boolean = current()
    internal fun checkLive() = check(isLive()) { "COMPANION_ACCESS_CHANGED" }
}

@Singleton
internal class CompanionLibrary(
    private val storeRoot: File, private val tokens: TokenManager, private val sessions: AccountSessionCoordinator,
    private val openRead: (Uri, CancellationSignal) -> AssetFileDescriptor?
) {
    @Inject constructor(@ApplicationContext context: Context, tokens: TokenManager, sessions: AccountSessionCoordinator) :
        this(context.noBackupFilesDir, tokens, sessions, { uri, signal ->
            context.contentResolver.openAssetFileDescriptor(uri, "r", signal)
        })
    private val revision = MutableStateFlow(0L)
    /** Installing or deleting an unselected pack cannot end an active check-in visit. */
    val selectionChanges = revision.asStateFlow()
    private companion object { val writer = Mutex() }

    suspend fun capture(expected: LocalDataSession, live: () -> Boolean): CompanionLibraryAccess = sessions.exclusive {
        tokens.requireOrdinaryReplicaAccess()
        val stamp = checkNotNull(tokens.capturePersonalDisplayStamp()) { "COMPANION_ACCESS_CHANGED" }
        val authenticated = checkNotNull(tokens.currentOrdinaryDisplaySession()) { "COMPANION_AUTH_REQUIRED" }
        check(authenticated == expected) { "COMPANION_ACCOUNT_CHANGED" }
        check(authenticated.companionBinding() == CompanionBinding.ACCOUNT) { "COMPANION_BINDING_REQUIRED" }
        CompanionLibraryAccess(authenticated) { tokens.isCurrentPersonalDisplayStamp(stamp) && live() }.also { it.checkLive() }
    }

    private suspend fun authorize(access: CompanionLibraryAccess) {
        access.checkLive()
        tokens.requireOrdinaryReplicaAccess()
        check(tokens.localFactAccess()?.session == access.session) { "COMPANION_ACCOUNT_CHANGED" }
        access.checkLive()
    }

    suspend fun preview(access: CompanionLibraryAccess, kind: CompanionKind, uri: Uri, live: () -> Boolean): CompanionCandidate {
        require(uri.scheme == ContentResolver.SCHEME_CONTENT) { "COMPANION_DOCUMENT_SCHEME" }
        fun checkRequest() {
            access.checkLive()
            check(live()) { "COMPANION_REQUEST_CHANGED" }
        }
        sessions.exclusive { authorize(access); checkRequest() }
        val documents = AppearanceDocuments({ source, signal ->
            checkRequest()
            openRead(source, signal)
        }, { _, _ -> error("Read-only document") }, "COMPANION_DOCUMENT")
        val bytes = documents.read(uri, { stream, check ->
            freezeCompanion(kind, stream) { check(); checkRequest() }
        }, { frozen, check -> check(); checkRequest(); frozen })
        val candidate = parse(access, kind, bytes, ::checkRequest)
        sessions.exclusive { authorize(access); checkRequest() }
        return candidate
    }

    private suspend fun parse(access: CompanionLibraryAccess, kind: CompanionKind, bytes: ByteArray,
        checkRequest: () -> Unit = {}) = withContext(Dispatchers.IO) {
        val coroutine = currentCoroutineContext()
        companionDecoder.withLock {
            CompanionCandidate.parse(access, kind, bytes) {
                coroutine.ensureActive(); access.checkLive(); checkRequest()
            }
        }
    }

    private suspend fun <T> files(access: CompanionLibraryAccess, notify: Boolean = false,
        action: (CompanionFiles) -> T): T = withContext(Dispatchers.IO) {
        val coroutine = currentCoroutineContext()
        writer.withLock {
            sessions.exclusive {
                authorize(access)
                val repository = CompanionFiles(storeRoot, access.owner, { coroutine.ensureActive(); access.checkLive() })
                val result = action(repository)
                if (notify) revision.update { it + 1 }
                access.checkLive()
                result
            }
        }
    }

    // A large installed image is read/hash-checked without holding the account coordinator.
    // Its original memory stamp gates IO and publication, and both ends authenticate the session.
    private suspend fun <T> inspect(access: CompanionLibraryAccess, action: (CompanionFiles) -> T): T =
        withContext(Dispatchers.IO) {
            sessions.exclusive { authorize(access) }
            val coroutine = currentCoroutineContext()
            val result = writer.withLock {
                access.checkLive()
                action(CompanionFiles(storeRoot, access.owner, { coroutine.ensureActive(); access.checkLive() }))
            }
            sessions.exclusive { authorize(access) }
            result
        }

    suspend fun selection(access: CompanionLibraryAccess): CompanionSelection? = inspect(access) { it.selection() }
    suspend fun catalog(access: CompanionLibraryAccess): CompanionCatalog = inspect(access) { it.catalog() }
    suspend fun install(access: CompanionLibraryAccess, candidate: CompanionCandidate): CompanionEntry {
        check(candidate.access === access) { "COMPANION_ACCESS_CHANGED" }
        return files(access) { it.install(candidate) }
    }
    suspend fun delete(access: CompanionLibraryAccess, entry: CompanionEntry) = files(access) { it.delete(entry) }
    suspend fun apply(access: CompanionLibraryAccess, expectedGeneration: Long, appearance: CompanionEntry?,
        personality: CompanionEntry?, mode: CompanionMode): CompanionSelection =
        files(access, notify = true) { it.apply(expectedGeneration, appearance, personality, mode) }
    suspend fun disable(access: CompanionLibraryAccess, expectedGeneration: Long): CompanionSelection =
        files(access, notify = true) { it.disable(expectedGeneration) }

    suspend fun claimFirstWeek(access: CompanionLibraryAccess, claim: com.dayforge.data.repository.WidgetFactClaim): Boolean {
        if (access.session != claim.session() || claim.completionUuid == null) return false
        return files(access) { it.claimFirstWeek(claim.habitUuid, claim.roundHead?.roundUuid, java.time.LocalDate.parse(claim.date)) }
    }

    suspend fun position(access: CompanionLibraryAccess, page: String): CompanionPosition? =
        inspect(access) { it.position(page) }
    suspend fun savePosition(access: CompanionLibraryAccess, page: String, position: CompanionPosition) =
        files(access) { it.savePosition(page, position) }

    suspend fun read(access: CompanionLibraryAccess, entry: CompanionEntry): CompanionCandidate {
        val bytes = inspect(access) { it.read(entry) }
        val candidate = parse(access, entry.kind, bytes)
        check(candidate.digest == entry.digest && candidate.packId == entry.packId && candidate.revision == entry.revision &&
            candidate.name == entry.name) { "COMPANION_DAMAGED" }
        inspect(access) { it.requireInstalled(entry) }
        return candidate
    }
}
