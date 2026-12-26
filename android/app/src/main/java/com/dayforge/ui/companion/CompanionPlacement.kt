package com.dayforge.ui.companion

import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import com.dayforge.data.local.DatabaseEpochPublication
import kotlin.math.abs
import kotlin.math.roundToInt

internal sealed interface CompanionDockTarget

/** Each rendered card owns an instance, even when another column shows the same habit UUID. */
internal class CompanionCardInstance(val habitUuid: String, private val publication: DatabaseEpochPublication? = null) : CompanionDockTarget {
    val receiptToken = Any()
    var receiptInstance by mutableStateOf<CompanionReceiptInstance?>(null)
    fun isCurrent() = publication?.isCurrentInMemory() != false
    fun matches(attempt: CompanionAttempt): Boolean {
        val selected = attempt.selection
        // Timer frames and dashboard lists intentionally use different publications.
        if (attempt.activity == CompanionActivity.TIMER && !attempt.timerCardEligible) return false
        val source = if (attempt.activity == CompanionActivity.TIMER) attempt.timerCardPublication else null
        return habitUuid == selected.uuid && publication === (source ?: selected.publication) &&
            isCurrent() && selected.publication.isCurrentInMemory()
    }
}
internal class CompanionHeaderEdge : CompanionDockTarget
internal data class CompanionDockChoice(val target: CompanionDockTarget, val name: String?, val column: String?)
private data class Edge(val bounds: Rect, val visible: Rect, val name: String? = null, val column: String? = null)
private data class Dock(val target: CompanionDockTarget, val fraction: Float)

/** Measured edges and card attachments belong to one page visit. */
internal class CompanionPlaces {
    val occupied = mutableStateMapOf<Any, Rect>()
    // The card's own occupied controls are safe. Only foreground surfaces
    // above Scaffold content can occlude an otherwise completely laid-out receipt.
    private val receiptCovers = mutableStateMapOf<Any, Rect>()

    fun cardReceiptClear(boundsInRoot: Rect, inHeader: Boolean = false): Boolean =
        !boundsInRoot.isEmpty && receiptCovers.none { (owner, area) ->
            !(inHeader && owner is CompanionHeaderEdge) && area.overlaps(boundsInRoot)
        }

    fun setReceiptCover(token: Any, bounds: Rect) {
        if (bounds.isEmpty) receiptCovers.remove(token) else receiptCovers[token] = bounds
    }

    /** Reserve the complete interaction target, including Compose's minimum touch expansion. */
    fun bubbleObstacles(minimum: Float): List<Rect> = buildList {
        for (bounds in occupied.values) {
            val dx = (minimum - bounds.width).coerceAtLeast(0f) / 2
            val dy = (minimum - bounds.height).coerceAtLeast(0f) / 2
            add(Rect(bounds.left - dx, bounds.top - dy, bounds.right + dx, bounds.bottom + dy))
        }
        addAll(receiptCovers.values)
    }

    private val visibleCards = mutableStateMapOf<CompanionCardInstance, Boolean>()
    fun hasVisibleCard(uuid: String): Boolean = visibleCards.keys.any { it.habitUuid == uuid && it.isCurrent() }
    fun receiptOwner(attempt: CompanionAttempt, summary: Boolean): CompanionReceiptInstance? {
        var fallback: CompanionReceiptInstance? = null
        for ((card, whole) in visibleCards) {
            val candidate = card.receiptInstance ?: continue
            if (!candidate.matches(attempt) || candidate.slot(summary).clippedFor == attempt.order) continue
            if (card.receiptToken === attempt.originCard) return candidate
            if (fallback == null || whole) fallback = candidate
        }
        return fallback
    }

    private val edges = mutableStateMapOf<CompanionDockTarget, Edge>()
    private var viewport: Rect? = null
    private var dock by mutableStateOf<Dock?>(null)
    private var useHeader by mutableStateOf(false)
    private var dragging by mutableStateOf<Offset?>(null)
    val isDragging: Boolean get() = dragging != null

