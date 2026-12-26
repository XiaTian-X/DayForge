package com.dayforge.data.repository

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.dayforge.data.local.entity.HabitEntity
import com.dayforge.data.model.FailMode
import com.dayforge.data.model.HabitSchedule
import com.dayforge.data.model.HabitType
import com.dayforge.domain.model.*
import com.dayforge.domain.service.FailureChecker
import com.dayforge.domain.service.HabitStatusCalculator
import com.dayforge.domain.service.StrictFailureState
import com.dayforge.ui.screens.dashboard.DashboardHabitListBuilder
import com.dayforge.ui.screens.nested.NestedHabitTreeBuilder
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.time.ZonedDateTime

@RunWith(AndroidJUnit4::class)
class CompanionGrowthSourceTest : NextObjectEditorFixture() {
    @Test fun bothPagesFollowQualifiedDaysAndUndoWithoutWritingFactsOrOutbox() = runBlocking<Unit> {
        startFixtureRounds()
        val repo = creatingHabits()
        suspend fun create(title: String, type: HabitType, parent: String? = null): HabitEntity {
            val goal = type == HabitType.GOAL
            val id = repo.createHabit(title, "", type, 0, "#123456", HabitSchedule.Daily,
                targetValue = if (type == HabitType.COUNTING) 8 else 1,
                parentHabitId = parent, targetCycles = if (goal) 7 else 4, failMode = FailMode.LOOSE,
                appearance = ObjectAppearance(IconReference.Role(if (goal) "goal.custom" else "habit.custom"), "#123456", "object"),
                completionPolicy = if (goal) null else "recurring", creationAuthority = creator.capture())
            return requireNotNull(db.habitDao().getVisibleHabitById(id))
        }
        val parent = create("Reading plan", HabitType.GOAL)
        val replica = ReplicaPresentationRepository(db, tokens, sessions)
        val counts = CountHistoryReader(db, tokens, sessions)
        val checks = CheckHistoryReader(db, tokens, sessions)
        val timers = NextTimerWriter(db, tokens, sessions)
        val failure = FailureChecker(db.completionDao(), db.timeLogDao(), counts, checks)
        val day = GoalDayReader(db, tokens, sessions, replica, counts, checks, timers)
        val tree = NestedHabitTreeBuilder(db.habitDao(), db.completionDao(), db.timeLogDao(), failure,
            onceRepository(), timers, counts, checks, goalDayReader = day)
        val dashboard = DashboardReadRepository(db, tokens, sessions, replica, counts, checks)
        val cards = DashboardHabitListBuilder(HabitStatusCalculator(failure, db.completionDao(), db.timeLogDao(),
            onceRepository(), timers, counts, checks))
        suspend fun compare(done: Int, vararg expected: Pair<HabitEntity, Int>) {
            val facts = db.completionDao().getAllCompletionsOnce()
            val queue = db.syncOutboxDao().getAll()
            val nested = tree.build(listOf(parent), facts).single()
            val page = requireNotNull(nested.todayGrowth)
            assertTrue(page.current(parent)); assertNull(nested.habit.goalSuccess)
            assertEquals(done, page.done); assertEquals(expected.size, page.total)
            assertEquals(nested.totalChildren, page.total); assertEquals(nested.completedChildren, page.done)
            val home = cards.project(dashboard.readProjection(ZonedDateTime.now()))
            assertNull(home.single { it.habit.uuid == parent.uuid }.challengeGrowth)
            for ((child, days) in expected) {
                val book = requireNotNull(nested.children.single { it.habit.uuid == child.uuid }.challengeGrowth)
                val row = home.single { it.habit.uuid == child.uuid }
                assertTrue(book.current(row.habit))
                assertEquals(row.challengeGrowth, book)
                assertEquals(initialChallengeRoundHead(child.uuid), book.roundHead)
                assertEquals(days, book.days); assertEquals(4, book.target)
            }
            assertEquals(facts, db.completionDao().getAllCompletionsOnce())
            assertEquals(queue, db.syncOutboxDao().getAll())
        }
        compare(0)
        val check = create("Read", HabitType.CHECK_IN, parent.uuid)
        val count = create("Water", HabitType.COUNTING, parent.uuid)
        assertNull(day.read(parent, listOf(check))) // invisible-to-caller second member
        compare(0, check to 0, count to 0)
        val tick = repo.logCompletion(app, check.id)
        repo.logCompletion(app, count.id, 7)
        compare(1, check to 1, count to 0)
        val eighth = repo.logCompletion(app, count.id)
        compare(2, check to 1, count to 1)
        val ninth = repo.logCompletion(app, count.id)
        compare(2, check to 1, count to 1)
        repo.undoCompletion(app, ninth)
        compare(2, check to 1, count to 1)
        repo.undoCompletion(app, eighth)
        compare(1, check to 1, count to 0)
        repo.logCompletion(app, count.id)
        repo.undoCompletion(app, tick)
        compare(1, check to 0, count to 1)
        val timer = create("Focus", HabitType.TIMER, parent.uuid)
        compare(1, check to 0, count to 1, timer to 0)
    }

