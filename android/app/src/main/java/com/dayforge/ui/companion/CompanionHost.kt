package com.dayforge.ui.companion

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitDragOrCancellation
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.awaitTouchSlopOrCancellation
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.AbsoluteAlignment
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.Modifier
import androidx.compose.ui.zIndex
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.*
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.compose.currentStateAsState
import com.dayforge.R
import com.dayforge.data.companion.*
import kotlin.math.roundToInt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

internal val LocalQuietCompanion = compositionLocalOf<CompanionDisplay?> { null }

@Composable
internal fun QuietCompanion(pose: String = "idle") {
    val state = LocalQuietCompanion.current
    if (!isCompanionEntry() || state?.mode != CompanionMode.FULL || state.loadingAppearance ||
        !state.live() || !state.knownCast || state.appearanceUnavailable) return
    val modifier = Modifier.testTag("companion-quiet")
    val actor = state.actor
    // The only non-idle use on a quiet page is a confirmed metric entry.
    if (actor == null) CompanionArt(importedPose(pose), state.appearance, 44.dp, modifier)
    else CompanionActorArt(actor, state.temperament ?: CompanionTemperament.QUIET,
        if (pose == "celebrate") "metric_saved" else pose, 44.dp, modifier, leaf = state.wearsLeaf())
}

@Composable
internal fun CompanionHost(model: CompanionDisplayModel?, page: String, visitId: Any,
    isCurrent: () -> Boolean, modifier: Modifier, canRender: () -> Boolean = { true }, content: @Composable () -> Unit) {
    val state = model?.display?.collectAsStateWithLifecycle()?.value
    val feedbackPage = key(page, visitId) {
        val pageCurrent by rememberUpdatedState(isCurrent)
        val mayDisplay by rememberUpdatedState(canRender)
        remember { CompletionFeedbackPage { pageCurrent() && mayDisplay() } }
    }
    DisposableEffect(feedbackPage) { onDispose { feedbackPage.leave() } }
    val focused = LocalWindowInfo.current.isWindowFocused
    val owner = LocalLifecycleOwner.current
    val lifecycle by owner.lifecycle.currentStateAsState()
    val view = LocalView.current
    val foreground = focused && lifecycle == Lifecycle.State.RESUMED
    val ime = WindowInsets.ime.getBottom(LocalDensity.current) > 0
    val keyboardVisible by rememberUpdatedState(ime)
    val explicit = state?.mode in setOf(CompanionMode.FULL, CompanionMode.COMPACT)
    val read = state?.modeRead
    val clock = LocalCompanionStageClock.current
    val visit = remember(model, page, visitId, read ?: state, clock) {
        if (state == null) null else {
            val current = { isCurrent() && canRender() && (read?.current() ?: state.live()) }
            CompanionVisit(clock = clock, belongsHere = current, currentEditorSession = { read?.session ?: state.access?.session },
                handlesProblems = { read?.explicitCompanion() ?: (explicit && state.live()) }) {
                current() && owner.lifecycle.currentState == Lifecycle.State.RESUMED && view.hasWindowFocus() && !keyboardVisible
            }
        }
    }
    DisposableEffect(visit) { onDispose { visit?.leave() } }
    LaunchedEffect(visit, focused, lifecycle, ime) {
        when {
            lifecycle != Lifecycle.State.RESUMED -> visit?.obscure()
            !focused || ime -> visit?.cover()
            else -> visit?.uncover()
        }
    }
    val pageScope = key(visit) { rememberCoroutineScope() }
    val route = remember(visit, model) {
        when {
            visit == null && model == null -> com.dayforge.ui.metrics.PageMetricRouting.Direct
            visit == null -> com.dayforge.ui.metrics.PageMetricRouting.Unavailable
            // The coordinator may consult this while publishing under its monitor. The native
            // account/graph fence already protects that publication; never acquire it in reverse.
            else -> com.dayforge.ui.metrics.PageMetricRouting({ visit.enabled && isCurrent() && read?.current() != false },
                reading = { read?.reading() == true }, launch = { work -> pageScope.launch { work() } }) {
                if (read == null) explicit else read.invitations()
            }
        }
    }
    val interactive = page == "habits" || page == "goals"
    val show = state != null && state.live() && isCurrent() && canRender() && foreground && !ime
    val places = remember(visit) { CompanionPlaces() }
    val placementScope = rememberCoroutineScope()
    val writes = remember(model) { PagePositionWrites(placementScope) }
    CompositionLocalProvider(LocalCompanionEntry provides (visitId as? androidx.navigation.NavBackStackEntry),
        LocalCompletionFeedbackPage provides feedbackPage,
        LocalCountBubble provides remember(visit) { CountBubble() },
        LocalLegacyCountCompanion provides (state?.legacyAllowed == true && show && page == "habits"),
        LocalCompanionPresentation provides visit.takeIf { explicit },
        LocalGrowthDisplay provides state.takeIf { show && interactive && explicit },
        LocalInquiryCast provides state.takeIf { show && interactive && state.mode == CompanionMode.FULL },
        LocalCompanionInquiry provides visit.takeIf { show && interactive && state.mode == CompanionMode.FULL },
        LocalCompanionInput provides visit.takeIf { explicit || state?.readingMode == true },
        LocalCompanionRouting provides route,
        LocalQuietCompanion provides state.takeIf { show && !interactive },
        LocalCompanionPlaces provides places.takeIf { show && interactive && explicit }) {
        Box(modifier.watchCompanionTouches(visit.takeIf { show && interactive && explicit })) {
            val stage = if (show && interactive && explicit && visit != null)
                prepareCompanionStage(model, state, page, visit, places, writes) else null
            CompositionLocalProvider(LocalCompanionStage provides stage?.frame) {
                content()
                stage?.render?.invoke()
            }
        }
    }
}