    fun setViewport(bounds: Rect) {
        if (viewport == bounds) return
        viewport = bounds
        for ((card, edge) in edges.toMap()) {
            if (card is CompanionCardInstance && !hasVisibleEdge(edge.bounds, edge.visible)) removeEdge(card)
        }
    }

    private fun hasVisibleEdge(bounds: Rect, visible: Rect): Boolean {
        if (visible.isEmpty || bounds.isEmpty || visible.top > bounds.top + .5f) return false
        return viewport?.let { bounds.top in it.top..it.bottom && it.overlaps(visible) } ?: true
    }

    fun register(card: CompanionCardInstance, bounds: Rect, visible: Rect, name: String? = null, column: String? = null) {
        if (visible.isEmpty) visibleCards.remove(card) else visibleCards[card] =
            visible.width >= bounds.width - 1f && visible.height >= bounds.height - 1f
        // A scrolled-off top cannot become a new edge at the clip boundary.
        if (!hasVisibleEdge(bounds, visible)) {
            removeEdge(card)
        } else edges[card] = Edge(bounds, visible, name, column)
    }

    fun rename(card: CompanionCardInstance, name: String?, column: String?) {
        val edge = edges[card] ?: return
        if (name != edge.name || column != edge.column) edges[card] = edge.copy(name = name, column = column)
    }

    fun registerHeader(header: CompanionHeaderEdge, bounds: Rect, visible: Rect) {
        // An empty Nested action row still marks the actual top of the page. A clipped
        // nonempty header must not invent an edge along the clipping boundary.
        if (bounds.width > 0f && (bounds.height == 0f || !visible.isEmpty && visible.bottom >= bounds.bottom - .5f))
            edges[header] = Edge(bounds, if (bounds.height == 0f) bounds else visible)
        else removeEdge(header)
        setReceiptCover(header, visible)
    }

    fun remove(card: CompanionCardInstance) {
        visibleCards.remove(card)
        removeEdge(card)
    }

    fun removeEdge(card: CompanionDockTarget) {
        if (card is CompanionHeaderEdge) receiptCovers.remove(card)
        edges.remove(card)
        if (dock?.target === card) {
            dock = null
            useHeader = true
        }
    }

    fun drag(point: Offset) { dragging = point }
    fun cancelDrag() { dragging = null }

    private fun top(target: CompanionDockTarget, edge: Edge, viewport: Rect, size: Size): Float {
        if (target is CompanionCardInstance) return edge.bounds.top - size.height
        // Prefer the foot on the header's lower edge. A shorter header has room only below it.
        return if (edge.bounds.bottom - size.height >= viewport.top) edge.bounds.bottom - size.height else edge.bounds.bottom
    }

    private fun dockPoint(target: Dock, viewport: Rect, size: Size): Offset? {
        val edge = edges[target.target] ?: return null
        if (target.target is CompanionCardInstance && !target.target.isCurrent()) return null
        val footX = edge.bounds.left + target.fraction * edge.bounds.width
        if (footX !in edge.visible.left..edge.visible.right) return null
        val point = Offset(footX - size.width / 2, top(target.target, edge, viewport, size))
        val bounds = Rect(point, size)
        return point.takeIf { bounds.left >= viewport.left && bounds.right <= viewport.right &&
            bounds.top >= viewport.top && bounds.bottom <= viewport.bottom && occupied.values.none(bounds::overlaps) }
    }

    private fun near(point: Offset, viewport: Rect, size: Size, snap: Float): Dock? {
        val footX = point.x + size.width / 2
        var nearest: Dock? = null
        var best = Float.POSITIVE_INFINITY
        for ((target, edge) in edges) {
            val distance = abs(top(target, edge, viewport, size) - point.y)
            if (distance > snap || distance >= best || footX !in edge.visible.left..edge.visible.right) continue
            val candidate = Dock(target, ((footX - edge.bounds.left) / edge.bounds.width).coerceIn(0f, 1f))
            if (dockPoint(candidate, viewport, size) != null) {
                nearest = candidate
                best = distance
            }
        }
        return nearest
    }