    @Test fun ordinaryReplicaKeepsTodaysWorksheetWithoutInventingAnyChallengeRound() = runBlocking<Unit> {
        register()
        val repo = creatingHabits()
        suspend fun create(title: String, type: HabitType, parent: String? = null): HabitEntity {
            val goal = type == HabitType.GOAL
            val id = repo.createHabit(title, "", type, 0, "#123456", HabitSchedule.Daily, parentHabitId = parent,
                targetCycles = if (goal) null else 4, failMode = FailMode.LOOSE,
                appearance = ObjectAppearance(IconReference.Role(if (goal) "goal.custom" else "habit.custom"), "#123456", "object"),
                completionPolicy = if (goal) null else "recurring", creationAuthority = creator.capture())
            return requireNotNull(db.habitDao().getVisibleHabitById(id))
        }
        val parent = create("Plan", HabitType.GOAL)
        val check = create("Reading", HabitType.CHECK_IN, parent.uuid)
        create("Water", HabitType.COUNTING, parent.uuid)
        create("Focus", HabitType.TIMER, parent.uuid)
        repo.logCompletion(app, check.id)
        val replica = ReplicaPresentationRepository(db, tokens, sessions)
        val counts = CountHistoryReader(db, tokens, sessions)
        val checks = CheckHistoryReader(db, tokens, sessions)
        val timers = NextTimerWriter(db, tokens, sessions)
        val failure = FailureChecker(db.completionDao(), db.timeLogDao(), counts, checks)
        val day = GoalDayReader(db, tokens, sessions, replica, counts, checks, timers)
        val tree = NestedHabitTreeBuilder(db.habitDao(), db.completionDao(), db.timeLogDao(), failure,
            onceRepository(), timers, counts, checks, goalDayReader = day)
        val nested = tree.build(listOf(parent), db.completionDao().getAllCompletionsOnce()).single()
        val page = requireNotNull(nested.todayGrowth)
        assertEquals(3, page.total)
        assertEquals(1, page.done)
        assertTrue(nested.children.all { it.challengeGrowth == null })
    }

    @Test fun missingTimerUnknownCountAndChangingDateOrZoneCannotYieldACompleteRoster() {
        val now = ZonedDateTime.now()
        val day = now.toLocalDate()
        val head = initialChallengeRoundHead(habit.uuid)
        val timerHead = initialChallengeRoundHead(timerHabit.uuid)
        val unknown = CountHistory(day, emptyMap(), mapOf(day to 8L), null, setOf(day), emptyList(), head)
        val frame = GoalDayFrame(now, mapOf(habit.id to unknown), emptyMap(), mapOf(timerHabit.id to null), tracksRounds = true)
        assertNull(frame.verifiedMember(habit, true, false))
        assertNull(frame.verifiedMember(timerHabit, true, false))
        val task = habit.copy(habitType = HabitType.CHECK_IN, completionPolicy = "recurring")
        val ordinary = CheckDisplayProjection(day, now.zone.id, 0L, null, 0, false, null, null)
        fun checkFrame(rounds: Boolean, value: CheckDisplayProjection) =
            GoalDayFrame(now, emptyMap(), mapOf(task.id to value), emptyMap(), tracksRounds = rounds)
                .verifiedMember(task, true, false)
        assertNull(checkFrame(true, ordinary))
        assertNull(checkFrame(false, ordinary.copy(roundHead = head)))
        assertNotNull(checkFrame(false, ordinary))
        assertNotNull(checkFrame(true, ordinary.copy(roundHead = head)))
        assertNull(unknown.summary.challengeFor(habit.copy(targetCycles = 4), now.zone, false))
        val parent = habit.copy(habitType = HabitType.GOAL, completionPolicy = null)
        val page = TodayGrowth(parent, 1, 2)
        assertTrue(page.current(parent))
        assertFalse(page.copy(today = day.minusDays(1)).current(parent))
        assertFalse(page.copy(zoneId = if (now.zone.id == "UTC") "Europe/Paris" else "UTC").current(parent))
        assertFalse(page.current(parent.copy(uuid = timerHead.activityUuid)))
    }

    @Test fun settledDisplayUsesItsOwnRoundAndThresholdAndRejectsPartialProgress() {
        val now = ZonedDateTime.now()
        val timer = timerHabit.copy(targetCycles = 4, targetValue = 5)
        val round = ChallengeRoundHead(timer.uuid, id(499), 1)
        val result = TimerDisplayProjection(now.toLocalDate(), now.zone.id, round, 300, 60_000,
            1, now.toLocalDate().minusDays(1), 0, 1, 100, StrictFailureState.NOT_FAILED)
        val book = requireNotNull(result.challengeFor(timer))
        assertEquals(round, book.roundHead); assertEquals(1, book.days); assertFalse(result.completedToday)
        assertFalse(book.current(timer.copy(targetCycles = 5)))
        assertFalse(book.current(timer.copy(uuid = habit.uuid)))
        assertFalse(book.copy(today = now.toLocalDate().minusDays(1)).current(timer))
        assertNull(result.challengeFor(timer.copy(targetCycles = 0)))
        assertNull(result.challengeFor(timer.copy(targetCycles = null)))
        assertNull(result.challengeFor(timer.copy(appearance = null)))
        assertNull(result.challengeFor(timer.copy(completionPolicy = "one_and_done")))
        assertNull(result.copy(targetSeconds = 60).challengeFor(timer))
        assertNull(result.copy(roundHead = null).challengeFor(timer))
        assertNull(result.copy(roundHead = initialChallengeRoundHead(habit.uuid)).challengeFor(timer))
        assertNull(result.copy(failure = StrictFailureState.AWAITING_TIMER_SETTLEMENT).challengeFor(timer))
        assertTrue(requireNotNull(result.copy(failure = StrictFailureState.FAILED).challengeFor(timer)).failed)
        assertEquals(5, requireNotNull(result.copy(qualifiedDayCount = 5).challengeFor(timer)).days)
    }
}
