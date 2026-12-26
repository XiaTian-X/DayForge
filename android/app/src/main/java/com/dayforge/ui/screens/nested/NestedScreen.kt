package com.dayforge.ui.screens.nested

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import com.dayforge.ui.companion.companionBounds
import com.dayforge.ui.companion.companionReceiptCover
import com.dayforge.ui.companion.timerSelection
import com.dayforge.ui.companion.growthCard
import com.dayforge.ui.companion.GrowthCapture
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.staggeredgrid.LazyVerticalStaggeredGrid
import androidx.compose.foundation.lazy.staggeredgrid.StaggeredGridCells
import androidx.compose.foundation.lazy.staggeredgrid.items
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.items as gridItems
import androidx.compose.material3.windowsizeclass.WindowSizeClass
import androidx.compose.material3.windowsizeclass.WindowHeightSizeClass
import androidx.compose.material3.windowsizeclass.WindowWidthSizeClass
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.core.net.toUri
import androidx.hilt.navigation.compose.hiltViewModel
import com.dayforge.R
import com.dayforge.domain.model.CardColorStyle
import com.dayforge.ui.components.EmptyListMessage
import com.dayforge.ui.components.GoalCompletionDialog
import com.dayforge.ui.components.ParentHabitCard
import com.dayforge.ui.components.PostCheckInDialog
import com.dayforge.domain.service.isLegacyTemporaryTask
import com.dayforge.ui.companion.CompanionActivity
import com.dayforge.ui.companion.CompanionIntent
import com.dayforge.ui.TimerLaunchInput
import com.dayforge.ui.progressReadSource
import com.dayforge.ui.renderedSelection
import com.dayforge.data.local.DatabaseObjectSelection
import kotlinx.coroutines.launch

