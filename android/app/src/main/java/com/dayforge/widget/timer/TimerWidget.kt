package com.dayforge.widget.timer

import com.dayforge.widget.base.DeviceWidgetTheme
import android.content.Context
import android.os.SystemClock
import android.util.Log
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.graphics.toColorInt
import androidx.datastore.preferences.core.*
import androidx.glance.*
import androidx.glance.action.ActionParameters
import androidx.glance.action.actionParametersOf
import androidx.glance.appwidget.*
import androidx.glance.appwidget.action.actionRunCallback
import androidx.glance.appwidget.action.actionStartActivity
import androidx.glance.appwidget.cornerRadius
import androidx.glance.appwidget.state.getAppWidgetState
import androidx.glance.appwidget.state.updateAppWidgetState
import androidx.glance.layout.*
import androidx.glance.text.FontWeight
import androidx.glance.text.Text
import androidx.glance.text.TextStyle
import androidx.glance.unit.ColorProvider
import androidx.glance.action.clickable
import com.dayforge.data.local.HabitDatabase
import com.dayforge.domain.service.ScheduleValidator
import com.dayforge.domain.service.TimerElapsedCalculator
import com.dayforge.util.DateTimeUtils
import com.dayforge.widget.WidgetFailureChecker
import com.dayforge.widget.base.StatusLabels
import com.dayforge.widget.base.WidgetColorResolver
import com.dayforge.widget.base.WidgetEmptyStates
import com.dayforge.widget.checkin.ReactivationActivity
import com.dayforge.di.DeviceThemeControllerEntryPoint
import com.dayforge.R
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first

/**
 * 2x2 Timer Widget for TIMER habits with state-based display.
 *
 * Layout per UI-SPEC.md:
 * - Top: Habit name (12sp, white, center)
 * - Middle: Timer display based on state (RUNNING/PAUSED/NOT_RUNNING)
 * - Bottom: "已完成" text or CheckCircle indicator when isCompleted
 *
 * Display formats (match CompletionButton in app):
 * - RUNNING: "MM:SS / X分钟"
 * - PAUSED: "MM:SS / X分钟 (已暂停)"
 * - NOT_RUNNING: "X/Y 分钟" (accumulatedMinutes/targetMinutes)
 */
class TimerWidget : GlanceAppWidget() {