/** Keep explicit choices ordered across visits, including a quick return to the same page. */
private class PagePositionWrites(private val scope: CoroutineScope) {
    private var last: Job? = null

    suspend fun settle() = last?.join()

    fun save(library: CompanionLibrary, access: CompanionLibraryAccess, page: String, position: CompanionPosition) {
        val previous = last
        last = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            previous?.join()
            try { library.savePosition(access, page, position) }
            catch (error: Exception) { if (error is CancellationException) throw error }
        }
    }
}

private class PreparedStage(val frame: CompanionStageFrame, val render: @Composable () -> Unit)

@Composable
private fun prepareCompanionStage(model: CompanionDisplayModel, state: CompanionDisplay, page: String,
    visit: CompanionVisit, places: CompanionPlaces, writes: PagePositionWrites): PreparedStage? {
    val access = state.access ?: return null
    var position by remember(access, page) { mutableStateOf(CompanionPosition(.5f, 0f, header = true)) }
    var placed by remember(access, page) { mutableStateOf(false) }
    var hasNoSavedPosition by remember(access, page) { mutableStateOf(false) }
    LaunchedEffect(access, page) {
        try {
            writes.settle()
            val saved = model.library.position(access, page)
            if (!placed) {
                hasNoSavedPosition = saved == null
                if (saved != null) position = saved
            }
        } catch (error: Exception) { if (error is CancellationException) throw error }
    }
    var moving by remember(visit) { mutableStateOf(false) }
    val full = state.mode == CompanionMode.FULL
    var viewport by remember { mutableStateOf(Rect.Zero) }
    var viewportOffset by remember { mutableStateOf(IntOffset.Zero) }
    val density = LocalDensity.current
    val side = with(density) { 64.dp.toPx() }
    val snap = with(density) { 12.dp.toPx() }
    val width = (viewport.width - side).coerceAtLeast(0f)
    val height = (viewport.height - side).coerceAtLeast(0f)
    val desired = viewport.topLeft + Offset(position.x * width, position.y * height)
    val avatarSize = Size(side, side)
    val resting = places.resting(viewport, avatarSize, desired, snap, preferHeader = position.header,
        automatic = hasNoSavedPosition && !placed, allowCorner = full && !moving)
    fun rememberPosition(point: Offset, header: Boolean) {
        val next = CompanionPosition(
            if (width > 0f) ((point.x - viewport.left) / width).coerceIn(0f, 1f) else 0f,
            if (height > 0f) ((point.y - viewport.top) / height).coerceIn(0f, 1f) else 0f,
            header = header
        )
        placed = true
        position = next
        writes.save(model.library, access, page, next)
    }
    fun ownsPosition() = visit.mayDraw() && model.display.value?.let {
        it === state || state.modeRead != null && state.modeRead === it.modeRead
    } == true
    fun drop(point: Offset, allowSnap: Boolean) {
        if (!ownsPosition()) { places.cancelDrag(); return }
        visit.restartQuietInterval()
        moving = false
        when (val result = places.drop(point, viewport, avatarSize, snap, allowSnap)) {
            is CompanionPlaces.Drop.Free -> rememberPosition(result.point, header = false)
            is CompanionPlaces.Drop.Header -> rememberPosition(result.point, header = true)
            CompanionPlaces.Drop.Card, null -> Unit
        }
    }
    var artCoordinates by remember(visit) { mutableStateOf<LayoutCoordinates?>(null) }
    val attempt = visit.current?.takeIf { it.visible() }
    val phase = attempt?.phase
    val answer = visit.activeAnswer()
    val waiting = visit.waitingAttempt()
    val week = attempt?.weekCandidate
    LaunchedEffect(attempt, week) {
        if (attempt != null && week != null && attempt.weekShown == null) {
            val show = try { model.library.claimFirstWeek(access, week) }
                catch (cancelled: CancellationException) { throw cancelled }
                catch (_: Exception) { false }
            attempt.weekReviewed(week, show)
        }
    }
    CompanionReceiptSchedule(visit)
    var longWrite by remember(attempt) { mutableStateOf(false) }
    LaunchedEffect(attempt, phase) {
        if (attempt != null && phase == CompanionPhase.WRITING) { delay(150); longWrite = true }
    }
    val summary = attempt?.summary ?: 0
    // A placement menu, active drag or narrow viewport can hide this event's bubble.
    // Choose the optional line on first use and retain it for the life of this result.
    val savedLine = if (full && attempt != null && (phase == CompanionPhase.SAVED || phase == CompanionPhase.COUNT_SAVED)) {
        val language = LocalConfiguration.current.locales[0].language
        val context = LocalContext.current
        val milestone = attempt.targetProgress != null || attempt.weekShown == true
        remember(attempt, phase, state.personality, language, milestone) {
            lazy(LazyThreadSafetyMode.NONE) {
                state.personality?.line(attempt.activity.savedLine, language, milestone)
                    ?: if (attempt.weekShown == true) com.dayforge.widget.motivation.MotivationMessages.getMessage(context, 7) else null
            }
        }
    } else null
    val builtin = state.knownCast && state.actor != null
    val offCard = attempt?.hasDirectReceipt == true && summary <= 1 &&
        (attempt.headerClaimed || attempt.receiptPlace == CompanionReceiptPlace.HEADER ||
            attempt.receiptPlace == CompanionReceiptPlace.ANSWER || !places.hasVisibleCard(attempt.selection.uuid))
    val blocked = moving || places.isDragging || state.loadingAppearance || state.appearanceUnavailable
    val frame = companionStageFrame(visit, attempt, answer, waiting, blocked, builtin,
        state.temperament ?: CompanionTemperament.QUIET, full = full, offCard = offCard,
        hasActorSpace = !full || resting != null)
    val pose = frame.pose
    BackHandler(enabled = moving) { moving = false }
    return PreparedStage(frame) {
        Box(Modifier.fillMaxSize().testTag("companion-viewport").drawWithContent { if (state.live() && visit.mayDraw()) drawContent() }
            .onGloballyPositioned {
                // The visible area can start inside a clipped split pane. Offsets are
                // relative to the unclipped host, while exclusions use root coordinates.
                val origin = it.localToRoot(Offset.Zero)
                val visible = it.boundsInRoot()
                viewportOffset = IntOffset(kotlin.math.ceil(visible.left - origin.x).toInt(),
                    kotlin.math.ceil(visible.top - origin.y).toInt())
                viewport = if (visible.isEmpty) Rect.Zero else Rect(origin.x + viewportOffset.x,
                    origin.y + viewportOffset.y, visible.right, visible.bottom)
                places.setViewport(viewport)
            }) {
            if (viewport.isEmpty || !state.live()) return@Box
            val moveLabel = stringResource(R.string.companion_move)
            val leftLabel = stringResource(R.string.companion_left)
            val rightLabel = stringResource(R.string.companion_right)
            if (moving) {
                Box(Modifier.matchParentSize().pointerInput(visit, viewport, side) {
                    detectTapGestures { drop(viewport.topLeft + it - Offset(viewportOffset.x + side / 2, viewportOffset.y + side / 2), true) }
                })
                Surface(Modifier.align(Alignment.BottomCenter).zIndex(1f), tonalElevation = 4.dp, shape = RoundedCornerShape(12.dp)) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Text(stringResource(R.string.companion_place))
                        val choices = places.choices(viewport, avatarSize)
                        if (choices.isNotEmpty()) Row(Modifier.horizontalScroll(rememberScrollState())) {
                            choices.forEach { choice ->
                                key(choice.target) {
                                    val label = if (choice.target is CompanionHeaderEdge) stringResource(R.string.companion_dock_header) else {
                                        val name = requireNotNull(choice.name)
                                        val destination = choice.column?.let { stringResource(R.string.companion_card_column, name, it) } ?: name
                                        val matches = choices.filter { it.name == name && it.column == choice.column }
                                        if (matches.size > 1) stringResource(R.string.companion_dock_duplicate, destination, matches.indexOf(choice) + 1)
                                        else stringResource(R.string.companion_dock_card, destination)
                                    }
                                    TextButton(onClick = {
                                        if (moving && ownsPosition() &&
                                            places.choose(choice, viewport, avatarSize)) {
                                            moving = false
                                            places.chosenHeaderPoint(viewport, avatarSize)?.let { rememberPosition(it, header = true) }
                                        }
                                    }, modifier = Modifier.widthIn(max = 280.dp)) { Text(label, maxLines = 2, overflow = TextOverflow.Ellipsis) }
                                }
                            }
                        }
                        Row(Modifier.horizontalScroll(rememberScrollState())) {
                            TextButton({ drop(Offset(viewport.left, resting?.y ?: desired.y), false) }) { Text(leftLabel) }
                            TextButton({ drop(Offset(viewport.right - side, resting?.y ?: desired.y), false) }) { Text(rightLabel) }
                            TextButton({ moving = false }) { Text(stringResource(R.string.action_cancel)) }
                        }
                    }
                }
            }
            places.snapGuide(viewport, avatarSize, snap)?.let { guide ->
                val local = guide - viewport.topLeft + Offset(viewportOffset.x.toFloat(), viewportOffset.y.toFloat())
                Box(Modifier.align(AbsoluteAlignment.TopLeft).absoluteOffset { IntOffset(local.x.roundToInt(), local.y.roundToInt()) }
                    .width(64.dp).height(2.dp).background(MaterialTheme.colorScheme.primary))
            }
            // Tie the line to an actual visible frame of this exact gesture. The count
            // summary can arrive later, but must not start the gesture a second time.
            var shownNode by remember(attempt, phase) { mutableStateOf<GrowthStage?>(null) }
            val onStageNode = frame.node
            if (onStageNode != null) SideEffect { shownNode = onStageNode }
            if (full && state.knownCast && !state.appearanceUnavailable && !state.loadingAppearance && resting != null) {
                val local = resting - viewport.topLeft + Offset(viewportOffset.x.toFloat(), viewportOffset.y.toFloat())
                val artModifier = Modifier.align(AbsoluteAlignment.TopLeft).absoluteOffset { IntOffset(local.x.roundToInt(), local.y.roundToInt()) }
                    .size(64.dp).testTag("companion-character")
                    .onGloballyPositioned { artCoordinates = it }
                    .pointerInput(visit, viewport, side) {
                        try {
                            awaitEachGesture {
                                val down = awaitFirstDown(requireUnconsumed = false)
                                var sample = awaitTouchSlopOrCancellation(down.id) { change, _ -> change.consume() }
                                while (sample != null && sample.id == down.id && visit.mayDraw()) {
                                    val coordinates = artCoordinates?.takeIf { it.isAttached } ?: break
                                    // Retain the original grab point while the character itself moves.
                                    val topLeft = coordinates.localToRoot(sample.position) - down.position
                                    sample.consume()
                                    if (!sample.pressed) {
                                        drop(topLeft, true)
                                        break
                                    }
                                    visit.growth?.let { visit.closeGrowth(it.owner) }
                                    places.drag(topLeft)
                                    sample = awaitDragOrCancellation(down.id)
                                }
                                places.cancelDrag()
                            }
                        } finally { places.cancelDrag() }
                    }.clickable(onClickLabel = moveLabel) {
                        visit.growth?.let { visit.closeGrowth(it.owner) }
                        visit.restartQuietInterval()
                        moving = !moving
                    }
                    .semantics { contentDescription = moveLabel; customActions = listOf(
                        CustomAccessibilityAction(leftLabel) { drop(Offset(viewport.left, resting.y), false); true },
                        CustomAccessibilityAction(rightLabel) { drop(Offset(viewport.right - side, resting.y), false); true }) }
                val growth = visit.growth
                val actor = state.actor
                if (growth != null && actor != null && growth.perform && growth.currentSource() &&
                    !moving && !places.isDragging && !visit.inquiryPanel.expanded) {
                    key(growth) {
                        val animate = remember { !growth.started }
                        DisposableEffect(growth) {
                            growth.started = true
                            growth.onStage = true
                            onDispose { growth.onStage = false }
                        }
                        GrowthActor(actor, state.temperament ?: CompanionTemperament.QUIET,
                            growth.stage, 64.dp, artModifier, motion = animate, leaf = state.wearsLeaf())
                    }
                } else {
                    CompanionStageArt(visit, state, frame, blocked, artModifier.stageDraw(visit, frame, "actor"))
                }
            }
            if (frame.bubbleOwners.isNotEmpty()) {
                val operation = frame.owner ?: frame.bubbleOwners.last()
                val named = frame.bubbleText(operation)
                val stage = when (phase) {
                    CompanionPhase.WRITING -> if (longWrite) "writing" else "received"
                    CompanionPhase.NOT_RECORDED -> "rolled_back"
                    CompanionPhase.UNKNOWN -> "unknown"
                    CompanionPhase.REFRESH_FAILED -> "refresh_failed"
                    else -> null
                }
                // Prior to a saved result, the pack selects only an app-translated tone.
                val tone = stage?.let { state.personality?.voice(it) }
                val temperament = state.temperament
                val spokenNode = onStageNode ?: shownNode?.takeIf { it == operation.autoGrowth && state.actor != null }
                val aside = when {
                    !frame.allowAside || !full || !state.knownCast || state.loadingPersonality || state.loadingAppearance ||
                        (!state.builtinAppearance && state.appearance == null) ||
                        week != null && attempt.weekShown == null -> null
                    !allowsCompanionAside(pose, operation, frame.group) -> null
                    spokenNode != null && temperament != null -> nodeLine(LocalContext.current.resources, state.actor, temperament,
                        operation.activity, spokenNode)
                    !state.builtinPersonality && state.personality == null -> null
                    else -> stageLine(LocalContext.current.resources, state.actor, temperament, pose,
                        frame.busy, frame.operationPose, tone, phase == CompanionPhase.WRITING,
                        operation.activity.savedLine.takeIf { phase == CompanionPhase.SAVED || phase == CompanionPhase.COUNT_SAVED }
                    ) { savedLine?.value }
                }
                val target = with(density) { 48.dp.roundToPx().toFloat() }
                val obstacles = places.bubbleObstacles(target)
                val actorBox = resting?.takeIf { full }?.let {
                    val local = it - viewport.topLeft
                    val origin = viewport.topLeft + Offset(local.x.roundToInt().toFloat(), local.y.roundToInt().toFloat())
                    val length = side.roundToInt().toFloat()
                    Rect(origin, Size(length, length))
                }
                val view = viewport
                val inset = viewportOffset
                val proposed = rememberBubblePlan(named, aside, view, actorBox, obstacles)
                val showAside = frame.canOpenAside(visit, proposed?.withAside == true)
                val plan = if (!showAside && proposed?.withAside == true)
                    rememberBubblePlan(named, null, view, actorBox, obstacles) else proposed
                // An unreadable pair stays on its separate original rows, never a partial name.
                val readable = frame.canOpenBubble(visit, plan != null)
                if (plan != null && readable) {
                    val bounds = Modifier.align(AbsoluteAlignment.TopLeft).absoluteOffset { inset + plan.offset }
                        .width(with(density) { plan.size.width.toDp() })
                        .drawWithContent {
                            // Positions may change between measurement and the first draw. Keep this
                            // guard outside the receipt and speech observers so nothing is consumed.
                            if (view == viewport && inset == viewportOffset && size.width == plan.size.width.toFloat() &&
                                size.height == plan.size.height.toFloat() &&
                                plan.stillSafe(view, actorBox, places.bubbleObstacles(target))) drawContent()
                        }.stageDraw(visit, frame, "bubble", showAside)
                    if (frame.summary > 1) CountSummaryBubble(visit, operation, named, bounds)
                    else CompanionBubble(named, aside.takeIf { showAside }, announce = false, modifier = bounds)
                }
            }
        }
    }
}

