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
    modifier: Modifier = Modifier, dark: Boolean = MaterialTheme.colorScheme.surface.luminance() < 0.4f,
    motion: Float = 0f) {
    val pixels = with(LocalDensity.current) { size.roundToPx().coerceIn(1, 512) }
    val frame = modifier.size(size)
    if (appearance == null) {
        BuiltinPose(pose, frame, motion)
        return
    }
    key(appearance, dark, pixels) {
        val owner = remember { Any() }
        var requested by remember(pose) { mutableStateOf(companionPoses.read(owner, pose)) }
        var damaged by remember(pose) { mutableStateOf(false) }
        DisposableEffect(owner) { onDispose { companionPoses.release(owner) } }
        LaunchedEffect(pose) {
            if (requested != null || !appearance.access.isLive()) return@LaunchedEffect
            try {
                val bitmap = appearance.raster(pose, dark, pixels)
                currentCoroutineContext().ensureActive()
                if (appearance.access.isLive()) {
                    if (bitmap == null) damaged = true else {
                        companionPoses.store(owner, pose, bitmap)
                        requested = bitmap
                    }
                }
            } catch (error: CancellationException) { throw error }
            catch (_: Exception) {
                if (appearance.access.isLive()) {
                    damaged = true
                    Log.w("CompanionArt", "Could not display requested pose")
                }
            }
        }
        // A previous success or failure says something about a different action. Only this
        // owner's neutral pose is safe to show while decoding the newly requested one.
        val guarded = frame.drawWithContent { if (appearance.access.isLive()) drawContent() }
        val image = requested ?: companionPoses.read(owner, "idle")
        when {
            !appearance.access.isLive() -> Spacer(frame)
            damaged -> BuiltinPose(pose, guarded, motion = 0f, fallback = true)
            image != null -> Image(image.asImageBitmap(), null, guarded)
            else -> Spacer(frame)
        }
    }
}

private val animatedPandaPoses = setOf("timer_focus", "timer_pause", "writing", "counting")

@Composable
private fun BuiltinPose(pose: String, modifier: Modifier, motion: Float, fallback: Boolean = false) {
    val builtin = when (pose) {
        "writing" -> if (fallback) R.drawable.count_companion_recording else R.drawable.companion_writing
        "count_mark", "celebrate" -> R.drawable.count_companion_saved
        "concerned" -> R.drawable.companion_concerned
        "timer_focus" -> R.drawable.companion_reading
        "timer_pause" -> R.drawable.companion_resting
        "waiting" -> R.drawable.companion_waiting
        "counting" -> R.drawable.companion_counting
        "relief" -> R.drawable.companion_relief
        "listening" -> R.drawable.companion_listening
        else -> R.drawable.companion_idle
    }
    val painter = if (motion > 0f && pose in animatedPandaPoses)
        pandaMotionPainter(builtin, motion.coerceAtMost(1f))
    else painterResource(builtin)
    Image(painter, null, modifier)
}
