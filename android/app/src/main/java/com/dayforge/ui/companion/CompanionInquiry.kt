package com.dayforge.ui.companion

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.rounded.Forum
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.layout
import androidx.compose.ui.unit.constrainHeight
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.dayforge.R

/** Observe the whole gesture without consuming it. Do not move a second button
 * out from under a finger when the first card's feedback disappears. */
internal fun Modifier.watchCompanionTouches(visit: CompanionVisit?): Modifier =
    if (visit == null) this else pointerInput(visit) {
        awaitEachGesture {
            awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
            visit.touch(true)
            try {
                while (awaitPointerEvent(PointerEventPass.Initial).changes.any { it.pressed }) {
                    // The business controls still receive every event.
                }
            } finally {
                visit.touch(false)
            }
        }
    }

private class MeasuredSlot(var height: Int? = null)

@Composable
internal fun CompanionCardFeedback(uuid: String, titleClipped: Boolean, textColor: Color) {
    val visit = currentInquiryVisit()
    if (visit == null) {
        CompanionCardStatus(uuid, titleClipped)
        return
    }
    StableFeedbackHeight(visit, uuid) {
        CompanionCardStatus(uuid, titleClipped)
        CompanionCardInquiry(uuid, textColor)
    }
}

@Composable
internal fun StableFeedbackHeight(visit: CompanionVisit, uuid: String, content: @Composable () -> Unit) {
    Column(Modifier.stableFeedbackHeight(visit, uuid)) { content() }
}

@Composable
internal fun Modifier.stableFeedbackHeight(visit: CompanionVisit, key: String): Modifier {
    val slot = remember(visit, key) { MeasuredSlot() }
    return clipToBounds().layout { measurable, constraints ->
        val child = measurable.measure(constraints)
        val height = if (visit.touching) slot.height ?: child.height
            else child.height.also { slot.height = it }
        layout(child.width, constraints.constrainHeight(height)) { child.placeRelative(0, 0) }
    }
}

/** Two columns may contain the same source. Only the tapped instance owns its answer. */
@Composable
internal fun CompanionCardInquiry(uuid: String, textColor: Color = LocalContentColor.current) {
    val visit = currentInquiryVisit() ?: return
    val subject = visit.subject(uuid) ?: return
    val owner = remember(visit, uuid) { Any() }
    DisposableEffect(visit, owner) { onDispose { visit.releaseCard(owner) } }
    key(subject.key) {
        InquiryRow(visit, subject, owner, visit.answerFor(owner), textColor, inList = false)
    }
}

internal class InquiryPanel {
    var expanded by mutableStateOf(false)
}

private val LocalInquiryPanel = compositionLocalOf<InquiryPanel?> { null }

/** The trigger lives alongside existing actions. A popup would steal the page's window focus. */
@Composable
internal fun CompanionInProgressButton(reserveHeight: Boolean = false) {
    val panel = LocalInquiryPanel.current
    if (panel == null) {
        if (reserveHeight && currentInquiryVisit() != null) Spacer(Modifier.height(48.dp))
        return
    }
    val visit = currentInquiryVisit() ?: return
    val label = stringResource(if (panel.expanded) R.string.companion_hide_progress else R.string.companion_in_progress)
    IconButton(onClick = {
        if (visit.inquiryPanel !== panel || !visit.mayDraw()) return@IconButton
        visit.growth?.let { visit.closeGrowth(it.owner) }
        panel.expanded = !panel.expanded
    },
        modifier = Modifier.size(48.dp).companionBounds().testTag("companion-in-progress")) {
        Icon(if (panel.expanded) Icons.Default.Close else Icons.Rounded.Forum, contentDescription = label)
    }
}