/** A terminal cannot speak for a group which finished before it took the stage. */
internal fun allowsCompanionAside(pose: String, attempt: CompanionAttempt, group: List<CompanionAttempt>?) =
    pose != "relief" || group?.contains(attempt) == true

/** The originating control announces its own result. Only a new grouped count is announced here. */
@Composable
internal fun CompanionBubble(fact: String, aside: String?, announce: Boolean, modifier: Modifier = Modifier,
    preview: Boolean = false) {
    // A decorative overlay must never handle a touch, even on the frame an obstacle moves.
    val colors = MaterialTheme.colorScheme
    val proof = remember { BubbleTextProof() }
    // Wrap the caller's draws too. In particular, a grouped count is not delivered
    // or announced when the text itself could not be painted in full.
    val verified = Modifier.drawWithContent {
        val inner = size.width.roundToInt() - 2 * bubbleHorizontal.roundToPx()
        val height = size.height.roundToInt() - 2 * bubbleVertical.roundToPx()
        if (proof.ready(fact, aside, inner, height)) drawContent()
    }.then(modifier)
    Column(verified.testTag(if (preview) "trial-bubble" else "companion-bubble").clearAndSetSemantics {
        if (announce) { contentDescription = fact; liveRegion = LiveRegionMode.Polite }
    }.background(colors.secondaryContainer, RoundedCornerShape(14.dp))
        .padding(horizontal = bubbleHorizontal, vertical = bubbleVertical)) {
        Text(fact, modifier = Modifier.fillMaxWidth(), maxLines = BubbleLines, overflow = TextOverflow.Clip,
            color = colors.onSecondaryContainer, style = MaterialTheme.typography.labelMedium,
            onTextLayout = { proof.main = it })
        if (aside != null) Text(aside, maxLines = BubbleLines, overflow = TextOverflow.Clip,
            modifier = Modifier.fillMaxWidth().then(if (preview) Modifier.testTag("companion-trial-line") else Modifier),
            color = colors.onSecondaryContainer, style = MaterialTheme.typography.labelSmall,
            onTextLayout = { proof.detail = it })
    }
}

