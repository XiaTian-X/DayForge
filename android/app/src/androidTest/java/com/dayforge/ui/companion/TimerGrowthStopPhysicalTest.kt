package com.dayforge.ui.companion

import android.content.Intent
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import androidx.activity.ComponentActivity
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.dayforge.data.local.DatabaseObjectSelection
import com.dayforge.data.local.PhysicalDatabaseEpochFixture
import com.dayforge.data.local.entity.TimeLogEntity
import com.dayforge.data.local.entity.TimerCommandEntity
import com.dayforge.data.local.entity.TimerSegmentEntity
import com.dayforge.data.model.FailMode
import com.dayforge.data.model.HabitSchedule
import com.dayforge.data.model.HabitType
import com.dayforge.data.repository.NEXT_TIMER
import com.dayforge.data.repository.TimerGrowthProof
import com.dayforge.data.repository.TimerTerminalFeedback
import com.dayforge.data.repository.TimerTransition
import com.dayforge.domain.model.IconReference
import com.dayforge.domain.model.ObjectAppearance
import com.dayforge.domain.service.TimerService
import com.dayforge.sync.AutoSyncCoordinator
import com.dayforge.widget.IsolatedWidgetRefreshRule
import dagger.hilt.android.testing.BindValue
import dagger.hilt.android.testing.HiltAndroidRule
import dagger.hilt.android.testing.HiltAndroidTest
import io.mockk.mockk
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Real countdown and committed terminal. The visit consumes the same receipt as the original card. */
@HiltAndroidTest
@RunWith(AndroidJUnit4::class)
class TimerGrowthStopPhysicalTest {
    @get:Rule(order = 0) val widgets = IsolatedWidgetRefreshRule()
    @get:Rule(order = 1) val epochs = PhysicalDatabaseEpochFixture()
    @get:Rule(order = 2) val hilt = HiltAndroidRule(this)
    @BindValue @JvmField val offlineScheduler: AutoSyncCoordinator = mockk(relaxUnitFun = true)
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app get() = instrumentation.targetContext

    @Test(timeout = 150_000)
    fun secondQualifiedDayPlaysHalfOnceAcrossObservers() = countdown(changePlan = false)

    @Test(timeout = 150_000)
    fun originalMinuteStillSavesButDoesNotQualifyForFiveMinutes() = countdown(changePlan = true)

