package com.dayforge.ui.companion

import android.graphics.Bitmap
import android.util.Log
import android.util.LruCache
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.Dp
import com.dayforge.R
import com.dayforge.data.companion.CompanionCandidate
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** Shared byte budget across windows. Each composition owns a private key for exactly one
 * candidate, size and palette; it releases every cached reference when that scope leaves. */
internal class CompanionPoseCache(private val capacityBytes: Int) {
    private data class Key(val owner: Any, val pose: String)
    private val entries = object : LruCache<Key, Bitmap>(capacityBytes) {
        override fun sizeOf(key: Key, value: Bitmap) = value.allocationByteCount
    }

    fun read(owner: Any, pose: String): Bitmap? = entries.get(Key(owner, pose))
    fun store(owner: Any, pose: String, image: Bitmap) {
        if (image.allocationByteCount <= capacityBytes) entries.put(Key(owner, pose), image)
    }
    fun release(owner: Any) {
        // One frame is up to 512 x 512 ARGB pixels. Published bitmaps may still be drawn
        // by Compose, so eviction releases references and never recycles a published frame.
        entries.snapshot().keys.filter { it.owner === owner }.forEach(entries::remove)
    }
}
private val companionPoses = CompanionPoseCache(4 * 1024 * 1024)

@Composable
internal fun CompanionArt(pose: String, appearance: CompanionCandidate?, size: Dp,
    modifier: Modifier = Modifier, dark: Boolean = MaterialTheme.colorScheme.surface.luminance() < 0.4f) {
    val pixels = with(LocalDensity.current) { size.roundToPx().coerceIn(1, 512) }
    val frame = modifier.size(size)
    if (appearance == null) {
        BuiltinPose(pose, frame)
        return
    }
    key(appearance, dark, pixels) {
        val owner = remember { Any() }
        var previous by remember { mutableStateOf<Bitmap?>(null) }
        var damaged by remember { mutableStateOf<String?>(null) }
        DisposableEffect(owner) { onDispose { companionPoses.release(owner) } }
        LaunchedEffect(pose) {
            if (!appearance.access.isLive()) return@LaunchedEffect
            try {
                val cached = companionPoses.read(owner, pose)
                val bitmap = cached ?: appearance.raster(pose, dark, pixels)
                currentCoroutineContext().ensureActive()
                if (appearance.access.isLive()) {
                    if (bitmap == null) damaged = pose else {
                        if (cached == null) companionPoses.store(owner, pose, bitmap)
                        previous = bitmap
                        damaged = null
                    }
                }
            } catch (error: CancellationException) { throw error }
            catch (_: Exception) {
                if (appearance.access.isLive()) {
                    damaged = pose
                    Log.w("CompanionArt", "Could not display requested pose")
                }
            }
        }
        // The first draw stays empty while loading. Only a confirmed failure requests the
        // built-in pose. While another pose loads the previous frame belongs to this same owner.
        val guarded = frame.drawWithContent { if (appearance.access.isLive()) drawContent() }
        val image = previous
        when {
            !appearance.access.isLive() -> Spacer(frame)
            damaged == pose -> BuiltinPose(pose, guarded)
            image != null -> Image(image.asImageBitmap(), null, guarded)
            else -> Spacer(frame)
        }
    }
}

@Composable
private fun BuiltinPose(pose: String, modifier: Modifier) {
    val builtin = when (pose) {
        "writing" -> R.drawable.count_companion_recording
        "count_mark", "celebrate" -> R.drawable.count_companion_saved
        "concerned" -> R.drawable.companion_concerned
        else -> R.drawable.companion_idle
    }
    Image(painterResource(builtin), null, modifier)
}
