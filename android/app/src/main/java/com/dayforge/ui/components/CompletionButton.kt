package com.dayforge.ui.components

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.animation.core.tween
import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.disabled
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Block
import androidx.compose.material.icons.filled.Cancel
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Remove
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.contentColorFor
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.runtime.remember
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.text.style.TextOverflow
import com.dayforge.R
import com.dayforge.ui.companion.onVisibleReceiptDraw
import com.dayforge.ui.companion.companionReceiptSlot
import com.dayforge.ui.companion.ownsCompanionReceipt
import com.dayforge.data.model.HabitType
import java.time.LocalDate
import java.time.temporal.ChronoUnit

/**
 * Timer state for displaying timer controls.
 */
enum class TimerState {
    NOT_RUNNING,    // No timer active for this habit
    RUNNING,        // Timer is running
    PAUSED          // Timer is paused
}

/**
 * CompletionButton component for habit check-in.
 *
 * Supports distinct UI for habit types:
 * - CHECK_IN: Shows "打卡" button, tap to complete. When completed, shows clickable
 *   "已完成" row - tap to undo.
 * - COUNTING: One check-in action. Count-up displays progress. Countdown displays
 *   the remaining amount and replaces the action with a completed label at zero.
 * - TIMER: Shows timer controls with states:
 *   - RUNNING: Pause button, "MM:SS / X分钟", Stop button
 *   - PAUSED: Resume button, "MM:SS / X分钟 (已暂停)", Stop button
 *   - NOT_RUNNING: Start button, "X/Y 分钟" progress, manual input on click
 *   CheckCircle icon shown when accumulated minutes >= target.
 *
 * Animation specs:
 * - Count and timer transitions fade for 150 ms. CHECK replaces its opposite action immediately.
 * - Minimum touch target 48dp height
 *
 * @param completed Whether the habit is completed today
 * @param undoAvailable Whether undo is available (same-session undo)
 * @param modifier Modifier for custom styling
 * @param habitType The type of habit (CHECK_IN, COUNTING, or TIMER)
 * @param targetValue The target value for counting habits (count) or timer habits (minutes)
 * @param currentCount Current count for counting habits, or seconds for timer habits
 * @param timerState State of the timer for TIMER habits (RUNNING, PAUSED, NOT_RUNNING)
 * @param isCountdown Whether this is a countdown timer (true) or countup timer (false)
 * @param onCheckIn Callback when user taps check-in button (with value for counting)
 * @param onUndo Callback when user taps undo (clicking completed area for check-in)
 * @param onIncrement Records a count-up check-in.
 * @param onDecrement Records a countdown check-in, reducing the remaining amount.
 * @param onTimerStart Callback to start the timer
 * @param onTimerPause Callback to pause the timer
 * @param onTimerResume Callback to resume the timer
 * @param onTimerStop Callback to stop the timer
 * @param showMetricPrompt Whether to show metric record button (for completed timer habits)
 * @param onRecordMetrics Callback to record metrics
 * @param isCheckInAllowed Whether today is a valid check-in day (for Weekly/Monthly/Custom schedules)
 * @param nextCheckInDate Next valid check-in date (shown when !isCheckInAllowed)
 * @param hasFailed Whether the target-based habit has failed (STRICT mode missed check-in)
 * @param isGoalCompleted Whether the goal has been completed (reached targetCycles and deactivated)
 * @param onReactivation Callback when user taps on "已失败" or "目标已完成" to reactivate the habit
 * @param textColor Color for text and icons on the card background
 */