@Composable
internal fun factText(attempt: CompanionAttempt): String {
    if (attempt.phase == CompanionPhase.COUNT_SAVED && attempt.summary > 1)
        return androidx.compose.ui.res.pluralStringResource(R.plurals.companion_count_entries, attempt.summary, attempt.summary)
    if (attempt.phase == CompanionPhase.SAVED && attempt.weekShown == true)
        return stringResource(R.string.companion_week_saved)
    val seconds = attempt.durationSeconds
    if (attempt.phase == CompanionPhase.SAVED && seconds != null)
        return stringResource(R.string.companion_timer_duration, android.text.format.DateUtils.formatElapsedTime(seconds.toLong()))
    if (attempt.phase == CompanionPhase.SAVED && attempt.activity == CompanionActivity.METRIC)
        return stringResource(R.string.companion_metric_recorded)
    return stringResource(when (attempt.phase) {
    CompanionPhase.ALREADY_RECORDED -> R.string.companion_check_already_recorded
    CompanionPhase.REMOVING -> R.string.companion_removing
    CompanionPhase.CHECK_UNCHANGED_READING -> R.string.companion_unchanged_reading
    CompanionPhase.UNCHANGED_REFRESH_FAILED -> R.string.companion_unchanged_refresh
    CompanionPhase.CHECK_ADD_READING, CompanionPhase.COUNT_ADD_READING -> R.string.companion_count_saved_reading
    CompanionPhase.CHECK_UNDO_READING, CompanionPhase.COUNT_UNDO_READING -> R.string.companion_count_undone_reading
    CompanionPhase.WRITING -> if (attempt.intent == CompanionIntent.REMOVE) R.string.companion_removing else R.string.companion_recording
    CompanionPhase.SAVED, CompanionPhase.COUNT_SAVED -> R.string.companion_confirmed
    CompanionPhase.UNDONE -> R.string.companion_removed
    CompanionPhase.NO_CHANGE -> if (attempt.activity == CompanionActivity.CHECK) R.string.companion_unchanged else R.string.companion_no_change
    CompanionPhase.NOT_RECORDED -> R.string.companion_not_recorded
    CompanionPhase.UNKNOWN -> R.string.companion_verify
    CompanionPhase.REFRESH_FAILED -> R.string.companion_refresh
    CompanionPhase.UNDO_REFRESH_FAILED -> R.string.companion_undo_refresh
    CompanionPhase.FOCUS -> R.string.companion_focusing
    CompanionPhase.PAUSED -> R.string.companion_resting
    CompanionPhase.ABANDONED -> R.string.companion_abandoned
    })
}

