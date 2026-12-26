package com.dayforge.domain.service

import android.content.Context
import com.dayforge.data.local.DatabaseEpochValue
import com.dayforge.data.local.DatabaseRuntimeHost
import com.dayforge.data.local.LocalCoreWriteAccess
import com.dayforge.data.local.entity.HabitEntity
import com.dayforge.data.local.entity.TimeLogEntity
import kotlinx.coroutines.flow.Flow
import android.os.SystemClock
import com.dayforge.data.local.dao.TimeLogDao
import com.dayforge.data.repository.HabitRepository
import com.dayforge.domain.model.ActiveTimerState
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.stateIn
import javax.inject.Inject
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.emitAll
import android.util.Log
import kotlinx.coroutines.CancellationException

/**
 * Shared active timer state provider extracted from DashboardViewModel and NestedViewModel.
 * Provides a StateFlow that updates every second for running timers.
 */
class ActiveTimerStateProvider private constructor(
    private val fixedTimeLogDao: TimeLogDao?,
    private val fixedHabitRepository: HabitRepository?,
    private val context: Context,
    private val timerWriter: com.dayforge.data.repository.NextTimerWriter?,
    private val databases: DatabaseRuntimeHost?
) {
    constructor(timeLogDao: TimeLogDao, habitRepository: HabitRepository, context: Context,
        timerWriter: com.dayforge.data.repository.NextTimerWriter? = null) :
        this(timeLogDao, habitRepository, context, timerWriter, null)
    @Inject internal constructor(@ApplicationContext context: Context, databases: DatabaseRuntimeHost) :
        this(null, null, context, null, databases)

    internal fun observeFrames(): Flow<DatabaseEpochValue<ActiveTimerState?>> = requireNotNull(databases).observe { graph ->
        // The source is owned by this actual graph. No old stateIn replay is tagged afresh,
        // and no external ViewModel-scope sharing job outlives the Host observation lease.
        graph.activeTimerStateProvider.source()
    }

    /**
     * Active timer state for real-time UI updates.
     * Uses a ticker flow to emit updates every second for running timers.
     * Combines active TimeLogEntity with habit data to provide target minutes.
     */
    fun observe(scope: CoroutineScope): StateFlow<ActiveTimerState?> {
        check(databases == null) { "DATABASE_EPOCH_INPUT_REQUIRED" }
        return source().stateIn(scope,
            SharingStarted.WhileSubscribed(stopTimeoutMillis = 1_000, replayExpirationMillis = 0), null)
    }

    private data class Publication(val log: TimeLogEntity?, val habit: HabitEntity?, val access: LocalCoreWriteAccess?)

    private fun source(): Flow<ActiveTimerState?> = flow {
        // A new subscription starts without any prior authority. Only an actual
        // business publication may retry a missing proof for the same binding.
        val publications = combine(
            requireNotNull(fixedTimeLogDao).getActiveTimeLogFlow(),
            requireNotNull(fixedHabitRepository).allHabits,
            timerWriter?.accessChanges ?: flowOf(null)
        ) { log, habits, access ->
            Publication(log, log?.let { active -> habits.find { it.id == active.habitId } }, access)
        }
        val ticks = flow {
            while (true) {
                emit(SystemClock.elapsedRealtime())
                delay(1000)
            }
        }
        var lastBinding: Publication? = null
        var unavailable: Publication? = null
        var authority: com.dayforge.domain.model.TimerActionAuthority? = null
        var legacyClaim: com.dayforge.data.repository.LegacyWidgetTimerClaim? = null
        var policy: com.dayforge.data.api.dto.TimerStartPolicy? = null
        emitAll(combine(publications, ticks) { source, _ ->
            val (activeLog, habit, access) = source
            if (activeLog == null || habit == null || habit.appearance != null && access == null) {
                lastBinding = null
                unavailable = null
                authority = null
                legacyClaim = null
                policy = null
                return@combine null
            }
            // Structural equality reuses a verified binding. Referential equality
            // distinguishes another Room emission from a tick of the same publication.
            if (source != lastBinding || unavailable != null && unavailable !== source) {
                unavailable = null
                lastBinding = source
                authority = null
                legacyClaim = null
                policy = null
                try {
                    if (habit.appearance == null) {
                        legacyClaim = timerWriter?.captureLegacyForDisplay(habit, activeLog)?.takeIf {
                            access != null && it.identity.session() == access.session &&
                                it.identity.deviceId == access.capturedDeviceId &&
                                it.identity.habitId == habit.id && it.identity.habitUuid == habit.uuid &&
                                it.sessionUuid == activeLog.uuid && it.nextSequence == activeLog.timerNextCommandSequence
                        }
                    } else {
                        authority = timerWriter?.capture(activeLog.habitId)?.takeIf {
                            access != null && it.session() == access.session && it.deviceId == access.capturedDeviceId &&
                                it.habitUuid == habit.uuid && it.sessionUuid == activeLog.uuid &&
                                it.nextSequence == activeLog.timerNextCommandSequence
                        }
                        if (authority != null) policy = timerWriter?.policy(activeLog.habitId, activeLog.uuid)
                    }
                } catch (error: Exception) {
                    if (error is CancellationException) throw error
                    // Retain persisted work, withhold controls, and retry on a fresh source publication.
                    // Never terminate stateIn or fall back to the newly edited target.
                    Log.w("ActiveTimerState", "Timer display proof unavailable", error)
                    authority = null
                    legacyClaim = null
                    policy = null
                }
            }
            if (habit.appearance != null && (authority == null || policy == null)) {
                unavailable = source
                return@combine null
            }
            // Legacy devices retain their elapsed readout while action controls are unavailable.
            if (habit.appearance == null && timerWriter != null && legacyClaim == null) unavailable = source
            val targetMinutes = policy?.targetSeconds?.div(60) ?: habit.targetValue

            val elapsedSeconds = TimerElapsedCalculator.elapsedSeconds(activeLog, context)

            ActiveTimerState(
                habitId = activeLog.habitId,
                elapsedSeconds = elapsedSeconds,
                isPaused = activeLog.isPaused,
                targetMinutes = targetMinutes,
                isCountdown = policy?.isCountdown ?: habit.isCountdown,
                authority = authority,
                legacyClaim = legacyClaim
            )
        })
    }
}