/**
 * NestedScreen displays habits in hierarchical tree structure.
 *
 * Per NEST-02: Tree display of parent-child hierarchy.
 * Per NEST-03: Expand/collapse functionality.
 * Per NEST-04: Check-in operations for child habits.
 * Per NEST-05: Aggregated completion progress displayed on parent cards.
 *
 * @param viewModel The NestedViewModel for data and operations
 * @param onHabitClick Callback when a child habit card is clicked (for detail screen)
 * @param onEditHabitClick Callback when edit is requested from menu (for edit screen)
 * @param onEditGoalClick Callback when a goal (parent habit) is clicked for detail view
 * @param onMetricClick Callback when a metric is clicked
 * @param modifier Modifier for custom styling
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun NestedScreen(
    viewModel: NestedViewModel = hiltViewModel(),
    windowSizeClass: WindowSizeClass,
    onHabitClick: (Long) -> Unit,
    onEditHabitClick: (Long) -> Unit = {},
    onEditGoalClick: (Long) -> Unit = {},
    onCreateGoalClick: () -> Unit = {},
    onMetricClick: (Long) -> Unit = {},
    modifier: Modifier = Modifier,
    onHabitSelection: ((DatabaseObjectSelection) -> Unit)? = null,
    onEditHabitSelection: ((DatabaseObjectSelection) -> Unit)? = null,
    onMetricSelection: ((DatabaseObjectSelection) -> Unit)? = null,
    onEditGoalSelection: ((DatabaseObjectSelection) -> Unit)? = null
) {
    val topLevelHabitsWithChildren by viewModel.topLevelHabitsWithChildren.collectAsStateWithLifecycle()
    val busyHabitIds by viewModel.busyHabitIds.collectAsStateWithLifecycle()
    val countButtonFrame by viewModel.countButtonFrame.collectAsStateWithLifecycle()
    val fixedCountButtons by viewModel.fixedCountButtonModels.collectAsStateWithLifecycle()
    val countButtons = if (viewModel.fixedGraphConstruction) fixedCountButtons else countButtonFrame?.value.orEmpty()
    val isInitialized by viewModel.isInitialized.collectAsStateWithLifecycle()
    val readError by viewModel.readError.collectAsStateWithLifecycle()
    val fixedActiveTimer by viewModel.activeTimerState.collectAsStateWithLifecycle()
    val activeTimerFrameValue by viewModel.activeTimerFrame.collectAsStateWithLifecycle()
    val renderedActiveTimerFrame = activeTimerFrameValue
    val activeTimer = if (viewModel.fixedGraphConstruction) fixedActiveTimer else renderedActiveTimerFrame?.value
    val pendingMetricHabits by viewModel.pendingMetricHabits.collectAsStateWithLifecycle()
    val fixedLinkedMetricsByHabit by viewModel.linkedMetricsByHabit.collectAsStateWithLifecycle()
    val linkedMetricFrameValue by viewModel.linkedMetricFrame.collectAsStateWithLifecycle()
    val renderedLinkedMetricFrame = linkedMetricFrameValue
    val linkedMetricsByHabit = if (viewModel.fixedGraphConstruction) fixedLinkedMetricsByHabit else renderedLinkedMetricFrame?.value ?: emptyMap()
    val fixedPostCheckInState by viewModel.postCheckInState.collectAsStateWithLifecycle()
    val postCheckInFrameValue by viewModel.postCheckInFrame.collectAsStateWithLifecycle()
    val renderedPostCheckInFrame = postCheckInFrameValue
    val postCheckInState = if (viewModel.fixedGraphConstruction) fixedPostCheckInState else renderedPostCheckInFrame?.value
    val expandedParentUuids by viewModel.expandedParentUuids.collectAsStateWithLifecycle()
    // Card color style for reactive card rendering (CARD-09)
    val cardColorStyle = com.dayforge.ui.theme.LocalDeviceCardStyle.current
    val goalDialogFrameValue by viewModel.goalDialogFrame.collectAsStateWithLifecycle()
    val renderedGoalDialogFrame = goalDialogFrameValue
    val fixedGoalState by viewModel.fixedGoalState.collectAsStateWithLifecycle()
    val goalState = if (viewModel.fixedGraphConstruction) fixedGoalState else renderedGoalDialogFrame?.value
    val fixedInvitations by viewModel.fixedInvitations.collectAsStateWithLifecycle()
    val invitationFrame by viewModel.invitationFrames.collectAsStateWithLifecycle()
    val timerFollowUps by viewModel.timerFollowUps.collectAsStateWithLifecycle()
    val metricInvitations = if (viewModel.fixedGraphConstruction) fixedInvitations else invitationFrame?.value.orEmpty()
    val routing = com.dayforge.ui.companion.currentMetricRouting()
    val feedbackPage = com.dayforge.ui.companion.currentCompletionFeedbackPage()
    SideEffect {
        viewModel.companionMetricRouting = routing
        viewModel.completionFeedbackPage = feedbackPage
    }

    val reactivationDialogFrameValue by viewModel.reactivationDialogFrame.collectAsStateWithLifecycle()
    val renderedReactivationDialogFrame = reactivationDialogFrameValue
    val deletionDialogFrameValue by viewModel.deletionDialogFrame.collectAsStateWithLifecycle()
    val renderedDeletionDialogFrame = deletionDialogFrameValue
    val fixedShowGoalDialog by viewModel.showGoalDialog.collectAsStateWithLifecycle()
    val showGoalDialog = if (viewModel.fixedGraphConstruction) fixedShowGoalDialog else renderedGoalDialogFrame?.value?.show ?: false
    val fixedGoalHabitId by viewModel.goalHabitId.collectAsStateWithLifecycle()
    val goalHabitId = if (viewModel.fixedGraphConstruction) fixedGoalHabitId else renderedGoalDialogFrame?.value?.habitId
    val fixedGoalProgress by viewModel.goalProgress.collectAsStateWithLifecycle()
    val goalProgress = if (viewModel.fixedGraphConstruction) fixedGoalProgress else renderedGoalDialogFrame?.value?.progress ?: 0
    val fixedGoalTarget by viewModel.goalTarget.collectAsStateWithLifecycle()
    val goalTarget = if (viewModel.fixedGraphConstruction) fixedGoalTarget else renderedGoalDialogFrame?.value?.target ?: 0
    // Reactivation dialog states
    val fixedShowReactivationDialog by viewModel.showReactivationDialog.collectAsStateWithLifecycle()
    val showReactivationDialog = if (viewModel.fixedGraphConstruction) fixedShowReactivationDialog else renderedReactivationDialogFrame?.value?.show ?: false
    val fixedReactivationHabitId by viewModel.reactivationHabitId.collectAsStateWithLifecycle()
    val reactivationHabitId = if (viewModel.fixedGraphConstruction) fixedReactivationHabitId else renderedReactivationDialogFrame?.value?.habitId
    val fixedReactivationHabitName by viewModel.reactivationHabitName.collectAsStateWithLifecycle()
    val reactivationHabitName = if (viewModel.fixedGraphConstruction) fixedReactivationHabitName else renderedReactivationDialogFrame?.value?.habitName ?: ""
    val fixedReactivationPreservesHistory by viewModel.reactivationPreservesHistory.collectAsStateWithLifecycle()
    val reactivationPreservesHistory = if (viewModel.fixedGraphConstruction) fixedReactivationPreservesHistory else renderedReactivationDialogFrame?.value?.preservesHistory ?: false
    // Children deletion dialog state
    val fixedShowChildrenDialog by viewModel.showChildrenDialog.collectAsStateWithLifecycle()
    val showChildrenDialog = if (viewModel.fixedGraphConstruction) fixedShowChildrenDialog else renderedDeletionDialogFrame?.value
    val scope = rememberCoroutineScope()
    val context = LocalContext.current

    val renderedTree = topLevelHabitsWithChildren
    fun habitSelection(id: Long): DatabaseObjectSelection? =
        renderedTree.firstOrNull { it.habit.id == id }?.renderedSelection()
            ?: renderedTree.asSequence().flatMap { it.children.asSequence() }.firstOrNull { it.habit.id == id }?.renderedSelection()
    val visit = com.dayforge.ui.companion.currentCompanionVisit()
    val timerRounds = remember(visit, renderedTree) {
        buildMap {
            if (visit != null) for (parent in renderedTree) for (row in parent.children) {
                val head = row.timerAuthority?.challengeHead ?: continue
                if (head.activityUuid == row.habit.uuid && row.sourceEpoch?.isCurrentInMemory() == true)
                    put(row.habit.id, head)
            }
        }
    }
    LaunchedEffect(visit, renderedTree) { visit?.discardExpiredChecks() }
    com.dayforge.ui.companion.ObserveCompanionProgressRead(visit, renderedTree) { rows, observed ->
        rows.asSequence().flatMap { it.children.asSequence() }.filter { it.progressReadGeneration != 0L }.forEach {
            observed(it.progressReadGeneration, it.renderedSelection())
        }
    }
    val growthDisplay = com.dayforge.ui.companion.LocalInquiryCast.current
    val showGrowth = visit != null && growthDisplay?.actor != null && growthDisplay.knownCast &&
        !growthDisplay.loadingAppearance && !growthDisplay.appearanceUnavailable && growthDisplay.live()
    fun growthFor(source: DatabaseObjectSelection): GrowthCapture? {
        if (!showGrowth) return null
        fun find(tree: List<ParentHabitWithChildren>) = tree.firstNotNullOfOrNull { parent ->
            parent.children.firstOrNull { it.habit.id == source.id && it.habit.uuid == source.uuid }?.growthCard(parent)
        }
        val original = find(renderedTree)?.takeIf { it.valid() } ?: return null
        return GrowthCapture(original) { find(viewModel.topLevelHabitsWithChildren.value) }
    }
    val timerSelection = renderedActiveTimerFrame?.timerSelection()
    com.dayforge.ui.companion.ObserveTimerCompanion(visit, activeTimer, timerSelection,
        timerSelection?.let { source ->
            renderedTree.asSequence().flatMap { it.children.asSequence() }
                .firstOrNull { it.habit.id == source.id && it.habit.uuid == source.uuid }?.habit?.name
        },
        viewModel.timerTerminals, renderedActiveTimerFrame?.publication, timerSelection?.let(::growthFor),
        rounds = timerRounds, remoteEnd = viewModel::observeRemoteTimerEnd) {
        if (timerSelection != null) com.dayforge.ui.navigateRenderedDatabaseInput(context, viewModel.fixedGraphConstruction,
            timerSelection.id, timerSelection, onHabitClick, onHabitSelection)
    }
    val inputVisit = com.dayforge.ui.companion.currentCompanionInput()
    fun feedback(id: Long, kind: CompanionActivity, intent: CompanionIntent): com.dayforge.ui.companion.CompanionAttempt? {
        val selection = habitSelection(id) ?: return null
        val rendered = renderedTree.asSequence().flatMap { it.children.asSequence() }.firstOrNull { it.habit.uuid == selection.uuid } ?: return null
        val row = rendered.habit
        if (row.completionPolicy == "one_and_done" || row.isLegacyTemporaryTask() || row.habitType == com.dayforge.data.model.HabitType.GOAL) return null
        return inputVisit?.request(selection, row.name, kind, (rendered.countActionIdentity?.roundHead ?: rendered.checkActionIdentity?.roundHead)?.roundUuid,
            refresh = { viewModel.retryProgress(rendered.progressReadSource()) }, intent = intent) {
            com.dayforge.ui.navigateRenderedDatabaseInput(context, viewModel.fixedGraphConstruction, id,
                selection, onHabitClick, onHabitSelection)
        }?.also { input ->
            input.watchGrowth(growthFor(selection))
            input.latestCompletion = {
                viewModel.topLevelHabitsWithChildren.value.asSequence().flatMap { it.children.asSequence() }
                    .firstOrNull { it.habit.id == id && it.habit.uuid == selection.uuid }?.lastCompletionId
            }
        }
    }
    fun navigateHabit(id: Long, edit: Boolean = false, goal: Boolean = false) = com.dayforge.ui.navigateRenderedDatabaseInput(
        context, viewModel.fixedGraphConstruction, id, habitSelection(id),
        if (goal) onEditGoalClick else if (edit) onEditHabitClick else onHabitClick,
        if (goal) onEditGoalSelection else if (edit) onEditHabitSelection else onHabitSelection)


    fun metricSelection(id: Long): DatabaseObjectSelection? {
        val frame = renderedLinkedMetricFrame ?: return null
        val metric = frame.value.values.asSequence().flatMap { it.asSequence() }.firstOrNull { it.metricId == id } ?: return null
        val uuid = metric.metricUuid ?: return null
        return DatabaseObjectSelection.metric(id, uuid, frame.publication)
    }
    fun navigateMetric(id: Long) = com.dayforge.ui.navigateRenderedDatabaseInput(context,
        viewModel.fixedGraphConstruction, id, metricSelection(id), onMetricClick, onMetricSelection)

    // Battery guidance and confirmation dialog states
    var showBatteryGuidanceDialog by remember { mutableStateOf(false) }
    var showTimerConfirmation by remember { mutableStateOf(false) }
    var pendingTimer by remember { mutableStateOf<TimerLaunchInput?>(null) }
    var permissionTimer by remember { mutableStateOf<TimerLaunchInput?>(null) }
    val renderedPendingTimer = pendingTimer
    fun timerInput(habitId: Long, target: Int) = TimerLaunchInput(habitId, target, habitSelection(habitId), renderedActiveTimerFrame)
    fun rejectTimerInput() { Toast.makeText(context, R.string.database_view_expired, Toast.LENGTH_LONG).show() }
    fun acceptPendingTimer(): TimerLaunchInput? {
        val original = renderedPendingTimer
        if (original == null || pendingTimer !== original || !original.isCurrentFor(viewModel.fixedGraphConstruction)) {
            rejectTimerInput(); return null
        }
        pendingTimer = null
        return original
    }

    // Notification permission launcher (Android 13+)
    val notificationPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { isGranted ->
        if (!isGranted) {
            Toast.makeText(context, context.getString(R.string.toast_notification_permission_denied), Toast.LENGTH_SHORT).show()
        }
        val original = permissionTimer
        permissionTimer = null
        if (original != null) {
            if (original.isCurrentFor(viewModel.fixedGraphConstruction))
                viewModel.startTimer(original.habitId, original.targetMinutes, original.selection)
            else rejectTimerInput()
        }
    }

    // Helper function to check and request notification permission
    fun checkNotificationPermissionAndStartTimer(original: TimerLaunchInput) {
        if (!original.isCurrentFor(viewModel.fixedGraphConstruction)) { rejectTimerInput(); return }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            // A second click is not allowed to replace the original in-flight permission input.
            if (permissionTimer != null) { rejectTimerInput(); return }
            permissionTimer = original
            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else viewModel.startTimer(original.habitId, original.targetMinutes, original.selection)
    }
    fun continuePendingTimer() {
        val original = acceptPendingTimer() ?: return
        checkNotificationPermissionAndStartTimer(original)
    }
    LaunchedEffect(renderedTree, pendingTimer) {
        val original = pendingTimer
        if (original != null && !original.isCurrentFor(viewModel.fixedGraphConstruction) && pendingTimer === original) {
            pendingTimer = null; showTimerConfirmation = false; showBatteryGuidanceDialog = false
        }
    }

    // Helper function to handle timer start with all checks
    fun handleTimerStart(habitId: Long, targetMinutes: Int) {
        val currentTimer = activeTimer

        // Check if there's an active timer for a different habit
        if (currentTimer != null && currentTimer.habitId != habitId) {
            // Show confirmation dialog
            pendingTimer = timerInput(habitId, targetMinutes)
            showTimerConfirmation = true
        } else if (currentTimer?.habitId == habitId) {
            // Timer already running for this habit, ignore
        } else {
            // No active timer, check battery guidance
            scope.launch {
                if (viewModel.shouldShowBatteryGuidance()) {
                    pendingTimer = timerInput(habitId, targetMinutes)
                    showBatteryGuidanceDialog = true
                } else {
                    checkNotificationPermissionAndStartTimer(timerInput(habitId, targetMinutes))
                }
            }
        }
    }

    // Preserve access to the right edge of a child card even in a short split pane.
    val compactHeight = windowSizeClass.heightSizeClass == WindowHeightSizeClass.Compact
    CompositionLocalProvider(com.dayforge.ui.LocalInFlightHabitIds provides busyHabitIds,
        com.dayforge.ui.LocalCountButtonModels provides countButtons) {
    Scaffold(
        topBar = { com.dayforge.ui.companion.CompanionReceiptTopBar {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                com.dayforge.ui.companion.CompanionInProgressButton(reserveHeight = true)
                Row(Modifier.weight(1f, fill = false).horizontalScroll(rememberScrollState())) {
                    com.dayforge.ui.companion.CompanionProblems()
                    if (metricInvitations.isNotEmpty() || timerFollowUps.isNotEmpty()) com.dayforge.ui.components.MetricInvitationMenu(metricInvitations, viewModel::openInvitation, timerFollowUps,
                            viewModel::openTimerFollowUp) { selection ->
                            com.dayforge.ui.navigateRenderedDatabaseInput(context, viewModel.fixedGraphConstruction,
                                selection.id, selection, onHabitClick, onHabitSelection)
                        }
                    if (compactHeight) {
                        IconButton(onClick = onCreateGoalClick, modifier = Modifier.companionBounds()) {
                            Icon(Icons.Default.Add, contentDescription = stringResource(R.string.fab_create_goal_content_description))
                        }
                    }
                }
            }
        } },
        floatingActionButton = {
            if (!compactHeight) FloatingActionButton(
                onClick = onCreateGoalClick,
                modifier = Modifier.companionBounds().companionReceiptCover(),
                containerColor = MaterialTheme.colorScheme.primary
            ) {
                Icon(Icons.Default.Add, contentDescription = stringResource(R.string.fab_create_goal_content_description))
            }
        }
    ) { padding ->
        // Show loading indicator while data is being loaded
        if (!isInitialized) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(padding),
                contentAlignment = Alignment.Center
            ) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(16.dp)
                ) {
                    CircularProgressIndicator()
                    Text(
                        text = stringResource(R.string.common_loading),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        } else if (readError) {
            com.dayforge.ui.components.DataReadFailure(viewModel::retryRead,
                Modifier.fillMaxSize().padding(padding))
        } else if (renderedTree.isEmpty()) {
            EmptyListMessage(
                R.string.nested_no_goal_title, R.string.nested_goal_hint,
                compactHeight, modifier.padding(padding)
            )
        } else {
            // Check if window is larger than phone (>=600dp) for adaptive layout
            val isExpandedWindow = windowSizeClass.widthSizeClass > WindowWidthSizeClass.Compact

            // Phase 92: Staggered Grid (瀑布流) for tablets (>=600dp), LazyColumn for phones (<600dp)
            if (isExpandedWindow) {
                // Tablet: Staggered Grid (瀑布流) - each item has independent height
                // Perfect solution: expanded item doesn't push other columns down
                LazyVerticalStaggeredGrid(
                    columns = StaggeredGridCells.Fixed(2),  // 2列瀑布流
                    modifier = modifier
                        .fillMaxSize()
                        .padding(padding),
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalItemSpacing = 8.dp  // 瀑布流垂直间距
                ) {
                    items(
                        items = renderedTree,
                        key = { it.habit.uuid }
                    ) { parentWithChildren ->
                        val isExpanded = expandedParentUuids.contains(parentWithChildren.habit.uuid)

                        // Use ParentHabitCard directly (staggered grid supports dynamic height)
                        ParentHabitCard(
                            sourceEpoch = parentWithChildren.sourceEpoch,
                            todayGrowth = parentWithChildren.todayGrowth,
                            parentHabit = parentWithChildren.habit,
                            cardColorStyle = cardColorStyle,
                            children = parentWithChildren.children,
                            completedChildren = parentWithChildren.completedChildren,
                            totalChildren = parentWithChildren.totalChildren,
                            totalChildrenIncludingNonCheckInDays = parentWithChildren.totalChildrenIncludingNonCheckInDays,
                            isCheckInAllowed = parentWithChildren.isCheckInAllowed,
                            nextCheckInDate = parentWithChildren.nextCheckInDate,
                            dayProgress = parentWithChildren.dayProgress,
                            isExpanded = isExpanded,  // Use existing expanded state
                            onClick = { navigateHabit(parentWithChildren.habit.id, goal = true) },
                            onExpandToggle = {
                                viewModel.toggleParentExpand(parentWithChildren.habit.uuid, parentWithChildren.renderedSelection())  // Use existing viewModel
                            },
                            onChildCheckIn = { habitId, value ->
                                parentWithChildren.children.firstOrNull { it.habit.id == habitId }?.let { child ->
                                    viewModel.logCompletion(habitId, value, child.renderedSelection(),
                                        feedback(habitId, CompanionActivity.CHECK, CompanionIntent.ADD), child)
                                }
                            },
                            onChildUndo = { habitId ->
                                val child = parentWithChildren.children.find { it.habit.id == habitId }
                                if (child != null && child.lastCompletionId != null) {
                                    viewModel.undoCompletion(child.lastCompletionId, selection = child.renderedSelection(),
                                        feedback = feedback(habitId, CompanionActivity.CHECK, CompanionIntent.REMOVE), displayed = child)
                                }
                            },
                            onChildIncrement = { habitId ->
                                viewModel.incrementCount(habitId, selection = habitSelection(habitId), feedback = feedback(habitId, CompanionActivity.COUNT, CompanionIntent.ADD))
                            },
                            onChildDecrement = { habitId ->
                                val child = parentWithChildren.children.find { it.habit.id == habitId }
                                if (child != null && child.displayIsCountdown) {
                                    viewModel.incrementCount(habitId, selection = habitSelection(habitId), feedback = feedback(habitId, CompanionActivity.COUNT, CompanionIntent.ADD))
                                } else {
                                    viewModel.decrementCount(habitId, selection = habitSelection(habitId), feedback = feedback(habitId, CompanionActivity.COUNT, CompanionIntent.REMOVE))
                                }
                            },
                            onChildTimerStart = { habitId, targetMinutes ->
                                handleTimerStart(habitId, targetMinutes)
                            },
                            onChildTimerPause = { viewModel.pauseTimer(renderedActiveTimerFrame) },
                            onChildTimerResume = { viewModel.resumeTimer(renderedActiveTimerFrame) },
                            onChildTimerStop = { viewModel.stopTimer(renderedActiveTimerFrame) },
                            activeTimer = activeTimer,
                            pendingMetricHabits = pendingMetricHabits,
                            linkedMetricsByHabit = linkedMetricsByHabit,
                            onMetricClick = { metricId -> navigateMetric(metricId) },
                            onRecordMetrics = { habitId ->
                                scope.launch {
                                    val habit = parentWithChildren.children.find { it.habit.id == habitId }?.habit
                                    if (habit != null) {
                                        viewModel.checkAndShowPostCheckInDialog(habitId, habit.name, habitSelection(habitId))
                                    }
                                }
                            },
                            onChildReactivation = { habitId ->
                                viewModel.showReactivationDialog(habitId, selection = habitSelection(habitId))
                            },
                            onChildClick = { habitId -> navigateHabit(habitId) },
                            onChildEdit = { habitId -> navigateHabit(habitId, edit = true) },
                            onChildDelete = { habitId ->
                                val child = parentWithChildren.children.find { it.habit.id == habitId }
                                if (child != null) {
                                    viewModel.deleteHabit(child.habit, selection = child.renderedSelection())
                                }
                            },
                            modifier = Modifier.width(420.dp) // Fixed width per cell (increased for better display)
                        )
                    }
                }
            } else {
                // Phone: LazyColumn with expand/collapse functionality
                LazyColumn(
                    modifier = modifier.padding(padding),
                    contentPadding = PaddingValues(vertical = 8.dp)
                ) {
                    items(
                        items = renderedTree,
                        key = { it.habit.uuid }
                    ) { parentWithChildren ->
                        val isExpanded = expandedParentUuids.contains(parentWithChildren.habit.uuid)

                        ParentHabitCard(
                            sourceEpoch = parentWithChildren.sourceEpoch,
                            todayGrowth = parentWithChildren.todayGrowth,
                            parentHabit = parentWithChildren.habit,
                            cardColorStyle = cardColorStyle,
                            children = parentWithChildren.children,
                            completedChildren = parentWithChildren.completedChildren,
                            totalChildren = parentWithChildren.totalChildren,
                            totalChildrenIncludingNonCheckInDays = parentWithChildren.totalChildrenIncludingNonCheckInDays,
                            isCheckInAllowed = parentWithChildren.isCheckInAllowed,
                            nextCheckInDate = parentWithChildren.nextCheckInDate,
                            dayProgress = parentWithChildren.dayProgress,
                            isExpanded = isExpanded,
                            onClick = { navigateHabit(parentWithChildren.habit.id, goal = true) },
                            onExpandToggle = {
                                viewModel.toggleParentExpand(parentWithChildren.habit.uuid, parentWithChildren.renderedSelection())
                            },
                            onChildCheckIn = { habitId, value ->
                                parentWithChildren.children.firstOrNull { it.habit.id == habitId }?.let { child ->
                                    viewModel.logCompletion(habitId, value, child.renderedSelection(),
                                        feedback(habitId, CompanionActivity.CHECK, CompanionIntent.ADD), child)
                                }
                            },
                            onChildUndo = { habitId ->
                                val child = parentWithChildren.children.find { it.habit.id == habitId }
                                if (child != null && child.lastCompletionId != null) {
                                    viewModel.undoCompletion(child.lastCompletionId, selection = child.renderedSelection(),
                                        feedback = feedback(habitId, CompanionActivity.CHECK, CompanionIntent.REMOVE), displayed = child)
                                }
                            },
                            onChildIncrement = { habitId ->
                                viewModel.incrementCount(habitId, selection = habitSelection(habitId), feedback = feedback(habitId, CompanionActivity.COUNT, CompanionIntent.ADD))
                            },
                            onChildDecrement = { habitId ->
                                val child = parentWithChildren.children.find { it.habit.id == habitId }
                                if (child != null && child.displayIsCountdown) {
                                    viewModel.incrementCount(habitId, selection = habitSelection(habitId), feedback = feedback(habitId, CompanionActivity.COUNT, CompanionIntent.ADD))
                                } else {
                                    viewModel.decrementCount(habitId, selection = habitSelection(habitId), feedback = feedback(habitId, CompanionActivity.COUNT, CompanionIntent.REMOVE))
                                }
                            },
                            onChildTimerStart = { habitId, targetMinutes ->
                                handleTimerStart(habitId, targetMinutes)
                            },
                            onChildTimerPause = {
                                viewModel.pauseTimer(renderedActiveTimerFrame)
                            },
                            onChildTimerResume = {
                                viewModel.resumeTimer(renderedActiveTimerFrame)
                            },
                            onChildTimerStop = {
                                viewModel.stopTimer(renderedActiveTimerFrame)
                            },
                            activeTimer = activeTimer,
                            pendingMetricHabits = pendingMetricHabits,
                            linkedMetricsByHabit = linkedMetricsByHabit,
                            onMetricClick = { metricId -> navigateMetric(metricId) },
                            onRecordMetrics = { habitId ->
                                scope.launch {
                                    val habit = parentWithChildren.children.find { it.habit.id == habitId }?.habit
                                    if (habit != null) {
                                        viewModel.checkAndShowPostCheckInDialog(habitId, habit.name, habitSelection(habitId))
                                    }
                                }
                            },
                            onChildReactivation = { habitId ->
                                viewModel.showReactivationDialog(habitId, selection = habitSelection(habitId))
                            },
                            onChildClick = { habitId ->
                                navigateHabit(habitId)
                            },
                            onChildEdit = { habitId ->
                                navigateHabit(habitId, edit = true)
                            },
                            onChildDelete = { habitId ->
                                val child = parentWithChildren.children.find { it.habit.id == habitId }
                                if (child != null) {
                                    viewModel.deleteHabit(child.habit, selection = child.renderedSelection())
                                }
                            },
                            modifier = Modifier
                        )
                    }
                }
            }
        }
    }

    }
    // Battery optimization guidance dialog
    if (showBatteryGuidanceDialog) {
        AlertDialog(
            onDismissRequest = dismissBattery@{
                if (pendingTimer !== renderedPendingTimer || renderedPendingTimer?.isCurrentFor(viewModel.fixedGraphConstruction) != true) return@dismissBattery
                showBatteryGuidanceDialog = false
                scope.launch {
                    viewModel.markBatteryGuidanceShown(renderedPendingTimer.selection)
                }
            },
            title = { Text(stringResource(R.string.dialog_battery_optimization_title)) },
            text = {
                Text(stringResource(R.string.dialog_battery_optimization_message))
            },
            confirmButton = {
                TextButton(
                    onClick = timerAction@{
                        if (pendingTimer !== renderedPendingTimer || renderedPendingTimer?.isCurrentFor(viewModel.fixedGraphConstruction) != true) { rejectTimerInput(); return@timerAction }
                        showBatteryGuidanceDialog = false
                        scope.launch {
                            viewModel.markBatteryGuidanceShown(renderedPendingTimer.selection)
                        }
                        try {
                            val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                                data = "package:${context.packageName}".toUri()
                            }
                            context.startActivity(intent)
                        } catch (e: Exception) {
                            try {
                                val fallbackIntent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                                    data = "package:${context.packageName}".toUri()
                                }
                                context.startActivity(fallbackIntent)
                            } catch (e2: Exception) {
                                Toast.makeText(context, context.getString(R.string.toast_cannot_open_settings), Toast.LENGTH_SHORT).show()
                            }
                        }
                        continuePendingTimer()
                    }
                ) {
                    Text(stringResource(R.string.dialog_battery_optimization_settings))
                }
            },
            dismissButton = {
                TextButton(
                    onClick = timerAction@{
                        if (pendingTimer !== renderedPendingTimer || renderedPendingTimer?.isCurrentFor(viewModel.fixedGraphConstruction) != true) { rejectTimerInput(); return@timerAction }
                        showBatteryGuidanceDialog = false
                        scope.launch {
                            viewModel.markBatteryGuidanceShown(renderedPendingTimer.selection)
                        }
                        continuePendingTimer()
                    }
                ) {
                    Text(stringResource(R.string.dialog_battery_optimization_later))
                }
            }
        )
    }

    // Multi-timer confirmation dialog
    if (showTimerConfirmation) {
        AlertDialog(
            onDismissRequest = { if (pendingTimer === renderedPendingTimer) { showTimerConfirmation = false; pendingTimer = null } },
            title = { Text(stringResource(R.string.dialog_timer_switch_title)) },
            text = { Text(stringResource(R.string.dialog_timer_switch_fallback)) },
            confirmButton = {
                TextButton(
                    onClick = timerAction@{
                        if (pendingTimer !== renderedPendingTimer || renderedPendingTimer?.isCurrentFor(viewModel.fixedGraphConstruction) != true) { rejectTimerInput(); return@timerAction }
                        showTimerConfirmation = false
                        continuePendingTimer()
                    }
                ) {
                    Text(stringResource(R.string.action_confirm))
                }
            },
            dismissButton = {
                TextButton(
                    onClick = timerAction@{
                        if (pendingTimer !== renderedPendingTimer || renderedPendingTimer?.isCurrentFor(viewModel.fixedGraphConstruction) != true) { rejectTimerInput(); return@timerAction }
                        showTimerConfirmation = false
                        if (pendingTimer === renderedPendingTimer) pendingTimer = null
                    }
                ) {
                    Text(stringResource(R.string.action_cancel))
                }
            }
        )
    }

    // Post-check-in dialog for recording linked metrics
    postCheckInState?.let { state ->
        if (state.show && state.timerReview != null) {
            com.dayforge.ui.metrics.TimerFollowUpDialog(state,
                onChoose = { uuid -> scope.launch { viewModel.chooseTimerStop(state, renderedPostCheckInFrame, uuid) } },
                onFinishSaved = { scope.launch { viewModel.finishSavedTimer(state, renderedPostCheckInFrame) } },
                onResolveLegacy = { scope.launch { viewModel.resolveLegacyTimer(state, renderedPostCheckInFrame) } },
                onDismiss = { scope.launch { viewModel.dismissPostCheckInDialog(state, renderedPostCheckInFrame) } })
        } else if (state.show && state.linkedMetrics.isNotEmpty()) {
            suspend fun finishSubmittedMetrics(neverAskAgain: Boolean) {
                com.dayforge.domain.service.afterCommittedAction {
                    if (neverAskAgain && state.timerStop == null) viewModel.setNeverAskAgain(state.habitId, true, state.oneTimePrompt?.eventUuid,
                        state.timerPrompt, state.preferenceClaim, state.factPrompt, frame = renderedPostCheckInFrame)
                    viewModel.dismissPostCheckInDialog(state, renderedPostCheckInFrame)
                }
            }
            PostCheckInDialog(
                habitName = state.habitName,
                sourcePublication = renderedPostCheckInFrame?.publication,
                linkedMetrics = state.linkedMetrics,
                allowNeverAsk = state.timerStop?.supportsNeverAsk != false,
                countInputDraft = state.countInputDraft,
                submissionProgress = state.factPrompt?.submissionPhase,
                savedSubmission = { state.factPrompt?.savedSubmissionForDisplay() },
                onContinue = if (state.factPrompt?.submissionPhase != null) ({
                    try {
                        val prompt = requireNotNull(state.factPrompt)
                        val saved = requireNotNull(prompt.savedSubmissionForDisplay())
                        if (viewModel.continueSavedMetricDelivery(state.habitId, prompt, renderedPostCheckInFrame))
                            finishSubmittedMetrics(saved.neverAskAgain)
                    } catch (error: Exception) {
                        if (error is kotlinx.coroutines.CancellationException) throw error
                        Toast.makeText(context, com.dayforge.ui.actionFailureMessage(context, error), Toast.LENGTH_LONG).show()
                    }
                }) else null,
                promptIdentity = state.oneTimePrompt?.eventUuid,
                missingTargets = state.oneTimePrompt?.entries?.filterNot { it.available }?.map { it.name }.orEmpty(),
                onRefreshMetadata = if (state.oneTimePrompt != null) { { viewModel.refreshPostCheckInMetadata(renderedPostCheckInFrame) } } else null,
                initialInputs = state.oneTimePrompt?.entries?.associate { it.metricId to (it.input to it.note) }.orEmpty(),
                onDraftChange = { inputs -> state.oneTimePrompt?.let { viewModel.savePostCheckInDraft(it.eventUuid, inputs, renderedPostCheckInFrame) } },
                onRecord = { values, neverAskAgain ->
                    run record@ {
                        try {
                            if (!viewModel.recordMetricValues(state.habitId, values, state.oneTimePrompt?.eventUuid, state.timerPrompt, state.preferenceClaim, state.factPrompt, frame = renderedPostCheckInFrame, neverAskAgain = neverAskAgain)) return@record
                            finishSubmittedMetrics(neverAskAgain)
                        } catch (error: Exception) {
                            if (error is kotlinx.coroutines.CancellationException) throw error
                            Toast.makeText(context, com.dayforge.ui.actionFailureMessage(context, error), Toast.LENGTH_LONG).show()
                        }
                    }
                },
                onSkip = { neverAskAgain ->
                    run {
                        try {
                            if (neverAskAgain) {
                                viewModel.setNeverAskAgain(state.habitId, true, state.oneTimePrompt?.eventUuid, state.timerPrompt, state.preferenceClaim, state.factPrompt, frame = renderedPostCheckInFrame)
                            }
                            viewModel.skipPostCheckInDialog(state.habitId, state.oneTimePrompt?.eventUuid, state.timerPrompt, state.preferenceClaim, state.factPrompt, frame = renderedPostCheckInFrame)
                        } catch (error: Exception) {
                            if (error is kotlinx.coroutines.CancellationException) throw error
                            Toast.makeText(context, com.dayforge.ui.actionFailureMessage(context, error), Toast.LENGTH_LONG).show()
                        }
                    }
                },
                onDismiss = {
                    try { viewModel.deferMetricForm(state, renderedPostCheckInFrame) }
                    catch (error: Exception) {
                        if (error is kotlinx.coroutines.CancellationException) throw error
                        Toast.makeText(context, com.dayforge.ui.actionFailureMessage(context, error), Toast.LENGTH_LONG).show()
                    }
                }
            )
        }
    }

    // Goal completion dialog for habits that reached targetCycles
    if (showGoalDialog && goalState?.habitName != null && postCheckInState == null) {
        GoalCompletionDialog(
            busy = goalHabitId in busyHabitIds,
            habitName = goalState.habitName,
            otherGoals = goalState.otherGoals,
            onSelectGoal = viewModel::selectGoal,
            progress = goalProgress,
            target = goalTarget,
            onConfirm = { viewModel.confirmGoalCompletion(renderedGoalDialogFrame) },
            onDismiss = { viewModel.dismissGoalDialog(renderedGoalDialogFrame) }
        )
    }

    // Reactivation dialog for failed habits
    if (showReactivationDialog) {
        AlertDialog(
            onDismissRequest = { viewModel.dismissReactivationDialog(renderedReactivationDialogFrame) },
            title = { Text(stringResource(R.string.dialog_reactivate_confirm)) },
            text = {
                Text(stringResource(if (reactivationPreservesHistory) R.string.restart_message
                    else R.string.nested_reactivation_message, reactivationHabitName))
            },
            confirmButton = {
                TextButton(enabled = reactivationHabitId !in busyHabitIds, onClick = { viewModel.confirmReactivation(renderedReactivationDialogFrame) }) {
                    Text(stringResource(R.string.action_confirm_activate), color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(enabled = reactivationHabitId !in busyHabitIds, onClick = { viewModel.dismissReactivationDialog(renderedReactivationDialogFrame) }) {
                    Text(stringResource(R.string.action_cancel))
                }
            }
        )
    }

    // Children deletion confirmation dialog
    showChildrenDialog?.let { deleteInfo ->
        AlertDialog(
            onDismissRequest = { viewModel.dismissChildrenDialog(renderedDeletionDialogFrame) },
            title = { Text(stringResource(R.string.dialog_delete_habit_with_children_title)) },
            text = {
                Text(stringResource(R.string.dialog_delete_habit_with_children_message, deleteInfo.habit.name, deleteInfo.childCount))
            },
            confirmButton = {
                TextButton(
                    enabled = deleteInfo.habit.id !in busyHabitIds,
                    onClick = { viewModel.deleteHabitWithChildren(renderedDeletionDialogFrame) }
                ) {
                    Text(stringResource(R.string.dialog_delete_habit_with_children), color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(enabled = deleteInfo.habit.id !in busyHabitIds, onClick = { viewModel.deleteHabitKeepChildren(renderedDeletionDialogFrame) }) {
                    Text(stringResource(R.string.dialog_delete_habit_keep_children))
                }
            }
        )
    }

}
