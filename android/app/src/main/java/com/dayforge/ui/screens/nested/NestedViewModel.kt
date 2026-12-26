package com.dayforge.ui.screens.nested

import com.dayforge.ui.CompletionDeliveryTiming
import com.dayforge.ui.CompletionDeliveryTiming.Stage
import com.dayforge.ui.progressReadSource
import com.dayforge.domain.service.HabitCompletionOutcome
import com.dayforge.ui.companion.CompanionAttempt
import com.dayforge.ui.companion.CompletionFailureFeedback
import android.content.Context
import com.dayforge.data.local.DatabaseEpochValue
import com.dayforge.data.local.DatabaseEpochPublication
import com.dayforge.data.local.DatabaseObjectSelection
import com.dayforge.domain.service.HabitGoalDialogState
import com.dayforge.domain.service.HabitReactivationDialogState
import android.util.Log
import android.widget.Toast
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.dayforge.R
import com.dayforge.data.local.PreferencesManager
import com.dayforge.data.local.dao.HabitDao
import com.dayforge.data.local.dao.TimeLogDao
import com.dayforge.data.local.entity.HabitEntity
import com.dayforge.data.model.HabitType
import com.dayforge.data.repository.HabitRepository
import com.dayforge.domain.model.ActiveTimerState
import com.dayforge.domain.service.HabitCompletionCoordinator
import com.dayforge.domain.service.HabitDeletionCoordinator
import com.dayforge.domain.service.HabitLifecycleCoordinator
import com.dayforge.domain.service.HabitTimerCoordinator
import com.dayforge.domain.service.ReactivationResult
import com.dayforge.ui.components.LinkedMetricInfo
import com.dayforge.ui.components.MetricValueInput
import com.dayforge.ui.metrics.LinkedMetricCoordinator
import com.dayforge.ui.metrics.LinkedMetricPromptState
import com.dayforge.util.DateTimeUtils
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import java.time.LocalDate
import javax.inject.Inject

/**
 * Data class representing a child habit with its completion stats.
 * Used for displaying child habits in ParentHabitCard.
 *
 * Per NEST-04: Child habits have check-in support.
 */
data class ChildHabitWithStats(
    val habit: HabitEntity,
    val completedToday: Boolean,
    val todayCount: Int,
    val lastCompletionId: Long?,
    val currentStreak: Int,
    val bestStreak: Int,
    val activityRate: Int = 100,  // 活跃度 0-100
    val isCheckInAllowed: Boolean = true,
    val nextCheckInDate: LocalDate? = null,
    val targetProgress: Int = 0,  // Distinct days completed for habits with targetCycles
    val hasFailed: Boolean = false,  // Failure status for target-based habits
    val oneTimeStatus: com.dayforge.domain.model.OneTimeStatus? = null,
    val timerAuthority: com.dayforge.domain.model.TimerActionAuthority? = null,
    val countHistory: com.dayforge.domain.model.CountHistory? = null,
    val countActionIdentity: com.dayforge.domain.model.CountActionIdentity? = countHistory?.actionIdentity,
    val checkActionIdentity: com.dayforge.domain.model.CheckActionIdentity? = null,
    val sourceEpoch: com.dayforge.data.local.DatabaseEpochPublication? = null,
    val progressReadGeneration: Long = 0L,
    val challengeGrowth: com.dayforge.domain.model.ChallengeGrowth? = null
) {
    val actualTodayCount: Long get() = countHistory?.todayQuantity ?: todayCount.toLong()
    val displayTargetValue: Int get() = countHistory?.todayPolicy?.targetValue ?: habit.targetValue
    val displayIsCountdown: Boolean get() = countHistory?.todayPolicy?.isCountdown ?: habit.isCountdown
    val completedForDisplay: Boolean get() = oneTimeStatus?.completed ?: completedToday
    /**
     * Whether the goal has been completed (reached targetCycles and deactivated).
     * Used for CompletionButton to show "目标已完成" state.
     */
    val isGoalCompleted: Boolean
        get() = habit.targetCycles != null && targetProgress >= habit.targetCycles && !habit.isActive
}

/**
 * Data class representing a parent habit with its children and completion stats.
 * Used for displaying top-level habits in NestedScreen.
 *
 * Per NEST-02: Parent habits displayed with child lists.
 * Per NEST-05: Aggregated completion progress.
 */
data class ParentHabitWithChildren(
    val habit: HabitEntity,
    val children: List<ChildHabitWithStats>,
    val completedChildren: Int,
    val totalChildren: Int,
    val totalChildrenIncludingNonCheckInDays: Int,  // All children count (for UI display)
    val isCheckInAllowed: Boolean = true,   // True for Daily schedule, calculated for Weekly/Monthly/Custom
    val nextCheckInDate: LocalDate? = null, // Null if check-in allowed today, otherwise next valid check-in date
    val dayProgress: Int = 0,  // Days since creation (for GOAL type display "第 X 天 / 共 Y 天")
    val sourceEpoch: com.dayforge.data.local.DatabaseEpochPublication? = null,
    val todayGrowth: com.dayforge.domain.model.TodayGrowth? = null
)

/**
 * Result of attempting to start a timer.
 * Used to communicate to UI whether to show confirmation dialogs.
 */
sealed class StartTimerResult {
    object Started : StartTimerResult()
    object AlreadyCompleted : StartTimerResult()
    data class HasActiveTimer(val currentHabitId: Long) : StartTimerResult()
}