    fun snapGuide(viewport: Rect, size: Size, snap: Float): Offset? {
        val candidate = near(dragging ?: return null, viewport, size, snap) ?: return null
        val edge = edges[candidate.target] ?: return null
        val point = dockPoint(candidate, viewport, size) ?: return null
        return Offset(point.x, if (candidate.target is CompanionHeaderEdge) edge.bounds.bottom else edge.bounds.top)
    }

    /** At a fixed edge height only horizontal intervals around real controls are unavailable. */
    private fun shortcut(target: CompanionDockTarget, viewport: Rect, size: Size, preferredX: Float? = null): Dock? {
        val edge = edges[target] ?: return null
        val half = size.width / 2
        val left = maxOf(edge.visible.left, viewport.left + half)
        val right = minOf(edge.visible.right, viewport.right - half)
        if (left > right) return null
        val center = preferredX?.coerceIn(left, right) ?: ((left + right) / 2)
        fun candidate(x: Float) = Dock(target, (x - edge.bounds.left) / edge.bounds.width)
        val preferred = candidate(center)
        if (dockPoint(preferred, viewport, size) != null) return preferred
        val candidates = buildList {
            add(left)
            add(right)
            occupied.values.forEach { add(it.left - half); add(it.right + half) }
        }
        return candidates.asSequence().filter { it in left..right }.sortedBy { abs(it - center) }
            .map(::candidate).firstOrNull { dockPoint(it, viewport, size) != null }
    }

    fun choices(viewport: Rect, size: Size): List<CompanionDockChoice> = edges.entries
        .sortedWith(compareBy({ it.key !is CompanionHeaderEdge }, { it.value.bounds.top }, { it.value.bounds.left }))
        .mapNotNull { (target, edge) ->
            if ((target is CompanionHeaderEdge || !edge.name.isNullOrBlank()) && shortcut(target, viewport, size) != null)
                CompanionDockChoice(target, edge.name, edge.column) else null
        }

    fun choose(choice: CompanionDockChoice, viewport: Rect, size: Size): Boolean {
        val edge = edges[choice.target] ?: return false
        if (isDragging || edge.name != choice.name || edge.column != choice.column) return false
        val selected = shortcut(choice.target, viewport, size) ?: return false
        dock = selected
        useHeader = choice.target is CompanionHeaderEdge
        return true
    }

    fun chosenHeaderPoint(viewport: Rect, size: Size): Offset? =
        dock?.takeIf { it.target is CompanionHeaderEdge }?.let { dockPoint(it, viewport, size) }

    fun resting(viewport: Rect, size: Size, free: Offset, snap: Float, preferHeader: Boolean, automatic: Boolean,
        allowCorner: Boolean = false): Offset? {
        fun fallback(point: Offset): Offset? = fit(viewport, size, point) ?:
            if (allowCorner && automatic && dock == null && !useHeader) automaticCorner(viewport, size, point) else null
        dragging?.let { point ->
            return near(point, viewport, size, snap)?.let { dockPoint(it, viewport, size) } ?: fit(viewport, size, point)
        }
        val target = dock
        if (target != null) dockPoint(target, viewport, size)?.let { return it }
        if (target != null || useHeader || preferHeader) {
            val header = edges.keys.filterIsInstance<CompanionHeaderEdge>().firstOrNull()
            if (header != null) {
                val x = if (preferHeader && target == null && !useHeader) free.x + size.width / 2 else null
                val onHeader = shortcut(header, viewport, size, x)?.let { dockPoint(it, viewport, size) }
                // A first visit may use nearby empty space. An explicit edge choice stays attached.
                if (onHeader != null || !automatic || target != null || useHeader) return onHeader
                return fallback(free)
            }
            return fallback(Offset(viewport.center.x - size.width / 2, viewport.top))
        }
        return fallback(free)
    }

