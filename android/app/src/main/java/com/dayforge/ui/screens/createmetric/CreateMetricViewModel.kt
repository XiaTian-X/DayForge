package com.dayforge.ui.screens.createmetric

import com.dayforge.domain.model.MetricWriteRules
import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.dayforge.R
import com.dayforge.data.local.dao.HabitDao
import com.dayforge.data.local.dao.MetricDao
import com.dayforge.data.local.entity.HabitEntity
import com.dayforge.data.local.entity.MetricEntity
import com.dayforge.data.repository.DuplicateMetricNameException
import com.dayforge.data.repository.MetricRepository
import com.dayforge.util.NumericInputUtils
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * UI state for the metric creation screen.
 *
 * Per D-04: Two-step creation process
 * Per D-05: Step 1 includes name, description, unit, decimalPlaces, targetDirection, targetValue
 * Per D-06: Step 2 includes icon, color (habit selection in 26-02)
 * Per D-07: Both steps can be navigated back
 */
data class CreateMetricUiState(
    // Step tracking
    val currentStep: Int = 1,

    // Basic info (Step 1)
    val name: String = "",
    val description: String = "",
    val unit: String = "",
    val isUnitCustom: Boolean = false,
    val customUnit: String = "",
    val decimalPlaces: Int = 0,
    val aggregationType: String = "average",  // "average" | "sum" | "by_time"
    val targetDirection: String? = null,  // "increase" | "decrease" | "range" | null
    val targetValueInput: String = "",    // String for UI input
    val targetValueUpperInput: String = "", // String for UI input (range upper bound)

    // Appearance (Step 2)
    val iconResId: Int = 1,  // Default to first icon (water)
    val colorHex: String = "#2196F3",
    val appearance: com.dayforge.domain.model.ObjectAppearance? = null,
    val creationAuthority: com.dayforge.data.repository.ObjectCreationAuthority? = null,

    // Habit links (for 26-02)
    val availableHabits: List<HabitEntity> = emptyList(),
    val selectedHabitIds: Set<Long> = emptySet(),
    val selectedHabitUuids: Map<Long, String> = emptyMap(),

    // Form state
    val isStepValid: Boolean = false,
    val isSaving: Boolean = false,
    val savedMetricId: Long? = null,

    // Dialog visibility
    val showIconPicker: Boolean = false,
    val showColorPicker: Boolean = false,
    val showUnitPicker: Boolean = false,
    val showDuplicateDialog: Boolean = false,

    // Error handling
    val errorMessage: String? = null
) {
    internal val targetInputsValid: Boolean
        get() = NumericInputUtils.validOptionalTargets(targetValueInput, targetValueUpperInput)
}

/**
 * ViewModel for creating metrics.
 *
 * Manages two-step creation flow with validation and persistence.
 */
