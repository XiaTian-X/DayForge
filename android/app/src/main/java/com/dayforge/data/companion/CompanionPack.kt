package com.dayforge.data.companion

import android.graphics.Bitmap
import com.dayforge.data.appearance.ICON_ARCHIVE_LIMIT
import com.dayforge.data.appearance.ICON_MANIFEST_LIMIT
import com.dayforge.data.appearance.IconPackZip
import com.dayforge.data.appearance.IconRasterSize
import com.dayforge.data.appearance.decodePng
import com.dayforge.data.appearance.freezeIconArchive
import com.dayforge.data.appearance.renderIcon
import com.dayforge.data.appearance.renderSvg
import com.dayforge.data.appearance.strictAppearanceJson
import com.dayforge.domain.model.ContractIntegerSerializer
import com.dayforge.domain.model.IconAsset
import com.dayforge.domain.model.IconBlob
import com.dayforge.domain.model.isContractName
import com.dayforge.domain.model.isContractUuid
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*

internal enum class CompanionKind(val format: String, val byteLimit: Int) {
    APPEARANCE("dayforge.companion-appearance", ICON_ARCHIVE_LIMIT),
    PERSONALITY("dayforge.companion-personality", 65_536)
}
internal enum class CompanionMode { FULL, COMPACT, OFF }

private val basePoses = setOf("idle", "writing", "celebrate", "concerned")
private val activityPoses = mapOf("count_mark" to "celebrate", "timer_focus" to "idle", "timer_pause" to "idle")
private val activities = setOf("check_saved", "count_saved", "timer_saved")
private val languages = setOf("zh", "en")
private val voices = mapOf("received" to "brisk", "writing" to "focused", "rolled_back" to "gentle",
    "unknown" to "gentle", "refresh_failed" to "gentle")
private val commonKeys = setOf("format", "format_version", "pack_id", "revision", "name")

// At most one native decode/validation at a time, across previews and real presentation.
internal val companionDecoder = Mutex()
internal fun companionHash(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes).hex()
private fun ByteArray.hex(): String = joinToString("") { "%02x".format(java.util.Locale.ROOT, it) }

private fun JsonObject.keys(required: Set<String>, optional: Set<String> = emptySet()) {
    require(keys.containsAll(required) && keys.all { it in required || it in optional })
}
private fun JsonElement.string(): String = jsonPrimitive.also { require(it.isString) }.content
private fun JsonElement.integer(): Int = Json.decodeFromJsonElement(ContractIntegerSerializer, this)
private fun JsonElement.sorted(): JsonElement = when (this) {
    is JsonObject -> JsonObject(toSortedMap().mapValues { it.value.sorted() })
    is JsonArray -> JsonArray(map { it.sorted() })
    else -> this
}
private fun canonicalManifest(root: JsonObject, kind: CompanionKind): ByteArray {
    val fields = root.toMutableMap()
    val variants = if (kind == CompanionKind.APPEARANCE) "activity_poses" else "activity_lines"
    if (fields[variants]?.jsonObject?.isEmpty() == true) fields.remove(variants)
    if (kind == CompanionKind.APPEARANCE) for (section in listOf("poses", variants)) {
        val poses = fields[section]?.jsonObject ?: continue
        fields[section] = JsonObject(poses.mapValues { (_, declaration) ->
            val pose = declaration.jsonObject
            if ("dark" in pose) pose else JsonObject(pose + ("dark" to JsonNull))
        })
    }
    return JsonObject(fields).sorted().toString().toByteArray(Charsets.UTF_8)
}
private fun plain(value: String, maximum: Int): Boolean = isContractName(value, maximum) &&
    value.none { it in '\u202A'..'\u202E' || it in '\u2066'..'\u2069' || it in "\u061C\u200E\u200F\u2028\u2029" }
private fun JsonElement.phrases(): List<String> = jsonArray.map {
    it.string().also { value -> require(plain(value, 40)) }
}.also { require(it.size in 1..3) }