    private fun countdown(changePlan: Boolean) = runBlocking<Unit> {
        check(app.packageName == "com.dayforge.testbed")
        hilt.inject()
        epochs.connect()
        epochs.prepareOfflineReplica(UUID.randomUUID().toString())
        val zone = ZoneId.systemDefault()
        val today = LocalDate.now(zone)
        // Yesterday qualifies under both rules, so editing cannot silently lose the first day.
        val minutes = if (changePlan) 5 else 1
        val id = epochs.current { graph ->
            graph.habitRepository.createHabit("Study", "", HabitType.TIMER, 0, "#476476", HabitSchedule.Daily,
                targetValue = minutes, isCountdown = true, targetCycles = 4, failMode = FailMode.LOOSE,
                appearance = ObjectAppearance(IconReference.Role("habit.custom"), "#476476", "object"),
                completionPolicy = "recurring", creationAuthority = graph.nextObjectCreator.capture())
        }
        val previous = prepareYesterday(id, today.minusDays(1), zone, minutes)
        if (changePlan) editPlan(id, minutes = 1, countdown = true)
        val before = card(id)
        val challenge = requireNotNull(before.challenge)
        assertEquals(4, challenge.target)
        assertEquals(1, challenge.days)
        assertEquals(today, challenge.today)
        assertEquals(1, before.habit.targetValue)
        assertTrue(before.habit.isCountdown)
        val launch = requireNotNull(before.timer)
        assertEquals(challenge.roundHead, launch.challengeHead)
        assertNull(launch.sessionUuid)

        if (Build.VERSION.SDK_INT >= 33) {
            instrumentation.uiAutomation.grantRuntimePermission(app.packageName, "android.permission.POST_NOTIFICATIONS")
        }
        ActivityScenario.launch(ComponentActivity::class.java).use {
            try {
                val start = SystemClock.elapsedRealtime()
                app.startForegroundService(Intent(app, TimerService::class.java).apply {
                    action = TimerService.ACTION_START
                    putExtra(TimerService.EXTRA_HABIT_ID, id)
                    launch.attach(this)
                })
                val active = withTimeout(15_000) {
                    var row = epochs.current { it.database.timeLogDao().getActiveTimeLogForHabit(id) }
                    while (row == null) {
                        delay(50)
                        row = epochs.current { it.database.timeLogDao().getActiveTimeLogForHabit(id) }
                    }
                    requireNotNull(row)
                }
                val terminal = async(start = CoroutineStart.UNDISPATCHED) {
                    withTimeout(75_000) {
                        epochs.host.observe { it.nextTimerWriter.terminalResults }.first { it.value.sessionUuid == active.uuid }
                    }
                }
                if (changePlan) editPlan(id, minutes = 5, countdown = false)
                val running = card(id)
                assertEquals(minutes, running.habit.targetValue)
                assertEquals(!changePlan, running.habit.isCountdown)
                assertEquals(challenge.roundHead, running.challenge?.roundHead)
                assertEquals(1, requireNotNull(running.challenge).days)
                assertFalse(running.completed)
                assertEquals(0L, running.quantity)
                assertEquals(active.uuid, requireNotNull(running.timer).sessionUuid)

                val session = CompanionTimer(running.habit.uuid, active.uuid, running.habit.name, false,
                    requireNotNull(running.source))
                val visit = withContext(Dispatchers.Main.immediate) { CompanionVisit { true }.apply { updateTimer(session) } }
                val frame = terminal.await()
                assertTrue(SystemClock.elapsedRealtime() - start >= 60_000)
                awaitStopped()
                assertTrue(frame.publication.isCurrentInMemory())
                val receipt = frame.value
                assertEquals(running.timer, receipt.source)
                assertEquals(2, receipt.sequence)
                assertEquals(TimerTerminalFeedback.Saved(60), receipt.outcome)
                verifyCommands(previous, active, today)

                val after = card(id)
                assertEquals(60L, after.quantity)
                assertEquals(!changePlan, after.completed)
                assertEquals(challenge.roundHead, after.challenge?.roundHead)
                assertEquals(if (changePlan) 1 else 2, requireNotNull(after.challenge).days)
                if (changePlan) {
                    assertNull(receipt.growth)
                } else {
                    val proof = requireNotNull(receipt.growth as? TimerGrowthProof)
                    assertEquals(1, proof.contributedDays)
                    assertTrue(proof.qualifiedToday)
                    assertEquals(60_000L, requireNotNull(proof.todayContribution))
                    assertTrue(proof.after.current(after.habit))
                    assertEquals(challenge.roundHead, proof.after.roundHead)
                    assertEquals(2, proof.after.days)
                    assertFalse(proof.after.failed)
                }
                withContext(Dispatchers.Main.immediate) {
                    verifyPerformance(visit, session, running, after, receipt, if (changePlan) null else GrowthStage.HALF)
                }
            } finally {
                app.stopService(Intent(app, TimerService::class.java))
                awaitStopped()
            }
        }
    }

    private fun verifyPerformance(visit: CompanionVisit, session: CompanionTimer, running: GrowthCard,
        after: GrowthCard, receipt: TimerTerminalFeedback, expected: GrowthStage?) {
        val selection = DatabaseObjectSelection.habit(running.habit, requireNotNull(running.source))
        fun deliver(window: CompanionVisit): CompanionAttempt {
            val attempt = requireNotNull(window.request(selection, running.habit.name, CompanionActivity.TIMER) {
                fail("A committed timer must not require inspection")
            })
            attempt.watchGrowth(GrowthCapture(running) { after }, session.session)
            attempt.terminal(receipt)
            return attempt
        }
        val first = deliver(visit)
        assertTrue(first.hasSavedReceipt)
        assertEquals("timer_saved", first.performancePose())
        assertEquals(expected, first.autoGrowth)
        assertTrue(visit.hasEnded(session.session))
        assertNull(deliver(visit).autoGrowth)
        assertSame(first, visit.current)

        // A second window still gets its own receipt, but may not replay the shared gesture.
        val other = CompanionVisit { true }.apply { updateTimer(session) }
        val second = deliver(other)
        assertTrue(second.hasSavedReceipt)
        assertEquals("timer_saved", second.performancePose())
        assertNull(second.autoGrowth)
        other.leave()
        visit.leave()
    }

