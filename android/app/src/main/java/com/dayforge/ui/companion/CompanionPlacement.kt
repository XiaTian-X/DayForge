package com.dayforge.ui.companion

import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import kotlin.math.abs

/** Bounds use root coordinates so a lazy row can move between columns without reusing its old slot. */
internal class CompanionPlaces {
    val occupied = mutableStateMapOf<Any, Rect>()
    val edges = mutableStateMapOf<Any, Rect>()

    fun fit(viewport: Rect, size: Size, desired: Offset, snap: Float): Offset? {
        if (viewport.width < size.width || viewport.height < size.height) return null
        fun clamp(point: Offset) = Offset(point.x.coerceIn(viewport.left, viewport.right - size.width),
            point.y.coerceIn(viewport.top, viewport.bottom - size.height))
        fun safe(point: Offset) = occupied.values.none { it.overlaps(Rect(point, size)) }
        val start = clamp(desired)
        for (edge in edges.values) {
            if (start.x + size.width / 2 !in edge.left..edge.right) continue
            val y = edge.top - size.height
            if (abs(y - start.y) <= snap) {
                val near = clamp(Offset(start.x, y))
                if (safe(near)) return near
            }
        }
        if (safe(start)) return start
        // Prefer the nearest side of an obstacle; avoids scanning every pixel on a moving list.
        val choices = mutableListOf(viewport.topLeft, Offset(viewport.right - size.width, viewport.top))
        for (bounds in occupied.values) {
            choices += clamp(Offset(bounds.right, start.y))
            choices += clamp(Offset(bounds.left - size.width, start.y))
            choices += clamp(Offset(start.x, bounds.top - size.height))
            choices += clamp(Offset(start.x, bounds.bottom))
        }
        return choices.asSequence().map(::clamp).filter(::safe).minByOrNull { (it - start).getDistanceSquared() }
    }
}

internal val LocalCompanionPlaces = compositionLocalOf<CompanionPlaces?> { null }

internal fun Modifier.companionBounds(edge: Boolean = false): Modifier = composed {
    if (!isCompanionEntry()) return@composed this
    val places = LocalCompanionPlaces.current ?: return@composed this
    val registry = if (edge) places.edges else places.occupied
    val token = remember { Any() }
    DisposableEffect(registry, token) { onDispose { registry.remove(token) } }
    onGloballyPositioned { coordinates ->
        val rect = coordinates.boundsInRoot()
        if (!rect.isEmpty) registry[token] = rect else registry.remove(token)
    }
}
