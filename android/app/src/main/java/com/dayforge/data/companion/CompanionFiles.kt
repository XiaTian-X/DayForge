package com.dayforge.data.companion

import android.system.Os
import android.system.OsConstants
import com.dayforge.data.appearance.strictAppearanceJson
import com.dayforge.domain.model.isContractName
import com.dayforge.domain.model.isContractUuid
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.security.MessageDigest
import java.util.UUID
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

internal data class CompanionEntry(
    val kind: CompanionKind, val packId: String, val revision: Int, val name: String,
    val digest: String, val instance: String, internal val owner: String
)
@Serializable
internal data class CompanionPosition(val x: Float, val y: Float, val header: Boolean = false) {
    init { require(x in 0f..1f && y in 0f..1f) }
}
internal data class CompanionSelection(
    val generation: Long, val appearance: CompanionEntry?, val personality: CompanionEntry?, val mode: CompanionMode,
    val autonomousMotion: Boolean = false, val cast: CompanionCast = CompanionCast()
)
internal data class CompanionCatalog(
    val entries: List<CompanionEntry>, val selection: CompanionSelection?, val damaged: Set<CompanionEntry>
) {
    val generation: Long get() = selection?.generation ?: 0L
}

private const val COMPANION_WEEK_LIMIT = 512
private const val INDEX_LIMIT = 262_144
internal const val COMPANION_READY_LIMIT = 64
internal const val COMPANION_VERSION_LIMIT = 512
internal const val COMPANION_LIBRARY_BYTES = 128L * 1024 * 1024
private val pageName = Regex("[a-z][a-z_]{0,31}")
private val digestPattern = Regex("[0-9a-f]{64}")

@Serializable
private data class Ready(val instance: String, val name: String, val bytes: Int, val fileHash: String) {
    init { require(isContractUuid(instance) && isContractName(name) && bytes > 0 && digestPattern.matches(fileHash)) }
}
@Serializable
private data class Version(val kind: CompanionKind, val id: String, val revision: Int, val digest: String,
    val ready: Ready? = null) {
    init { require(isContractUuid(id) && revision > 0 && digestPattern.matches(digest) && (ready?.bytes ?: 0) <= kind.byteLimit) }
    fun entry(owner: String): CompanionEntry? = ready?.let { CompanionEntry(kind, id, revision, it.name, digest, it.instance, owner) }
}
@Serializable
private data class Pick(val generation: Long, val appearance: String?, val personality: String?, val mode: CompanionMode) {
    init { require(generation > 0) }
}
@Serializable
private data class Index(val versions: List<Version> = emptyList(), val pick: Pick? = null,
    val positions: Map<String, CompanionPosition> = emptyMap(), val weekDays: Map<String, Long> = emptyMap()) {
    init {
        require(weekDays.size <= COMPANION_WEEK_LIMIT && weekDays.keys.all(digestPattern::matches))
        require(positions.size <= 32 && positions.keys.all { pageName.matches(it) })
        require(versions.size <= COMPANION_VERSION_LIMIT) { "COMPANION_LIMIT" }
        require(versions.distinctBy { Triple(it.kind, it.id, it.revision) }.size == versions.size)
        val installed = versions.mapNotNull { it.ready }
        require(installed.size <= COMPANION_READY_LIMIT) { "COMPANION_LIMIT" }
        require(installed.distinctBy { it.instance }.size == installed.size)
        require(installed.sumOf { it.bytes.toLong() } <= COMPANION_LIBRARY_BYTES) { "COMPANION_LIMIT" }
        listOf(pick?.appearance to CompanionKind.APPEARANCE, pick?.personality to CompanionKind.PERSONALITY).forEach { (ref, kind) ->
            require(ref == null || versions.any { it.kind == kind && it.ready?.instance == ref })
        }
    }
}

private fun syncDir(dir: File) {
    val fd = Os.open(dir.path, OsConstants.O_RDONLY or OsConstants.O_NONBLOCK or OsConstants.O_NOFOLLOW, 0)
    try {
        check(OsConstants.S_ISDIR(Os.fstat(fd).st_mode)) { "COMPANION_DIRECTORY_REQUIRED" }
        Os.fsync(fd)
    } finally { Os.close(fd) }
}
private fun privateDirectory(parent: File, name: String): File {
    val directory = File(parent, name)
    if (!Files.exists(directory.toPath(), NOFOLLOW_LINKS)) {
        Files.createDirectory(directory.toPath())
        syncDir(parent)
    }
    check(Files.isDirectory(directory.toPath(), NOFOLLOW_LINKS))
    return directory
}