    private suspend fun card(id: Long): GrowthCard {
        val frame = epochs.host.snapshot { graph ->
            graph.habitStatusCalculator.calculate(requireNotNull(graph.habitDao.getVisibleHabitById(id)))
        }
        return frame.value.copy(sourceEpoch = frame.publication).growthCard().also { assertTrue(it.valid()) }
    }

    private suspend fun editPlan(id: Long, minutes: Int, countdown: Boolean) = epochs.current { graph ->
        val edit = graph.habitRepository.getHabitForEditing(id)
        graph.habitRepository.updateHabit(requireNotNull(edit.value).copy(targetValue = minutes, isCountdown = countdown),
            editAuthority = edit.authority)
    }

    /** History only. Exercise both original typed transitions, including the real allocation and outbox. */
    private suspend fun prepareYesterday(id: Long, day: LocalDate, zone: ZoneId, minutes: Int) = epochs.current { graph ->
        val habit = requireNotNull(graph.habitDao.getVisibleHabitById(id))
        val writer = graph.nextTimerWriter
        val session = UUID.randomUUID().toString()
        val start = day.atTime(12, 0).atZone(zone).toInstant().toEpochMilli()
        val elapsed = minutes * 60_000L
        val end = start + elapsed
        val begin = TimerTransition.Start(
            TimeLogEntity(habitId = id, uuid = session, startTime = start, endTime = null, durationSeconds = 0,
                date = day.atStartOfDay(zone).toInstant().toEpochMilli(), timerNextCommandSequence = 2,
                timerControlGeneration = 1, timerLastCommandAt = start, timerTimezone = zone.id,
                createdAt = start, updatedAt = start),
            TimerCommandEntity(sessionUuid = session, sequence = 1, commandType = "start", occurredAt = start,
                expectedControlGeneration = 0, activityUuid = habit.uuid, timezone = zone.id),
            TimerSegmentEntity(sessionUuid = session, sequence = 1, startedAt = start))
        val logId = writer.write(id, requireNotNull(writer.capture(id))) { writer.applyTransition(begin) }
        val stop = TimerTransition.Stop(logId, end, minutes * 60, 0L, 3, elapsed,
            TimerCommandEntity(sessionUuid = session, sequence = 2, commandType = "stop", occurredAt = end,
                expectedControlGeneration = 1, activeElapsedMillis = elapsed), wasPaused = false)
        writer.write(id, requireNotNull(writer.capture(id))) { writer.applyTransition(stop) }
        val part = graph.database.timeLogDao().getDayAllocations(session).single()
        assertEquals(day.toString(), part.localDate)
        assertEquals(elapsed, part.durationMillis)
        session
    }

    private suspend fun verifyCommands(previous: String, active: TimeLogEntity, today: LocalDate) = epochs.current { graph ->
        val dao = graph.database.timeLogDao()
        assertNull(dao.getActiveTimeLog())
        val saved = requireNotNull(dao.getById(active.id))
        assertNotNull(saved.endTime)
        assertEquals(60, saved.durationSeconds)
        assertEquals(60_000L, saved.timerActiveElapsedMillis)
        val part = dao.getDayAllocations(active.uuid).single()
        assertEquals(today.toString(), part.localDate)
        assertEquals(60_000L, part.durationMillis)
        val commands = dao.getPendingTimerCommands()
        assertEquals(listOf("start", "stop", "start", "stop"), commands.map { it.commandType })
        assertEquals(listOf(previous, previous, active.uuid, active.uuid), commands.map { it.sessionUuid })
        assertEquals(listOf(1, 2, 1, 2), commands.map { it.sequence })
        commands.forEach { assertNotNull(graph.database.nextRequestDao().origin(NEXT_TIMER, it.commandId)) }
    }

    private suspend fun awaitStopped() {
        withTimeout(15_000) {
            while (true) {
                val descriptor = instrumentation.uiAutomation.executeShellCommand(
                    "dumpsys activity services ${app.packageName}/com.dayforge.domain.service.TimerService")
                val dump = ParcelFileDescriptor.AutoCloseInputStream(descriptor).bufferedReader().use { it.readText() }
                if (!dump.contains("ServiceRecord{")) break
                delay(50)
            }
        }
        instrumentation.waitForIdleSync()
    }
}