@Composable
fun CompletionButton(
    completed: Boolean,
    undoAvailable: Boolean,
    modifier: Modifier = Modifier,
    habitType: HabitType = HabitType.CHECK_IN,
    targetValue: Int = 1,
    currentCount: Int = 0,
    actualCount: Long = currentCount.toLong(),
    timerState: TimerState = TimerState.NOT_RUNNING,
    isCountdown: Boolean = false,
    onCheckIn: (Int) -> Unit,
    onUndo: () -> Unit,
    onIncrement: () -> Unit = {},
    onDecrement: () -> Unit = {},
    onTimerStart: () -> Unit = {},
    onTimerPause: () -> Unit = {},
    onTimerResume: () -> Unit = {},
    onTimerStop: () -> Unit = {},
    showMetricPrompt: Boolean = false,
    onRecordMetrics: () -> Unit = {},
    isCheckInAllowed: Boolean = true,
    nextCheckInDate: LocalDate? = null,
    hasFailed: Boolean = false,
    isGoalCompleted: Boolean = false,
    onReactivation: () -> Unit = {},
    textColor: Color = Color.Unspecified,
    actionsEnabled: Boolean = true,
    countRuleKnown: Boolean = true,
    busy: Boolean = false,
    countCommandModel: com.dayforge.ui.CountButtonModel? = null,
    clippedCountName: String? = null,
    countHabitUuid: String? = null
) {
    // Resolve text color: use provided color or fallback to theme default
    val resolvedTextColor = if (textColor != Color.Unspecified) {
        textColor
    } else {
        MaterialTheme.colorScheme.onPrimary
    }

    // A keyboard or accessibility activation can reach these controls without a
    // pointer event. Interrupt the optional pose before dispatch, even on refusal.
    val timerVisit = if (habitType == HabitType.TIMER) com.dayforge.ui.companion.currentInquiryVisit() else null
    fun timerAction(action: () -> Unit) {
        if (busy) return
        timerVisit?.restartQuietInterval()
        action()
    }

    val countState = if (habitType != HabitType.COUNTING) null else when {
        busy -> stringResource(R.string.widget_count_processing)
        countCommandModel?.kind == com.dayforge.ui.CountButtonModel.Kind.SAVED_ADD -> stringResource(R.string.count_action_saved_add)
        countCommandModel?.kind == com.dayforge.ui.CountButtonModel.Kind.SAVED_UNDO -> stringResource(R.string.count_action_saved_undo)
        countCommandModel?.kind == com.dayforge.ui.CountButtonModel.Kind.NO_EFFECT -> stringResource(R.string.count_action_no_effect)
        else -> null
    }
    val actionState = if (busy && habitType != HabitType.COUNTING)
        stringResource(R.string.metric_submission_processing) else countState
    val countReceipt = if (countHabitUuid != null && !busy && habitType == HabitType.COUNTING &&
        countCommandModel != null)
        com.dayforge.ui.companion.currentCompanionVisit()?.cardStatus(countHabitUuid) else null
    val receiptDraw = if (countReceipt != null && countCommandModel != null && !countReceipt.headerClaimed &&
        ownsCompanionReceipt(countReceipt)) Modifier.companionReceiptSlot(countReceipt).onVisibleReceiptDraw {
            if (!countReceipt.headerClaimed) countReceipt.countButtonDrawn(countCommandModel)
        } else Modifier
    val checkReceipt = if (habitType == HabitType.CHECK_IN && countHabitUuid != null)
        com.dayforge.ui.companion.currentCompanionVisit()?.buttonStatus(countHabitUuid) else null
    val target = when {
        // 1. TIMER 运行中/暂停中 - 最高优先级，不中断计时
        habitType == HabitType.TIMER && timerState == TimerState.RUNNING -> "timer_running"
        habitType == HabitType.TIMER && timerState == TimerState.PAUSED -> "timer_paused"
        habitType == HabitType.COUNTING && !countRuleKnown -> "count_unknown"

        // 2. 非打卡日 - 禁止新打卡（但不中断运行中的计时）
        !isCheckInAllowed -> "disabled_checkin"

        // 3. 目标习惯已失败 - 禁止打卡
        hasFailed -> "failed"

        // 4. TIMER 已完成且有 pending metrics（优先于 goal_completed，显示记录按钮）
        habitType == HabitType.TIMER && completed && showMetricPrompt -> "timer_completed"

        // 5. 目标习惯已完成（达成且停用）- 禁止打卡，点击触发重新激活
        isGoalCompleted -> "goal_completed"

        // 6. TIMER 已完成（无 pending metrics）
        habitType == HabitType.TIMER && completed -> "timer_completed"

        // 7. TIMER 未开始
        habitType == HabitType.TIMER -> "timer_static"

        // 8. COUNTING
        habitType == HabitType.COUNTING -> "counting"

        // 9. 已完成/可撤销
        completed || undoAvailable -> "completed"

        // Do not present the old add control beside its own successful receipt.
        checkReceipt?.awaitingCheckRow == true -> "check_waiting"
        else -> "checkin"
    }
    val bounds = modifier.then(receiptDraw).animateContentSize().semantics {
        actionState?.let { stateDescription = if (countState != null && clippedCountName != null) "$clippedCountName · $it" else it }
    }
    val render: @Composable (String) -> Unit = { state ->
        val content: @Composable () -> Unit = {
            when (state) {
                "count_unknown" -> Text(stringResource(R.string.count_rule_unknown_quantity, actualCount),
                    color = resolvedTextColor, style = MaterialTheme.typography.labelLarge)
                "timer_running" -> {
                    // Running timer: [Pause] MM:SS / X分钟 [Stop]
                    // For countdown mode: [Pause] 还剩 MM:SS / X分钟 [Stop]
                    val targetSeconds = targetValue * 60
                    val displayText = if (isCountdown) {
                        // Countdown mode: display remaining time
                        val remainingSeconds = (targetSeconds - currentCount).coerceAtLeast(0)
                        val minutes = remainingSeconds / 60
                        val seconds = remainingSeconds % 60
                        stringResource(R.string.timer_remaining_format, minutes, seconds, targetValue)
                    } else {
                        // Countup mode: display elapsed time
                        val minutes = currentCount / 60
                        val seconds = currentCount % 60
                        stringResource(R.string.timer_elapsed_format, minutes, seconds, targetValue)
                    }
                    val isCompleted = if (isCountdown) {
                        // Countdown: completed when remaining <= 0
                        (targetSeconds - currentCount) <= 0
                    } else {
                        // Countup: completed when elapsed >= target
                        currentCount >= targetSeconds
                    }
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.height(48.dp)
                    ) {
                        // Pause button
                        FilledIconButton(onClick = { timerAction(onTimerPause) }, enabled = !busy, modifier = Modifier.offset(x = (-4).dp)) {
                            Icon(
                                imageVector = Icons.Default.Pause,
                                contentDescription = stringResource(R.string.action_pause)
                            )
                        }

                        // Progress display
                        Text(
                            text = displayText,
                            style = MaterialTheme.typography.labelLarge,
                            color = resolvedTextColor,
                            modifier = Modifier.weight(1f, fill=false),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )

                        // Stop button
                        FilledIconButton(onClick = { timerAction(onTimerStop) }, enabled = !busy) {
                            Icon(
                                imageVector = Icons.Default.Stop,
                                contentDescription = stringResource(R.string.action_stop)
                            )
                        }

                        // Completed badge when target reached
                        if (isCompleted) {
                            Spacer(modifier = Modifier.width(4.dp))
                            Icon(
                                imageVector = Icons.Default.CheckCircle,
                                contentDescription = stringResource(R.string.habit_card_status_completed),
                                tint = resolvedTextColor,
                                modifier = Modifier.size(20.dp)
                            )
                        }
                    }
                }
                "timer_paused" -> {
                    // Paused timer: [Resume] MM:SS / X分钟 (已暂停) [Stop]
                    // For countdown mode: [Resume] 还剩 MM:SS / X分钟 (已暂停) [Stop]
                    val targetSeconds = targetValue * 60
                    val displayText = if (isCountdown) {
                        // Countdown mode: display remaining time
                        val remainingSeconds = (targetSeconds - currentCount).coerceAtLeast(0)
                        val minutes = remainingSeconds / 60
                        val seconds = remainingSeconds % 60
                        stringResource(R.string.timer_remaining_paused_format, minutes, seconds, targetValue)
                    } else {
                        // Countup mode: display elapsed time
                        val minutes = currentCount / 60
                        val seconds = currentCount % 60
                        stringResource(R.string.timer_elapsed_paused_format, minutes, seconds, targetValue)
                    }
                    val isCompleted = if (isCountdown) {
                        // Countdown: completed when remaining <= 0
                        (targetSeconds - currentCount) <= 0
                    } else {
                        // Countup: completed when elapsed >= target
                        currentCount >= targetSeconds
                    }
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.height(48.dp)
                    ) {
                        // Resume button
                        FilledIconButton(onClick = { timerAction(onTimerResume) }, enabled = !busy, modifier = Modifier.offset(x = (-4).dp)) {
                            Icon(
                                imageVector = Icons.Default.PlayArrow,
                                contentDescription = stringResource(R.string.action_resume)
                            )
                        }

                        // Progress display with paused indicator
                        Text(
                            text = displayText,
                            style = MaterialTheme.typography.labelLarge,
                            color = resolvedTextColor.copy(alpha = 0.5f),
                            modifier = Modifier.weight(1f, fill=false),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )

                        // Stop button
                        FilledIconButton(onClick = { timerAction(onTimerStop) }, enabled = !busy) {
                            Icon(
                                imageVector = Icons.Default.Stop,
                                contentDescription = stringResource(R.string.action_stop)
                            )
                        }

                        // Completed badge when target reached
                        if (isCompleted) {
                            Spacer(modifier = Modifier.width(4.dp))
                            Icon(
                                imageVector = Icons.Default.CheckCircle,
                                contentDescription = stringResource(R.string.habit_card_status_completed),
                                tint = resolvedTextColor,
                                modifier = Modifier.size(20.dp)
                            )
                        }
                    }
                }
                "timer_static" -> {
                    // No active timer: Start button + target only
                    val progressText = stringResource(R.string.timer_target_format, targetValue)
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.height(48.dp)
                    ) {
                        // Start button
                        FilledIconButton(onClick = { timerAction(onTimerStart) }, enabled = !busy, modifier = Modifier.offset(x = (-4).dp)) {
                            Icon(
                                imageVector = Icons.Default.PlayArrow,
                                contentDescription = stringResource(R.string.action_start_timer)
                            )
                        }

                        // Progress display
                        Text(
                            text = progressText,
                            style = MaterialTheme.typography.labelLarge,
                            color = resolvedTextColor,
                            modifier = Modifier.weight(1f, fill=false),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
                "timer_completed" -> {
                    // Timer already completed today - show completed badge, no start button
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.height(48.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Default.CheckCircle,
                            contentDescription = stringResource(R.string.habit_card_status_completed),
                            tint = resolvedTextColor,
                            modifier = Modifier.size(20.dp)
                        )
                        Spacer(modifier = Modifier.width(4.dp))
                        Text(
                            text = stringResource(R.string.habit_card_status_completed),
                            style = MaterialTheme.typography.labelLarge,
                            color = resolvedTextColor,
                            modifier = Modifier.weight(1f, fill=false),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )

                        // Record metrics button for timer habits with pending metrics
                        if (showMetricPrompt) {
                            Spacer(modifier = Modifier.width(12.dp))
                            TextButton(
                                onClick = { if (!busy) onRecordMetrics() },
                                enabled = !busy,
                                colors = ButtonDefaults.textButtonColors(
                                    contentColor = resolvedTextColor
                                )
                            ) {
                                Icon(
                                    imageVector = Icons.Default.Add,
                                    contentDescription = null,
                                    modifier = Modifier.size(18.dp)
                                )
                                Spacer(modifier = Modifier.width(4.dp))
                                Text(stringResource(R.string.action_record_metrics))
                            }
                        }
                    }
                }
                "counting" -> {
                    // 统一使用打卡按钮样式
                    val remaining = if (isCountdown) {
                        (targetValue.toLong() - actualCount).coerceAtLeast(0L)
                    } else {
                        0
                    }

                    val isCompleted = if (isCountdown) {
                        remaining <= 0
                    } else {
                        actualCount >= targetValue
                    }

                    // 倒计数完成后不能再打卡，正计数可以继续打卡
                    val canCheckIn = if (isCountdown) {
                        remaining > 0
                    } else {
                        true  // 正计数始终可以打卡
                    }

                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.height(48.dp)
                    ) {
                        if (isCountdown && isCompleted) {
                            // 倒计数完成：只显示 "✓ 已完成"
                            Icon(
                                imageVector = Icons.Default.CheckCircle,
                                contentDescription = null,
                                tint = resolvedTextColor,
                                modifier = Modifier.size(20.dp)
                            )
                            Spacer(modifier = Modifier.width(4.dp))
                            Text(
                                text = stringResource(R.string.habit_card_status_completed),
                                style = MaterialTheme.typography.labelLarge,
                                color = resolvedTextColor,
                            modifier = Modifier.weight(1f, fill=false),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                            )
                        } else {
                            // 正计数或倒计数未完成：显示打卡按钮 + 进度
                            // 完成标记（正计数达标后显示）
                            if (isCompleted) {
                                Icon(
                                    imageVector = Icons.Default.CheckCircle,
                                    contentDescription = null,
                                    tint = resolvedTextColor,
                                    modifier = Modifier.size(20.dp)
                                )
                                Spacer(modifier = Modifier.width(4.dp))
                            }

                            // 打卡按钮
                            Button(
                                onClick = { if (isCountdown) onDecrement() else onIncrement() },
                                enabled = actionsEnabled && !busy,
                                modifier = Modifier.height(36.dp)
                            ) {
                                Box(contentAlignment = Alignment.Center) {
                                    // Keep the original text's layout dimensions while busy; only
                                    // the visual content changes. No extra delay or local arithmetic.
                                    Text(text = stringResource(R.string.action_check_in),
                                        style = MaterialTheme.typography.labelMedium,
                                        modifier = Modifier.alpha(if (busy) 0f else 1f))
                                    if (busy) CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                                }
                            }
                            Spacer(modifier = Modifier.width(8.dp))

                            // 进度显示
                            val progressText = if (isCountdown) {
                                stringResource(R.string.timer_countdown_remaining, remaining)
                            } else {
                                stringResource(R.string.timer_countup_progress, actualCount, targetValue)
                            }
                            Text(
                                text = progressText,
                                style = MaterialTheme.typography.labelLarge,
                                color = resolvedTextColor,
                            modifier = Modifier.weight(1f, fill=false),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }
                "completed" -> {
                    // An undo must have its own drawn control. The previous add button
                    // must never supply a down event to an undo that has not appeared yet.
                    val drawn = remember { mutableStateOf(false) }
                    val canUndo = undoAvailable && actionsEnabled && !busy && drawn.value
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier
                            .height(48.dp)
                            .drawWithContent {
                                drawContent()
                                if (!drawn.value) drawn.value = true
                            }
                            .clickable(enabled = canUndo) {
                                if (canUndo) onUndo()
                            }
                    ) {
                        Icon(
                            imageVector = Icons.Default.CheckCircle,
                            contentDescription = null,
                            tint = resolvedTextColor,
                            modifier = Modifier.size(20.dp)
                        )
                        Spacer(modifier = Modifier.width(4.dp))
                        Text(
                            text = stringResource(R.string.habit_card_status_completed),
                            style = MaterialTheme.typography.labelLarge,
                            color = resolvedTextColor.copy(alpha = 0.9f),
                            modifier = Modifier.weight(1f, fill=false),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        if (showMetricPrompt) {
                            TextButton(onClick = { if (!busy) onRecordMetrics() }, enabled = !busy) {
                                Text(stringResource(R.string.post_checkin_record), color = resolvedTextColor)
                            }
                        }
                    }
                }
                "disabled_checkin" -> {
                    // Non-check-in day: Show disabled state with next check-in date hint
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.height(48.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Default.Block,
                            contentDescription = null,
                            tint = resolvedTextColor.copy(alpha = 0.5f),
                            modifier = Modifier.size(20.dp)
                        )
                        Spacer(modifier = Modifier.width(4.dp))
                        Text(
                            text = stringResource(R.string.habit_card_status_non_checkin_day),
                            style = MaterialTheme.typography.labelLarge,
                            color = resolvedTextColor.copy(alpha = 0.5f),
                            modifier = Modifier.weight(1f, fill=false),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        if (nextCheckInDate != null) {
                            Spacer(modifier = Modifier.width(8.dp))
                            val daysUntil = ChronoUnit.DAYS.between(LocalDate.now(), nextCheckInDate)
                            val hint = when {
                                daysUntil == 1L -> stringResource(R.string.next_checkin_tomorrow)
                                daysUntil <= 7L -> stringResource(R.string.next_checkin_days, daysUntil)
                                else -> stringResource(R.string.next_checkin_date, nextCheckInDate.monthValue, nextCheckInDate.dayOfMonth)
                            }
                            Text(
                                text = hint,
                                style = MaterialTheme.typography.labelSmall,
                                color = resolvedTextColor.copy(alpha = 0.6f)
                            )
                        }
                    }
                }
                "failed" -> {
                    // Target-based habit has failed (STRICT mode missed check-in)
                    // Clickable to trigger reactivation dialog
                    Surface(
                        modifier = Modifier.clickable(enabled = !busy) { if (!busy) onReactivation() },
                        color = Color.White.copy(alpha = 0.85f),
                        shape = RoundedCornerShape(8.dp)
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Default.Cancel,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.error,
                                modifier = Modifier.size(20.dp)
                            )
                            Spacer(modifier = Modifier.width(4.dp))
                            Text(
                                text = stringResource(R.string.status_already_failed),
                                style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.error,
                            modifier = Modifier.weight(1f, fill=false),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }
                "goal_completed" -> {
                    // Target-based habit has completed goal (reached targetCycles and deactivated)
                    // Clickable to trigger reactivation dialog
                    Surface(
                        modifier = Modifier.clickable(enabled = !busy) { if (!busy) onReactivation() },
                        color = Color.White.copy(alpha = 0.85f),
                        shape = RoundedCornerShape(8.dp)
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Default.CheckCircle,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary,  // Use theme primary color
                                modifier = Modifier.size(20.dp)
                            )
                            Spacer(modifier = Modifier.width(4.dp))
                            Text(
                                text = stringResource(R.string.status_goal_completed),
                                style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.primary,  // Use theme primary color
                            modifier = Modifier
                            )
                        }
                    }
                }
                "check_waiting" -> {
                    // Consume a tap in the old button's footprint so it cannot open the parent
                    // card. The card's existing live region announces the actual write result.
                    val waiting = stringResource(if (checkReceipt?.phase == com.dayforge.ui.companion.CompanionPhase.ALREADY_RECORDED)
                        R.string.companion_check_already_recorded else R.string.companion_check_waiting_for_card)
                    val label = rememberTextMeasurer().measure(stringResource(R.string.action_check_in),
                        style = MaterialTheme.typography.labelMedium).size
                    val density = LocalDensity.current
                    Button(onClick = {}, enabled = false, modifier = Modifier.heightIn(min = 48.dp)
                        .clearAndSetSemantics {
                            contentDescription = waiting
                            disabled()
                        }.pointerInput(Unit) {
                            awaitEachGesture {
                                awaitFirstDown(requireUnconsumed = false).consume()
                                waitForUpOrCancellation()?.consume()
                            }
                        }) {
                        Box(contentAlignment = Alignment.Center) {
                            Spacer(with(density) { Modifier.size(label.width.toDp(), label.height.toDp()) })
                            Box(Modifier.matchParentSize(), contentAlignment = Alignment.Center) {
                                Icon(Icons.Default.CheckCircle, null)
                            }
                        }
                    }
                }
                "checkin" -> {
                    Button(
                        onClick = { if (actionsEnabled && !busy) onCheckIn(1) },
                        enabled = actionsEnabled && !busy,
                        modifier = Modifier.heightIn(min = 48.dp)
                    ) {
                        Text(
                            text = stringResource(R.string.action_check_in),
                            style = MaterialTheme.typography.labelMedium
                        )
                    }
                }
            }
        }
        if (habitType == HabitType.COUNTING) {
            content()
        } else Box(propagateMinConstraints = true) {
            content()
            if (busy && state != "check_waiting") {
                // Decoration only: matchParentSize is measured after the retained content.
                // It adds no minimum size, input handler or duplicate accessibility message.
                Box(Modifier.matchParentSize().clearAndSetSemantics { }) {
                    CircularProgressIndicator(Modifier.align(Alignment.TopEnd).size(16.dp), strokeWidth = 2.dp)
                }
            }
        }
    }
    if (habitType == HabitType.CHECK_IN) {
        // Never compose a fading "check in" over a live undo, or vice versa. Replacing
        // the input node also cancels any finger that went down on the previous action.
        Box(bounds) { androidx.compose.runtime.key(target) { render(target) } }
    } else {
        AnimatedContent(targetState = target, transitionSpec = {
            fadeIn(animationSpec = tween(150)) togetherWith fadeOut(animationSpec = tween(150))
        }, modifier = bounds) { state -> render(state) }
    }
}
