package com.dayforge.domain.service

import android.content.Context
import com.dayforge.data.local.DatabaseEpochPublication
import com.dayforge.data.local.DatabaseEpochValue
import com.dayforge.data.local.DatabaseRuntimeHost
import com.dayforge.data.local.TokenManager
import com.dayforge.data.local.entity.HabitEntity
import com.dayforge.data.model.FailMode
import com.dayforge.data.repository.HabitRepository
import com.dayforge.data.repository.WidgetFactSnapshot
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Shared goal-completion and reactivation state for habit list screens. */
class HabitLifecycleCoordinator private constructor(
    private val context: Context,
    private val fixedRepository: HabitRepository?,
    private val databases: DatabaseRuntimeHost?,
    private val stableTokens: TokenManager?
) {
    constructor(context: Context, habitRepository: HabitRepository) : this(context, habitRepository, null, null)
    @Inject internal constructor(@ApplicationContext context: Context, databases: DatabaseRuntimeHost,
        tokens: TokenManager) : this(context, null, databases, tokens)
    private val habitRepository get() = fixedRepository ?: requireNotNull(databases).boundGraph().habitRepository
    private val _goalFrames = MutableStateFlow<DatabaseEpochValue<HabitGoalDialogState>?>(null)
    internal val goalFrames = _goalFrames.asStateFlow()
    private val _reactivationFrames = MutableStateFlow<DatabaseEpochValue<HabitReactivationDialogState>?>(null)
    internal val reactivationFrames = _reactivationFrames.asStateFlow()

    private val _showGoalDialog = MutableStateFlow(false)
    val showGoalDialog: StateFlow<Boolean> = _showGoalDialog.asStateFlow()

    private val _goalHabitId = MutableStateFlow<Long?>(null)
    val goalHabitId: StateFlow<Long?> = _goalHabitId.asStateFlow()

    private val _goalProgress = MutableStateFlow(0)
    val goalProgress: StateFlow<Int> = _goalProgress.asStateFlow()

    private val _goalTarget = MutableStateFlow(0)
    val goalTarget: StateFlow<Int> = _goalTarget.asStateFlow()
    private class GoalRequest(val habit: HabitEntity, val progress: Int, val snapshot: WidgetFactSnapshot? = null,
        val followUp: (suspend (WidgetFactSnapshot, () -> Boolean) -> Unit)? = null,
        val publication: DatabaseEpochPublication? = null, val afterLegacyDecision: (suspend () -> Unit)? = null,
        val legacyFact: com.dayforge.data.local.entity.CompletionEntity? = null) {
        val choice = PendingHabitGoal(habit.name)
        val writes = Mutex()
    }
    private val queuedGoals = linkedMapOf<Long, GoalRequest>()
    private val preparingGoals = mutableMapOf<Long, Any>()
    private val _goalState = MutableStateFlow<HabitGoalDialogState?>(null)
    internal val goalState = _goalState.asStateFlow()
    private val presentationMonitor = Any()
    @Volatile private var blocked = false
    @Volatile private var goalRequest: GoalRequest? = null
    private val invalidator = object : com.dayforge.data.local.PersonalDataDisplayMemory.Listener {
        override fun transition(blocked: Boolean) {
            synchronized(presentationMonitor) {
                this@HabitLifecycleCoordinator.blocked = blocked
                clearGoalDialog()
                clearReactivationDialog()
            }
        }
    }

    private val _showReactivationDialog = MutableStateFlow(false)
    val showReactivationDialog: StateFlow<Boolean> = _showReactivationDialog.asStateFlow()

    private val _reactivationHabitId = MutableStateFlow<Long?>(null)
    val reactivationHabitId: StateFlow<Long?> = _reactivationHabitId.asStateFlow()

    private val _reactivationHabitName = MutableStateFlow("")
    val reactivationHabitName: StateFlow<String> = _reactivationHabitName.asStateFlow()
    @Volatile private var reactivationRequest: com.dayforge.data.repository.HabitReactivationRequest? = null
    private var reactivationGeneration = 0
    private var reactivationPublication: DatabaseEpochPublication? = null
    private val _reactivationPreservesHistory = MutableStateFlow(false)
    val reactivationPreservesHistory: StateFlow<Boolean> = _reactivationPreservesHistory.asStateFlow()

    init {
        if (databases == null) habitRepository.registerCompletionConsumer(invalidator)
        else requireNotNull(stableTokens).registerPersonalDisplay(invalidator)
    }
    private val graphRegistration = databases?.observeMemory(object : DatabaseRuntimeHost.MemoryListener {
        override fun transition(blocked: Boolean) {
            if (blocked) synchronized(presentationMonitor) {
                clearGoalDialog(); clearReactivationDialog()
                _goalFrames.value = null; _reactivationFrames.value = null
            }
        }
    })

    /** Original TokenManager source fence -> presentation monitor -> Host memory gate. */
    internal fun publishGoalDisplay(frame: DatabaseEpochValue<HabitGoalDialogState>?, assignment: () -> Unit): Boolean {
        fun assign() = synchronized(presentationMonitor) {
            if (_goalFrames.value !== frame || frame?.value?.show == true && blocked) false
            else if (frame == null) { assignment(); true } else frame.publication.publish(assignment)
        }
        return if (frame == null) assign() else frame.publication.withSourceFence(::assign)
    }
    internal fun publishReactivationDisplay(frame: DatabaseEpochValue<HabitReactivationDialogState>?, assignment: () -> Unit): Boolean {
        fun assign() = synchronized(presentationMonitor) {
            if (_reactivationFrames.value !== frame || frame?.value?.show == true && blocked) false
            else if (frame == null) { assignment(); true } else frame.publication.publish(assignment)
        }
        return if (frame == null) assign() else frame.publication.withSourceFence(::assign)
    }

    private fun publishGoalFrame(publication: DatabaseEpochPublication?) {
        val request = goalRequest
        val value = if (_showGoalDialog.value && request != null)
            HabitGoalDialogState(true, request.habit.id, request.progress, requireNotNull(request.habit.targetCycles),
                request.habit.uuid, request.habit.name, queuedGoals.values.filter { it !== request }.map { it.choice })
        else null
        _goalState.value = value
        _goalFrames.value = if (value != null && publication != null) DatabaseEpochValue(value, publication) else null
    }
    private fun publishReactivationFrame(publication: DatabaseEpochPublication?) {
        if (databases == null) return
        if (publication == null || !_showReactivationDialog.value) { _reactivationFrames.value = null; return }
        val value = HabitReactivationDialogState(true, _reactivationHabitId.value,
            _reactivationHabitName.value, _reactivationPreservesHistory.value, reactivationRequest?.habit?.uuid)
        _reactivationFrames.value = DatabaseEpochValue(value, publication)
    }

    fun showGoalCompletion(habit: HabitEntity?, progress: Int, afterDecision: (suspend () -> Unit)? = null) {
        check(habit?.appearance == null) { "COMPLETION_FOLLOW_UP_REQUIRED" }
        habit?.targetCycles ?: return
        synchronized(presentationMonitor) {
            if (blocked) return
            preparingGoals.remove(habit.id)
            retainGoal(GoalRequest(habit, progress, publication = databases?.currentPublication(),
                afterLegacyDecision = afterDecision))
        }
    }

    internal suspend fun showLegacyGoalCompletion(habit: HabitEntity, progress: Int, factId: Long?, factUuid: String?,
        isCurrent: () -> Boolean, followUp: suspend () -> Unit) {
        val publication = databases?.currentPublication()
        val fact = habitRepository.legacyGoalFact(habit, factId, factUuid)
        synchronized(presentationMonitor) {
            if (!blocked && isCurrent()) retainGoal(GoalRequest(habit, progress, publication = publication,
                legacyFact = fact, afterLegacyDecision = followUp))
        }
    }

    suspend fun showGoalCompletion(snapshot: WidgetFactSnapshot,
        isCurrent: () -> Boolean = { true },
        followUp: suspend (WidgetFactSnapshot, () -> Boolean) -> Unit) {
        val target = requireNotNull(snapshot.habit.targetCycles)
        check(snapshot.targetProgress >= target) { "COMPLETION_GOAL_CHANGED" }
        val request = GoalRequest(snapshot.habit, snapshot.targetProgress, snapshot, followUp, databases?.currentPublication())
        val identity = Any()
        synchronized(presentationMonitor) { if (blocked) return; preparingGoals[snapshot.habit.id] = identity }
        try {
            habitRepository.publishCompletion(snapshot, requireUnchangedProgress = true) {
                synchronized(presentationMonitor) {
                    if (!blocked && preparingGoals[snapshot.habit.id] === identity && isCurrent()) retainGoal(request)
                }
            }
        } finally {
            synchronized(presentationMonitor) {
                if (preparingGoals[snapshot.habit.id] === identity) preparingGoals.remove(snapshot.habit.id)
            }
        }
    }

    private fun retainGoal(request: GoalRequest) {
        queuedGoals[request.habit.id] = request
        val active = goalRequest?.let { queuedGoals[it.habit.id] } ?: request
        displayGoal(active)
    }

    private fun displayGoal(request: GoalRequest) {
        goalRequest = request
        publishGoal(request.habit, request.progress, requireNotNull(request.habit.targetCycles))
    }

    /** A menu row is the exact retained request. Revalidate its fact and round before selecting it. */
    internal suspend fun selectGoal(choice: PendingHabitGoal) {
        val request = synchronized(presentationMonitor) { queuedGoals.values.firstOrNull { it.choice === choice } } ?: return
        val select: suspend () -> Unit = {
            fun publish() = synchronized(presentationMonitor) {
                if (!blocked && queuedGoals[request.habit.id] === request) displayGoal(request)
            }
            if (request.snapshot != null) habitRepository.publishCompletion(request.snapshot, requireUnchangedProgress = true) { publish() }
            else if (request.legacyFact != null) {
                if (habitRepository.legacyGoalFact(request.habit, request.legacyFact.id, request.legacyFact.uuid) == request.legacyFact) publish()
            } else if (habitRepository.getHabitById(request.habit.id) == request.habit) publish()
        }
        if (databases == null) select() else databases.withSourceGraph(request.publication) { select() }
    }

    private fun publishGoal(habit: HabitEntity, progress: Int, target: Int) {
        _goalHabitId.value = habit.id
        _goalProgress.value = progress
        _goalTarget.value = target
        // Visibility is the commit signal consumed by the UI. Publish it only
        // after the dialog payload is complete.
        _showGoalDialog.value = true
        publishGoalFrame(goalRequest?.publication)
    }

    /** Capture before coroutine dispatch; an older button cannot adopt a newer dialog. */
    fun captureGoalCompletion(complete: Boolean): suspend () -> Boolean {
        check(databases == null) { "DATABASE_EPOCH_INPUT_REQUIRED" }
        val request = synchronized(presentationMonitor) { goalRequest.takeUnless { blocked } }
        return { applyGoal(request, complete) }
    }

    internal fun captureGoalCompletion(complete: Boolean,
        frame: DatabaseEpochValue<HabitGoalDialogState>): suspend () -> Boolean {
        val request = synchronized(presentationMonitor) {
            check(_goalFrames.value === frame && frame.value.show) { "DATABASE_EPOCH_SELECTION_CHANGED" }
            goalRequest.takeUnless { blocked }
        }
        return { applyGoal(request, complete) }
    }

    suspend fun confirmGoalCompletion(): Boolean {
        check(databases == null) { "DATABASE_EPOCH_INPUT_REQUIRED" }
        return applyGoal(goalRequest, true)
    }

    suspend fun dismissGoalDialog(habit: HabitEntity?) {
        check(databases == null) { "DATABASE_EPOCH_INPUT_REQUIRED" }
        val request = goalRequest ?: return
        if (habit != null) check(habit.id == request.habit.id && habit.uuid == request.habit.uuid) {
            "COMPLETION_GOAL_CHANGED"
        }
        applyGoal(request, false)
    }

    private suspend fun applyGoal(request: GoalRequest?, complete: Boolean): Boolean {
        if (request == null) return false
        return request.writes.withLock {
            if (databases == null) applyGoalInGraph(request, complete)
            else databases.withSourceGraph(request.publication) { applyGoalInGraph(request, complete) }
        }
    }

    private suspend fun applyGoalInGraph(request: GoalRequest?, complete: Boolean): Boolean {
        if (request == null || blocked || goalRequest !== request) return false
        val next = request.snapshot?.let { habitRepository.applyCompletionGoal(context, it, complete) }
        if (request.legacyFact != null) habitRepository.applyLegacyGoal(context, request.habit, request.legacyFact, complete)
        else if (request.snapshot == null) {
            if (complete) habitRepository.updateIsActive(request.habit.id, false, context, expectedHabitUuid = request.habit.uuid)
            else if (request.habit.failMode == FailMode.STRICT)
                habitRepository.updateFailMode(request.habit.id, FailMode.LOOSE, context, expectedHabitUuid = request.habit.uuid)
        }
        return afterCommittedAction {
            fun current() = synchronized(presentationMonitor) { !blocked && queuedGoals[request.habit.id] === request }
            if (!current()) return@afterCommittedAction false
            try {
                if (next != null) request.followUp?.invoke(next, ::current)
                else request.afterLegacyDecision?.invoke()
            } finally {
                synchronized(presentationMonitor) {
                    if (queuedGoals[request.habit.id] === request) {
                        queuedGoals.remove(request.habit.id)
                        val active = goalRequest?.let { queuedGoals[it.habit.id] } ?: queuedGoals.values.firstOrNull()
                        if (active != null) displayGoal(active) else resetGoalDisplay()
                    }
                }
            }
            true
        }
    }

    private fun clearGoalDialog() {
        queuedGoals.clear()
        preparingGoals.clear()
        resetGoalDisplay()
    }

    private fun resetGoalDisplay() {
        val publication = goalRequest?.publication
        goalRequest = null
        _showGoalDialog.value = false
        _goalHabitId.value = null
        _goalProgress.value = 0
        _goalTarget.value = 0
        publishGoalFrame(publication)
    }

    suspend fun showReactivationDialog(habit: HabitEntity?) {
        habit ?: return
        val publication = databases?.currentPublication()
        val generation = synchronized(presentationMonitor) { ++reactivationGeneration }
        val request = habitRepository.prepareReactivation(habit)
        synchronized(presentationMonitor) {
            if (blocked || generation != reactivationGeneration) return
            reactivationRequest = request
            reactivationPublication = publication
            _reactivationPreservesHistory.value = request.preservesHistory
            _reactivationHabitId.value = habit.id
            _reactivationHabitName.value = habit.name
            // Keep the visible state from exposing an empty/stale payload.
            _showReactivationDialog.value = true
            publishReactivationFrame(publication)
        }
    }

    /** Capture at the button click, not later when its coroutine is dispatched. */
    fun captureReactivation(habit: HabitEntity?): suspend () -> ReactivationResult {
        check(databases == null) { "DATABASE_EPOCH_INPUT_REQUIRED" }
        val request = reactivationRequest
        return { confirmReactivation(habit, request) }
    }

    internal fun captureReactivation(habit: HabitEntity?,
        frame: DatabaseEpochValue<HabitReactivationDialogState>): suspend () -> ReactivationResult {
        val request = synchronized(presentationMonitor) {
            check(_reactivationFrames.value === frame && frame.value.show) { "DATABASE_EPOCH_SELECTION_CHANGED" }
            reactivationRequest
        }
        return { confirmReactivation(habit, request, frame.publication) }
    }

    suspend fun confirmReactivation(habit: HabitEntity?): ReactivationResult {
        check(databases == null) { "DATABASE_EPOCH_INPUT_REQUIRED" }
        return confirmReactivation(habit, reactivationRequest)
    }

    private suspend fun confirmReactivation(habit: HabitEntity?,
        captured: com.dayforge.data.repository.HabitReactivationRequest?,
        publication: DatabaseEpochPublication? = null): ReactivationResult {
        val request = captured ?: return ReactivationResult.NO_HABIT
        val result = if (habit == null || habit.id != request.habit.id || habit.uuid != request.habit.uuid) {
            ReactivationResult.NO_HABIT
        } else {
            try {
                if (databases == null) habitRepository.reactivate(request, context)
                else databases.withSourceGraph(publication) { habitRepository.reactivate(request, context) }
                ReactivationResult.SUCCESS
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                ReactivationResult.FAILURE
            }
        }
        synchronized(presentationMonitor) { if (reactivationRequest === request) clearReactivationDialog() }
        return result
    }

    fun dismissReactivationDialog() {
        check(databases == null) { "DATABASE_EPOCH_INPUT_REQUIRED" }
        synchronized(presentationMonitor) { clearReactivationDialog() }
    }

    internal fun dismissReactivationDialog(frame: DatabaseEpochValue<HabitReactivationDialogState>) {
        synchronized(presentationMonitor) {
            if (_reactivationFrames.value === frame) clearReactivationDialog()
        }
    }

    private fun clearReactivationDialog() {
        val publication = reactivationPublication
        reactivationPublication = null
        reactivationGeneration++
        reactivationRequest = null
        _showReactivationDialog.value = false
        _reactivationHabitId.value = null
        _reactivationHabitName.value = ""
        _reactivationPreservesHistory.value = false
        publishReactivationFrame(publication)
    }
}

class PendingHabitGoal internal constructor(val habitName: String)

data class HabitGoalDialogState(val show: Boolean, val habitId: Long?, val progress: Int, val target: Int,
    val habitUuid: String? = null, val habitName: String? = null, val otherGoals: List<PendingHabitGoal> = emptyList())
data class HabitReactivationDialogState(val show: Boolean, val habitId: Long?, val habitName: String,
    val preservesHistory: Boolean, val habitUuid: String? = null)

enum class ReactivationResult {
    SUCCESS,
    FAILURE,
    NO_HABIT
}