@Composable
internal fun CompanionInquiryHeader(
    results: @Composable (Dp?) -> Unit = {},
    actions: @Composable () -> Unit
) {
    val visit = currentInquiryVisit()
    val panel = visit?.inquiryPanel
    val active = visit?.inProgress().orEmpty()
    val answer = if (visit != null && panel != null) visit.answerFor(panel) else null
    val available = active.isNotEmpty() || answer != null
    // Neither the action strip nor a disappearing inquiry may move a held result button.
    val owner = visit ?: currentCompanionVisit()
    Column(if (owner != null) Modifier.stableFeedbackHeight(owner, "actions") else Modifier) {
        CompositionLocalProvider(LocalInquiryPanel provides panel?.takeIf { available }) { actions() }
    }
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val limit = (maxHeight * .35f).coerceIn(48.dp, 224.dp)
        // Reserve two touch heights for the result toggle and text. If they cannot
        // both fit below an answer, scroll both sections together beneath the controls.
        // This decision depends only on available space, never on an arriving receipt.
        val shared = if (maxHeight - limit < 96.dp)
            (maxHeight - 48.dp).coerceAtLeast(48.dp).coerceAtMost(maxHeight) else null
        val scroll = rememberScrollState()
        val content = if (shared == null) Modifier else Modifier.heightIn(max = shared)
            .padding(end = 72.dp) // Scaffold's 56dp floating action plus its 16dp margin.
            .verticalScroll(scroll)
        Column(content) {
            Column(if (owner != null) Modifier.stableFeedbackHeight(owner, "inquiry") else Modifier) {
                if (visit != null && panel != null && available && panel.expanded) {
                    InquiryRows(visit, panel, active, answer, if (shared == null) limit else null)
                }
            }
            results(shared)
        }
    }
}

@Composable
private fun InquiryRows(visit: CompanionVisit, panel: InquiryPanel, active: List<CompanionSubject>,
    answer: CompanionSubject?, limit: Dp?) {
    DisposableEffect(panel) {
        onDispose {
            visit.closeAnswer(panel)
            panel.expanded = false
        }
    }
    BackHandler { panel.expanded = false }
    // Keep a settled answer readable until dismissed, even when the last active row leaves.
    val rows = if (answer == null) active else listOf(answer) + active.filterNot { it.key == answer.key }
    val scroll = rememberScrollState()
    val content = if (limit == null) Modifier else Modifier.heightIn(max = limit).verticalScroll(scroll)
    Column(Modifier.fillMaxWidth().companionBounds().then(content).padding(horizontal = 12.dp)) {
        for (subject in rows) key(subject.key) {
            InquiryRow(visit, subject, panel, answer, LocalContentColor.current, inList = true)
        }
    }
}