/** Caller holds the library and account locks on IO; paths derive only from validated identifiers. */
internal class CompanionFiles(parent: File, private val owner: String, private val checkpoint: () -> Unit,
    private val afterIntent: () -> Unit = {}) {
    init { require(digestPattern.matches(owner)) }
    private val root = privateDirectory(parent, "companion-library-v1")
    private val dir = privateDirectory(root, owner)
    // Older releases strictly decode Pick and count every non-catalog file in dir
    // towards the pack quota. Keep this opt-in outside both, under the same writer.
    // This file stores an opt-in only. The authenticated history grants the item.
    private val leaf = File(root, "$owner.leaf")
    private val motion = File(root, "$owner.motion")
    private val pendingMotion = File(root, "$owner.motion-next")
    private val castFile = File(root, "$owner.cast")
    private val pendingCast = File(root, "$owner.cast-next")
    private val index = File(dir, "catalog.json")
    private val intent = File(dir, "catalog.intent")
    private val temp = File(dir, "writing.part")
    private var state = open()

    private fun open(): Index {
        checkpoint()
        val next = if (Files.exists(intent.toPath(), NOFOLLOW_LINKS)) {
            val confirmed = load(intent)
            // Only a confirmed catalog intent can activate a prepared opt-in.
            // Promote first so recovering either rename after a crash is idempotent.
            if (confirmed.pick != null && matchesMotion(pendingMotion, confirmed.pick)) {
                replace(pendingMotion, motion)
            }
            if (confirmed.pick != null && readCast(pendingCast, confirmed.pick) != null) {
                replace(pendingCast, castFile)
            }
            replace(intent, index)
            confirmed
        } else if (Files.exists(index.toPath(), NOFOLLOW_LINKS)) load(index) else Index()
        // An interrupted, unconfirmed draft must not latch onto a future Apply.
        if (Files.deleteIfExists(pendingMotion.toPath())) syncDir(root)
        if (Files.deleteIfExists(pendingCast.toPath())) syncDir(root)
        if (Files.isRegularFile(castFile.toPath(), NOFOLLOW_LINKS) &&
            (next.pick == null || readCast(castFile, next.pick) == null)) {
            Files.delete(castFile.toPath())
            syncDir(root)
        }
        // A deleted or rebuilt catalog must not inherit an opt-in when its
        // generation numbers start at one again.
        if (Files.isRegularFile(motion.toPath(), NOFOLLOW_LINKS) &&
            (next.pick == null || !matchesMotion(motion, next.pick))) {
            Files.delete(motion.toPath())
            syncDir(root)
        }
        // Only confirmed install bytes referenced by the index survive process death. Ordinary drafts are in RAM.
        val keep = next.versions.mapNotNull { it.ready?.let { row -> "${row.instance}.pack" } }.toSet()
        var removed = false
        Files.newDirectoryStream(dir.toPath()).use { paths ->
            for (path in paths) {
                checkpoint()
                val name = path.fileName.toString()
                if (name == temp.name || (name.endsWith(".pack") && name !in keep && isContractUuid(name.removeSuffix(".pack")))) {
                    Files.delete(path)
                    removed = true
                }
            }
        }
        if (removed) syncDir(dir)
        return next
    }

    private fun load(file: File): Index {
        check(Files.isRegularFile(file.toPath(), NOFOLLOW_LINKS) && file.length() <= INDEX_LIMIT)
        val bytes = file.inputStream().use { readCompanionBytes(it, INDEX_LIMIT, checkpoint) }
        val source = strictAppearanceJson(bytes, INDEX_LIMIT, checkpoint) { throw IllegalStateException("COMPANION_CATALOG") }
        return Json.decodeFromString<Index>(source)
    }
    private fun replace(from: File, to: File) {
        Files.move(from.toPath(), to.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
        syncDir(requireNotNull(to.parentFile))
        if (from.parentFile != to.parentFile) syncDir(requireNotNull(from.parentFile))
    }
    private fun stage(target: File, write: (OutputStream) -> Unit) {
        check(temp.createNewFile())
        try {
            FileOutputStream(temp).use { stream -> write(stream); stream.fd.sync() }
            checkpoint()
            replace(temp, target)
        } finally { Files.deleteIfExists(temp.toPath()) }
    }
    private fun commit(next: Index) {
        val bytes = Json.encodeToString(next).toByteArray(Charsets.UTF_8)
        require(bytes.size <= INDEX_LIMIT)
        stage(intent) { it.write(bytes) }
        afterIntent()
        state = open()
    }
    private fun matchesMotion(file: File, pick: Pick): Boolean {
        if (!Files.isRegularFile(file.toPath(), NOFOLLOW_LINKS)) return false
        val expected = pick.generation.toString().toByteArray(Charsets.US_ASCII)
        return file.inputStream().use { input ->
            expected.all { input.read() == it.toInt() } && input.read() == -1
        }
    }
    // The same intent commits both built-in IDs, the motion choice and the two
    // installed references. Unsupported IDs remain readable for independent Off.
    private fun readCast(file: File, pick: Pick): CompanionCast? {
        if (!Files.isRegularFile(file.toPath(), NOFOLLOW_LINKS) || file.length() !in 1L..128L) return null
        val fields = file.readText(Charsets.US_ASCII).split('\n')
        if (fields.size != 3 || fields[0] != pick.generation.toString() ||
            !CompanionCast.valid(fields[1], fields[2])) return null
        return CompanionCast(fields[1], fields[2])
    }
    private fun selected(pick: Pick): CompanionSelection {
        fun slot(id: String?) = id?.let { ref -> state.versions.single { it.ready?.instance == ref }.entry(owner) }
        return CompanionSelection(pick.generation, slot(pick.appearance), slot(pick.personality), pick.mode,
            matchesMotion(motion, pick), readCast(castFile, pick) ?: CompanionCast())
    }
    fun selection(): CompanionSelection? = state.pick?.let(::selected)

    fun catalog(): CompanionCatalog {
        val selection = selection()
        val damaged = listOfNotNull(selection?.appearance, selection?.personality).filter { entry ->
            try {
                !intact(requireEntry(entry))
            } catch (error: java.io.IOException) {
                // The slot loader can retry. Only a verified mismatch is damage.
                android.util.Log.w("CompanionFiles", "Catalog read unavailable: ${error.javaClass.simpleName}")
                false
            }
        }.toSet()
        return CompanionCatalog(state.versions.mapNotNull { it.entry(owner) }, selection, damaged)
    }
    private fun requireEntry(entry: CompanionEntry): Version {
        check(entry.owner == owner) { "COMPANION_ACCOUNT_CHANGED" }
        return checkNotNull(state.versions.find { it.entry(owner) == entry }) { "COMPANION_STALE_INSTANCE" }
    }
    private fun payload(row: Ready) = File(dir, "${row.instance}.pack")
    private fun matchingFile(file: File, row: Ready): Boolean = try {
        val attributes = Files.readAttributes(file.toPath(), java.nio.file.attribute.BasicFileAttributes::class.java, NOFOLLOW_LINKS)
        attributes.isRegularFile && attributes.size() == row.bytes.toLong()
    } catch (_: java.nio.file.NoSuchFileException) {
        false
    }

    private fun intact(version: Version): Boolean {
        val row = requireNotNull(version.ready)
        val file = payload(row)
        if (!matchingFile(file, row)) return false
        val sum = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(65_536)
            var length = 0
            while (true) {
                checkpoint()
                val read = input.read(buffer)
                if (read < 0) break
                length += read
                if (length > row.bytes) return false
                sum.update(buffer, 0, read)
            }
            if (length != row.bytes) return false
        }
        return sum.digest().joinToString("") { "%02x".format(java.util.Locale.ROOT, it) } == row.fileHash
    }

    fun requireInstalled(entry: CompanionEntry) { requireEntry(entry) }

    fun claimFirstWeek(habitUuid: String, round: String?, day: java.time.LocalDate): Boolean {
        require(isContractUuid(habitUuid) && (round == null || isContractUuid(round)))
        val scope = companionHash("$habitUuid/${round.orEmpty()}".toByteArray(Charsets.US_ASCII))
        val previous = state.weekDays[scope]
        val epochDay = day.toEpochDay()
        if (previous != null && previous >= epochDay || previous == null && state.weekDays.size >= COMPANION_WEEK_LIMIT) return false
        commit(state.copy(weekDays = state.weekDays + (scope to epochDay)))
        return true
    }

    fun leafChoice(): String? {
        checkpoint()
        if (!Files.isRegularFile(leaf.toPath(), NOFOLLOW_LINKS) || leaf.length() != 36L) return null
        return leaf.readText(Charsets.US_ASCII).takeIf(::isContractUuid)
    }

    fun chooseLeaf(expected: String?, on: Boolean): Boolean {
        val saved = leafChoice()
        if (saved != expected || (saved != null) == on) return false
        checkpoint()
        if (on) {
            val marker = java.util.UUID.randomUUID().toString().toByteArray(Charsets.US_ASCII)
            stage(leaf) { it.write(marker) }
        } else {
            Files.delete(leaf.toPath())
            syncDir(root)
        }
        return true
    }

    fun position(page: String): CompanionPosition? {
        require(pageName.matches(page))
        return state.positions[page]
    }
    fun savePosition(page: String, position: CompanionPosition) {
        require(pageName.matches(page))
        if (state.positions[page] != position) commit(state.copy(positions = state.positions + (page to position)))
    }

    fun read(entry: CompanionEntry): ByteArray {
        val row = requireNotNull(requireEntry(entry).ready)
        val file = payload(row)
        check(matchingFile(file, row)) { "COMPANION_DAMAGED" }
        val bytes = file.inputStream().use { readCompanionBytes(it, row.bytes, checkpoint) }
        check(bytes.size == row.bytes && companionHash(bytes) == row.fileHash) { "COMPANION_DAMAGED" }
        return bytes
    }

    fun install(candidate: CompanionCandidate): CompanionEntry {
        val old = state.versions.find { it.kind == candidate.kind && it.id == candidate.packId && it.revision == candidate.revision }
        check(old == null || old.digest == candidate.digest) { "COMPANION_VERSION_CONFLICT" }
        if (old?.ready != null) {
            check(intact(old)) { "COMPANION_DAMAGED" }
            return requireNotNull(old.entry(owner))
        }
        val row = Ready(UUID.randomUUID().toString(), candidate.name, candidate.byteCount, candidate.fileHash)
        val version = Version(candidate.kind, candidate.packId, candidate.revision, candidate.digest, row)
        val next = state.copy(versions = state.versions.filter { it != old } + version)
        // Count actual on-disk files as well as declarations. A damaged large file can still
        // be deselected, disabled and removed; no new install may overrun the private budget.
        var physicalBytes = row.bytes.toLong()
        var physicalFiles = 1
        Files.newDirectoryStream(dir.toPath()).use { paths ->
            for (path in paths) {
                checkpoint()
                if (path.fileName.toString() == index.name) continue
                check(Files.isRegularFile(path, NOFOLLOW_LINKS)) { "COMPANION_LIMIT" }
                val size = Files.size(path)
                check(++physicalFiles <= COMPANION_READY_LIMIT && size in 0..(COMPANION_LIBRARY_BYTES - physicalBytes)) {
                    "COMPANION_LIMIT"
                }
                physicalBytes += size
            }
        }
        check(!Files.exists(payload(row).toPath(), NOFOLLOW_LINKS))
        stage(payload(row), candidate::writeTo)
        commit(next)
        return requireNotNull(version.entry(owner))
    }

    fun delete(entry: CompanionEntry) {
        val version = requireEntry(entry)
        check(state.pick?.appearance != entry.instance && state.pick?.personality != entry.instance) { "COMPANION_SELECTED" }
        commit(state.copy(versions = state.versions.map { if (it == version) it.copy(ready = null) else it }))
    }

    fun apply(expectedGeneration: Long, appearance: CompanionEntry?, personality: CompanionEntry?, mode: CompanionMode,
        autonomousMotion: Boolean? = null, cast: CompanionCast = CompanionCast()): CompanionSelection {
        generation(expectedGeneration)
        listOf(appearance to CompanionKind.APPEARANCE, personality to CompanionKind.PERSONALITY).forEach { (entry, kind) ->
            if (entry != null) {
                require(entry.kind == kind)
                check(intact(requireEntry(entry))) { "COMPANION_DAMAGED" }
            }
        }
        val choice = cast.forSlots(appearance, personality)
        require(choice.actor != null && choice.temperament != null) { "COMPANION_UNSUPPORTED_CAST" }
        return save(Pick(Math.incrementExact(expectedGeneration), appearance?.instance, personality?.instance, mode),
            autonomousMotion, choice)
    }
    fun disable(expectedGeneration: Long): CompanionSelection {
        generation(expectedGeneration)
        val prior = state.pick
        if (prior?.mode == CompanionMode.OFF) return selected(prior)
        return save(Pick(Math.incrementExact(expectedGeneration), prior?.appearance, prior?.personality, CompanionMode.OFF))
    }
    private fun save(pick: Pick, autonomousMotion: Boolean? = null, cast: CompanionCast? = null): CompanionSelection {
        val choice = cast ?: state.pick?.let { readCast(castFile, it) } ?: CompanionCast()
        if (choice != CompanionCast()) {
            stage(pendingCast) {
                it.write("${pick.generation}\n${choice.actorId}\n${choice.temperamentId}".toByteArray(Charsets.US_ASCII))
            }
        }
        val enabled = autonomousMotion ?: (state.pick?.let { matchesMotion(motion, it) } == true)
        if (enabled) {
            stage(pendingMotion) { it.write(pick.generation.toString().toByteArray(Charsets.US_ASCII)) }
        }
        // A new generation without a matching marker always means off.
        commit(state.copy(pick = pick))
        return selected(pick)
    }
    private fun generation(expected: Long) = check((state.pick?.generation ?: 0L) == expected) { "COMPANION_SELECTION_CHANGED" }
}