/** The URI is opened once. Each slot retains one bounded array until confirmed or dismissed. */
internal fun freezeCompanion(kind: CompanionKind, stream: InputStream, checkpoint: () -> Unit): ByteArray {
    if (kind == CompanionKind.APPEARANCE) return freezeIconArchive(stream, checkpoint)
    return readCompanionBytes(stream, kind.byteLimit, checkpoint)
}

internal fun readCompanionBytes(stream: InputStream, limit: Int, checkpoint: () -> Unit): ByteArray {
    val output = ByteArrayOutputStream()
    val buffer = ByteArray(8192)
    while (true) {
        checkpoint()
        val requested = minOf(buffer.size, limit - output.size() + 1)
        val count = stream.read(buffer, 0, requested)
        require(count in -1..requested)
        when (count) {
            -1 -> return output.toByteArray()
            0 -> {
                val single = stream.read()
                require(single in -1..255)
                if (single < 0) return output.toByteArray()
                require(output.size() < limit)
                output.write(single)
            }
            else -> {
                require(count <= limit - output.size())
                output.write(buffer, 0, count)
            }
        }
    }
}

private data class Content(
    val poses: Map<String, IconAsset> = emptyMap(),
    val voices: Map<String, String> = emptyMap(),
    val lines: Map<String, Map<String, List<String>>> = emptyMap(),
    val activityLines: Map<String, Map<String, List<String>>> = emptyMap()
)

internal class CompanionCandidate private constructor(
    internal val access: CompanionLibraryAccess,
    val kind: CompanionKind, val packId: String, val revision: Int, val name: String, val formatVersion: Int,
    val digest: String, private val source: ByteArray, private val archive: IconPackZip?, private val content: Content
) {
    val features: Set<String> get() = if (kind == CompanionKind.APPEARANCE) content.poses.keys.toSet()
        else (content.lines.keys + content.activityLines.values.flatMap { it.keys }).toSet()
    internal val byteCount get() = source.size
    internal val fileHash: String get() = companionHash(source)
    internal fun writeTo(target: OutputStream) = target.write(source)

    /** Unknown/pre-save states can never index user-authored dialogue. */
    fun line(activity: String, language: String, milestone: Boolean = false): String? {
        if (!access.isLive() || activity !in activities || language !in languages) return null
        val choices = if (milestone) content.lines[language]?.get("milestone")
            else content.activityLines[activity]?.get(language) ?: content.lines[language]?.get("saved")
        return choices?.randomOrNull()
    }
    fun voice(stage: String): String? = content.voices[stage]?.takeIf { access.isLive() }

    suspend fun raster(pose: String, dark: Boolean, size: Int): Bitmap? = withContext(Dispatchers.Default) {
        require(size in 1..512)
        val asset = content.poses[pose] ?: activityPoses[pose]?.let(content.poses::get) ?: return@withContext null
        val zip = archive ?: return@withContext null
        val context = currentCoroutineContext()
        companionDecoder.withLock {
            val checkpoint = { context.ensureActive(); access.checkLive() }
            checkpoint()
            val blob = if (dark) asset.dark ?: asset.light else asset.light
            val data = zip.read("blobs/${blob.sha256}", blob.byteLength, checkpoint)
            val bitmap = renderIcon(data, asset, dark, IconRasterSize(size, size), 0).bitmap
            try { checkpoint(); bitmap } catch (failure: Throwable) { bitmap.recycle(); throw failure }
        }
    }

    companion object {
        /** Takes ownership of a freshly frozen, private array. */
        internal fun parse(access: CompanionLibraryAccess, kind: CompanionKind, bytes: ByteArray,
            checkpoint: () -> Unit): CompanionCandidate {
            require(bytes.size <= kind.byteLimit)
            checkpoint()
            val zip = if (kind == CompanionKind.APPEARANCE) IconPackZip(bytes, checkpoint) else null
            val manifest = zip?.read("manifest.json", ICON_MANIFEST_LIMIT, checkpoint) ?: bytes
            val limit = if (zip == null) kind.byteLimit else ICON_MANIFEST_LIMIT
            val root = Json.parseToJsonElement(strictAppearanceJson(manifest, limit, checkpoint) {
                throw IllegalArgumentException("COMPANION_JSON_$it")
            }).jsonObject
            require(root.getValue("format").string() == kind.format)
            val version = root.getValue("format_version").integer()
            require(version in 1..2) { "COMPANION_FORMAT_VERSION" }
            val id = root.getValue("pack_id").string().also { require(isContractUuid(it)) }
            val rev = root.getValue("revision").integer().also { require(it > 0) }
            val name = root.getValue("name").string().also { require(plain(it, 80)) }
            val content = if (zip == null) personality(root, version) else appearance(root, version, id, name)
            val hash = MessageDigest.getInstance("SHA-256")
            val canonical = canonicalManifest(root, kind)
            hash.update(canonical)
            if (zip != null) {
                val declarations = content.poses.values.flatMap { listOfNotNull(it.light, it.dark) }.groupBy { it.sha256 }
                require(zip.names == setOf("manifest.json") + declarations.keys.map { "blobs/$it" })
                require(declarations.values.sumOf { it.first().byteLength.toLong() } <= 67_108_864L)
                declarations.toSortedMap().forEach { (sha, group) ->
                    val blob = group.first()
                    require(group.all { it == blob })
                    val image = zip.read("blobs/$sha", blob.byteLength, checkpoint)
                    val bitmap = if (blob.mediaType == "image/png") decodePng(image, blob) else renderSvg(image, blob)
                    try { checkpoint(); hash.update(image) } finally { bitmap.recycle() }
                }
            }
            checkpoint()
            return CompanionCandidate(access, kind, id, rev, name, version, hash.digest().hex(), bytes, zip, content)
        }
    }
}