    companion object {
        private const val TAG = "TimerWidget"

        const val PREFS_NAME = "timer_widget_prefs"
        const val PREF_HABIT_ID_PREFIX = "habit_id_"

        // Glance DataStore keys
        val HABIT_ID_KEY = longPreferencesKey("habitId")
        val HABIT_NAME_KEY = stringPreferencesKey("habitName")
        val COLOR_HEX_KEY = stringPreferencesKey("colorHex")
        val TARGET_MINUTES_KEY = intPreferencesKey("targetMinutes")
        val ACCUMULATED_SECONDS_KEY = intPreferencesKey("accumulatedSeconds")
        val TIMER_STATE_KEY = stringPreferencesKey("timerState")  // "RUNNING", "PAUSED", "NOT_RUNNING"
        val ELAPSED_SECONDS_KEY = intPreferencesKey("elapsedSeconds")
        internal val TICK_PLAN_KEY = stringPreferencesKey("timerTickPlan")
        internal val TICK_LOG_HASH_KEY = stringPreferencesKey("timerTickLogHash")
        internal val TICK_DATE_KEY = stringPreferencesKey("timerTickDate")
        internal val TICK_ZONE_KEY = stringPreferencesKey("timerTickZone")
        internal val TICK_COMPLETED_SECONDS_KEY = intPreferencesKey("timerTickCompletedSeconds")
        val IS_COMPLETED_KEY = booleanPreferencesKey("isCompleted")
        val DATA_LOADED_KEY = booleanPreferencesKey("dataLoaded")
        val READ_FAILED_KEY = booleanPreferencesKey("timerReadFailed")
        val ACTION_PROOF_KEY = stringPreferencesKey("timerActionProof")
        val LEGACY_ACTION_PROOF_KEY = stringPreferencesKey("legacyTimerActionProof")
        val LEGACY_RESTART_PROOF_KEY = stringPreferencesKey("legacyRestartProof")
        val IS_DELETED_KEY = booleanPreferencesKey("isDeleted")
        val APP_WIDGET_ID_KEY = intPreferencesKey("appWidgetId")
        val IS_ACTIVE_KEY = booleanPreferencesKey("isActive")
        val IS_COUNTDOWN_KEY = booleanPreferencesKey("isCountdown")
        val REMAINING_SECONDS_KEY = intPreferencesKey("remainingSeconds")
        val SHOW_METRIC_PROMPT_KEY = booleanPreferencesKey("showMetricPrompt")  // Whether to show record button
        // 新增状态字段
        val IS_CHECKIN_ALLOWED_KEY = booleanPreferencesKey("isCheckInAllowed")
        val NEXT_CHECKIN_DATE_KEY = stringPreferencesKey("nextCheckInDate")
        val HAS_FAILED_KEY = booleanPreferencesKey("hasFailed")
        val IS_GOAL_REACHED_KEY = booleanPreferencesKey("isGoalReached")
        val TARGET_PROGRESS_KEY = intPreferencesKey("targetProgress")
        val TARGET_CYCLES_KEY = intPreferencesKey("targetCycles")
        // Pre-computed colors for widget rendering (per WIDGET-COLOR-01, WIDGET-COLOR-06)
        val BACKGROUND_COLOR_KEY = intPreferencesKey("backgroundColor")
        val TEXT_COLOR_KEY = intPreferencesKey("textColor")

        /**
         * Refreshes widget data from the database.
         *
         * Steps:
         * 1. Query habit by ID from HabitDatabase.habitDao().getVisibleHabitById(habitId)
         * 2. If habit is null, set IS_DELETED_KEY = true and return
         * 3. Query active timer: timeLogDao.getActiveTimeLogForHabit(habitId)
         * 4. Calculate timer state:
         *    - If activeTimer != null and !activeTimer.isPaused -> RUNNING
         *    - If activeTimer != null and activeTimer.isPaused -> PAUSED
         *    - Else -> NOT_RUNNING
         * 5. Calculate elapsed seconds if timer active (use System.currentTimeMillis() - startTime, accounting for pausedAt)
         * 6. Calculate today's accumulated seconds through TimerProgressCalculator's day-allocation-aware query
         * 7. Check completion: accumulatedSeconds >= targetMinutes * 60
         * 8. Write all values to Glance state via updateAppWidgetState
         */
        suspend fun refreshWidgetData(context: Context, glanceId: GlanceId, habitId: Long? = null) {
            com.dayforge.di.WidgetEntryPoint.from(context).configurationWorkflow().refresh(
                com.dayforge.domain.service.WidgetConfigurationKind.TIMER, glanceId, habitId)
        }

        internal suspend fun refreshWidgetDataInScope(context: Context, glanceId: GlanceId, habitId: Long,
            publication: com.dayforge.data.repository.WidgetDisplayPublisher.Publication): Boolean =
            com.dayforge.di.WidgetEntryPoint.withGraph(context) { refreshInGraph(context, glanceId, habitId, publication) }
        private suspend fun refreshInGraph(context: Context, glanceId: GlanceId, habitId: Long,
            publication: com.dayforge.data.repository.WidgetDisplayPublisher.Publication): Boolean {
            val appContext = context.applicationContext
            val database = com.dayforge.di.WidgetEntryPoint.database(appContext)
            var publishingDisplay = false
            try {
                val visibleHabit = database.habitDao().getVisibleHabitById(habitId)
                if (visibleHabit == null) {
                    return publication {
                        publishingDisplay = true
                        updateAppWidgetState(appContext, glanceId) { prefs ->
                            publication.stampFrame(prefs)
                            clearActionAndTickState(prefs)
                            prefs[HABIT_ID_KEY] = habitId
                            prefs[IS_DELETED_KEY] = true
                            prefs[DATA_LOADED_KEY] = true
                            prefs[READ_FAILED_KEY] = false
                        }
                    }
                }
                if (visibleHabit.appearance != null) {
                    val published = com.dayforge.di.WidgetEntryPoint.from(appContext).timerWriter()
                        .renderWidgetDisplaySnapshot(visibleHabit, publication::isCurrentWhileAccountLocked) { snapshot ->
                            publishingDisplay = true
                            writeWidgetState(appContext, glanceId, habitId, snapshot.habit, snapshot, publication)
                        }
                    if (published) return true
                    publication { publishingDisplay = true; writeReadFailure(appContext, glanceId, habitId, publication) }
                    return false
                }
                // v4 sources are prepared outside the lock; typed healthy snapshots still
                // keep NextTimerWriter's stronger lock through all reads and display IO.
                val display = prepareWidgetState(appContext, glanceId, habitId, visibleHabit, null, publication,
                    publication.legacyRestartClaim(visibleHabit))
                return publication { publishingDisplay = true; display() }
            } catch (error: Exception) {
                if (error is CancellationException || publishingDisplay) throw error
                Log.w(TAG, "Timer widget original policy unavailable", error)
                publication { writeReadFailure(appContext, glanceId, habitId, publication) }
                return false
            }
        }

        private fun clearActionAndTickState(prefs: MutablePreferences) {
            prefs.remove(ACTION_PROOF_KEY)
            prefs.remove(LEGACY_ACTION_PROOF_KEY)
            prefs.remove(LEGACY_RESTART_PROOF_KEY)
            prefs.remove(TICK_PLAN_KEY); prefs.remove(TICK_LOG_HASH_KEY)
            prefs.remove(TICK_DATE_KEY); prefs.remove(TICK_ZONE_KEY); prefs.remove(TICK_COMPLETED_SECONDS_KEY)
        }

        private suspend fun writeReadFailure(context: Context, glanceId: GlanceId, habitId: Long,
            publication: com.dayforge.data.repository.WidgetDisplayPublisher.Publication) {
            updateAppWidgetState(context, glanceId) { prefs ->
                publication.stampFrame(prefs)
                clearActionAndTickState(prefs)
                prefs[HABIT_ID_KEY] = habitId
                prefs[DATA_LOADED_KEY] = false
                prefs[READ_FAILED_KEY] = true
                prefs[IS_DELETED_KEY] = false
            }
        }

        /** False requests a normal full refresh; ticks never synthesize a new action claim. */
        internal suspend fun refreshElapsedWidgetData(context: Context, glanceId: GlanceId, habitId: Long): Boolean =
            com.dayforge.di.WidgetEntryPoint.withGraph(context) { refreshElapsedInGraph(context, glanceId, habitId) }
        private suspend fun refreshElapsedInGraph(context: Context, glanceId: GlanceId, habitId: Long): Boolean {
            val appContext = context.applicationContext
            val bound = com.dayforge.di.WidgetEntryPoint.from(appContext).configurationWorkflow()
                .bound(com.dayforge.domain.service.WidgetConfigurationKind.TIMER, glanceId) ?: return false
            val selected = bound.habit ?: return false
            // A ticker for another habit has nothing to update on this configured instance.
            if (selected.id != habitId) return true
            val publication = bound.publication
            val previous = TimerWidget().getAppWidgetState<Preferences>(appContext, glanceId)
            // A partial elapsed update must never attach fresh ownership to old cached names/stats.
            if (!publication.ownsFrame(previous)) return false
            if (previous[HABIT_ID_KEY] != habitId || previous[DATA_LOADED_KEY] != true ||
                previous[READ_FAILED_KEY] == true || previous[IS_DELETED_KEY] == true) return false
            val database = com.dayforge.di.WidgetEntryPoint.database(appContext)
            val habit = database.habitDao().getVisibleHabitById(habitId) ?: return false
            // v4 has no retained-proof audit; keep its original loader and display semantics.
            if (habit.appearance == null) {
                return refreshWidgetDataInScope(appContext, glanceId, habitId, publication)
            }
            if (previous[TICK_DATE_KEY] != DateTimeUtils.today().toString() ||
                previous[TICK_ZONE_KEY] != java.time.ZoneId.systemDefault().id) return false
            val plan = previous[TICK_PLAN_KEY] ?: return false
            val logHash = previous[TICK_LOG_HASH_KEY] ?: return false
            val completed = previous[TICK_COMPLETED_SECONDS_KEY] ?: return false
            val proof = previous[ACTION_PROOF_KEY] ?: return false
            var publishingDisplay = false
            var written = false
            try {
                val claim = WidgetTimerAction.decode(proof)
                if (claim.habitId != habitId || claim.authority.sessionUuid == null) return false
                com.dayforge.di.WidgetEntryPoint.from(appContext).timerWriter()
                    .renderWidgetTick(habitId, plan, logHash, claim.authority) { log, original ->
                        if (!publication.isCurrentWhileAccountLocked()) return@renderWidgetTick
                        publishingDisplay = true
                        val policy = WidgetTimerPolicy.read(habit, log, original)
                        val elapsed = policy.elapsed(TimerElapsedCalculator.elapsedSeconds(log, appContext))
                        val accumulated = Math.addExact(completed, elapsed)
                        updateAppWidgetState(appContext, glanceId) { prefs ->
                            // Do not overwrite a full refresh published while awaiting the account lock.
                            if (prefs.toPreferences() == previous &&
                                previous[TICK_DATE_KEY] == DateTimeUtils.today().toString() &&
                                previous[TICK_ZONE_KEY] == java.time.ZoneId.systemDefault().id) {
                                prefs[ELAPSED_SECONDS_KEY] = elapsed
                                prefs[ACCUMULATED_SECONDS_KEY] = accumulated
                                prefs[REMAINING_SECONDS_KEY] = policy.remaining(log, completed, elapsed)
                                prefs[IS_COMPLETED_KEY] = accumulated >= policy.targetSeconds
                                written = true
                            }
                        }
                    }
            } catch (error: Exception) {
                if (error is CancellationException || publishingDisplay) throw error
                Log.w(TAG, "Timer tick original unavailable", error)
                publication {
                    updateAppWidgetState(appContext, glanceId) { prefs ->
                        if (prefs.toPreferences() == previous) {
                            prefs[DATA_LOADED_KEY] = false
                            prefs[READ_FAILED_KEY] = true
                            clearActionAndTickState(prefs)
                        }
                    }
                }
            }
            return written
        }

        private suspend fun writeWidgetState(context: Context, glanceId: GlanceId, habitId: Long,
            habit: com.dayforge.data.local.entity.HabitEntity,
            snapshot: com.dayforge.data.repository.WidgetTimerDisplaySnapshot?,
            publication: com.dayforge.data.repository.WidgetDisplayPublisher.Publication) {
            prepareWidgetState(context, glanceId, habitId, habit, snapshot, publication)()
        }

        private suspend fun prepareWidgetState(context: Context, glanceId: GlanceId, habitId: Long,
            habit: com.dayforge.data.local.entity.HabitEntity,
            snapshot: com.dayforge.data.repository.WidgetTimerDisplaySnapshot?,
            publication: com.dayforge.data.repository.WidgetDisplayPublisher.Publication,
            legacyIdentity: com.dayforge.data.repository.LegacyWidgetRestartClaim? = null): suspend () -> Unit {
            val appContext = context.applicationContext
            val database = com.dayforge.di.WidgetEntryPoint.database(appContext)
            val timeLogDao = database.timeLogDao()
            val activeTimer = snapshot?.activeLog ?: if (snapshot == null) timeLogDao.getActiveTimeLogForHabit(habitId) else null
            val legacyClaim = legacyIdentity?.let {
                com.dayforge.di.WidgetEntryPoint.from(appContext).timerWriter().captureLegacyWidget(it, activeTimer)
            }
            val legacyProof = legacyIdentity?.encode()
            val policy = WidgetTimerPolicy.read(habit, activeTimer, snapshot?.policy)
            val targetMinutes = policy.targetMinutes
            val isCountdown = policy.isCountdown
            val targetSeconds = policy.targetSeconds

            // Determine timer state
            val timerState: String
            var elapsedSeconds = 0

            when {
                activeTimer != null && !activeTimer.isPaused -> {
                    timerState = "RUNNING"
                    val rawElapsed = TimerElapsedCalculator.elapsedSeconds(activeTimer, context)
                    // Clamp to safe limit to prevent abnormal display from system date changes
                    elapsedSeconds = policy.elapsed(rawElapsed)
                }
                activeTimer != null && activeTimer.isPaused -> {
                    timerState = "PAUSED"
                    val rawElapsed = TimerElapsedCalculator.elapsedSeconds(activeTimer, context)
                    // Clamp to safe limit
                    elapsedSeconds = policy.elapsed(rawElapsed)
                }
                else -> {
                    timerState = "NOT_RUNNING"
                    elapsedSeconds = 0
                }
            }

            // Calculate today's accumulated seconds (completed sessions only)
            // Use local timezone to match how TimeLogEntity.date is stored
            val today = DateTimeUtils.startOfDayMillis()
            val tomorrow = DateTimeUtils.startOfNextDayMillis(today)

            // Add current session elapsed time to accumulated if timer is running/paused
            val accumulatedFromCompleted = snapshot?.projection?.todaySeconds?.coerceAtMost(Int.MAX_VALUE.toLong())?.toInt() ?: timeLogDao.getCompletedDurationSecondsForDate(
                habitId, java.time.LocalDate.now().toString(), today, tomorrow
            )
            val accumulatedSeconds = if (timerState != "NOT_RUNNING") {
                accumulatedFromCompleted + elapsedSeconds
            } else {
                accumulatedFromCompleted
            }

            // Check completion
            val isCompleted = accumulatedSeconds >= targetSeconds

            val entry = com.dayforge.di.WidgetEntryPoint.from(appContext)
            val pendingHabits = publication.session?.let { session ->
                entry.preferencesManager().pendingMetricHabitUuids(session, setOf(habit.uuid)).first()
            }.orEmpty()
            // The typed renderer already owns the account lock through publication.
            val timerStops = if (snapshot != null) entry.timerWriter().pendingMetricStopsWhileAccountLocked(habit.id)
                else entry.timerWriter().pendingMetricStops(habit.id)
            val showMetricPrompt = timerStops.any { !it.goalPending } || (isCompleted && habit.uuid in pendingHabits)

            // Calculate remaining seconds for countdown mode
            val remainingSeconds = policy.remaining(activeTimer, accumulatedFromCompleted, elapsedSeconds)

            // 新增状态计算
            val isCheckInAllowed = ScheduleValidator.isCheckInAllowedToday(habit.schedule, habit.createdAt)
            val nextCheckInDate = if (!isCheckInAllowed) {
                ScheduleValidator.getNextCheckInDate(habit.schedule, habit.createdAt).toString()
            } else ""

            // Target progress - count days where timer target was met
            val targetProgress = if (habit.targetCycles != null) {
                snapshot?.projection?.qualifiedDayCount ?: timeLogDao.getTargetMetDayCount(habit.id, targetSeconds)
            } else 0
            // 目标完成：进度达标且习惯已被停用（用户点击了"确认完成"）
            val isGoalReached = habit.targetCycles != null && targetProgress >= habit.targetCycles && !habit.isActive

            // 失败状态判定
            val hasFailed = snapshot?.projection?.hasFailed ?: WidgetFailureChecker.checkFailure(habit, database)

            // Pre-compute widget colors using WidgetColorResolver
            // Per WIDGET-COLOR-01, WIDGET-COLOR-06: Colors must be pre-calculated before rendering
            return suspend {
                val themes = DeviceThemeControllerEntryPoint.from(appContext).themeController()
                val widgetColorResolver = WidgetColorResolver(appContext, themes)
                val resolvedColors = widgetColorResolver.resolveWidgetColors(habit.colorHex)

                // Write all values to Glance state
                updateAppWidgetState(appContext, glanceId) { prefs ->
                    publication.stampFrame(prefs)
                    prefs[HABIT_ID_KEY] = habitId
                    // 倒计时习惯添加标签
                    prefs[HABIT_NAME_KEY] = habit.name
                    prefs[COLOR_HEX_KEY] = habit.colorHex
                    prefs[TARGET_MINUTES_KEY] = targetMinutes
                    prefs[ACCUMULATED_SECONDS_KEY] = accumulatedSeconds
                    prefs[TIMER_STATE_KEY] = timerState
                    prefs[ELAPSED_SECONDS_KEY] = elapsedSeconds
                    prefs[IS_COMPLETED_KEY] = isCompleted
                    prefs[IS_ACTIVE_KEY] = habit.isActive
                    prefs[IS_COUNTDOWN_KEY] = isCountdown
                    prefs[REMAINING_SECONDS_KEY] = remainingSeconds
                    prefs[SHOW_METRIC_PROMPT_KEY] = showMetricPrompt
                    prefs[IS_DELETED_KEY] = false
                    prefs[DATA_LOADED_KEY] = true
                    prefs[READ_FAILED_KEY] = false
                    if (snapshot != null) prefs[ACTION_PROOF_KEY] = WidgetTimerAction(snapshot.habit.id, snapshot.authority, snapshot.startGuard).encode()
                    else prefs.remove(ACTION_PROOF_KEY)
                    if (legacyClaim != null) prefs[LEGACY_ACTION_PROOF_KEY] = legacyClaim.encode()
                    else prefs.remove(LEGACY_ACTION_PROOF_KEY)
                    if (legacyProof != null) prefs[LEGACY_RESTART_PROOF_KEY] = legacyProof else prefs.remove(LEGACY_RESTART_PROOF_KEY)
                    if (snapshot != null) {
                        prefs[TICK_PLAN_KEY] = com.dayforge.data.repository.NextStructureMapper.writePlan(habit).toString()
                        snapshot.activeLogHash?.let { prefs[TICK_LOG_HASH_KEY] = it } ?: prefs.remove(TICK_LOG_HASH_KEY)
                        prefs[TICK_DATE_KEY] = snapshot.projection.today.toString()
                        prefs[TICK_ZONE_KEY] = java.time.ZoneId.systemDefault().id
                        prefs[TICK_COMPLETED_SECONDS_KEY] = accumulatedFromCompleted
                    } else {
                        prefs.remove(TICK_PLAN_KEY); prefs.remove(TICK_LOG_HASH_KEY)
                        prefs.remove(TICK_DATE_KEY); prefs.remove(TICK_ZONE_KEY); prefs.remove(TICK_COMPLETED_SECONDS_KEY)
                    }
                    // 写入新增状态
                    prefs[IS_CHECKIN_ALLOWED_KEY] = isCheckInAllowed
                    prefs[NEXT_CHECKIN_DATE_KEY] = nextCheckInDate
                    prefs[HAS_FAILED_KEY] = hasFailed
                    prefs[IS_GOAL_REACHED_KEY] = isGoalReached
                    prefs[TARGET_PROGRESS_KEY] = targetProgress
                    prefs[TARGET_CYCLES_KEY] = habit.targetCycles ?: 0
                    // Pre-computed colors (Int ARGB for Glance state)
                    prefs[BACKGROUND_COLOR_KEY] = resolvedColors.backgroundColorArgb
                    prefs[TEXT_COLOR_KEY] = resolvedColors.textColorArgb
                }

                Log.d(
                    TAG, "refreshWidgetData: wrote state for habit '${habit.name}', " +
                    "timerState=$timerState, elapsed=$elapsedSeconds, accumulated=$accumulatedSeconds, " +
                    "isCompleted=$isCompleted, showMetricPrompt=$showMetricPrompt, bgColor=${resolvedColors.backgroundColorArgb}"
                )
            }
        }
    }

