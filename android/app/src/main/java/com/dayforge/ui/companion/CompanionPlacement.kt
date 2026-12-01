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

/** Each rendered card owns an instance, even when another column shows the same habit UUID. */
internal class CompanionCardInstance(val habitUuid: String)
private data class CardEdge(val bounds: Rect, val visible: Rect)
private data class CardDock(val card: CompanionCardInstance, val fraction: Float)

/** Coordinates and card attachments belong to one visit. Only an explicit free drop is persisted. */
internal class CompanionPlaces {
    val occupied = mutableStateMapOf<Any, Rect>()
    private val visibleCards = mutableStateMapOf<CompanionCardInstance, Unit>()
    fun hasVisibleCard(uuid: String): Boolean = visibleCards.keys.any { it.habitUuid == uuid }
    private val edges = mutableStateMapOf<CompanionCardInstance, CardEdge>()
    private var viewport: Rect? = null
    private var dock by mutableStateOf<CardDock?>(null)
    private var useHeader by mutableStateOf(false)
    private var dragging by mutableStateOf<Offset?>(null)
    val isDragging: Boolean get() = dragging != null

    fun setViewport(bounds: Rect) {
        if (viewport == bounds) return
        viewport = bounds
        for ((card, edge) in edges.toMap()) {
            if (!hasVisibleEdge(edge.bounds, edge.visible)) removeEdge(card)
        }
    }

    private fun hasVisibleEdge(bounds: Rect, visible: Rect): Boolean {
        if (visible.isEmpty || bounds.isEmpty || visible.top > bounds.top + .5f) return false
        return viewport?.let { bounds.top in it.top..it.bottom && it.overlaps(visible) } ?: true
    }

    fun register(card: CompanionCardInstance, bounds: Rect, visible: Rect) {
        if (visible.isEmpty) visibleCards.remove(card) else visibleCards[card] = Unit
        // A scrolled-off top cannot become a new edge at the clip boundary.
        if (!hasVisibleEdge(bounds, visible)) {
            removeEdge(card)
        } else edges[card] = CardEdge(bounds, visible)
    }

    fun remove(card: CompanionCardInstance) {
        visibleCards.remove(card)
        removeEdge(card)
    }

    private fun removeEdge(card: CompanionCardInstance) {
        edges.remove(card)
        if (dock?.card === card) {
            dock = null
            useHeader = true
        }
    }

    fun drag(point: Offset) { dragging = point }
    fun cancelDrag() { dragging = null }

    private fun dockPoint(target: CardDock, viewport: Rect, size: Size): Offset? {
        val edge = edges[target.card] ?: return null
        val footX = edge.bounds.left + target.fraction * edge.bounds.width
        if (footX !in edge.visible.left..edge.visible.right) return null
        val point = Offset(footX - size.width / 2, edge.bounds.top - size.height)
        val bounds = Rect(point, size)
        return point.takeIf { bounds.left >= viewport.left && bounds.right <= viewport.right &&
            bounds.top >= viewport.top && bounds.bottom <= viewport.bottom && occupied.values.none(bounds::overlaps) }
    }

    private fun near(point: Offset, viewport: Rect, size: Size, snap: Float): CardDock? {
        val foot = point + Offset(size.width / 2, size.height)
        var nearest: CardDock? = null
        var best = Float.POSITIVE_INFINITY
        for ((card, edge) in edges) {
            val distance = abs(edge.bounds.top - foot.y)
            if (distance > snap || distance >= best || foot.x !in edge.visible.left..edge.visible.right) continue
            val target = CardDock(card, ((foot.x - edge.bounds.left) / edge.bounds.width).coerceIn(0f, 1f))
            if (dockPoint(target, viewport, size) != null) {
                nearest = target
                best = distance
            }
        }
        return nearest
    }

    fun resting(viewport: Rect, size: Size, free: Offset, snap: Float): Offset? {
        dragging?.let { point ->
            return near(point, viewport, size, snap)?.let { dockPoint(it, viewport, size) } ?: fit(viewport, size, point)
        }
        val target = dock
        if (target != null) dockPoint(target, viewport, size)?.let { return it }
        val desired = if (target != null || useHeader) Offset(viewport.center.x - size.width / 2, viewport.top) else free
        return fit(viewport, size, desired)
    }

    /** Returns the new free position only. An edge attachment never replaces the saved free spot. */
    fun drop(point: Offset, viewport: Rect, size: Size, snap: Float, allowCard: Boolean = true): Offset? {
        dragging = null
        val target = if (allowCard) near(point, viewport, size, snap) else null
        if (target != null) {
            dock = target
            useHeader = false
            return null
        }
        val free = fit(viewport, size, point) ?: return null
        dock = null
        useHeader = false
        return free
    }

    fun fit(viewport: Rect, size: Size, desired: Offset, avoid: Rect? = null): Offset? {
        if (viewport.width < size.width || viewport.height < size.height) return null
        fun clamp(point: Offset) = Offset(point.x.coerceIn(viewport.left, viewport.right - size.width),
            point.y.coerceIn(viewport.top, viewport.bottom - size.height))
        fun safe(point: Offset): Boolean {
            val bounds = Rect(point, size)
            return avoid?.overlaps(bounds) != true && occupied.values.none(bounds::overlaps)
        }
        val start = clamp(desired)
        if (safe(start)) return start
        val choices = mutableListOf(viewport.topLeft, Offset(viewport.right - size.width, viewport.top))
        fun addSides(bounds: Rect) {
            choices += clamp(Offset(bounds.right, start.y))
            choices += clamp(Offset(bounds.left - size.width, start.y))
            choices += clamp(Offset(start.x, bounds.top - size.height))
            choices += clamp(Offset(start.x, bounds.bottom))
        }
        occupied.values.forEach(::addSides)
        if (avoid != null) addSides(avoid)
        return choices.asSequence().map(::clamp).filter(::safe).minByOrNull { (it - start).getDistanceSquared() }
    }
}

internal val LocalCompanionPlaces = compositionLocalOf<CompanionPlaces?> { null }

internal fun Modifier.companionBounds(cardUuid: String? = null): Modifier = composed {
    if (!isCompanionEntry()) return@composed this
    val places = LocalCompanionPlaces.current ?: return@composed this
    if (cardUuid == null) {
        val token = remember(places) { Any() }
        DisposableEffect(places, token) { onDispose { places.occupied.remove(token) } }
        onGloballyPositioned { coordinates ->
            val visible = coordinates.boundsInRoot()
            if (visible.isEmpty) places.occupied.remove(token) else places.occupied[token] = visible
        }
    } else {
        val card = remember(places, cardUuid) { CompanionCardInstance(cardUuid) }
        DisposableEffect(places, card) { onDispose { places.remove(card) } }
        onGloballyPositioned { coordinates ->
            val top = coordinates.localToRoot(Offset.Zero)
            val bottom = coordinates.localToRoot(Offset(coordinates.size.width.toFloat(), coordinates.size.height.toFloat()))
            places.register(card, Rect(top, bottom), coordinates.boundsInRoot())
        }
    }
}