@Composable
internal fun CompanionCardStatus(uuid: String, titleClipped: Boolean = false) {
    val visit = currentCompanionVisit() ?: return
    val current = visit.cardStatus(uuid) ?: return
    if (current.summary > 1) CountSummaryRow(visit, current)
    if (current.hasDirectReceipt && (current.headerClaimed || current.receiptPlace == CompanionReceiptPlace.HEADER ||
            current.receiptPlace == CompanionReceiptPlace.ANSWER || visit.answered(current))) return
    if (!ownsCompanionReceipt(current)) return
    // COUNT's original button already supplies one accessible saved/undo/no-effect state.
    if (current.activity == CompanionActivity.COUNT && current.phase in setOf(
            CompanionPhase.COUNT_SAVED, CompanionPhase.UNDONE, CompanionPhase.NO_CHANGE) && current.remainingDays == null) return
    val progress = current.targetProgress
    val remaining = current.remainingDays
    val progressText = when {
        remaining != null -> " · " + androidx.compose.ui.res.pluralStringResource(R.plurals.companion_remaining_days, remaining, remaining)
        progress != null -> " · " + androidx.compose.ui.res.pluralStringResource(R.plurals.companion_goal_days, progress, progress)
        else -> ""
    }
    val fact = if (current.activity == CompanionActivity.COUNT && remaining != null) progressText.removePrefix(" · ")
        else factText(current) + progressText
    val named = "${current.name} · $fact"
    val source = when {
        current.phase.readingCount -> Modifier.testTag("companion-count-local-$uuid")
        current.phase.readingCheck -> Modifier.testTag("companion-check-local-$uuid")
        else -> Modifier
    }
    // Both cards can be in flight at once. Keep the existing status line at its required
    // wrapped height from admission through progress reading, without moving the next button.
    val slot = if ((current.activity == CompanionActivity.COUNT || current.activity == CompanionActivity.CHECK) && current.phase.pending) {
        val add = stringResource(R.string.companion_count_saved_reading)
        val undo = stringResource(R.string.companion_count_undone_reading)
        val prefix = if (titleClipped) "${current.name} · " else ""
        val measure = rememberTextMeasurer()
        val style = MaterialTheme.typography.labelMedium
        Modifier.layout { measurable, constraints ->
            val placed = measurable.measure(constraints)
            val width = Constraints(maxWidth = constraints.maxWidth)
            val height = maxOf(placed.height, measure.measure(prefix + add, style, constraints = width).size.height,
                measure.measure(prefix + undo, style, constraints = width).size.height)
            layout(placed.width, constraints.constrainHeight(height)) { placed.placeRelative(0, 0) }
        }
    } else Modifier
    var clipped by remember { mutableStateOf(false) }
    // Count progress alone does not prove its original button drew the accepted command.
    val independent = current.hasDirectReceipt && visit.ownsReceipt(current)
    val announce = rememberReceiptAnnouncement(current, summary = false,
        ready = independent && current.receiptPlace == CompanionReceiptPlace.CARD && !visit.answered(current))
    val drawn = if (independent && current.activity != CompanionActivity.COUNT)
        Modifier.companionReceiptSlot(current).onVisibleReceiptDraw {
            if (!clipped && !current.headerClaimed && !visit.answered(current) && visit.cardStatus(uuid) === current)
                current.markReceiptDrawn(CompanionReceiptPlace.CARD)
        } else Modifier
    Text(if (titleClipped) named else fact, source.then(slot).then(drawn).companionBounds().semantics {
        contentDescription = named
        if (!visit.answered(current) && (!independent || announce))
            liveRegion = LiveRegionMode.Polite
    }, style = MaterialTheme.typography.labelMedium, onTextLayout = { clipped = it.hasVisualOverflow })
}