@HiltViewModel
class CreateMetricViewModel private constructor(
    @param:ApplicationContext private val context: Context,
    private val fixedMetricRepository: MetricRepository?,
    private val fixedReads: com.dayforge.data.repository.CreationReadRepository?,
    private val databases: com.dayforge.data.local.DatabaseRuntimeHost?
) : ViewModel() {
    constructor(context: Context, metricRepository: MetricRepository, metricDao: MetricDao, habitDao: HabitDao) :
        this(context, metricRepository, com.dayforge.data.repository.CreationReadRepository(habitDao, metricDao), null)
    @Inject internal constructor(@ApplicationContext context: Context, databases: com.dayforge.data.local.DatabaseRuntimeHost) :
        this(context, null, null, databases)
    private val metricRepository get() = databases?.boundGraph()?.metricRepository ?: requireNotNull(fixedMetricRepository)
    private val reads get() = databases?.boundGraph()?.creationReadRepository ?: requireNotNull(fixedReads)

    private val expiredMessage = context.getString(R.string.database_view_expired)
    private val _uiState = com.dayforge.ui.CreationState(databases, CreateMetricUiState(),
        { CreateMetricUiState(errorMessage = expiredMessage) })
    val uiState: StateFlow<CreateMetricUiState> = _uiState.asStateFlow()

    internal fun beginSource(input: com.dayforge.data.local.DatabaseCreationInput) {
        _uiState.bind(input)
        input.authority?.let(::beginCreation)
    }

    fun beginCreation(authority: com.dayforge.data.repository.ObjectCreationAuthority) {
        val current = _uiState.value
        if (current.creationAuthority === authority) return
        check(current.creationAuthority == null && !current.isSaving && current.savedMetricId == null)
        _uiState.value = current.copy(creationAuthority = authority,
            appearance = com.dayforge.domain.model.ObjectAppearance(com.dayforge.domain.model.IconReference.Role("metric.default"),
                current.colorHex, "theme"))
    }

    fun updateAppearance(value: com.dayforge.domain.model.ObjectAppearance) {
        if (_uiState.value.creationAuthority == null) return
        _uiState.value = _uiState.value.copy(appearance = value, colorHex = value.accentColor, showIconPicker = false)
    }

    // Double-click prevention flag
    @Volatile
    private var isSavingInProgress = false

    // Lazy load flag for habits
    @Volatile
    private var hasLoadedHabits = false

    /**
     * Load available habits when user enters step 2 (habit linking step).
     * Lazy loading to avoid database query on ViewModel init.
     */
    fun loadHabitsIfNeeded() {
        if (!_uiState.isCurrent() || hasLoadedHabits) return
        hasLoadedHabits = true

        viewModelScope.launch {
            _uiState.withGraph(com.dayforge.data.local.DatabaseRuntimeHost.Work.OBSERVATION) {
                reads.habits().collect { habits ->
                    _uiState.value = _uiState.value.copy(availableHabits = habits)
                }
            }
        }
    }

    // ========== Step Navigation ==========

    private var pendingNameCheck: Job? = null

    fun goToStep(step: Int) {
        pendingNameCheck?.cancel()
        val initial = _uiState.value
        if (step == 1) {
            _uiState.value = initial.copy(currentStep = 1)
            return
        }
        if (step != 2 || initial.currentStep != 1 || !_uiState.isCurrent() ||
            !initial.targetInputsValid || !validateStep1(initial)) return

        val checkedName = initial.name.trim()
        pendingNameCheck = viewModelScope.launch {
            val existing = try {
                _uiState.withGraph { reads.metricByName(checkedName) }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                ensureActive()
                if (_uiState.isCurrent()) {
                    _uiState.value = _uiState.value.copy(errorMessage = com.dayforge.ui.actionFailureMessage(context, error))
                }
                return@launch
            }
            ensureActive()
            // The name check covers only its key. All other fields can still be edited while Room reads.
            val latest = _uiState.value
            if (!_uiState.isCurrent() || latest.currentStep != 1 || latest.creationAuthority !== initial.creationAuthority ||
                latest.name.trim() != checkedName || !latest.targetInputsValid || !validateStep1(latest)) return@launch
            if (existing != null) {
                _uiState.value = latest.copy(showDuplicateDialog = true)
            } else {
                _uiState.value = latest.copy(currentStep = 2, errorMessage = null)
                loadHabitsIfNeeded()
            }
        }
    }

    fun dismissDuplicateDialog() {
        _uiState.value = _uiState.value.copy(showDuplicateDialog = false)
    }

    // ========== Field Updates ==========

    fun updateName(name: String) {
        val current = _uiState.value
        if (name.trim() != current.name.trim()) pendingNameCheck?.cancel()
        val newState = current.copy(
            name = name,
            errorMessage = null
        )
        _uiState.value = newState.copy(
            isStepValid = validateCurrentStep(newState)
        )
    }

    fun updateDescription(description: String) {
        _uiState.value = _uiState.value.copy(description = description)
    }

    fun updateUnit(unit: String) {
        val isCustom = !unit.isNullOrEmpty() && !com.dayforge.ui.components.MetricUnits.isPreset(unit)
        val newState = _uiState.value.copy(
            unit = unit,
            isUnitCustom = isCustom,
            customUnit = if (isCustom) unit else "",
            showUnitPicker = false,
            errorMessage = null
        )
        _uiState.value = newState.copy(
            isStepValid = validateCurrentStep(newState)
        )
    }

    fun updateDecimalPlaces(places: Int) {
        _uiState.value = _uiState.value.copy(decimalPlaces = places)
    }

    fun updateAggregationType(type: String) {
        _uiState.value = _uiState.value.copy(aggregationType = type)
    }

    fun updateTargetDirection(direction: String?) {
        val newState = _uiState.value.copy(
            targetDirection = direction,
            // Clear target values if no direction
            targetValueInput = if (direction == null) "" else _uiState.value.targetValueInput,
            targetValueUpperInput = if (direction != "range") "" else _uiState.value.targetValueUpperInput
        )
        _uiState.value = newState
    }

    fun updateTargetValueInput(value: String) {
        val filtered = NumericInputUtils.editMetricTarget(value, _uiState.value.decimalPlaces)
        _uiState.value = _uiState.value.copy(targetValueInput = filtered)
    }

    fun updateTargetValueUpperInput(value: String) {
        val filtered = NumericInputUtils.editMetricTarget(value, _uiState.value.decimalPlaces)
        _uiState.value = _uiState.value.copy(targetValueUpperInput = filtered)
    }

    fun updateIcon(iconResId: Int) {
        if (_uiState.value.appearance != null) return
        val newState = _uiState.value.copy(
            iconResId = iconResId,
            showIconPicker = false
        )
        _uiState.value = newState.copy(
            isStepValid = validateCurrentStep(newState)
        )
    }

    fun updateColor(colorHex: String) {
        val newState = _uiState.value.copy(
            colorHex = colorHex,
            appearance = _uiState.value.appearance?.copy(accentColor = colorHex),
            showColorPicker = false
        )
        _uiState.value = newState.copy(
            isStepValid = validateCurrentStep(newState)
        )
    }

    // ========== Habit Selection ==========

    /**
     * Toggle habit selection for metric linking.
     * Per D-09: 0 selections is valid (metric is independent)
     */
    fun toggleHabitSelection(habitId: Long, expectedUuid: String? = null) {
        if (!_uiState.isCurrent()) return
        if (databases != null) require(expectedUuid != null) { "DATABASE_EPOCH_INPUT_REQUIRED" }
        val currentSelection = _uiState.value.selectedHabitIds
        val newSelection = if (habitId in currentSelection) {
            currentSelection - habitId
        } else {
            currentSelection + habitId
        }
        val identities = if (habitId in newSelection && expectedUuid != null)
            _uiState.value.selectedHabitUuids + (habitId to expectedUuid)
            else _uiState.value.selectedHabitUuids - habitId
        _uiState.value = _uiState.value.copy(selectedHabitIds = newSelection, selectedHabitUuids = identities)
    }

    // ========== Dialog Toggles ==========

    fun toggleIconPicker() {
        _uiState.value = _uiState.value.copy(
            showIconPicker = !_uiState.value.showIconPicker
        )
    }

    fun toggleColorPicker() {
        _uiState.value = _uiState.value.copy(
            showColorPicker = !_uiState.value.showColorPicker
        )
    }

    fun toggleUnitPicker() {
        _uiState.value = _uiState.value.copy(
            showUnitPicker = !_uiState.value.showUnitPicker
        )
    }

    // ========== Validation ==========

    private fun validateCurrentStep(state: CreateMetricUiState): Boolean {
        return when (state.currentStep) {
            1 -> validateStep1(state)
            2 -> validateStep2(state)
            else -> false
        }
    }

    /**
     * Validate Step 1: name and unit are required.
     */
    private fun validateStep1(state: CreateMetricUiState): Boolean {
        val nameValid = state.name.isNotBlank() && state.name.length <= 50
        val unitValid = state.unit.isNotBlank()
        return nameValid && unitValid
    }

    /**
     * Validate Step 2: icon and color are required (have defaults, so always valid).
     */
    private fun validateStep2(state: CreateMetricUiState): Boolean {
        // Icon and color have default values, so step 2 is always valid
        return true
    }

    // ========== Save ==========

    fun saveMetric() {
        if (!_uiState.isCurrent()) return
        // Prevent double-click
        if (isSavingInProgress || _uiState.value.savedMetricId != null) return

        val currentState = _uiState.value
        if (!currentState.targetInputsValid || !validateStep1(currentState) || !validateStep2(currentState)) return

        isSavingInProgress = true
        _uiState.value = currentState.copy(isSaving = true)

        viewModelScope.launch {
            try {
                _uiState.withGraph {
                // The repository checks the name in the same transaction as rows and links.
                val trimmedName = currentState.name.trim()

                // Pre-generate UUID for sync (D-08)
                val metricUuid = java.util.UUID.randomUUID().toString()

                val metric = MetricEntity(
                    name = trimmedName,
                    description = currentState.description.trim(),
                    unit = currentState.unit,
                    decimalPlaces = currentState.decimalPlaces,
                    aggregationType = currentState.aggregationType,
                    targetDirection = currentState.targetDirection,
                    targetValue = MetricWriteRules.parse(currentState.targetValueInput),
                    targetValueUpper = MetricWriteRules.parse(currentState.targetValueUpperInput),
                    iconResId = currentState.iconResId,
                    colorHex = currentState.colorHex,
                    isActive = true,
                    uuid = metricUuid,
                    appearance = currentState.appearance
                )

                val metricId = metricRepository.createMetric(metric, currentState.selectedHabitIds, currentState.creationAuthority,
                    expectedHabitUuids = currentState.selectedHabitUuids.takeIf { databases != null })

                _uiState.value = _uiState.value.copy(
                    isSaving = false,
                    savedMetricId = metricId,
                    showIconPicker = false,
                    showColorPicker = false,
                    showUnitPicker = false
                )
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                _uiState.value = _uiState.value.copy(isSaving = false)
                throw e
            } catch (_: DuplicateMetricNameException) {
                _uiState.value = _uiState.value.copy(
                    isSaving = false,
                    showDuplicateDialog = true
                )
            } catch (e: Exception) {
                _uiState.value = _uiState.value.copy(
                    isSaving = false,
                    errorMessage = context.getString(R.string.toast_save_failed, e.message)
                )
            } finally {
                isSavingInProgress = false
            }
        }
    }

    // ========== Utility ==========

    fun clearSavedMetric() {
        _uiState.value = _uiState.value.copy(savedMetricId = null)
    }

    fun resetState() {
        isSavingInProgress = false
        _uiState.value = CreateMetricUiState()
    }
}
