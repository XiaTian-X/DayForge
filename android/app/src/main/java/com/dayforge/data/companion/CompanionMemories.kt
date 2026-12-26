package com.dayforge.data.companion

import com.dayforge.data.local.DatabaseEpochPublication
import com.dayforge.data.local.DatabaseRuntimeHost
import com.dayforge.data.repository.CompanionAlbum
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.*

/** A display snapshot, never a credential for granting a keepsake. */
internal class MemoryPage(
    val album: CompanionAlbum,
    val choice: String?,
    val access: CompanionLibraryAccess,
    val publication: DatabaseEpochPublication,
    private val currentRevision: () -> Boolean
) {
    val available get() = album.entries.any { it.qualified }
    fun readable() = access.isLive() && publication.isCurrentInMemory()
    fun live() = readable() && currentRevision()
    fun wearing() = choice != null && available && live()
}

/** The account-specific file remembers only the user's choice. The graph always
 * rechecks qualification, including when a previously disabled character returns. */
@OptIn(ExperimentalCoroutinesApi::class)
internal class CompanionMemories(private val library: CompanionLibrary, private val host: DatabaseRuntimeHost) {
    private val changes = MutableStateFlow(0L)

    private fun changed() = changes.update { it + 1 }

    suspend fun choose(page: MemoryPage, on: Boolean) {
        check(page.live() && (page.choice == null) == on && (!on || page.available))
        val accepted = host.withSourceGraph(page.publication) { graph ->
            library.changeLeaf(page.access, page.choice, on, graph.companionAlbum, page::live, ::changed)
        }
        check(accepted) { "COMPANION_LEAF_CHANGED" }
    }

    /** The preference and the history have separate lifetimes. Taking off a
     * leaf cannot clear the open album or force it to reread the same facts. */
    fun pages(access: CompanionLibraryAccess, onlyIfWorn: Boolean): Flow<MemoryPage?> {
        val choices = changes.map { version -> version to library.leafChoice(access) }
        val active = if (onlyIfWorn) choices.map { it.second != null }.distinctUntilChanged() else flowOf(true)
        return active.flatMapLatest { open ->
            if (!open) return@flatMapLatest flowOf(null)
            val results = host.observe { graph ->
                val reader = graph.companionAlbum
                reader.changes.conflate().map {
                    access.checkLive()
                    try {
                        library.reviewAlbum(access, reader, ::changed)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failure: Exception) {
                        // Keep observing. A later complete read can restore the same choice.
                        android.util.Log.w("CompanionAlbum", "History unavailable (${failure.javaClass.simpleName})")
                        null
                    }
                }
            }
            results.combine(choices) { frame, (version, choice) ->
                frame.value?.let { album ->
                    MemoryPage(album, choice, access, frame.publication) { changes.value == version }
                }?.takeIf { it.readable() }
            }
        }.catch { failure ->
            if (failure is CancellationException) throw failure
            android.util.Log.w("CompanionAlbum", "Album temporarily unavailable (${failure.javaClass.simpleName})")
            emit(null)
        }.flowOn(Dispatchers.IO)
    }
}