@HiltViewModel
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class NestedViewModel internal constructor(
    @param:ApplicationContext private val context: Context,
    habitDao: HabitDao?,
    timeLogDao: TimeLogDao?,
    habitRepository: HabitRepository?,
    nestedHabitTreeBuilder: NestedHabitTreeBuilder?,
    private val completionCoordinator: HabitCompletionCoordinator,
    private val deletionCoordinator: HabitDeletionCoordinator,
    private val preferencesManager: PreferencesManager,
    private val metricCoordinator: LinkedMetricCoordinator,
    private val lifecycleCoordinator: HabitLifecycleCoordinator,
    private val timerCoordinator: HabitTimerCoordinator,
    private val countActions: com.dayforge.domain.service.CountActionGate? = null,
    private val databaseHost: com.dayforge.data.local.DatabaseRuntimeHost? = null,
    private val deliveryTiming: CompletionDeliveryTiming? = null
) : ViewModel() {
    private val fixedOverviewReads by lazy {
        com.dayforge.data.repository.OverviewReadRepository(requireNotNull(timeLogDao), habitDao)
    }
    private val overviewReads get() = databaseHost?.boundGraph()?.overviewReadRepository ?: fixedOverviewReads
    private val fixedHabitRepository = habitRepository
    private val habitRepository: HabitRepository get() = databaseHost?.boundGraph()?.habitRepository ?: requireNotNull(fixedHabitRepository)
    private val fixedNestedHabitTreeBuilder = nestedHabitTreeBuilder
    private val nestedHabitTreeBuilder: NestedHabitTreeBuilder get() = databaseHost?.boundGraph()?.nestedHabitTreeBuilder ?: requireNotNull(fixedNestedHabitTreeBuilder)

    @Inject internal constructor(@ApplicationContext context: Context,
        databaseHost: com.dayforge.data.local.DatabaseRuntimeHost,
        completionCoordinator: HabitCompletionCoordinator, deletionCoordinator: HabitDeletionCoordinator,
        preferencesManager: PreferencesManager, metricCoordinator: LinkedMetricCoordinator,
        lifecycleCoordinator: HabitLifecycleCoordinator, timerCoordinator: HabitTimerCoordinator,
        countActions: com.dayforge.domain.service.CountActionGate,
        deliveryTiming: java.util.Optional<CompletionDeliveryTiming> = java.util.Optional.empty()
    ) : this(context, null, null, null, null, completionCoordinator, deletionCoordinator,
        preferencesManager, metricCoordinator, lifecycleCoordinator, timerCoordinator, countActions, databaseHost, deliveryTiming.orElse(null))


    internal val fixedGraphConstruction: Boolean get() = databaseHost == null

    companion object {
        private const val TAG = "NestedViewModel"
    }

    // Track if data has been loaded at least once
    private val _isInitialized = MutableStateFlow(false)
    val isInitialized: StateFlow<Boolean> = _isInitialized.asStateFlow()

    // Listen to all completions to trigger UI updates
    private val allCompletions by lazy { this@NestedViewModel.habitRepository.getAllCompletions() }

    /**
     * Top-level habits (parentHabitId = null) with their children and stats.
     */
    private val readMonitor = com.dayforge.ui.DataReadMonitor(TAG)
    val readError = readMonitor.error
    fun retryRead() {
        val host = databaseHost
        host?.requestRebuild()
        readMonitor.retry(host?.let { it::requestRebuild })
    }
    internal fun retryProgress(source: com.dayforge.ui.ProgressReadSource?) = readMonitor.retryProgress(databaseHost, source)
    val topLevelHabitsWithChildren: StateFlow<List<ParentHabitWithChildren>> = databaseHost?.let { host ->
        com.dayforge.ui.epochPublishedState(viewModelScope, host, com.dayforge.ui.VisibleScreenSharing,
            emptyList(), host.observe { graph -> readMonitor.recoverForGeneration(emptyList()) { generation ->
                var requestedRead = readMonitor.takeProgressRead(generation)
                combine(
                    graph.overviewReadRepository.topLevelHabits(),
                    combine(graph.habitRepository.getAllCompletions(), graph.habitRepository.oneTimeChanges,
                        graph.habitRepository.countChanges) { rows, _, _ -> rows },
                    graph.overviewReadRepository.activeTimerChanges(), preferencesManager.dateChangeTrigger
                ) { habits, completions, _, _ -> habits to completions }.mapLatest { (habits, completions) ->
                    val request = requestedRead?.takeIf { it.outstanding }
                    val rows = readMonitor.read(emptyList()) {
                        val parents = graph.nestedHabitTreeBuilder.build(habits, completions)
                        val source = host.currentPublication()
                        parents.map { parent -> parent.copy(sourceEpoch = source, children = parent.children.map { child ->
                            val refreshed = request?.takeIf { it.matches(child.habit, child.countActionIdentity, child.checkActionIdentity) }
                            child.copy(sourceEpoch = source, progressReadGeneration = refreshed?.generation ?: 0L)
                        }) }
                    }
                    // StateFlow can conflate consecutive successful frames before the page sees its receipt.
                    requestedRead = request?.takeIf { original ->
                        rows.any { parent -> parent.children.any { it.progressReadGeneration == original.generation } }
                    }
                    rows
                }
            } }, initialized = { _isInitialized.value = it })
    } ?: readMonitor.recover(emptyList()) { combine(
        this@NestedViewModel.overviewReads.topLevelHabits(),
        combine(allCompletions, this@NestedViewModel.habitRepository.oneTimeChanges, this@NestedViewModel.habitRepository.countChanges) { rows, _, _ -> rows },
        this@NestedViewModel.overviewReads.activeTimerChanges(),
        preferencesManager.dateChangeTrigger
    ) { topLevelHabits, completions, _, _ -> topLevelHabits to completions }
        .mapLatest { (topLevelHabits, completions) ->
            Log.d(TAG, "topLevelHabitsWithChildren combine triggered: topLevelHabits=${topLevelHabits.size}")
            readMonitor.read(emptyList()) { this@NestedViewModel.nestedHabitTreeBuilder.build(topLevelHabits, completions) }
        } }
        .onEach { _isInitialized.value = true }
        .stateIn(
            scope = viewModelScope,
            started = com.dayforge.ui.VisibleScreenSharing,
            initialValue = emptyList()
        )

    /**
     * Active timer state for real-time UI updates.
     * Delegates to HabitTimerCoordinator for shared implementation.
     */
    val activeTimerFrame: StateFlow<DatabaseEpochValue<ActiveTimerState?>?> = databaseHost?.let { host ->
        com.dayforge.ui.epochPublishedState(viewModelScope, host, com.dayforge.ui.VisibleScreenSharing,
            null, timerCoordinator.observeActiveTimerFrames().map { frame ->
                DatabaseEpochValue<DatabaseEpochValue<ActiveTimerState?>?>(frame, frame.publication)
            })
    } ?: MutableStateFlow(null)
    // Fixed-graph compatibility only. Production UI consumes the atomic frame above.
    val activeTimerState: StateFlow<ActiveTimerState?> = if (databaseHost != null) MutableStateFlow(null)
        else timerCoordinator.observeActiveTimer(viewModelScope)

    /**
     * Habits that have pending metric recording.
     */
    val pendingMetricHabits: StateFlow<Set<Long>> = databaseHost?.let { host ->
        com.dayforge.ui.epochPublishedState(viewModelScope, host, com.dayforge.ui.VisibleScreenSharing,
            emptySet(), metricCoordinator.pendingMetricHabitFrames)
    } ?: metricCoordinator.pendingMetricHabits
        .stateIn(
            scope = viewModelScope,
            started = com.dayforge.ui.VisibleScreenSharing,
            initialValue = emptySet()
        )

    /**
     * Expanded parent habit UUIDs for persisting expand/collapse state.
     */
    val expandedParentUuids: StateFlow<Set<String>> = preferencesManager.expandedParentUuids
        .stateIn(
            scope = viewModelScope,
            started = com.dayforge.ui.VisibleScreenSharing,
            initialValue = emptySet()
        )



    /**
     * Linked metrics by habit ID.
     */
    val linkedMetricFrame: StateFlow<DatabaseEpochValue<Map<Long, List<LinkedMetricInfo>>>?> = databaseHost?.let { host ->
        val values = host.observe { graph -> metricCoordinator.observeLinkedMetrics(
            habitIds = graph.habitRepository.allHabits.map { rows -> rows.map { it.id }.toSet() },
            onlyShownInHabitDetail = false
        ) }
        com.dayforge.ui.epochPublishedState(viewModelScope, host, com.dayforge.ui.VisibleScreenSharing,
            null, values.map { frame -> DatabaseEpochValue<DatabaseEpochValue<Map<Long, List<LinkedMetricInfo>>>?>(frame, frame.publication) })
    } ?: MutableStateFlow(null)

    val linkedMetricsByHabit: StateFlow<Map<Long, List<LinkedMetricInfo>>> = if (databaseHost != null) MutableStateFlow(emptyMap()) else
        metricCoordinator.observeLinkedMetrics(
            habitIds = this@NestedViewModel.habitRepository.allHabits.map { habits -> habits.map { it.id }.toSet() },
            onlyShownInHabitDetail = false
        )
        .stateIn(
            scope = viewModelScope,
            started = com.dayforge.ui.VisibleScreenSharing,
            initialValue = emptyMap()
        )

    /**
     * State for the post-check-in dialog.
     */
    internal fun observeRemoteTimerEnd(original: DatabaseObjectSelection, source: com.dayforge.domain.model.TimerActionAuthority) =
        com.dayforge.domain.service.observeCompanionRemoteEnd(databaseHost, original, source)

    internal val timerTerminals = databaseHost?.observe { it.nextTimerWriter.terminalResults }
        ?: kotlinx.coroutines.flow.emptyFlow()
    private val timerStopEntries = com.dayforge.ui.metrics.TimerStopEntries(context, viewModelScope, databaseHost, metricCoordinator)
    internal val timerFollowUps = timerStopEntries.entries
    internal suspend fun openTimerFollowUp(item: com.dayforge.ui.metrics.PageTimerStop, complete: Boolean?):
        com.dayforge.data.repository.LegacyTimerGoalReview? =
        try { timerStopEntries.open(item, complete) } catch (error: Exception) { reportInputFailure(error); null }
    @Volatile internal var companionMetricRouting = com.dayforge.ui.metrics.PageMetricRouting.Direct
    @Volatile internal var completionFeedbackPage = com.dayforge.ui.companion.CompletionFeedbackPage.Standalone
    internal val invitationFrames = databaseHost?.let { host ->
        com.dayforge.ui.producerEpochFrameState(viewModelScope, host, com.dayforge.ui.VisibleScreenSharing,
            metricCoordinator.invitationFrames, metricCoordinator::publishInvitationFrame)
    } ?: MutableStateFlow(null)
    internal val fixedInvitations = if (databaseHost == null) metricCoordinator.invitations else MutableStateFlow(emptyList())
    internal val fixedGoalState = if (databaseHost == null) lifecycleCoordinator.goalState else MutableStateFlow(null)

    internal fun openInvitation(item: com.dayforge.ui.metrics.MetricInvitation) {
        viewModelScope.launch {
            try { metricCoordinator.openInvitation(item) } catch (error: Exception) { reportInputFailure(error) }
        }
    }

    internal fun selectGoal(item: com.dayforge.domain.service.PendingHabitGoal) {
        viewModelScope.launch {
            try { lifecycleCoordinator.selectGoal(item) } catch (error: Exception) { reportInputFailure(error) }
        }
    }

    internal suspend fun deferMetricForm(state: LinkedMetricPromptState, frame: DatabaseEpochValue<LinkedMetricPromptState?>?) =
        withPromptInput(frame) { metricCoordinator.deferPrompt(state, frame) }

    val postCheckInFrame: StateFlow<DatabaseEpochValue<LinkedMetricPromptState?>?> = databaseHost?.let { host ->
        com.dayforge.ui.producerEpochFrameState(viewModelScope, host, com.dayforge.ui.VisibleScreenSharing,
            metricCoordinator.postCheckInFrames, metricCoordinator::publishPromptFrame)
    } ?: MutableStateFlow(null)
    val postCheckInState: StateFlow<LinkedMetricPromptState?> = if (databaseHost != null) MutableStateFlow(null)
        else metricCoordinator.postCheckInState

    // ========== Goal Completion Dialog State ==========

    /**
     * State for the goal completion dialog shown when targetCycles is reached.
     * Per TARGET-08: Dialog appears when check-in reaches target cycles.
     */
    val goalDialogFrame: StateFlow<DatabaseEpochValue<HabitGoalDialogState>?> = databaseHost?.let { host ->
        com.dayforge.ui.producerEpochFrameState(viewModelScope, host, com.dayforge.ui.VisibleScreenSharing,
            lifecycleCoordinator.goalFrames, lifecycleCoordinator::publishGoalDisplay)
    } ?: MutableStateFlow(null)
    val reactivationDialogFrame: StateFlow<DatabaseEpochValue<HabitReactivationDialogState>?> = databaseHost?.let { host ->
        com.dayforge.ui.producerEpochFrameState(viewModelScope, host, com.dayforge.ui.VisibleScreenSharing,
            lifecycleCoordinator.reactivationFrames, lifecycleCoordinator::publishReactivationDisplay)
    } ?: MutableStateFlow(null)
    val deletionDialogFrame: StateFlow<DatabaseEpochValue<com.dayforge.domain.service.PendingHabitDeletion?>?> = databaseHost?.let { host ->
        com.dayforge.ui.producerEpochFrameState(viewModelScope, host, com.dayforge.ui.VisibleScreenSharing,
            deletionCoordinator.pendingDeletionFrames, deletionCoordinator::publishPendingDeletion)
    } ?: MutableStateFlow(null)

    val showGoalDialog: StateFlow<Boolean> = if (databaseHost != null) MutableStateFlow(false) else lifecycleCoordinator.showGoalDialog
    val goalHabitId: StateFlow<Long?> = if (databaseHost != null) MutableStateFlow(null) else lifecycleCoordinator.goalHabitId
    val goalProgress: StateFlow<Int> = if (databaseHost != null) MutableStateFlow(0) else lifecycleCoordinator.goalProgress
    val goalTarget: StateFlow<Int> = if (databaseHost != null) MutableStateFlow(0) else lifecycleCoordinator.goalTarget

    // ========== Reactivation Dialog State ==========

    val showReactivationDialog: StateFlow<Boolean> = if (databaseHost != null) MutableStateFlow(false) else lifecycleCoordinator.showReactivationDialog
    val reactivationHabitId: StateFlow<Long?> = if (databaseHost != null) MutableStateFlow(null) else lifecycleCoordinator.reactivationHabitId
    val reactivationHabitName: StateFlow<String> = if (databaseHost != null) MutableStateFlow("") else lifecycleCoordinator.reactivationHabitName
    val reactivationPreservesHistory: StateFlow<Boolean> = if (databaseHost != null) MutableStateFlow(false) else lifecycleCoordinator.reactivationPreservesHistory

    val showChildrenDialog = if (databaseHost != null) MutableStateFlow<com.dayforge.domain.service.PendingHabitDeletion?>(null) else deletionCoordinator.pendingDeletion

    // ========== Check-in Operations ==========

    private fun bindCheck(feedback: CompletionFailureFeedback, original: ChildHabitWithStats): Boolean {
        val source = original.progressReadSource() ?: return false
        fun current(): Boolean {
            val row = topLevelHabitsWithChildren.value.asSequence().flatMap { it.children.asSequence() }
                .firstOrNull { it.habit.id == original.habit.id } ?: return true
            return source.matches(row.habit, row.countActionIdentity, row.checkActionIdentity)
        }
        if (!current()) return false
        feedback.bindCheck(::current)
        return true
    }

    /**
     * Log a completion for a child habit.
     * Uses the shared completion coordinator for consistent behavior with DashboardViewModel.
     * Per TARGET-15: Triggers goal completion dialog if targetCycles reached.
     * Triggers post-check-in dialog for linked metrics.
     */
    fun logCompletion(habitId: Long, value: Int = 1, selection: com.dayforge.data.local.DatabaseObjectSelection? = null, feedback: CompanionAttempt? = null,
        displayed: ChildHabitWithStats? = topLevelHabitsWithChildren.value.asSequence().flatMap { it.children.asSequence() }.firstOrNull { it.habit.id == habitId }) {
        val original = CompletionFailureFeedback(completionFeedbackPage, selection?.publication, feedback)
        if (!acceptsRenderedInput(habitId, selection, failure = original)) return
        val displayedHabit = displayed?.habit ?: findHabitById(habitId)
        if (displayedHabit?.habitType == HabitType.COUNTING) {
            launchCompletion(habitId, displayed?.countActionIdentity, isCount = true, selection = selection, feedback = feedback) {
                val receipt = completionCoordinator.recordCompletion(habitId, value, displayed?.countActionIdentity)
                if (displayed != null) acceptCountButtonResult(displayed.habit.uuid, receipt, selection?.publication, feedback = feedback)
            }
            return
        }
        val failure = original.forRecurring(displayedHabit)
        val trackedCheck = failure?.takeIf { databaseHost != null && displayedHabit?.habitType == HabitType.CHECK_IN }
        if (trackedCheck != null && (displayed == null || selection == null || selection.uuid != displayed.habit.uuid ||
                selection.publication !== displayed.sourceEpoch || !bindCheck(trackedCheck, displayed))) {
            original.publish { showCompletionError(context.getString(com.dayforge.R.string.database_view_expired)) }
            return
        }
        val prompt = metricCoordinator.capturePagePrompt(companionMetricRouting)
        launchCompletion(habitId, timing = com.dayforge.domain.service.CompletionActionTiming.Operation.CHECK_IN, selection = selection, feedback = feedback, failure = failure) {
            val outcome = completionCoordinator.checkIn(
                habitId = habitId,
                finalizeTemporaryTasks = false,
                displayedHabit = { displayedHabit },
                oneTimeAuthority = displayed?.oneTimeStatus?.authority,
                captureChange = trackedCheck != null || feedback != null ||
                    databaseHost != null && displayedHabit?.let { it.appearance == null && it.targetCycles != null } == true,
                onlyIfIncomplete = trackedCheck != null,
                onLocalCheck = trackedCheck?.let { it::checkReturned },
                reportWriteRefusal = failure != null && databaseHost != null,
                checkIdentity = displayed?.checkActionIdentity
            )
            if (feedback != null) deliveryTiming?.await(feedback.order, Stage.BEFORE_PUBLICATION)
            if (outcome.rejectedBeforeWrite && failure != null) failure.rejected(context, ::showCompletionError)
            else feedback?.check(outcome)
            if (publishCompletionFollowUp(outcome, displayedHabit, prompt)) return@launchCompletion
            outcome.goalProgress?.let { progress -> onGoalReached(displayedHabit, progress) }
            outcome.metricPromptHabit?.let { habit ->
                com.dayforge.domain.service.afterCommittedAction { showBoundPostCheckInDialog(habitId, habit.name, prompt, habit.uuid) }
            }
        }
    }

    /**
     * Undo a completion for a child habit.
     */
    fun undoCompletion(completionId: Long, selection: com.dayforge.data.local.DatabaseObjectSelection? = null,
        feedback: CompanionAttempt? = null, displayed: ChildHabitWithStats? =
            topLevelHabitsWithChildren.value.asSequence().flatMap { it.children.asSequence() }.firstOrNull { it.lastCompletionId == completionId }) {
        if ((databaseHost != null && !acceptsRenderedInput(selection?.id ?: -1L, selection)) ||
            displayed == null || displayed.lastCompletionId != completionId) {
            feedback?.endSourceCheck()
            return
        }
        val authority = displayed.oneTimeStatus?.authority
        val checkIdentity = displayed.checkActionIdentity
        val original = CompletionFailureFeedback(completionFeedbackPage, selection?.publication, feedback)
        val failure = original.forRecurring(displayed.habit)
        if (databaseHost != null && displayed.habit.habitType == HabitType.CHECK_IN && failure != null) {
            if (selection == null || selection.uuid != displayed.habit.uuid || selection.publication !== displayed.sourceEpoch ||
                !bindCheck(failure, displayed)) {
                original.publish { showCompletionError(context.getString(com.dayforge.R.string.database_view_expired)) }
                return
            }
            launchCompletion(displayed.habit.id, selection = selection, feedback = feedback, failure = failure) {
                feedback?.removing()
                val change = completionCoordinator.undoCheck(displayed.habit, completionId, checkIdentity)
                feedback?.check(HabitCompletionOutcome(checkChange = change))
            }
            return
        }
        // This fallback has no companion callback.
        feedback?.endSourceCheck()
        launchCompletion(displayed.habit.id, displayed.countActionIdentity, displayed.habit.habitType == HabitType.COUNTING, selection = selection) {
            check(displayed.habit.appearance == null || displayed.habit.completionPolicy != "recurring" ||
                displayed.habit.habitType != HabitType.CHECK_IN || checkIdentity != null) { "CHECK_ACTION_REQUIRED" }
            val receipt = completionCoordinator.undoCompletion(completionId, authority, displayed.countActionIdentity, checkIdentity = checkIdentity)
            acceptCountButtonResult(displayed.habit.uuid, receipt, selection?.publication)
        }
    }

    private fun reportInputFailure(error: Exception, failure: CompletionFailureFeedback? = null) {
        if (error is kotlinx.coroutines.CancellationException) throw error
        Log.w(TAG, "Screen input rejected", error)
        val show = { showCompletionError(com.dayforge.ui.actionFailureMessage(context, error)) }
        if (failure == null) show() else failure.publish(show)
    }
    private fun <T> captureInput(failure: CompletionFailureFeedback? = null, block: () -> T): T? = try { block() }
        catch (error: Exception) { reportInputFailure(error, failure); null }

    private suspend fun <T> withPromptInput(frame: DatabaseEpochValue<LinkedMetricPromptState?>?,
        block: suspend () -> T): T {
        val host = databaseHost ?: return block()
        return host.withSourceGraph(frame?.publication) { block() }
    }

    private fun acceptsRenderedInput(id: Long, selection: DatabaseObjectSelection?,
        kind: DatabaseObjectSelection.Kind = DatabaseObjectSelection.Kind.HABIT, failure: CompletionFailureFeedback? = null): Boolean {
        val host = databaseHost ?: return true
        return captureInput(failure) {
            check(selection != null && selection.kind == kind && selection.id == id && selection.publication.belongsTo(host)) {
                "DATABASE_EPOCH_INPUT_REQUIRED"
            }
            check(selection.publication.isCurrentInMemory()) { "DATABASE_EPOCH_INPUT_EXPIRED" }
            true
        } == true
    }

    private suspend fun <T> withRenderedInput(habitId: Long,
        selection: com.dayforge.data.local.DatabaseObjectSelection?,
        source: com.dayforge.data.local.DatabaseEpochPublication? = selection?.publication,
        block: suspend (HabitEntity?) -> T): T {
        val host = databaseHost ?: return block(null)
        return host.withSourceGraph(source) { graph ->
            val verifiedHabit = if (selection != null) {
                check(selection.kind == com.dayforge.data.local.DatabaseObjectSelection.Kind.HABIT && selection.id == habitId) {
                    "DATABASE_EPOCH_SELECTION_CHANGED"
                }
                requireNotNull(graph.overviewReadRepository.visibleHabit(habitId)) { "DATABASE_EPOCH_SELECTION_CHANGED" }
                    .also(selection::requireHabit)
            } else null
            // Carry this exact checked row to delayed adapters; a later numeric-ID lookup
            // must not replace the original UUID before its own claim is frozen.
            // Original fresh access, claim/round and actual END/publication remain required.
            block(verifiedHabit)
        }
    }

    private val countButtonModels = com.dayforge.ui.CountButtonModels(viewModelScope, databaseHost)
    val countButtonFrame = countButtonModels.frames
    val fixedCountButtonModels = countButtonModels.fixedState

    private fun countObserver(habitId: Long, identity: com.dayforge.domain.model.CountActionIdentity?, feedback: CompanionAttempt?) =
        feedback?.countObserver(identity, countActions) {
            topLevelHabitsWithChildren.value.asSequence().flatMap { it.children.asSequence() }
                .firstOrNull { it.habit.id == habitId }?.countActionIdentity
        }

    private suspend fun acceptCountButtonResult(habitUuid: String,
        receipt: com.dayforge.data.repository.CountCommandReceipt?,
        original: com.dayforge.data.local.DatabaseEpochPublication?, feedback: CompanionAttempt? = null,
        addition: HabitCompletionOutcome? = null): Boolean {
        if (receipt == null) return true
        val model = com.dayforge.ui.CountButtonModel.committed(receipt)
        if (!countButtonModels.accept(habitUuid, model, original)) return false
        feedback?.count(model, receipt.factUuid, addition?.recordedCountId, addition?.followUp)
        if (!receipt.requiresMetricFollowUp) com.dayforge.domain.service.afterCommittedAction {
            completionCoordinator.acknowledgeCountResultDelivery(receipt)
        }
        return true
    }

    private val completionActions = com.dayforge.ui.InFlightActions()
    val busyHabitIds = countActions?.let { gate ->
        combine(completionActions.active, gate.busyHabitIds) { local, shared -> local + shared }
            .stateIn(viewModelScope, kotlinx.coroutines.flow.SharingStarted.Eagerly, emptySet())
    } ?: completionActions.active

    private fun showCompletionError(message: String) {
        Toast.makeText(context, message, Toast.LENGTH_LONG).show()
    }

    private fun launchCompletion(habitId: Long, identity: com.dayforge.domain.model.CountActionIdentity? = null,
        isCount: Boolean = false, timing: com.dayforge.domain.service.CompletionActionTiming.Operation? = null,
        selection: com.dayforge.data.local.DatabaseObjectSelection? = null,
        sourceEpoch: com.dayforge.data.local.DatabaseEpochPublication? = selection?.publication,
        feedback: CompanionAttempt? = null, failure: CompletionFailureFeedback? = null,
        block: suspend (HabitEntity?) -> Unit) {
        val operation: suspend () -> Unit = operation@{
            try {
                if (isCount) (identity?.habitUuid ?: selection?.uuid)?.let { countButtonModels.begin(it, sourceEpoch) }
                if (feedback != null) deliveryTiming?.await(feedback.order, Stage.BEFORE_SOURCE)
                val admitted: suspend () -> Unit = { withRenderedInput(habitId, selection, sourceEpoch) { habit ->
                    if (failure == null) feedback?.admitted() else failure.admit()
                    if (feedback != null) deliveryTiming?.await(feedback.order, Stage.ADMITTED) { expected -> feedback.admissionFor(expected) }
                    com.dayforge.ui.companion.withCompletionOrigin(feedback, null) { block(habit) }
                } }
                if (timing == null) admitted()
                else com.dayforge.domain.service.CompletionActionTiming.withOperation(timing, admitted)
            }
            catch (error: Exception) {
                if (error is kotlinx.coroutines.CancellationException) throw error
                if (error is com.dayforge.domain.service.CheckAlreadyRecorded && failure != null) {
                    failure.alreadyRecorded(context, ::showCompletionError)
                    return@operation
                }
                Log.e(TAG, "Completion operation failed", error)
                if (failure == null) showCompletionError(com.dayforge.ui.actionFailureMessage(context, error))
                else failure.failed(context, error, ::showCompletionError)
            } finally { feedback?.finish() }
        }
        if (isCount && countActions != null) {
            if (identity == null || countActions.launch(viewModelScope, identity, operation) == null) {
                feedback?.endSourceCheck()
                viewModelScope.launch(kotlinx.coroutines.Dispatchers.Main.immediate) {
                    if (identity == null) {
                        if (sourceEpoch != null) failure?.rejected(context, ::showCompletionError)
                    } else {
                        val busy = { Toast.makeText(context, R.string.widget_count_busy_not_recorded, Toast.LENGTH_SHORT).show() }
                        if (failure != null) failure.publish(busy)
                        else if (databaseHost == null || sourceEpoch?.isCurrentInMemory() == true) busy()
                    }
                }
            }
        } else if (!completionActions.launch(viewModelScope, habitId, block = operation)) {
            feedback?.endSourceCheck()
        }
    }

    /**
     * Increment count for a COUNTING habit.
     * Uses the shared completion coordinator for consistent behavior across habit screens.
     * Triggers goal completion dialog if targetCycles reached.
     * Triggers post-check-in dialog for linked metrics.
     */
    fun incrementCount(habitId: Long, selection: com.dayforge.data.local.DatabaseObjectSelection? = null, feedback: CompanionAttempt? = null) {
        val original = CompletionFailureFeedback(completionFeedbackPage, selection?.publication, feedback)
        if (!acceptsRenderedInput(habitId, selection, failure = original)) return
        val displayed = topLevelHabitsWithChildren.value.flatMap { it.children }.find { it.habit.id == habitId } ?: run {
            if (selection != null) original.rejected(context, ::showCompletionError)
            return
        }
        val prompt = metricCoordinator.capturePagePrompt(companionMetricRouting)
        launchCompletion(habitId, displayed.countActionIdentity, isCount = true,
            timing = com.dayforge.domain.service.CompletionActionTiming.Operation.COUNT_INCREMENT, selection = selection, feedback = feedback, failure = original) {
            val identity = displayed.countActionIdentity
            val onLocal = countObserver(habitId, identity, feedback)
            val outcome = if (onLocal == null) completionCoordinator.incrementCount(habitId, identity) { displayed.habit }
                else completionCoordinator.incrementCount(habitId, identity, onLocal) { displayed.habit }
            if (feedback != null) deliveryTiming?.await(feedback.order, Stage.BEFORE_PUBLICATION)
            if (countActions != null && displayed.countActionIdentity?.let(countActions::isCurrent) != true) return@launchCompletion
            if (!acceptCountButtonResult(displayed.habit.uuid, outcome.command, selection?.publication,
                    feedback = feedback, addition = outcome)) return@launchCompletion
            feedback?.progress(outcome.followUp)
            if (publishCompletionFollowUp(outcome, displayed.habit, prompt, displayed.countActionIdentity)) return@launchCompletion
            outcome.goalProgress?.let { progress -> onGoalReached(displayed.habit, progress) }
            outcome.metricPromptHabit?.let { habit ->
                com.dayforge.domain.service.afterCommittedAction {
                    if (displayed.countActionIdentity != null) metricCoordinator.showCountPrompt(displayed.countActionIdentity, habit.name, outcome.command, page = prompt)
                    else showBoundPostCheckInDialog(habitId, habit.name, prompt, habit.uuid)
                }
            }
        }
    }

    /**
     * Decrement count for a COUNTING habit.
     * Uses the shared completion coordinator for consistent behavior across habit screens.
     */
    fun decrementCount(habitId: Long, selection: com.dayforge.data.local.DatabaseObjectSelection? = null, feedback: CompanionAttempt? = null) {
        val original = CompletionFailureFeedback(completionFeedbackPage, selection?.publication, feedback)
        if (!acceptsRenderedInput(habitId, selection, failure = original)) return
        val displayed = topLevelHabitsWithChildren.value.flatMap { it.children }.find { it.habit.id == habitId } ?: run {
            if (selection != null) original.rejected(context, ::showCompletionError)
            return
        }
        launchCompletion(habitId, displayed.countActionIdentity, isCount = true,
            timing = com.dayforge.domain.service.CompletionActionTiming.Operation.COUNT_DECREMENT, selection = selection, feedback = feedback, failure = original) {
            val identity = displayed.countActionIdentity
            val onLocal = countObserver(habitId, identity, feedback)
            val outcome = completionCoordinator.decrementCount(habitId, identity, onLocal)
            if (countActions != null && displayed.countActionIdentity?.let(countActions::isCurrent) != true) return@launchCompletion
            if (!acceptCountButtonResult(displayed.habit.uuid, outcome.command, selection?.publication, feedback = feedback)) return@launchCompletion
            outcome.goalProgress?.let { progress -> onGoalReached(displayed.habit, progress) }
        }
    }

    // ========== Timer Operations ==========

    /**
     * Check if can start a timer. Returns result for UI to handle.
     *
     * @return StartTimerResult indicating whether to start, already completed, or has active timer
     */
    fun checkStartTimer(habitId: Long, targetMinutes: Int,
        selection: DatabaseObjectSelection? = null): StartTimerResult {
        if (databaseHost != null) {
            check(selection != null && selection.kind == DatabaseObjectSelection.Kind.HABIT && selection.id == habitId && selection.publication.belongsTo(databaseHost)) { "DATABASE_EPOCH_INPUT_REQUIRED" }
            check(selection.publication.isCurrentInMemory()) { "DATABASE_EPOCH_INPUT_EXPIRED" }
        }
        val currentTimer = (if (databaseHost == null) activeTimerState.value else activeTimerFrame.value?.value)

        // Check if there's an active timer for a different habit
        if (currentTimer != null && currentTimer.habitId != habitId) {
            return StartTimerResult.HasActiveTimer(currentTimer.habitId)
        }

        // Check if already completed today
        viewModelScope.launch {
            try { withRenderedInput(habitId, selection) {
            val todayStart = DateTimeUtils.startOfDayMillis()
            val todayEnd = DateTimeUtils.startOfNextDayMillis(todayStart)
            val completedSeconds = overviewReads.completedSeconds(
                habitId, java.time.LocalDate.now().toString(), todayStart, todayEnd
            )
            val targetSeconds = targetMinutes * 60

            if (completedSeconds >= targetSeconds) {
                // Already completed - UI should handle this
            }
            } } catch (error: Exception) { reportInputFailure(error) }
        }

        return StartTimerResult.Started
    }

    /**
     * Start a timer for a child habit.
     * Delegates to HabitTimerCoordinator for shared implementation.
     */
    fun startTimer(habitId: Long, targetMinutes: Int, selection: com.dayforge.data.local.DatabaseObjectSelection? = null) {
        if (!acceptsRenderedInput(habitId, selection)) return
        val authority = topLevelHabitsWithChildren.value.flatMap { it.children }
            .find { it.habit.id == habitId }?.timerAuthority
        launchCompletion(habitId, selection = selection) { verifiedHabit ->
            try { timerCoordinator.startTimer(habitId, targetMinutes, authority, expectedHabit = verifiedHabit) }
            catch (error: Exception) {
                if (error is kotlinx.coroutines.CancellationException) throw error
                Toast.makeText(context, com.dayforge.ui.actionFailureMessage(context, error), Toast.LENGTH_LONG).show()
            }
        }
    }

    /**
     * Pause the currently running timer.
     * Delegates to HabitTimerCoordinator for shared implementation.
     */
    fun pauseTimer(frame: DatabaseEpochValue<ActiveTimerState?>? = null) {
        if (databaseHost == null) { timerCoordinator.pauseTimer(activeTimerState.value); return }
        val value = captureInput {
            requireNotNull(frame) { "DATABASE_EPOCH_INPUT_REQUIRED" }.value
        } ?: return
        viewModelScope.launch {
            try {
                databaseHost.withSourceGraph(requireNotNull(frame).publication) { timerCoordinator.pauseTimer(value) }
            } catch (error: Exception) { reportInputFailure(error) }
        }
    }

    /**
     * Resume a paused timer.
     * Delegates to HabitTimerCoordinator for shared implementation.
     */
    fun resumeTimer(frame: DatabaseEpochValue<ActiveTimerState?>? = null) {
        if (databaseHost == null) { timerCoordinator.resumeTimer(activeTimerState.value); return }
        val value = captureInput {
            requireNotNull(frame) { "DATABASE_EPOCH_INPUT_REQUIRED" }.value
        } ?: return
        viewModelScope.launch {
            try {
                databaseHost.withSourceGraph(requireNotNull(frame).publication) { timerCoordinator.resumeTimer(value) }
            } catch (error: Exception) { reportInputFailure(error) }
        }
    }

    /**
     * Stop the currently running timer.
     * Delegates to HabitTimerCoordinator for shared implementation.
     */
    fun stopTimer(frame: DatabaseEpochValue<ActiveTimerState?>? = null) {
        val currentState = captureInput {
            if (databaseHost == null) activeTimerState.value
            else requireNotNull(frame) { "DATABASE_EPOCH_INPUT_REQUIRED" }.value
        } ?: return
        val prompt = metricCoordinator.capturePagePrompt(companionMetricRouting)
        launchCompletion(currentState.habitId, sourceEpoch = frame?.publication) {
            try {
                metricCoordinator.showPromptAfterTimerStop(timerCoordinator.stopTimer(currentState), currentState.authority, page = prompt)
            } catch (error: Exception) {
                if (error is kotlinx.coroutines.CancellationException) throw error
                Toast.makeText(context, com.dayforge.ui.actionFailureMessage(context, error), Toast.LENGTH_LONG).show()
            }
        }
    }

    /**
     * Check if a specific habit has the active timer.
     */
    fun isHabitTimerActive(habitId: Long): Boolean {
        return timerCoordinator.isHabitTimerActive((if (databaseHost == null) activeTimerState.value else activeTimerFrame.value?.value), habitId)
    }

    // ========== Battery Optimization ==========

    /**
     * Check if battery optimization guidance should be shown.
     */
    suspend fun shouldShowBatteryGuidance(): Boolean {
        return !preferencesManager.hasShownBatteryGuidance.first()
    }

    /**
     * Mark battery optimization guidance as shown.
     */
    suspend fun markBatteryGuidanceShown(selection: DatabaseObjectSelection? = null) {
        try {
            if (databaseHost == null) preferencesManager.setBatteryGuidanceShown()
            else databaseHost.withSelection(selection, DatabaseObjectSelection.Kind.HABIT) { preferencesManager.setBatteryGuidanceShown() }
        } catch (error: Exception) { reportInputFailure(error) }
    }

    // ========== Post-Check-In Dialog ==========

    /**
     * Called after a habit check-in to potentially show the metric recording dialog.
     */
    suspend fun checkAndShowPostCheckInDialog(habitId: Long, habitName: String,
        selection: com.dayforge.data.local.DatabaseObjectSelection? = null) {
        try { withRenderedInput(habitId, selection) { showBoundPostCheckInDialog(habitId, habitName) } }
        catch (error: Exception) { reportInputFailure(error) }
    }

    private suspend fun showBoundPostCheckInDialog(habitId: Long, habitName: String,
        page: com.dayforge.ui.metrics.CompletionPromptRequest? = null, expectedUuid: String? = null) {
        metricCoordinator.showPromptIfNeeded(habitId, habitName, page = page, expectedUuid = expectedUuid)
    }

    /**
     * Record a metric value from the post-check-in dialog.
     */
    suspend fun recordMetricValues(
        habitId: Long,
        values: List<MetricValueInput>,
        expectedEventUuid: String? = null,
        expectedTimerPrompt: com.dayforge.ui.metrics.TimerMetricPrompt? = null,
        expectedPreferenceClaim: com.dayforge.data.repository.HabitPreferenceClaim? = null,
        expectedFactPrompt: com.dayforge.ui.metrics.FactMetricPrompt? = null,
        frame: DatabaseEpochValue<LinkedMetricPromptState?>? = null,
        neverAskAgain: Boolean = false
    ): Boolean {
        // Establish diagnostics before acquiring the Host source lease or any command ticket.
        // Existing/recovered tickets are still acquired and consumed inside the original call.
        val record: suspend () -> Boolean = { withPromptInput(frame) {
            metricCoordinator.recordMetricValues(habitId, values, expectedEventUuid, expectedTimerPrompt,
                expectedFactPrompt = expectedFactPrompt, expectedPreferenceClaim = expectedPreferenceClaim, frame = frame,
                neverAskAgain = neverAskAgain)
        } }
        return if (expectedFactPrompt?.command == null) record()
        else com.dayforge.domain.service.CompletionActionTiming.withOperation(
            com.dayforge.domain.service.CompletionActionTiming.Operation.LINKED_METRICS, record)
    }

    internal suspend fun chooseTimerStop(state: LinkedMetricPromptState, frame: DatabaseEpochValue<LinkedMetricPromptState?>?, uuid: String) {
        try { withPromptInput(frame) { metricCoordinator.chooseTimerStop(state, frame, uuid) } }
        catch (error: Exception) { reportInputFailure(error) }
    }
    internal suspend fun finishSavedTimer(state: LinkedMetricPromptState, frame: DatabaseEpochValue<LinkedMetricPromptState?>?) {
        try { withPromptInput(frame) { metricCoordinator.finishSavedTimer(state, frame) } }
        catch (error: Exception) { reportInputFailure(error) }
    }
    internal suspend fun resolveLegacyTimer(state: LinkedMetricPromptState, frame: DatabaseEpochValue<LinkedMetricPromptState?>?) {
        try { withPromptInput(frame) { metricCoordinator.resolveLegacyTimer(state, frame) } }
        catch (error: Exception) { reportInputFailure(error) }
    }

    suspend fun continueSavedMetricDelivery(habitId: Long, prompt: com.dayforge.ui.metrics.FactMetricPrompt,
        frame: DatabaseEpochValue<LinkedMetricPromptState?>? = null): Boolean =
        com.dayforge.domain.service.CompletionActionTiming.withOperation(
            com.dayforge.domain.service.CompletionActionTiming.Operation.LINKED_METRICS) {
            withPromptInput(frame) { metricCoordinator.continueSavedMetricDelivery(habitId, prompt, frame) }
        }


    /**
     * Set "never ask again" preference for a habit's metric prompt.
     */
    suspend fun setNeverAskAgain(habitId: Long, value: Boolean, expectedEventUuid: String? = null,
        expectedTimerPrompt: com.dayforge.ui.metrics.TimerMetricPrompt? = null,
        expectedPreferenceClaim: com.dayforge.data.repository.HabitPreferenceClaim? = null,
        expectedFactPrompt: com.dayforge.ui.metrics.FactMetricPrompt? = null,
        frame: DatabaseEpochValue<LinkedMetricPromptState?>? = null) = withPromptInput(frame) {
        metricCoordinator.setNeverAskAgain(habitId, value, expectedEventUuid, expectedTimerPrompt,
            expectedFactPrompt = expectedFactPrompt, expectedPreferenceClaim = expectedPreferenceClaim, frame = frame)
    }

    /**
     * Dismiss the post-check-in dialog.
     */
    suspend fun dismissPostCheckInDialog(expected: LinkedMetricPromptState? = null,
        frame: DatabaseEpochValue<LinkedMetricPromptState?>? = null) = withPromptInput(frame) {
        metricCoordinator.closePrompt(expected, frame)
    }

    suspend fun skipPostCheckInDialog(habitId: Long, expectedEventUuid: String? = null,
        expectedTimerPrompt: com.dayforge.ui.metrics.TimerMetricPrompt? = null,
        expectedPreferenceClaim: com.dayforge.data.repository.HabitPreferenceClaim? = null,
        expectedFactPrompt: com.dayforge.ui.metrics.FactMetricPrompt? = null,
        frame: DatabaseEpochValue<LinkedMetricPromptState?>? = null) = withPromptInput(frame) {
        metricCoordinator.skipPrompt(habitId, expectedEventUuid, expectedTimerPrompt,
            expectedFactPrompt = expectedFactPrompt, expectedPreferenceClaim = expectedPreferenceClaim, frame = frame)
    }

    suspend fun refreshPostCheckInMetadata(frame: DatabaseEpochValue<LinkedMetricPromptState?>? = null) {
        run {
            try { withPromptInput(frame) { metricCoordinator.refreshPrompt(frame) } }
            catch (error: Exception) {
                if (error is kotlinx.coroutines.CancellationException) throw error
                android.widget.Toast.makeText(context, context.getString(com.dayforge.R.string.metric_error_record_failed,
                    error.message.orEmpty()), android.widget.Toast.LENGTH_LONG).show()
            }
        }
    }

    suspend fun savePostCheckInDraft(eventUuid: String, inputs: List<com.dayforge.ui.components.MetricInputState>,
        frame: DatabaseEpochValue<LinkedMetricPromptState?>? = null) = withPromptInput(frame) {
        metricCoordinator.savePromptDraft(eventUuid, inputs, frame)
    }

    // ========== Goal Completion Dialog Methods ==========

    /**
     * Called when a habit reaches its targetCycles.
     * Per TARGET-08: Shows goal completion dialog.
     *
     * @param habitId The ID of the habit that reached its target
     * @param progress The current progress (distinct days count)
     */
    private fun onGoalReached(habit: com.dayforge.data.local.entity.HabitEntity?, progress: Int) {
        lifecycleCoordinator.showGoalCompletion(habit, progress)
    }

    private suspend fun publishCompletionFollowUp(outcome: com.dayforge.domain.service.HabitCompletionOutcome,
        displayed: com.dayforge.data.local.entity.HabitEntity?,
        prompt: com.dayforge.ui.metrics.CompletionPromptRequest,
        countIdentity: com.dayforge.domain.model.CountActionIdentity? = null): Boolean {
        val snapshot = outcome.followUp
        if (snapshot == null) {
            check(displayed?.appearance == null || displayed.completionPolicy != "recurring" ||
                outcome.goalProgress == null && outcome.metricPromptHabit == null) { "COMPLETION_FOLLOW_UP_REQUIRED" }
            val progress = outcome.goalProgress
            if (progress != null && displayed != null && displayed.appearance == null) {
                val followUp: suspend () -> Unit = {
                    if (outcome.metricPromptHabit != null && metricCoordinator.isCurrentCompletionPrompt(prompt)) {
                        if (countIdentity != null) metricCoordinator.showCountPrompt(countIdentity, displayed.name, outcome.command, page = prompt)
                        else showBoundPostCheckInDialog(displayed.id, displayed.name, prompt, displayed.uuid)
                    }
                }
                val factId = outcome.checkChange?.takeIf { it.kind == com.dayforge.data.model.CheckFactChange.Kind.ADDED }?.factId
                if (databaseHost != null && displayed.completionPolicy != "one_and_done") {
                    lifecycleCoordinator.showLegacyGoalCompletion(displayed, progress, factId, outcome.command?.factUuid,
                        { metricCoordinator.isCurrentCompletionPrompt(prompt) }, followUp)
                } else lifecycleCoordinator.showGoalCompletion(displayed, progress, followUp)
                return true
            }
            return false
        }
        com.dayforge.domain.service.afterCommittedAction {
            if (outcome.goalProgress != null) lifecycleCoordinator.showGoalCompletion(snapshot,
                isCurrent = { metricCoordinator.isCurrentCompletionPrompt(prompt) }) { next, isCurrent ->
                if (outcome.metricPromptHabit != null) metricCoordinator.showCompletionPrompt(next, prompt, isCurrent, outcome.command)
            } else if (outcome.metricPromptHabit != null) metricCoordinator.showCompletionPrompt(snapshot, prompt, command = outcome.command)
        }
        return true
    }

    /**
     * Confirms goal completion, setting habit isActive = false.
     * Per TARGET-08: User can confirm to mark habit as complete.
     */
    fun confirmGoalCompletion(frame: DatabaseEpochValue<HabitGoalDialogState>? = null) {
        val captured = captureInput {
            if (databaseHost == null) {
                val id = lifecycleCoordinator.goalHabitId.value ?: return@captureInput null
                Triple(id, lifecycleCoordinator.captureGoalCompletion(complete = true), null)
            } else {
                val original = requireNotNull(frame) { "DATABASE_EPOCH_INPUT_REQUIRED" }
                Triple(requireNotNull(original.value.habitId), lifecycleCoordinator.captureGoalCompletion(true, original), original.publication)
            }
        } ?: return
        val (habitId, action, source) = captured
        launchCompletion(habitId, sourceEpoch = source) {
            if (action()) Toast.makeText(context, context.getString(R.string.toast_habit_completed), Toast.LENGTH_SHORT).show()
        }
    }

    /**
     * Dismisses the goal completion dialog without completing the habit.
     * Per TARGET-08: User can continue tracking if they dismiss.
     * Switches to LOOSE mode to prevent failure detection for the continued cycle.
     * Dialog will reappear on next goal-reaching check-in.
     */
    fun dismissGoalDialog(frame: DatabaseEpochValue<HabitGoalDialogState>? = null) {
        val captured = captureInput {
            if (databaseHost == null) {
                val id = lifecycleCoordinator.goalHabitId.value ?: return@captureInput null
                Triple(id, lifecycleCoordinator.captureGoalCompletion(complete = false), null)
            } else {
                val original = requireNotNull(frame) { "DATABASE_EPOCH_INPUT_REQUIRED" }
                Triple(requireNotNull(original.value.habitId), lifecycleCoordinator.captureGoalCompletion(false, original), original.publication)
            }
        } ?: return
        val (habitId, action, source) = captured
        launchCompletion(habitId, sourceEpoch = source) {
            action()
        }
    }

    // ========== Reactivation Dialog Methods ==========

    /**
     * Shows reactivation dialog for a failed habit.
     * Called when user taps on "已失败" status.
     */
    fun showReactivationDialog(habitId: Long, selection: com.dayforge.data.local.DatabaseObjectSelection? = null) {
        if (!acceptsRenderedInput(habitId, selection)) return
        val habit = findHabitById(habitId)
        viewModelScope.launch {
            try { withRenderedInput(habitId, selection) { lifecycleCoordinator.showReactivationDialog(habit) } }
            catch (error: Exception) {
                if (error is kotlinx.coroutines.CancellationException) throw error
                Toast.makeText(context, context.getString(R.string.restart_failed), Toast.LENGTH_SHORT).show()
            }
        }
    }

    /**
     * Confirms the captured restart; challenge profiles preserve history.
     */
    fun confirmReactivation(frame: DatabaseEpochValue<HabitReactivationDialogState>? = null) {
        val captured = captureInput {
            val habitId = if (databaseHost == null) lifecycleCoordinator.reactivationHabitId.value
                else requireNotNull(frame) { "DATABASE_EPOCH_INPUT_REQUIRED" }.value.habitId
            if (habitId == null) return@captureInput null
            val habit = findHabitById(habitId)
            val preserve = if (databaseHost == null) lifecycleCoordinator.reactivationPreservesHistory.value else requireNotNull(frame).value.preservesHistory
            val action = if (databaseHost == null) lifecycleCoordinator.captureReactivation(habit)
                else lifecycleCoordinator.captureReactivation(habit, requireNotNull(frame))
            Triple(habitId, preserve, action)
        } ?: return
        val (habitId, preservesHistory, confirmation) = captured
        launchCompletion(habitId, sourceEpoch = frame?.publication) {
            when (confirmation()) {
                ReactivationResult.SUCCESS -> Toast.makeText(context, context.getString(if (preservesHistory)
                    R.string.restart_completed else R.string.toast_habit_reactivated), Toast.LENGTH_SHORT).show()
                ReactivationResult.FAILURE -> Toast.makeText(context, context.getString(R.string.restart_failed), Toast.LENGTH_SHORT).show()
                ReactivationResult.NO_HABIT -> Unit
            }
        }
    }

    /**
     * Dismisses the reactivation dialog.
     */
    fun dismissReactivationDialog(frame: DatabaseEpochValue<HabitReactivationDialogState>? = null) {
        captureInput {
            val id = if (databaseHost == null) lifecycleCoordinator.reactivationHabitId.value
                else requireNotNull(frame) { "DATABASE_EPOCH_INPUT_REQUIRED" }.value.habitId
            if (id in busyHabitIds.value) return@captureInput
            if (databaseHost == null) lifecycleCoordinator.dismissReactivationDialog()
            else lifecycleCoordinator.dismissReactivationDialog(requireNotNull(frame))
        }
    }

    // ========== Habit Delete ==========

    /**
     * Delete a child habit.
     */
    fun deleteHabit(habit: HabitEntity, selection: com.dayforge.data.local.DatabaseObjectSelection? = null) {
        if (!acceptsRenderedInput(habit.id, selection)) return
        runDeletion(habit.id, selection) {
            deletionCoordinator.requestDeletion(habit)
        }
    }

    fun deleteHabitWithChildren(frame: DatabaseEpochValue<com.dayforge.domain.service.PendingHabitDeletion?>? = null) {
        val captured = captureInput {
            if (databaseHost == null) {
                val pending = deletionCoordinator.pendingDeletion.value ?: return@captureInput null
                pending.habit.id to suspend { deletionCoordinator.deleteWithChildren() }
            } else {
                val original = requireNotNull(frame) { "DATABASE_EPOCH_INPUT_REQUIRED" }
                val pending = requireNotNull(original.value) { "DATABASE_EPOCH_SELECTION_CHANGED" }
                pending.habit.id to deletionCoordinator.captureDeletion(original, withChildren = true)
            }
        } ?: return
        runDeletion(captured.first, sourceEpoch = frame?.publication) { captured.second() }
    }

    fun deleteHabitKeepChildren(frame: DatabaseEpochValue<com.dayforge.domain.service.PendingHabitDeletion?>? = null) {
        val captured = captureInput {
            if (databaseHost == null) {
                val pending = deletionCoordinator.pendingDeletion.value ?: return@captureInput null
                pending.habit.id to suspend { deletionCoordinator.deleteKeepingChildren() }
            } else {
                val original = requireNotNull(frame) { "DATABASE_EPOCH_INPUT_REQUIRED" }
                val pending = requireNotNull(original.value) { "DATABASE_EPOCH_SELECTION_CHANGED" }
                pending.habit.id to deletionCoordinator.captureDeletion(original, withChildren = false)
            }
        } ?: return
        runDeletion(captured.first, sourceEpoch = frame?.publication) { captured.second() }
    }

    fun dismissChildrenDialog(frame: DatabaseEpochValue<com.dayforge.domain.service.PendingHabitDeletion?>? = null) {
        captureInput {
            val pending = if (databaseHost == null) deletionCoordinator.pendingDeletion.value
                else requireNotNull(frame) { "DATABASE_EPOCH_INPUT_REQUIRED" }.value
            if (pending?.habit?.id in busyHabitIds.value) return@captureInput
            if (databaseHost == null) deletionCoordinator.dismissDeletion()
            else deletionCoordinator.dismissDeletion(requireNotNull(frame))
        }
    }

    private fun runDeletion(habitId: Long, selection: com.dayforge.data.local.DatabaseObjectSelection? = null,
        sourceEpoch: DatabaseEpochPublication? = selection?.publication, action: suspend () -> Unit) {
        launchCompletion(habitId, selection = selection, sourceEpoch = sourceEpoch) {
            try { action() } catch (error: Exception) {
                if (error is kotlinx.coroutines.CancellationException) throw error
                Toast.makeText(context, context.getString(R.string.goal_delete_failed, error.message), Toast.LENGTH_LONG).show()
            }
        }
    }

    // ========== Expand State Management ==========

    /**
     * Toggle expand state for a parent habit.
     * Persists the change to DataStore.
     */
    fun toggleParentExpand(uuid: String, selection: DatabaseObjectSelection? = null) {
        viewModelScope.launch {
            try {
                val change: suspend () -> Unit = {
                    val current = expandedParentUuids.value
                    preferencesManager.setExpandedParentUuids(if (uuid in current) current - uuid else current + uuid)
                }
                if (databaseHost == null) change()
                else databaseHost.withSelection(selection, DatabaseObjectSelection.Kind.HABIT) {
                    check(requireNotNull(selection).uuid == uuid) { "DATABASE_EPOCH_SELECTION_CHANGED" }
                    change()
                }
            } catch (error: Exception) { reportInputFailure(error) }
        }
    }

    // ========== Helper Methods ==========

    private fun findHabitById(habitId: Long): HabitEntity? {
        return topLevelHabitsWithChildren.value
            .flatMap { it.children }
            .find { it.habit.id == habitId }
            ?.habit
    }

}