private fun appearance(root: JsonObject, version: Int, id: String, name: String): Content {
    root.keys(commonKeys + "poses", if (version == 2) setOf("activity_poses") else emptySet())
    val poses = root.getValue("poses").jsonObject.also { it.keys(basePoses) }
    val variants = root["activity_poses"]?.jsonObject.orEmpty().also { require(activityPoses.keys.containsAll(it.keys)) }
    val assets = (poses + variants).mapValues { (_, pose) ->
        val fields = pose.jsonObject.also { it.keys(setOf("light"), setOf("dark")) }
        val light = Json.decodeFromJsonElement<IconBlob>(fields.getValue("light"))
        val dark = fields["dark"]?.takeUnless { it == JsonNull }?.let { Json.decodeFromJsonElement<IconBlob>(it) }
        IconAsset(id, name, "general", "original", light, dark)
    }
    return Content(poses = assets)
}

private fun personality(root: JsonObject, version: Int): Content {
    root.keys(commonKeys + setOf("voices", "lines"), if (version == 2) setOf("activity_lines") else emptySet())
    val tones = root.getValue("voices").jsonObject.also { it.keys(voices.keys) }.mapValues { (stage, value) ->
        value.string().also { require(it == "neutral" || it == voices.getValue(stage)) }
    }
    val lines = root.getValue("lines").jsonObject.also { require(it.isNotEmpty() && languages.containsAll(it.keys)) }
        .mapValues { (_, value) ->
            value.jsonObject.also { require(it.isNotEmpty() && setOf("saved", "milestone").containsAll(it.keys)) }
                .mapValues { it.value.phrases() }
        }
    val extra = root["activity_lines"]?.jsonObject.orEmpty().also { require(activities.containsAll(it.keys)) }
        .mapValues { (_, value) ->
            value.jsonObject.also { require(it.isNotEmpty() && languages.containsAll(it.keys)) }
                .mapValues { it.value.phrases() }
        }
    return Content(voices = tones, lines = lines, activityLines = extra)
}
