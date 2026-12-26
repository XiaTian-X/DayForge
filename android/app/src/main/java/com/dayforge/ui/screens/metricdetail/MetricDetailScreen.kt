package com.dayforge.ui.screens.metricdetail

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Link
import androidx.compose.material.icons.filled.LinkOff
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.lifecycle.compose.currentStateAsState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.key
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalAccessibilityManager
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.core.graphics.toColorInt
import androidx.hilt.navigation.compose.hiltViewModel
import com.dayforge.R
import com.dayforge.ui.companion.CompanionAttempt
import com.dayforge.ui.companion.MetricPresentation
import com.dayforge.ui.companion.CompanionVisit
import com.dayforge.ui.components.MetricValueInput
import com.dayforge.ui.components.TrendChart
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * MetricDetailScreen displays metric information, history, linked habits,
 * and allows recording values, editing, and deletion.
 *
 * Screen layout:
 * - TopAppBar with metric name, back button, and edit button
 * - Metric info card showing unit, decimal places, target info
 * - History section showing recorded values with dates and notes
 * - Linked habits section with unlink buttons
 * - Record Value button
 * - Delete Metric button
 *
 * Per D-15: Metric detail page allows viewing metric info, history, and managing links
 * Per D-16: Delete with confirmation, cascade to logs and links
 *
 * @param metricId The ID of the metric to display (extracted from SavedStateHandle in ViewModel)
 * @param onNavigateBack Callback when user taps back button
 * @param onEditClick Callback when user taps edit button
 * @param onDeleted Callback when metric is deleted
 * @param viewModel MetricDetailViewModel injected via Hilt
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MetricDetailScreen(
    metricId: Long,
    onNavigateBack: () -> Unit,
    onEditClick: (Long) -> Unit = {},
    onDeleted: () -> Unit = {},
    viewModel: MetricDetailViewModel = hiltViewModel(),
    onEditMetricSelection: ((com.dayforge.data.local.DatabaseObjectSelection) -> Unit)? = null,
    sourceSelection: com.dayforge.data.local.DatabaseObjectSelection? = null
) {
    val context = LocalContext.current
    LifecycleStartEffect(viewModel, sourceSelection) {
        viewModel.resumeReads(sourceSelection)
        onStopOrDispose { viewModel.pauseReads() }
    }
    val observedUiState by viewModel.uiState.collectAsStateWithLifecycle()
    val uiState = observedUiState // Every callback retains this exact rendered frame.

    val visit = com.dayforge.ui.companion.currentCompanionVisit()
    var confirmedMetric by remember(visit, metricId) { mutableStateOf<MetricPresentation?>(null) }
    var confirmedAttempt by remember(visit, metricId) { mutableStateOf<CompanionAttempt?>(null) }
    val foreground = androidx.compose.ui.platform.LocalWindowInfo.current.isWindowFocused
    val owner = androidx.lifecycle.compose.LocalLifecycleOwner.current
    val ownerState by owner.lifecycle.currentStateAsState()
    var resumedVisit by remember(visit, metricId) { mutableStateOf<Any?>(null) }
    androidx.lifecycle.compose.LifecycleResumeEffect(visit, metricId) {
        resumedVisit = Any()
        onPauseOrDispose {
            resumedVisit = null
            confirmedMetric = null
            confirmedAttempt?.let { visit?.dismiss(it) }
            confirmedAttempt = null
        }
    }
    val sourceResume = resumedVisit
    val selection = uiState.sourceSelection
    val sourceMetric = uiState.metric
    fun confirmForVisit(): ((String) -> Unit)? {
        if (visit == null || sourceResume == null || selection == null || sourceMetric?.uuid != selection.uuid) return null
        val delivery = MetricPresentation(selection)
        return { fact ->
            if (resumedVisit === sourceResume && owner.lifecycle.currentState == androidx.lifecycle.Lifecycle.State.RESUMED &&
                delivery.confirm(fact)) confirmedMetric = delivery
        }
    }
    val otherDialog = uiState.showDeleteConfirm || uiState.showUnlinkConfirm != null || uiState.showLinkHabit
    LaunchedEffect(visit, confirmedMetric, foreground, ownerState, uiState.showValueInput, otherDialog) {
        val delivery = confirmedMetric ?: return@LaunchedEffect
        val source = delivery.source
        if (otherDialog) { confirmedMetric = null; return@LaunchedEffect }
        if (foreground && ownerState == androidx.lifecycle.Lifecycle.State.RESUMED && !uiState.showValueInput) {
            confirmedMetric = null
            if (visit != null && sourceMetric != null && source.uuid == sourceMetric.uuid && !uiState.sourceExpired) {
                visit.request(source, sourceMetric.name, com.dayforge.ui.companion.CompanionActivity.METRIC) { }?.let { attempt ->
                    attempt.metricSaved(delivery)
                    if (visit.current === attempt) confirmedAttempt = attempt
                }
            }
        }
    }
    val confirmation = visit?.current?.takeIf {
        it === confirmedAttempt && it.phase == com.dayforge.ui.companion.CompanionPhase.SAVED &&
            it.selection.uuid == sourceMetric?.uuid && visit.accepts(it) && uiState.metricSaved &&
            !uiState.metricSavePendingDelivery && foreground && ownerState == androidx.lifecycle.Lifecycle.State.RESUMED &&
            !uiState.showValueInput && !otherDialog
    }

    // Navigate back after delete
    LaunchedEffect(uiState.isDeleted) {
        if (uiState.isDeleted && viewModel.isTerminalCurrent(uiState)) {
            onDeleted()
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        text = uiState.metric?.name ?: stringResource(R.string.metric_detail_title),
                        style = MaterialTheme.typography.titleLarge
                    )
                },
                navigationIcon = {
                    IconButton(onClick = onNavigateBack) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = stringResource(R.string.content_description_back)
                        )
                    }
                },
                actions = {
                    com.dayforge.ui.companion.QuietCompanion(confirmation?.phase?.pose ?: "idle")
                    if (uiState.isMutating) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                    IconButton(enabled = !uiState.isMutating && !uiState.isRecording, onClick = { com.dayforge.ui.navigateRenderedDatabaseInput(context, !viewModel.usesSourceEpoch,
                        metricId, uiState.sourceSelection.takeIf { uiState.metric != null && !uiState.sourceExpired },
                        onEditClick, onEditMetricSelection) }) {
                        Icon(
                            imageVector = Icons.Default.Edit,
                            contentDescription = stringResource(R.string.content_description_edit)
                        )
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.surface,
                    titleContentColor = MaterialTheme.colorScheme.onSurface,
                    navigationIconContentColor = MaterialTheme.colorScheme.onSurface,
                    actionIconContentColor = MaterialTheme.colorScheme.onSurface
                )
            )
        }
    ) { paddingValues ->
        if (uiState.isLoading) {
            // Loading state
            Surface(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(paddingValues),
                color = MaterialTheme.colorScheme.background
            ) {
                Box(
                    modifier = Modifier.fillMaxSize(),
                    contentAlignment = Alignment.Center
                ) {
                    CircularProgressIndicator(
                        color = MaterialTheme.colorScheme.primary
                    )
                }
            }
        } else if (uiState.metric == null) {
            // Error state
            Surface(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(paddingValues),
                color = MaterialTheme.colorScheme.background
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(16.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Text(
                        text = uiState.errorMessage ?: stringResource(R.string.metric_not_found),
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.error,
                        textAlign = TextAlign.Center
                    )
                }
            }
        } else {
            // Content
            Surface(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(paddingValues)
                    .verticalScroll(rememberScrollState()),
                color = MaterialTheme.colorScheme.background
            ) {
                Column(
                    modifier = Modifier.padding(16.dp)
                ) {
                    uiState.metric.let { metric ->

                    // Hero Section
                    val metricColor = try {
                        androidx.compose.ui.graphics.Color(metric.colorHex.toColorInt())
                    } catch (e: Exception) {
                        MaterialTheme.colorScheme.primary
                    }

                    Column(
                        modifier = Modifier.fillMaxWidth().padding(top = 48.dp, bottom = 24.dp),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.Center
                        ) {
                            com.dayforge.ui.components.ObjectIcon(metric, metricColor, 56.dp, MaterialTheme.colorScheme.background)

                            Spacer(modifier = Modifier.width(16.dp))

                            // Latest value display
                            uiState.latestValue?.let { value ->
                                Text(
                                    text = "${formatMetricValue(value, metric.decimalPlaces)} ${uiState.latestUnit.orEmpty()}",
                                    style = MaterialTheme.typography.displayMedium,
                                    color = MaterialTheme.colorScheme.onBackground
                                )
                            } ?: run {
                                Text(
                                    text = stringResource(R.string.metric_no_records_yet),
                                    style = MaterialTheme.typography.headlineMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }

                        uiState.latestValue?.let {
                            Spacer(modifier = Modifier.height(12.dp))

                            val lastLogStr = (uiState.latestLogDate ?: uiState.logs.firstOrNull()?.date)?.let {
                                val sdf = java.text.SimpleDateFormat("MMM dd", java.util.Locale.getDefault())
                                sdf.format(java.util.Date(it))
                            }
                            if (lastLogStr != null) {
                                Text(
                                    text = stringResource(R.string.metric_card_last_recorded, lastLogStr),
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }

                        }

                        // Configuration remains visible even before the first record.
                        Spacer(modifier = Modifier.height(8.dp))
                        Text(
                            text = stringResource(R.string.metric_configuration_summary, metric.unit, metric.decimalPlaces),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        // Target info in Hero Section
                        metric.targetValue?.let { target ->
                            val directionLabel = when (metric.targetDirection) {
                                "increase" -> stringResource(R.string.metric_target_increase)
                                "decrease" -> stringResource(R.string.metric_target_decrease)
                                "range" -> stringResource(R.string.metric_target_range)
                                else -> stringResource(R.string.metric_target_label)
                            }
                            val targetDisplay = if (metric.targetDirection == "range" && metric.targetValueUpper != null) {
                                "${formatMetricValue(target, metric.decimalPlaces)} - ${formatMetricValue(metric.targetValueUpper, metric.decimalPlaces)} ${metric.unit}"
                            } else {
                                "${formatMetricValue(target, metric.decimalPlaces)} ${metric.unit}"
                            }
                            Spacer(modifier = Modifier.height(4.dp))
                            Text(
                                text = "$directionLabel: $targetDisplay",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }

                    if (uiState.metricSaved) {
                        if (confirmation != null) {
                            key(confirmation) { RecordedMetricConfirmation(visit, confirmation) }
                        } else Text(stringResource(if (uiState.metricSavePendingDelivery)
                            R.string.independent_metric_pending_delivery else R.string.independent_metric_saved))
                        Text(stringResource(R.string.independent_metric_saved_value,
                            requireNotNull(uiState.metricSavedValue).toString(), uiState.metricSavedUnit.orEmpty()),
                            modifier = Modifier.onGloballyPositioned { viewModel.deliveredIndependentResult(uiState) })
                    }
                    if (uiState.metricEntryEnded) Text(stringResource(R.string.independent_metric_ended),
                        modifier = Modifier.onGloballyPositioned { viewModel.deliveredIndependentEnd(uiState) })
                    if (uiState.metricSaveUnknown) Text(stringResource(R.string.independent_metric_unknown))
                    if (uiState.metricSaveUnknown && uiState.metricSaveReference != null) {
                        TextButton(enabled = !uiState.isRecording && !uiState.isMutating,
                            onClick = { viewModel.endIndependentValue(uiState) }) {
                            Text(stringResource(R.string.independent_metric_check_end))
                        }
                    }
                    if ((uiState.metricSaveUnknown && uiState.metricSaveReference != null) || uiState.metricSavePendingDelivery) {
                        TextButton(enabled = !uiState.isRecording, onClick = { viewModel.continueIndependentValue(uiState, confirmForVisit()) }) {
                            Text(stringResource(R.string.action_continue))
                        }
                    }
                    // Keep the original control in place while accepting/saving one command.
                    Button(
                        enabled = !uiState.isRecording && !uiState.isMutating && !uiState.metricSaveUnknown,
                        onClick = { viewModel.toggleValueInput(uiState) },
                        modifier = Modifier.fillMaxWidth().height(56.dp),
                        shape = MaterialTheme.shapes.large
                    ) {
                        Text(
                            text = stringResource(R.string.metric_record_value),
                            style = MaterialTheme.typography.titleMedium
                        )
                    }

                    Spacer(modifier = Modifier.height(32.dp))

                    // Trend Chart Section (D-01)
                    Spacer(modifier = Modifier.height(24.dp))
                    Text(
                        text = stringResource(R.string.metric_trend_section),
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    TrendChart(
                        metric = metric,
                        logs = uiState.trendLogs ?: uiState.logs,
                        modifier = Modifier.fillMaxWidth(),
                        onAggregationTypeChange = { aggregationType ->
                            viewModel.updateAggregationType(aggregationType.value, uiState)
                        }
                    )

                    // History Section
                    Spacer(modifier = Modifier.height(24.dp))
                    Text(
                        text = stringResource(R.string.metric_history_section),
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Spacer(modifier = Modifier.height(8.dp))

                    if (uiState.logs.isEmpty()) {
                        Text(
                            text = stringResource(R.string.metric_no_records_yet),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    } else {
                        uiState.logs.take(10).forEach { log ->
                            Card(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(vertical = 4.dp),
                                colors = CardDefaults.cardColors(
                                    containerColor = MaterialTheme.colorScheme.surfaceVariant
                                ),
                                shape = MaterialTheme.shapes.small
                            ) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(12.dp),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Column {
                                        Text(
                                            text = "${formatMetricValue(log.value, metric.decimalPlaces)} ${log.unit}",
                                            style = MaterialTheme.typography.bodyLarge
                                        )
                                        if (log.note.isNotBlank()) {
                                            Text(
                                                text = log.note,
                                                style = MaterialTheme.typography.bodySmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant
                                            )
                                        }
                                    }
                                    Text(
                                        text = formatDateTime(log.date),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            }
                        }

                        if ((uiState.totalLogCount ?: uiState.logs.size.toLong()) > 10) {
                            Spacer(modifier = Modifier.height(8.dp))
                            Text(
                                text = stringResource(R.string.metric_more_records, (uiState.totalLogCount ?: uiState.logs.size.toLong()) - 10),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }

                    // Linked Habits Section
                    Spacer(modifier = Modifier.height(24.dp))
                    Text(
                        text = stringResource(R.string.metric_linked_habits_section),
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Spacer(modifier = Modifier.height(8.dp))

                    if (uiState.links.isEmpty()) {
                        Text(
                            text = stringResource(R.string.metric_no_linked_habits),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    } else {
                        uiState.links.forEach { linkWithHabit ->
                            Card(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(vertical = 4.dp),
                                colors = CardDefaults.cardColors(
                                    containerColor = MaterialTheme.colorScheme.surfaceVariant
                                ),
                                shape = MaterialTheme.shapes.small
                            ) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(12.dp),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(
                                        text = linkWithHabit.habitName,
                                        style = MaterialTheme.typography.bodyLarge
                                    )
                                    IconButton(onClick = { viewModel.showUnlinkConfirm(linkWithHabit.link.id, uiState) }) {
                                        Icon(
                                            imageVector = Icons.Default.LinkOff,
                                            contentDescription = stringResource(R.string.metric_unlink),
                                            tint = MaterialTheme.colorScheme.error
                                        )
                                    }
                                }
                            }
                        }
                    }

                    // Link Habit Button
                    Spacer(modifier = Modifier.height(8.dp))
                    OutlinedButton(
                        onClick = { viewModel.showLinkHabitDialog(uiState) },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Icon(
                            imageVector = Icons.Default.Link,
                            contentDescription = null
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(text = stringResource(R.string.metric_link_habit))
                    }

                    // Delete Section
                    Spacer(modifier = Modifier.height(24.dp))
                    OutlinedButton(
                        onClick = { viewModel.toggleDeleteConfirm(uiState) },
                        colors = ButtonDefaults.outlinedButtonColors(
                            contentColor = MaterialTheme.colorScheme.error
                        ),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Icon(
                            imageVector = Icons.Default.Delete,
                            contentDescription = null
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(text = stringResource(R.string.metric_delete_metric))
                    }

                    // Error message display
                    uiState.errorMessage?.let { error ->
                        Spacer(modifier = Modifier.height(16.dp))
                        Text(
                            text = error,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error
                        )
                    }
                    } // closes metric?.let block
                }
            }
        }

        // Value Input Dialog
        if (uiState.showValueInput) {
            uiState.metric?.let { metric ->
                MetricValueInput(
                    busy = uiState.isRecording,
                    metricName = metric.name,
                    unit = metric.unit,
                    decimalPlaces = metric.decimalPlaces,
                    currentValue = uiState.latestValue,
                    currentValueUnit = uiState.latestUnit.orEmpty(),
                    targetValue = metric.targetValue,
                    targetDirection = metric.targetDirection,
                    targetValueUpper = metric.targetValueUpper,
                    onConfirm = { value, note ->
                        viewModel.recordValue(value, note, uiState, confirmForVisit())
                    },
                    onDismiss = { viewModel.toggleValueInput(uiState) }
                )
            }
        }

        // Delete Confirmation Dialog
        if (uiState.showDeleteConfirm) {
            uiState.metric?.let { metric ->
                AlertDialog(
                    onDismissRequest = { viewModel.toggleDeleteConfirm(uiState) },
                    title = { Text(text = stringResource(R.string.metric_delete_confirm_title)) },
                    text = {
                        Text(
                            text = stringResource(R.string.metric_delete_confirm_message, metric.name)
                        )
                    },
                    confirmButton = {
                        Button(
                            enabled = !uiState.isMutating,
                            onClick = { viewModel.deleteMetric(uiState) },
                            colors = ButtonDefaults.buttonColors(
                                containerColor = MaterialTheme.colorScheme.error
                            )
                        ) {
                            Text(text = stringResource(R.string.action_delete))
                        }
                    },
                    dismissButton = {
                        TextButton(enabled = !uiState.isMutating, onClick = { viewModel.toggleDeleteConfirm(uiState) }) {
                            Text(text = stringResource(R.string.action_cancel))
                        }
                    }
                )
            }
        }

        // Unlink Confirmation Dialog
        uiState.showUnlinkConfirm?.let { linkId ->
            val linkWithHabit = uiState.links.find { it.link.id == linkId }
            if (linkWithHabit != null) {
                AlertDialog(
                    onDismissRequest = { viewModel.dismissUnlinkConfirm(uiState) },
                    title = { Text(text = stringResource(R.string.metric_unlink_confirm_title)) },
                    text = {
                        Text(
                            text = stringResource(
                                R.string.metric_unlink_confirm_message,
                                uiState.metric?.name ?: stringResource(R.string.metric_not_found),
                                linkWithHabit.habitName
                            )
                        )
                    },
                    confirmButton = {
                        Button(enabled = !uiState.isMutating, onClick = { viewModel.unlinkHabit(uiState) }) {
                            Text(text = stringResource(R.string.metric_unlink))
                        }
                    },
                    dismissButton = {
                        TextButton(enabled = !uiState.isMutating, onClick = { viewModel.dismissUnlinkConfirm(uiState) }) {
                            Text(text = stringResource(R.string.action_cancel))
                        }
                    }
                )
            }
        }

        // Link Habit Dialog
        if (uiState.showLinkHabit) {
            AlertDialog(
                onDismissRequest = { viewModel.dismissLinkHabitDialog(uiState) },
                title = { Text(text = stringResource(R.string.metric_link_habits_title)) },
                text = {
                    Column {
                        if (uiState.availableHabits.isEmpty()) {
                            Text(
                                text = stringResource(R.string.metric_no_habits_to_link),
                                style = MaterialTheme.typography.bodyMedium
                            )
                        } else {
                            Text(
                                text = stringResource(R.string.metric_select_habits_to_link),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Spacer(modifier = Modifier.height(12.dp))
                            LazyColumn(
                                modifier = Modifier.heightIn(max = 300.dp)
                            ) {
                                items(uiState.availableHabits.size) { index ->
                                    val habit = uiState.availableHabits[index]
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .clickable(enabled = !habit.isAlreadyLinked) {
                                                viewModel.toggleHabitSelection(habit.id, uiState)
                                            }
                                            .padding(vertical = 8.dp),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Checkbox(
                                            checked = habit.id in uiState.selectedHabitIds || habit.isAlreadyLinked,
                                            onCheckedChange = if (!habit.isAlreadyLinked) {
                                                { viewModel.toggleHabitSelection(habit.id, uiState) }
                                            } else null,
                                            enabled = !habit.isAlreadyLinked
                                        )
                                        Spacer(modifier = Modifier.width(8.dp))
                                        Column {
                                            Text(
                                                text = habit.name,
                                                style = MaterialTheme.typography.bodyLarge,
                                                color = if (habit.isAlreadyLinked) {
                                                    MaterialTheme.colorScheme.onSurfaceVariant
                                                } else {
                                                    MaterialTheme.colorScheme.onSurface
                                                }
                                            )
                                            if (habit.isAlreadyLinked) {
                                                Text(
                                                    text = stringResource(R.string.metric_already_linked),
                                                    style = MaterialTheme.typography.bodySmall,
                                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                },
                confirmButton = {
                    Button(
                        onClick = { viewModel.linkSelectedHabits(uiState) },
                        enabled = uiState.selectedHabitIds.isNotEmpty() && !uiState.isMutating
                    ) {
                        Text(text = stringResource(R.string.metric_link_habit))
                    }
                },
                dismissButton = {
                    TextButton(enabled = !uiState.isMutating, onClick = { viewModel.dismissLinkHabitDialog(uiState) }) {
                        Text(text = stringResource(R.string.action_cancel))
                    }
                }
            )
        }
    }
}


@Composable
private fun RecordedMetricConfirmation(visit: CompanionVisit, confirmation: CompanionAttempt) {
    var readable by remember { mutableStateOf(false) }
    Text(stringResource(R.string.companion_metric_recorded), Modifier
        .semantics { liveRegion = LiveRegionMode.Polite }
        .onGloballyPositioned { layout ->
            val visible = layout.boundsInWindow()
            readable = !visible.isEmpty && visible.width >= layout.size.width - 1f &&
                visible.height >= layout.size.height - 1f
        })
    val accessibility = LocalAccessibilityManager.current
    if (readable) LaunchedEffect(confirmation) {
        kotlinx.coroutines.delay(accessibility?.calculateRecommendedTimeoutMillis(1800L, containsText = true) ?: 1800L)
        visit.dismiss(confirmation)
    }
}

/**
 * Formats a metric value according to its decimal places setting.
 */
private fun formatMetricValue(value: Double, decimalPlaces: Int): String {
    return if (decimalPlaces == 0) {
        value.toLong().toString()
    } else {
        String.format(Locale.getDefault(), "%.${decimalPlaces}f", value)
    }
}

/**
 * Formats a timestamp to a human-readable date/time string.
 * Format: "Mar 23, 2026 10:30 AM"
 * Uses device's local timezone explicitly for consistent display.
 */
private fun formatDateTime(timestamp: Long): String {
    val sdf = SimpleDateFormat("MMM dd, yyyy hh:mm a", Locale.getDefault())
    sdf.timeZone = TimeZone.getDefault() // Explicitly use device timezone
    return sdf.format(Date(timestamp))
}
