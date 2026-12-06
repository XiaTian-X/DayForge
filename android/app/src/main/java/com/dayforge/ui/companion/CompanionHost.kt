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
    if (isCompanionEntry() && state?.mode == CompanionMode.FULL && !state.loadingAppearance && state.live())
        CompanionArt(pose, state.appearance, 44.dp, Modifier.testTag("companion-quiet"))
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
    val explicit = state?.mode in setOf(CompanionMode.FULL, CompanionMode.COMPACT)
    val read = state?.modeRead
    val visit = remember(model, page, visitId, read ?: state) {
        if (state == null) null else {
            val current = { isCurrent() && canRender() && (read?.current() ?: state.live()) }
            CompanionVisit(belongsHere = current, currentEditorSession = { read?.session ?: state.access?.session },
                handlesProblems = { read?.explicitCompanion() ?: (explicit && state.live()) }) {
                current() && owner.lifecycle.currentState == Lifecycle.State.RESUMED && view.hasWindowFocus()
            }
        }
    }
    DisposableEffect(visit) { onDispose { visit?.leave() } }
    LaunchedEffect(visit, foreground) { if (!foreground) visit?.obscure() }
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
        LocalLegacyCountCompanion provides (state?.legacyAllowed == true && show && page == "habits"),
        LocalCompanionPresentation provides visit.takeIf { explicit },
        LocalCompanionInput provides visit.takeIf { explicit || state?.readingMode == true },
        LocalCompanionRouting provides route,
        LocalQuietCompanion provides state.takeIf { show && !interactive },
        LocalCompanionPlaces provides places.takeIf { show && interactive && explicit }) {
        Box(modifier) {
            content()
            if (show && interactive && explicit && visit != null)
                CompanionOverlay(model, state, page, visit, places, writes)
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

@Composable
private fun CompanionOverlay(model: CompanionDisplayModel, state: CompanionDisplay, page: String,
    visit: CompanionVisit, places: CompanionPlaces, writes: PagePositionWrites) {
    val access = state.access ?: return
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
    val density = LocalDensity.current
    val side = with(density) { 64.dp.toPx() }
    val snap = with(density) { 12.dp.toPx() }
    val width = (viewport.width - side).coerceAtLeast(0f)
    val height = (viewport.height - side).coerceAtLeast(0f)
    val desired = viewport.topLeft + Offset(position.x * width, position.y * height)
    val avatarSize = Size(side, side)
    val resting = places.resting(viewport, avatarSize, desired, snap, preferHeader = position.header,
        automatic = hasNoSavedPosition && !placed)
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
    val week = attempt?.weekCandidate
    LaunchedEffect(attempt, week) {
        if (attempt != null && week != null && attempt.weekShown == null) {
            val show = try { model.library.claimFirstWeek(access, week) }
                catch (cancelled: CancellationException) { throw cancelled }
                catch (_: Exception) { false }
            attempt.weekReviewed(week, show)
        }
    }
    val accessibility = LocalAccessibilityManager.current
    val group = attempt?.group
    LaunchedEffect(attempt, phase, group?.lastAdmission, group?.pending, group?.additions) {
        if (attempt != null && phase == CompanionPhase.COUNT_SAVED && group != null &&
            group.pending == 0 && !group.announced) {
            delay(group.remainingQuietMillis())
            visit.announceCount(attempt)
        }
    }
    var longWrite by remember(attempt) { mutableStateOf(false) }
    LaunchedEffect(attempt, phase) {
        if (attempt != null && phase == CompanionPhase.WRITING) { delay(150); longWrite = true }
    }
    val summary = attempt?.summary ?: 0
    LaunchedEffect(attempt, phase, summary, attempt?.weekShown, attempt?.receiptPlace == CompanionReceiptPlace.HEADER) {
        if (attempt != null && phase?.pending == false && !phase.refreshFailed &&
            phase != CompanionPhase.UNKNOWN && phase != CompanionPhase.NOT_RECORDED) {
            if (phase == CompanionPhase.COUNT_SAVED && summary == 0) return@LaunchedEffect
            val readingTime = if (attempt.targetProgress != null || attempt.weekShown == true || summary > 1) 5000L else 4000L
            val duration = accessibility?.calculateRecommendedTimeoutMillis(readingTime, containsText = true) ?: readingTime
            delay(duration)
            visit.dismiss(attempt)
        }
    }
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
    BackHandler(enabled = moving) { moving = false }
    Box(Modifier.fillMaxSize().testTag("companion-viewport").drawWithContent { if (state.live() && visit.mayDraw()) drawContent() }
        .onGloballyPositioned { viewport = it.boundsInRoot(); places.setViewport(viewport) }) {
        if (viewport.isEmpty || !state.live()) return@Box
        val moveLabel = stringResource(R.string.companion_move)
        val leftLabel = stringResource(R.string.companion_left)
        val rightLabel = stringResource(R.string.companion_right)
        if (moving) {
            Box(Modifier.matchParentSize().pointerInput(visit, viewport, side) {
                detectTapGestures { drop(viewport.topLeft + it - Offset(side / 2, side / 2), true) }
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
            val local = guide - viewport.topLeft
            Box(Modifier.offset { IntOffset(local.x.roundToInt(), local.y.roundToInt()) }
                .width(64.dp).height(2.dp).background(MaterialTheme.colorScheme.primary))
        }
        val offCardSave = attempt?.hasSavedReceipt == true && summary <= 1 &&
            (attempt.receiptPlace == CompanionReceiptPlace.HEADER || !places.hasVisibleCard(attempt.selection.uuid))
        if (full && !state.loadingAppearance && resting != null) {
            val local = resting - viewport.topLeft
            val artModifier = Modifier.offset { IntOffset(local.x.roundToInt(), local.y.roundToInt()) }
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
                                places.drag(topLeft)
                                sample = awaitDragOrCancellation(down.id)
                            }
                            places.cancelDrag()
                        }
                    } finally { places.cancelDrag() }
                }.clickable(onClickLabel = moveLabel) { moving = !moving }
                .semantics { contentDescription = moveLabel; customActions = listOf(
                    CustomAccessibilityAction(leftLabel) { drop(Offset(viewport.left, resting?.y ?: desired.y), false); true },
                    CustomAccessibilityAction(rightLabel) { drop(Offset(viewport.right - side, resting?.y ?: desired.y), false); true }) }
            val pose = if (offCardSave) visit.timerPose ?: "idle" else phase?.pose ?: visit.timerPose ?: "idle"
            CompanionArt(pose, state.appearance, 64.dp, artModifier)
        }
        if (!moving && !places.isDragging && attempt != null && !offCardSave && (phase != CompanionPhase.COUNT_SAVED || summary > 0) &&
            (full || summary > 1 || phase == CompanionPhase.UNKNOWN || phase?.refreshFailed == true)) {
            val fact = factText(attempt)
            val stage = when (phase) {
                CompanionPhase.WRITING -> if (longWrite) "writing" else "received"
                CompanionPhase.NOT_RECORDED -> "rolled_back"
                CompanionPhase.UNKNOWN -> "unknown"
                CompanionPhase.REFRESH_FAILED -> "refresh_failed"
                else -> null
            }
            // Prior to a saved result, the pack selects only an app-translated tone.
            val tone = when (stage?.let { state.personality?.voice(it) }) {
                "brisk" -> stringResource(R.string.trial_brisk)
                "focused" -> stringResource(R.string.trial_focused)
                "gentle" -> stringResource(R.string.trial_gentle)
                else -> null
            }
            val aside = if (!full || state.loadingPersonality || summary > 1 || week != null && attempt.weekShown == null) null else tone ?: savedLine?.value ?: when (phase) {
                CompanionPhase.WRITING -> stringResource(R.string.companion_working)
                CompanionPhase.COUNT_SAVED -> stringResource(R.string.companion_count_saved)
                CompanionPhase.SAVED -> stringResource(if (attempt.activity == CompanionActivity.TIMER)
                    R.string.companion_time_saved else R.string.companion_check_saved)
                else -> null
            }
            val named = "${attempt.name} · $fact"
            val bubbleWidth = 180.dp
            val measurer = rememberTextMeasurer()
            val maxWidth = with(density) { bubbleWidth.roundToPx() - 2 * 8.dp.roundToPx() }
            val textBounds = Constraints(maxWidth = maxWidth.coerceAtLeast(1))
            val factLayout = measurer.measure(named, style = MaterialTheme.typography.labelMedium,
                maxLines = 2, overflow = TextOverflow.Ellipsis, constraints = textBounds)
            if (!factLayout.hasVisualOverflow) {
                val asideLayout = aside?.let { measurer.measure(it, style = MaterialTheme.typography.labelSmall,
                    maxLines = 1, overflow = TextOverflow.Ellipsis, constraints = textBounds) }?.takeUnless { it.hasVisualOverflow }
                val padding = with(density) { 2 * 4.dp.roundToPx() }
                fun place(extraHeight: Int): Offset? {
                    val size = Size(with(density) { bubbleWidth.toPx() }, (padding + factLayout.size.height + extraHeight).toFloat())
                    return places.fit(viewport, size, Offset((resting?.x ?: viewport.center.x) - size.width,
                        resting?.y ?: viewport.top), resting?.takeIf { full }?.let { Rect(it, avatarSize) })
                }
                val withAside = asideLayout?.let { place(it.size.height) }
                val spot = withAside ?: place(0)
                if (spot != null) {
                    val local = spot - viewport.topLeft
                    CompanionBubble(named, aside.takeIf { withAside != null }, announce = summary > 1,
                        modifier = Modifier.offset { IntOffset(local.x.roundToInt(), local.y.roundToInt()) }
                            .widthIn(max = bubbleWidth))
                }
            }
        }
    }
}