    /** Last resort for an unplaced actor only. After the one-axis choices fail,
     * sweep the free horizontal intervals at each obstacle edge. Use the same
     * integer pixel offsets as the actor, even for a fractional viewport origin. */
    private fun automaticCorner(viewport: Rect, size: Size, desired: Offset): Offset? {
        val width = size.width.roundToInt().toFloat()
        val height = size.height.roundToInt().toFloat()
        val maxX = kotlin.math.floor(viewport.width - width)
        val maxY = kotlin.math.floor(viewport.height - height)
        if (maxX < 0f || maxY < 0f) return null
        val start = desired - viewport.topLeft
        val blocks = (occupied.values + receiptCovers.values).filter { it.overlaps(viewport) }
            .map { it.translate(-viewport.left, -viewport.top) }.sortedBy { it.left }
        val rows = sortedSetOf(0f, maxY, kotlin.math.round(start.y).coerceIn(0f, maxY))
        for (block in blocks) {
            rows += kotlin.math.floor(block.top - height)
            rows += kotlin.math.ceil(block.bottom)
        }
        var best: Offset? = null
        var distance = Float.POSITIVE_INFINITY
        for (y in rows) {
            if (y !in 0f..maxY) continue
            var left = 0f
            fun consider(right: Float) {
                if (left > right) return
                val point = Offset(kotlin.math.round(start.x).coerceIn(left, right), y)
                val delta = (point - start).getDistanceSquared()
                if (delta < distance) {
                    distance = delta
                    best = viewport.topLeft + point
                }
            }
            for (block in blocks) {
                if (block.top >= y + height || block.bottom <= y) continue
                consider(kotlin.math.floor(block.left - width))
                left = maxOf(left, kotlin.math.ceil(block.right))
                if (left > maxX) break
            }
            consider(maxX)
        }
        return best
    }

    /** Only explicit free and header drops change the saved page preference. */
    internal sealed interface Drop {
        data class Free(val point: Offset) : Drop
        data class Header(val point: Offset) : Drop
        data object Card : Drop
    }

    fun drop(point: Offset, viewport: Rect, size: Size, snap: Float, allowSnap: Boolean = true): Drop? {
        dragging = null
        val target = if (allowSnap) near(point, viewport, size, snap) else null
        if (target != null) {
            dock = target
            useHeader = target.target is CompanionHeaderEdge
            return if (useHeader) dockPoint(target, viewport, size)?.let { Drop.Header(it) } else Drop.Card
        }
        val free = fit(viewport, size, point) ?: return null
        dock = null
        useHeader = false
        return Drop.Free(free)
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

/** Registers a Scaffold floating action area without changing placement or input. */
internal fun Modifier.companionReceiptCover(): Modifier = composed {
    if (!isCompanionEntry()) return@composed this
    val places = LocalCompanionPlaces.current ?: return@composed this
    val token = remember(places) { Any() }
    DisposableEffect(places, token) { onDispose { places.setReceiptCover(token, Rect.Zero) } }
    onGloballyPositioned { places.setReceiptCover(token, it.boundsInRoot()) }
}

internal fun Modifier.companionHeaderEdge(): Modifier = composed {
    if (!isCompanionEntry()) return@composed this
    val places = LocalCompanionPlaces.current ?: return@composed this
    val target = remember(places) { CompanionHeaderEdge() }
    DisposableEffect(places, target) { onDispose { places.removeEdge(target) } }
    onGloballyPositioned { coordinates ->
        val origin = coordinates.localToRoot(Offset.Zero)
        val end = coordinates.localToRoot(Offset(coordinates.size.width.toFloat(), coordinates.size.height.toFloat()))
        places.registerHeader(target, Rect(origin, end), coordinates.boundsInRoot())
    }
}

internal fun Modifier.companionBounds(cardUuid: String? = null, name: String? = null, column: String? = null, publication: DatabaseEpochPublication? = null): Modifier = composed {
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
        val card = LocalKanbanReceipt.current?.card?.takeIf { it.habitUuid == cardUuid }
            ?: remember(places, cardUuid, publication) { CompanionCardInstance(cardUuid, publication) }
        SideEffect { places.rename(card, name, column) }
        DisposableEffect(places, card) { onDispose { places.remove(card) } }
        onGloballyPositioned { coordinates ->
            val top = coordinates.localToRoot(Offset.Zero)
            val bottom = coordinates.localToRoot(Offset(coordinates.size.width.toFloat(), coordinates.size.height.toFloat()))
            places.register(card, Rect(top, bottom), coordinates.boundsInRoot(), name, column)
        }
    }
}
