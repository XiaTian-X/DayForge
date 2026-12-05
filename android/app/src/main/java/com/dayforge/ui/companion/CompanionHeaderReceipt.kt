package com.dayforge.ui.companion

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.dayforge.R

internal enum class CompanionReceiptPlace { CARD, HEADER }

/** A precomposed or scrolled-out lazy item can receive a result without presenting it. */
@Composable
internal fun Modifier.onVisibleReceiptDraw(onDrawn: () -> Unit): Modifier {
    var fullyVisible by remember { mutableStateOf(false) }
    return onGloballyPositioned {
        val visible = it.boundsInRoot()
        fullyVisible = !visible.isEmpty && visible.width >= it.size.width - 1f && visible.height >= it.size.height - 1f
    }.drawWithContent {
        drawContent()
        if (fullyVisible) onDrawn()
    }
}

@Composable
internal fun CompanionReceiptTopBar(actions: @Composable () -> Unit) {
    Column(Modifier.fillMaxWidth().companionHeaderEdge()) {
        actions()
        val visit = currentCompanionVisit() ?: return@Column
        val places = LocalCompanionPlaces.current ?: return@Column
        val attempt = visit.current ?: return@Column
        if (!attempt.visible() || !attempt.hasSavedReceipt) return@Column
        if (attempt.activity == CompanionActivity.COUNT && attempt.summary != 1) return@Column

        val uuid = attempt.selection.uuid
        val sourceVisible = places.hasVisibleCard(uuid)
        LaunchedEffect(attempt, sourceVisible) {
            if (!sourceVisible && attempt.receiptPlace != CompanionReceiptPlace.HEADER) {
                // Let the current layout/draw finish before deciding between the original card and this header.
                withFrameNanos { }
                if (visit.current === attempt && visit.mayDraw() && !places.hasVisibleCard(uuid)) {
                    if (attempt.receiptPlace == CompanionReceiptPlace.CARD) visit.dismiss(attempt)
                    else attempt.markReceiptDrawn(CompanionReceiptPlace.HEADER)
                }
            }
        }
        if (attempt.receiptPlace == CompanionReceiptPlace.HEADER && visit.mayDraw()) {
            val fact = if (attempt.activity == CompanionActivity.CHECK) stringResource(R.string.companion_confirmed)
                else factText(attempt)
            val named = "${attempt.name} · $fact"
            Row(Modifier.fillMaxWidth().companionBounds().testTag("companion-header-receipt")
                .drawWithContent { if (visit.mayDraw() && attempt.visible()) drawContent() }
                .clearAndSetSemantics { contentDescription = named; liveRegion = LiveRegionMode.Polite }
                .padding(horizontal = 16.dp, vertical = 2.dp)) {
                Text(attempt.name, Modifier.weight(1f, fill = false), maxLines = 1, overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.labelMedium)
                Text(" · $fact", style = MaterialTheme.typography.labelMedium)
            }
        }
    }
}
