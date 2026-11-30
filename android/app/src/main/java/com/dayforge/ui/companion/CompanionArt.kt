package com.dayforge.ui.companion

import android.util.Log
import androidx.compose.foundation.Image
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

@Composable
internal fun CompanionArt(pose: String, appearance: CompanionCandidate?, size: Dp,
    modifier: Modifier = Modifier, dark: Boolean = MaterialTheme.colorScheme.surface.luminance() < 0.4f) {
    val pixels = with(LocalDensity.current) { size.roundToPx().coerceIn(1, 512) }
    val bitmap = key(appearance, pose, dark, pixels) {
        produceState<android.graphics.Bitmap?>(null) {
            try { value = appearance?.raster(pose, dark, pixels) }
            catch (error: Exception) {
                if (error is CancellationException) throw error
                Log.w("CompanionArt", "Could not display requested pose")
            }
        }.value
    }
    if (bitmap != null && appearance?.access?.isLive() == true)
        Image(bitmap.asImageBitmap(), null, modifier.size(size).drawWithContent {
            if (appearance.access.isLive()) drawContent()
        })
    else {
        val builtin = when (pose) {
            "writing" -> R.drawable.count_companion_recording
            "count_mark", "celebrate" -> R.drawable.count_companion_saved
            "concerned" -> R.drawable.companion_concerned
            else -> R.drawable.companion_idle
        }
        Image(painterResource(builtin), null, modifier.size(size))
    }
}