    override suspend fun provideGlance(context: Context, id: GlanceId) {
        Log.d(TAG, "provideGlance called for id=$id")

        try {
            val appWidgetId = androidx.glance.appwidget.GlanceAppWidgetManager(context).getAppWidgetId(id)
            updateAppWidgetState(context, id) { prefs ->
                prefs[APP_WIDGET_ID_KEY] = appWidgetId
            }

            // Passive renderer: config/worker/retry own full reads, ticks own elapsed display only.
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "Error loading initial data", e)
            updateAppWidgetState(context, id) { prefs ->
                prefs[DATA_LOADED_KEY] = false
                prefs[READ_FAILED_KEY] = true
            }
        }

        provideContent {
            DeviceWidgetTheme(context) {
                val context = androidx.glance.LocalContext.current
                val state = currentState<Preferences>()
                val habitId = state[HABIT_ID_KEY] ?: -1L
                val dataLoaded = state[DATA_LOADED_KEY] ?: false
                val isDeleted = state[IS_DELETED_KEY] ?: false
                val appWidgetId = state[APP_WIDGET_ID_KEY] ?: android.appwidget.AppWidgetManager.INVALID_APPWIDGET_ID

                if (habitId == -1L) {
                    WidgetEmptyStates.EmptyConfigState(context.getString(R.string.widget_configure_first))
                } else if (isDeleted) {
                    val intent = android.content.Intent(
                        context,
                        TimerWidgetConfigActivity::class.java
                    ).apply {
                        putExtra(android.appwidget.AppWidgetManager.EXTRA_APPWIDGET_ID, appWidgetId)
                        flags = android.content.Intent.FLAG_ACTIVITY_NEW_TASK or android.content.Intent.FLAG_ACTIVITY_CLEAR_TASK
                    }
                    WidgetEmptyStates.EmptyConfigState(
                        message = context.getString(R.string.widget_habit_deleted),
                        modifier = GlanceModifier.clickable(
                            androidx.glance.appwidget.action.actionStartActivity(intent)
                        )
                    )
                } else if (state[READ_FAILED_KEY] == true) {
                    WidgetEmptyStates.EmptyConfigState(
                        context.getString(R.string.data_read_failed) + "\n" + context.getString(R.string.action_retry),
                        GlanceModifier.clickable(actionRunCallback<WidgetTimerRefreshCallback>(
                            actionParametersOf(ActionParameters.Key<String>("widget") to "timer")))
                    )
                } else if (!dataLoaded) {
                    WidgetEmptyStates.EmptyConfigState(context.getString(R.string.common_loading))
                } else {
                    val isActive = state[IS_ACTIVE_KEY] ?: true
                    val isCountdown = state[IS_COUNTDOWN_KEY] ?: false
                    val remainingSeconds = state[REMAINING_SECONDS_KEY] ?: 0
                    val isCheckInAllowed = state[IS_CHECKIN_ALLOWED_KEY] ?: true
                    val nextCheckInDate = state[NEXT_CHECKIN_DATE_KEY] ?: ""
                    val hasFailed = state[HAS_FAILED_KEY] ?: false
                    val isGoalReached = state[IS_GOAL_REACHED_KEY] ?: false
                    // Read pre-computed colors from state (Int ARGB)
                    val backgroundColorArgb = state[BACKGROUND_COLOR_KEY] ?: "#2196F3".toColorInt()
                    val textColorArgb = state[TEXT_COLOR_KEY] ?: android.graphics.Color.WHITE
                    TimerWidgetContent(
                        habitName = state[HABIT_NAME_KEY] ?: "",
                        backgroundColorArgb = backgroundColorArgb,
                        textColorArgb = textColorArgb,
                        isActive = isActive,
                        targetMinutes = state[TARGET_MINUTES_KEY] ?: 1,
                        accumulatedSeconds = state[ACCUMULATED_SECONDS_KEY] ?: 0,
                        timerState = state[TIMER_STATE_KEY] ?: "NOT_RUNNING",
                        elapsedSeconds = state[ELAPSED_SECONDS_KEY] ?: 0,
                        isCompleted = state[IS_COMPLETED_KEY] ?: false,
                        isCountdown = isCountdown,
                        remainingSeconds = remainingSeconds,
                        showMetricPrompt = state[SHOW_METRIC_PROMPT_KEY] ?: false,
                        habitId = habitId,
                        isCheckInAllowed = isCheckInAllowed,
                        nextCheckInDate = nextCheckInDate,
                        hasFailed = hasFailed,
                        isGoalReached = isGoalReached,
                        actionProof = state[ACTION_PROOF_KEY],
                        legacyActionProof = state[LEGACY_ACTION_PROOF_KEY],
                        legacyProof = state[LEGACY_RESTART_PROOF_KEY]
                    )
                }
            }
        }
    }

    @Composable
    private fun TimerWidgetContent(
        habitName: String,
        backgroundColorArgb: Int,
        textColorArgb: Int,
        isActive: Boolean,
        targetMinutes: Int,
        accumulatedSeconds: Int,
        timerState: String,
        elapsedSeconds: Int,
        isCompleted: Boolean,
        isCountdown: Boolean,
        remainingSeconds: Int,
        showMetricPrompt: Boolean,
        habitId: Long,
        isCheckInAllowed: Boolean = true,
        nextCheckInDate: String = "",
        hasFailed: Boolean = false,
        isGoalReached: Boolean = false,
        actionProof: String? = null,
        legacyActionProof: String? = null,
        legacyProof: String? = null
    ) {
        val context = androidx.glance.LocalContext.current
        // Use pre-computed colors from WidgetColorResolver
        // Apply 0.5f opacity for inactive habits
        val bgColor = if (isActive) Color(backgroundColorArgb) else Color(backgroundColorArgb).copy(alpha = 0.5f)
        val textColor = Color(textColorArgb)

        Box(
            modifier = GlanceModifier
                .fillMaxSize()
                .background(bgColor)
                .padding(12.dp),
            contentAlignment = Alignment.Center
        ) {
            Column(
                modifier = GlanceModifier.fillMaxSize(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                // Top: Habit name (prominent with adaptive font size + Bold)
                Text(
                    text = habitName,
                    style = TextStyle(
                        fontSize = StatusLabels.getAdaptiveFontSize(habitName),
                        fontWeight = FontWeight.Bold,
                        color = ColorProvider(textColor)
                    ),
                    maxLines = 1
                )

                // Status labels row below habit name
                StatusLabels.UnifiedLabelsRow(
                    hasFailed = hasFailed,
                    isGoalReached = isGoalReached,
                    isCheckInAllowed = isCheckInAllowed,
                    modeText = if (isCountdown) context.getString(R.string.widget_status_countdown_mode) else null
                )

                Spacer(modifier = GlanceModifier.height(12.dp))

                // Middle: Timer display and buttons based on state
                when (timerState) {
                    "RUNNING" -> {
                        RunningTimerContent(
                            elapsedSeconds = elapsedSeconds,
                            targetMinutes = targetMinutes,
                            isCountdown = isCountdown,
                            remainingSeconds = remainingSeconds,
                            habitId = habitId,
                            isCheckInAllowed = isCheckInAllowed,
                            hasFailed = hasFailed,
                            isGoalReached = isGoalReached,
                            textColorArgb = textColorArgb,
                            actionProof = actionProof,
                            legacyActionProof = legacyActionProof
                        )
                    }
                    "PAUSED" -> {
                        PausedTimerContent(
                            elapsedSeconds = elapsedSeconds,
                            targetMinutes = targetMinutes,
                            isCountdown = isCountdown,
                            remainingSeconds = remainingSeconds,
                            habitId = habitId,
                            isCheckInAllowed = isCheckInAllowed,
                            hasFailed = hasFailed,
                            isGoalReached = isGoalReached,
                            textColorArgb = textColorArgb,
                            actionProof = actionProof,
                            legacyActionProof = legacyActionProof
                        )
                    }
                    else -> {
                        NotRunningTimerContent(
                            accumulatedSeconds = accumulatedSeconds,
                            targetMinutes = targetMinutes,
                            isCountdown = isCountdown,
                            isCompleted = isCompleted,
                            showMetricPrompt = showMetricPrompt,
                            habitId = habitId,
                            habitName = habitName,
                            isCheckInAllowed = isCheckInAllowed,
                            hasFailed = hasFailed,
                            isGoalReached = isGoalReached,
                            textColorArgb = textColorArgb,
                            actionProof = actionProof,
                            legacyActionProof = legacyActionProof,
                            legacyProof = legacyProof
                        )
                    }
                }

                // Bottom: "已完成" indicator when target reached
                if (isCompleted) {
                    Spacer(modifier = GlanceModifier.height(8.dp))
                    Text(
                        text = context.getString(R.string.widget_status_completed),
                        style = TextStyle(
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Normal,
                            color = ColorProvider(textColor)
                        )
                    )
                }
            }
        }
    }

    @Composable
    private fun RunningTimerContent(
        elapsedSeconds: Int,
        targetMinutes: Int,
        isCountdown: Boolean,
        remainingSeconds: Int,
        habitId: Long,
        isCheckInAllowed: Boolean = true,
        hasFailed: Boolean = false,
        isGoalReached: Boolean = false,
        textColorArgb: Int = android.graphics.Color.WHITE,
        actionProof: String? = null,
        legacyActionProof: String? = null
    ) {
        val context = androidx.glance.LocalContext.current
        val textColor = Color(textColorArgb)
        val displayText = if (isCountdown) {
            // Countdown mode: display remaining time
            val minutes = remainingSeconds / 60
            val seconds = remainingSeconds % 60
            context.getString(R.string.widget_remaining_time_format, minutes, seconds)
        } else {
            // Countup mode: display elapsed time
            val minutes = elapsedSeconds / 60
            val seconds = elapsedSeconds % 60
            context.getString(R.string.widget_elapsed_time_format, minutes, seconds, targetMinutes)
        }

        Row(
            modifier = GlanceModifier.fillMaxWidth(),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalAlignment = Alignment.CenterVertically
        ) {
            // Pause button
            Button(
                text = context.getString(R.string.action_pause),
                onClick = widgetTimerAction(context, habitId, targetMinutes, "pause", actionProof, legacyActionProof),
                modifier = GlanceModifier.height(36.dp).width(50.dp),
                colors = ButtonDefaults.buttonColors(
                    backgroundColor = ColorProvider(Color.Gray),
                    contentColor = ColorProvider(Color.White)
                )
            )

            Spacer(modifier = GlanceModifier.width(8.dp))

            // Timer display - use textColorArgb for proper theme contrast
            Text(
                text = displayText,
                style = TextStyle(
                    fontSize = 18.sp,
                    fontWeight = FontWeight.Bold,
                    color = ColorProvider(textColor)
                ),
                maxLines = 1
            )

            Spacer(modifier = GlanceModifier.width(8.dp))

            // Stop button
            Button(
                text = context.getString(R.string.action_stop),
                onClick = widgetTimerAction(context, habitId, targetMinutes, "stop", actionProof, legacyActionProof),
                modifier = GlanceModifier.height(36.dp).width(50.dp),
                colors = ButtonDefaults.buttonColors(
                    backgroundColor = ColorProvider(Color.Gray),
                    contentColor = ColorProvider(Color.White)
                )
            )
        }
    }

    @Composable
    private fun PausedTimerContent(
        elapsedSeconds: Int,
        targetMinutes: Int,
        isCountdown: Boolean,
        remainingSeconds: Int,
        habitId: Long,
        isCheckInAllowed: Boolean = true,
        hasFailed: Boolean = false,
        isGoalReached: Boolean = false,
        textColorArgb: Int = android.graphics.Color.WHITE,
        actionProof: String? = null,
        legacyActionProof: String? = null
    ) {
        val context = androidx.glance.LocalContext.current
        val textColor = Color(textColorArgb)
        val displayText = if (isCountdown) {
            // Countdown mode: display remaining time
            val minutes = remainingSeconds / 60
            val seconds = remainingSeconds % 60
            context.getString(R.string.widget_remaining_time_format, minutes, seconds)
        } else {
            // Countup mode: display elapsed time
            val minutes = elapsedSeconds / 60
            val seconds = elapsedSeconds % 60
            context.getString(R.string.widget_elapsed_time_format, minutes, seconds, targetMinutes)
        }

        Row(
            modifier = GlanceModifier.fillMaxWidth(),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalAlignment = Alignment.CenterVertically
        ) {
            // Resume button
            Button(
                text = context.getString(R.string.action_resume),
                onClick = widgetTimerAction(context, habitId, targetMinutes, "resume", actionProof, legacyActionProof),
                modifier = GlanceModifier.height(36.dp).width(50.dp),
                colors = ButtonDefaults.buttonColors(
                    backgroundColor = ColorProvider(Color.Gray),
                    contentColor = ColorProvider(Color.White)
                )
            )

            Spacer(modifier = GlanceModifier.width(8.dp))

            // Timer display (paused) - use textColorArgb for proper theme contrast
            Column(
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Text(
                    text = displayText,
                    style = TextStyle(
                        fontSize = 18.sp,
                        fontWeight = FontWeight.Bold,
                        color = ColorProvider(textColor)
                    ),
                    maxLines = 1
                )
                Text(
                    text = context.getString(R.string.widget_paused),
                    style = TextStyle(
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Normal,
                        color = ColorProvider(textColor.copy(alpha = 0.8f))
                    )
                )
            }

            Spacer(modifier = GlanceModifier.width(8.dp))

            // Stop button
            Button(
                text = context.getString(R.string.action_stop),
                onClick = widgetTimerAction(context, habitId, targetMinutes, "stop", actionProof, legacyActionProof),
                modifier = GlanceModifier.height(36.dp).width(50.dp),
                colors = ButtonDefaults.buttonColors(
                    backgroundColor = ColorProvider(Color.Gray),
                    contentColor = ColorProvider(Color.White)
                )
            )
        }
    }

    @Composable
    private fun NotRunningTimerContent(
        accumulatedSeconds: Int,
        targetMinutes: Int,
        isCountdown: Boolean,
        isCompleted: Boolean,
        showMetricPrompt: Boolean,
        habitId: Long,
        habitName: String,
        isCheckInAllowed: Boolean = true,
        hasFailed: Boolean = false,
        isGoalReached: Boolean = false,
        textColorArgb: Int = android.graphics.Color.WHITE,
        actionProof: String? = null,
        legacyActionProof: String? = null,
        legacyProof: String? = null
    ) {
        val context = androidx.glance.LocalContext.current
        val textColor = Color(textColorArgb)
        // Unified display: always show target minutes
        val progressText = context.getString(R.string.widget_target_minutes_format, targetMinutes)

        Row(
            modifier = GlanceModifier.fillMaxWidth(),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalAlignment = Alignment.CenterVertically
        ) {
            // Start button - only show if not completed and allowed to check in
            // 按钮是否隐藏（失败/目标完成/非打卡日）
            val shouldHideStartButton = !isCheckInAllowed || hasFailed || isGoalReached

            // 失败/完成/非打卡日状态：在原来开始按钮位置显示状态，点击可重新激活
            if (shouldHideStartButton) {
                if (hasFailed) {
                    val intent = ReactivationActivity.createIntent(
                        context,
                        habitId,
                        habitName,
                        isFailed = true,
                        timerProof = actionProof,
                        legacyProof = legacyProof
                    )
                    Box(
                        modifier = GlanceModifier
                            .cornerRadius(16.dp)
                            .background(ColorProvider(Color.White.copy(alpha = 0.95f)))
                            .padding(horizontal = 16.dp, vertical = 10.dp)
                            .clickable(actionStartActivity(intent)),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = context.getString(R.string.widget_status_failed),
                            style = TextStyle(
                                fontSize = 16.sp,
                                fontWeight = FontWeight.Medium,
                                color = ColorProvider(Color.Red)
                            )
                        )
                    }
                } else if (isGoalReached) {
                    val intent = ReactivationActivity.createIntent(
                        context,
                        habitId,
                        habitName,
                        isFailed = false,
                        timerProof = actionProof,
                        legacyProof = legacyProof
                    )
                    Box(
                        modifier = GlanceModifier
                            .cornerRadius(16.dp)
                            .background(ColorProvider(Color.White.copy(alpha = 0.95f)))
                            .padding(horizontal = 16.dp, vertical = 10.dp)
                            .clickable(actionStartActivity(intent)),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = context.getString(R.string.status_goal_completed),
                            style = TextStyle(
                                fontSize = 16.sp,
                                fontWeight = FontWeight.Medium,
                                color = ColorProvider(Color(0xFF4CAF50))
                            )
                        )
                    }
                }
                // 非打卡日不显示任何可点击内容
            } else {
                if (!isCompleted) {
                    Button(
                        text = context.getString(R.string.widget_start),
                        onClick = widgetTimerAction(context, habitId, targetMinutes, "start", actionProof, legacyActionProof),
                        modifier = GlanceModifier.height(36.dp)
                    )

                    Spacer(modifier = GlanceModifier.width(12.dp))
                }

                // Progress display - use textColorArgb for proper theme contrast
                Text(
                    text = progressText,
                    style = TextStyle(
                        fontSize = if (isCompleted) 20.sp else 24.sp,
                        fontWeight = FontWeight.Bold,
                        color = ColorProvider(textColor)
                    ),
                    maxLines = 1
                )

                // Record button - show when completed with pending metrics
                if (showMetricPrompt) {
                    Spacer(modifier = GlanceModifier.width(12.dp))

                    Button(
                        text = context.getString(R.string.widget_record),
                        onClick = if (actionProof != null) actionStartActivity(com.dayforge.widget.checkin.MetricPromptActivity.createIntent(
                            context, habitId, habitName, WidgetTimerAction.decode(actionProof).authority))
                        else actionRunCallback<RecordMetricCallback>(
                            actionParametersOf(
                                ActionParameters.Key<Long>("habitId") to habitId,
                                ActionParameters.Key<String>("habitName") to habitName,
                                ActionParameters.Key<String>("legacyWidgetIdentity") to (legacyProof ?: "")
                            )
                        ),
                        modifier = GlanceModifier.height(36.dp),
                        colors = ButtonDefaults.buttonColors(
                            backgroundColor = ColorProvider(Color.White.copy(alpha = 0.3f)),
                            contentColor = ColorProvider(Color.White)
                        )
                    )
                }
            }
        }
    }
}