/** The originating control announces its own result. Only a new grouped count is announced here. */
@Composable
internal fun CompanionBubble(fact: String, aside: String?, announce: Boolean, modifier: Modifier = Modifier) {
    Surface(modifier.testTag("companion-bubble").clearAndSetSemantics {
        if (announce) { contentDescription = fact; liveRegion = LiveRegionMode.Polite }
    }, shape = RoundedCornerShape(14.dp), color = MaterialTheme.colorScheme.secondaryContainer) {
        Column(Modifier.padding(horizontal = 8.dp, vertical = 4.dp)) {
            Text(fact, maxLines = 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.labelMedium)
            if (aside != null) Text(aside, maxLines = 1, overflow = TextOverflow.Ellipsis,
                style = MaterialTheme.typography.labelSmall)
        }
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
    CompanionPhase.WRITING -> R.string.companion_recording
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
    if (current.hasSavedReceipt && current.receiptPlace == CompanionReceiptPlace.HEADER) return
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
    val drawn = if (current.hasSavedReceipt) Modifier.onVisibleReceiptDraw { current.markReceiptDrawn(CompanionReceiptPlace.CARD) }
        else Modifier
    Text(if (titleClipped) named else fact, source.then(slot).then(drawn).companionBounds().semantics {
        contentDescription = named
        liveRegion = LiveRegionMode.Polite
    }, style = MaterialTheme.typography.labelMedium)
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