@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
private fun InquiryRow(visit: CompanionVisit, subject: CompanionSubject, owner: Any,
    answer: CompanionSubject?, textColor: Color, inList: Boolean) {
    val name = subject.name ?: stringResource(R.string.companion_current_timer)
    val tag = if (inList) "companion-list" else "companion"
    val focus = remember { FocusRequester() }
    val manager = androidx.compose.ui.platform.LocalFocusManager.current
    var request by remember { mutableIntStateOf(0) }
    // The list scrolls behind the page's 56 dp Add button. A visible close
    // control must remain tappable when its card is at the bottom edge.
    val endSpace = if (inList) 0.dp else 64.dp
    Column(Modifier.fillMaxWidth().padding(end = endSpace)) {
        TextButton(
            onClick = {
                if (visit.inquiryPanel !== subject.window || !visit.mayDraw()) return@TextButton
                visit.ask(subject, owner)
                if (visit.answerFor(owner)?.key == subject.key) {
                    focus.requestFocus()
                    request++
                }
            },
            modifier = Modifier.heightIn(min = 48.dp).focusRequester(focus)
                .companionBounds().testTag("$tag-ask-${subject.uuid}"),
            colors = ButtonDefaults.textButtonColors(contentColor = textColor)
        ) {
            Text(stringResource(R.string.companion_ask_named, name),
                maxLines = if (inList) Int.MAX_VALUE else 1, overflow = TextOverflow.Ellipsis)
        }
        if (answer != null && answer.key == subject.key) {
            val fact = when {
                answer.attempt != null -> factText(answer.attempt)
                answer.endedElsewhere -> stringResource(R.string.companion_timer_ended_elsewhere)
                answer.verifyingTimer -> stringResource(R.string.companion_timer_verifying)
                answer.paused -> stringResource(R.string.companion_resting)
                else -> stringResource(R.string.companion_focusing)
            }
            val named = "$name · $fact"
            val display = LocalInquiryCast.current
            val temperament = display?.temperament
            val input = answer.attempt
            val frame = LocalCompanionStage.current
            // A standalone inquiry without an overlay still owns its named reply.
            val response = if (frame == null) answer.replyPose() else frame.response?.takeIf {
                frame.answerKey == answer.key && frame.question == visit.question?.input &&
                    frame.owner === input && frame.phase == input?.phase
            }
            val aside = if (response != null && display != null && display.live() && display.knownCast && !display.loadingPersonality &&
                !display.loadingAppearance && (display.builtinAppearance || display.appearance != null) && temperament != null) {
                companionLine(LocalContext.current.resources, display.actor, temperament, response,
                    frame?.busy ?: (input != null && visit.busy && response != "concerned"),
                    if (frame != null) frame.operationPose else answer.operationPose)
            } else null
            val reply = remember { BringIntoViewRequester() }
            // Only a fresh question may move the viewport. A timer update must not
            // pull someone away from another result or move a held control.
            LaunchedEffect(subject.key, request) {
                if (request == 0) return@LaunchedEffect
                withFrameNanos { }
                if (!visit.touching && visit.answerFor(owner)?.key == subject.key) reply.bringIntoView()
            }
            Row(Modifier.fillMaxWidth().companionBounds().bringIntoViewRequester(reply),
                verticalAlignment = Alignment.CenterVertically) {
                // Recreate only the live answer on an explicit repeat. The button keeps focus.
                key(request) {
                    val summary = input?.summary
                    // A result arriving during an open answer has one automatic announcement,
                    // even if this card leaves the viewport. A fresh explicit request can repeat it.
                    val repeatResult = remember { request > 0 && input?.hasDirectReceipt == true }
                    var readable by remember(input, input?.phase, summary, named) { mutableStateOf(false) }
                    val announce = if (input?.hasDirectReceipt == true) {
                        val automatic = rememberReceiptAnnouncement(input, input.summary > 1, readable)
                        automatic || repeatResult
                    } else true
                    Column(Modifier.weight(1f).testTag("$tag-answer-${subject.uuid}")
                        .semantics(mergeDescendants = true) {
                            contentDescription = named
                            if (announce) liveRegion = LiveRegionMode.Polite
                        }) {
                        // Record the visible fact itself. The optional aside may wrap outside its bounds.
                        var layout by remember { mutableStateOf<TextLayoutResult?>(null) }
                        val receipt = if (input?.hasDirectReceipt == true) {
                            Modifier.onReadableReceipt(input, named, inHeader = inList, layout = { layout }) { covered, _ ->
                                if (visit.answerFor(owner)?.attempt === input && input.summary == summary) {
                                    readable = true
                                    if (covered) {
                                        input.markReceiptDrawn(CompanionReceiptPlace.ANSWER)
                                        if (input.summary > 1) input.markSummaryDrawn(CompanionReceiptPlace.ANSWER)
                                    }
                                }
                            }
                        } else Modifier
                        Text(named, receipt.clearAndSetSemantics { }, color = textColor,
                            style = MaterialTheme.typography.bodyMedium, onTextLayout = { layout = it })
                        // Keep the visible text inside a non-announcing container:
                        // the named fact above is the only live region.
                        if (aside != null) Box(Modifier.clearAndSetSemantics { }) {
                            Text(aside, color = textColor, style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
                IconButton(onClick = {
                    // A stale close from another row of the shared panel must not dismiss this one.
                    if (visit.inquiryPanel === subject.window && visit.answerFor(owner)?.key == subject.key) {
                        val stillActive = visit.inProgress().any { it.key == subject.key }
                        if (stillActive) focus.requestFocus()
                        else manager.moveFocus(androidx.compose.ui.focus.FocusDirection.Next)
                        visit.closeAnswer(owner)
                    }
                }, modifier = Modifier.size(48.dp).testTag("$tag-close-${subject.uuid}")) {
                    Icon(Icons.Default.Close, stringResource(R.string.companion_close_answer, name), tint = textColor)
                }
            }
        }
    }
}