@Composable
internal fun CompanionProblems() {
    val visit = currentCompanionVisit() ?: return
    val problems = visit.problems.filter { visit.canInspect(it) }
    if (problems.isEmpty()) return
    var open by remember(visit) { mutableStateOf(false) }
    Box(Modifier.companionBounds()) {
        TextButton(onClick = { open = true }) { Text(stringResource(R.string.companion_problems, problems.size)) }
        // A focusable popup owns a new AndroidComposeView. Keep the originating page's
        // language, available width and text scale for the named action in that window.
        val pageContext = LocalContext.current
        val pageConfig = LocalConfiguration.current
        val pageDensity = LocalDensity.current
        val bounds = if (pageConfig.screenWidthDp > 0) Modifier.widthIn(max = pageConfig.screenWidthDp.dp) else Modifier
        DropdownMenu(expanded = open, onDismissRequest = { open = false }, modifier = bounds) {
            CompositionLocalProvider(LocalContext provides pageContext, LocalConfiguration provides pageConfig,
                LocalDensity provides pageDensity) {
                for (entry in problems) {
                    if (entry.canRefresh) DropdownMenuItem(
                        text = { Text(stringResource(R.string.companion_refresh_progress, entry.name)) },
                        onClick = { open = false; entry.refresh() })
                    DropdownMenuItem(
                        text = { Text("${entry.name} · ${factText(entry)} · ${stringResource(R.string.companion_inspect)}") },
                        onClick = { open = false; entry.inspect() })
                }
            }
        }
    }
}
