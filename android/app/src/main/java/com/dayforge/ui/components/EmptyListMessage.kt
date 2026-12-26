package com.dayforge.ui.components

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.dayforge.ui.companion.companionBounds

/** Protect only the visible text. A short viewport can scroll without reserving
 * space for the character or changing the user's placement. */
@Composable
internal fun EmptyListMessage(
    @StringRes title: Int,
    @StringRes hint: Int,
    compactHeight: Boolean,
    modifier: Modifier = Modifier
) {
    key(title, hint) {
        // In short windows Add lives in the top bar. Elsewhere allow the last
        // line to scroll above the floating button (56 dp plus its 16 dp inset).
        Column(
            modifier = modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(
                horizontal = if (compactHeight) 12.dp else 32.dp,
                vertical = if (compactHeight) 4.dp else 80.dp
            ),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center
        ) {
            // The simple Text semantics reader can rebuild a paragraph at the
            // incoming maximum width. Constrain each line block to its actual
            // width, still capped by the viewport, for layout and hit avoidance.
            val message = Modifier.width(IntrinsicSize.Max).companionBounds()
            Text(
                text = stringResource(title),
                modifier = message,
                style = MaterialTheme.typography.headlineSmall,
                textAlign = TextAlign.Center
            )
            Spacer(Modifier.height(if (compactHeight) 4.dp else 8.dp))
            Text(
                text = stringResource(hint),
                modifier = message,
                style = MaterialTheme.typography.bodyMedium,
                textAlign = TextAlign.Center,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}
