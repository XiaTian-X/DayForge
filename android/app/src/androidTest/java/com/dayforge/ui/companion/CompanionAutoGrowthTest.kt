package com.dayforge.ui.companion

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.dayforge.data.local.AuthenticationSession
import com.dayforge.data.local.DatabaseEpochPublication
import com.dayforge.data.local.DatabaseObjectSelection
import com.dayforge.data.local.LocalDataSession
import com.dayforge.data.local.entity.HabitEntity
import com.dayforge.data.model.CheckFactChange
import com.dayforge.data.model.HabitSchedule
import com.dayforge.data.model.HabitType
import com.dayforge.data.repository.TimerGrowthProof
import com.dayforge.data.repository.TimerDayContribution
import com.dayforge.data.repository.TimerTerminalFeedback
import com.dayforge.data.repository.WidgetFactClaim
import com.dayforge.data.repository.WidgetFactSnapshot
import com.dayforge.domain.model.*
import com.dayforge.domain.service.HabitCompletionOutcome
import com.dayforge.domain.service.DurationDayAllocator
import com.dayforge.data.local.entity.TimerSegmentEntity
import com.dayforge.ui.CountButtonModel
import io.mockk.every
import io.mockk.mockk
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Exercise the original terminal and admission paths. Never synthesize an operation from a stage. */
@RunWith(AndroidJUnit4::class)
class CompanionAutoGrowthTest {
    private fun uuid() = UUID.randomUUID().toString()
    private val day = LocalDate.now()
    private val zone = ZoneId.systemDefault().id
    private val session = LocalDataSession(AuthenticationSession(uuid(), uuid()), uuid(), uuid())
    private val device = uuid()
    private val plan = JsonObject(emptyMap())
    private var live = true
    private val source = DatabaseEpochPublication(Any(), { live }, { if (live) { it(); true } else false }, { live && it() })
    private val row = HabitEntity(id = 11, name = "Read", habitType = HabitType.CHECK_IN,
        iconResId = 1, colorHex = "#123456", schedule = HabitSchedule.Daily, targetCycles = 4,
        completionPolicy = "recurring", appearance = ObjectAppearance(IconReference.Role("habit.custom"), "#123456", "theme"))
    private val head = initialChallengeRoundHead(row.uuid)
    private val claim = WidgetFactClaim(session.authentication.userId, session.authentication.generation,
        session.serverInstanceId, session.syncEpoch, device, row.id, row.uuid, plan, day.toString(), zone,
        uuid(), null, null, 1, head)
    private val before = GrowthCard(row, source, ChallengeGrowth(row, head, 1, false), null,
        false, 0L, null, CheckActionIdentity(session, row.id, row.uuid, device, plan, head), null, null, null)
    private fun checkSnapshot(id: Long, days: Int = 2) = WidgetFactSnapshot(row, claim, null, true, days,
        checkDisplay = CheckDisplayProjection(day, zone, 1L, id, days, false, head, before.check))
    private fun request(visit: CompanionVisit, card: GrowthCard = before, latest: GrowthCard = card,
        timer: String? = null): CompanionAttempt {
        val kind = when (card.habit.habitType) {
            HabitType.COUNTING -> CompanionActivity.COUNT
            HabitType.TIMER -> CompanionActivity.TIMER
            else -> CompanionActivity.CHECK
        }
        return requireNotNull(visit.request(DatabaseObjectSelection.habit(card.habit, source), card.habit.name,
            kind, card.challenge?.roundHead?.roundUuid) { fail("Unexpected navigation") }).also {
            it.watchGrowth(GrowthCapture(card) { latest }, timer)
            it.admitted()
        }
    }

    private fun CompanionAttempt.add(id: Long, snapshot: WidgetFactSnapshot = checkSnapshot(id)) {
        check(HabitCompletionOutcome(followUp = snapshot, checkChange = CheckFactChange(CheckFactChange.Kind.ADDED, id)))
        finish()
    }

    @Test fun verifiedFirstHalfAndTargetUseOnlyOneGestureAndUndoNeverRearmsTheNode() {
        val visit = CompanionVisit { true }
        val first = request(visit, before.copy(challenge = ChallengeGrowth(row, head, 0, false)))
        first.add(1, checkSnapshot(1, 1))
        assertEquals(GrowthStage.FIRST, first.autoGrowth)
        val half = request(visit)
        half.add(2)
        assertEquals(GrowthStage.HALF, half.autoGrowth)
        assertEquals("celebrate", half.performancePose())
        val undo = request(visit)
        undo.check(HabitCompletionOutcome(checkChange = CheckFactChange(CheckFactChange.Kind.REMOVED, 2)))
        undo.finish()
        assertEquals(CompanionPhase.UNDONE, undo.phase)
        assertNull(undo.autoGrowth)
        visit.obscure()
        val repeat = request(visit)
        repeat.add(3)
        assertTrue(repeat.hasSavedReceipt)
        assertNull(repeat.autoGrowth)
        val end = request(visit, before.copy(challenge = ChallengeGrowth(row, head, 3, false)))
        end.add(4, checkSnapshot(4, 4))
        assertEquals(GrowthStage.REACHED, end.autoGrowth)
        val newHead = ChallengeRoundHead(row.uuid, uuid(), 1)
        val newCard = before.copy(challenge = ChallengeGrowth(row, newHead, 1, false),
            check = requireNotNull(before.check).copy(roundHead = newHead))
        val fresh = request(visit, newCard)
        fresh.add(5, checkSnapshot(5).copy(claim = claim.copy(roundHead = newHead),
            checkDisplay = CheckDisplayProjection(day, zone, 1L, 5, 2, false, newHead, newCard.check)))
        assertEquals(GrowthStage.HALF, fresh.autoGrowth)
    }

    @Test fun receivingASaveIsNotEnoughWithoutTheCorrectOriginalDayAndContribution() {
        val projection = requireNotNull(checkSnapshot(1).checkDisplay)
        val read = checkSnapshot(1)
        val changedCache = row.copy(activityRate = 37, activityRateUpdatedAt = row.activityRateUpdatedAt + 1)
        val refreshed = GrowthCapture(before) {
            before.copy(habit = changedCache, completed = true, latest = 1L, quantity = 1L)
        }
        assertNull(GrowthCapture(before) { before.copy(habit = changedCache) }.addition(read, 1, null))
        assertEquals(GrowthStage.HALF, refreshed.addition(read.copy(habit = changedCache), 1, null)?.stage)
        val capture = GrowthCapture(before) { before }
        for (stale in listOf(read.copy(habit = row.copy(targetCycles = 3)), read.copy(hasFailed = true),
            read.copy(claim = claim.copy(generation = uuid())), read.copy(claim = claim.copy(plan = JsonObject(mapOf(
                "other" to kotlinx.serialization.json.JsonNull)))), read.copy(claim = claim.copy(completionUuid = null)),
            read.copy(claim = claim.copy(date = day.minusDays(1).toString())),
            read.copy(claim = claim.copy(timezone = if (zone == "UTC") "Europe/Berlin" else "UTC")),
            read.copy(checkDisplay = projection.copy(todayLatestCompletionId = 2L)),
            read.copy(checkDisplay = projection.copy(todayQuantity = 2L)),
            read.copy(checkDisplay = projection.copy(roundHead = null)), checkSnapshot(1, 3))) {
            assertNull(capture.addition(stale, 1, null))
        }
        assertNull(GrowthCapture(before) { null }.addition(read, 1, null))
        assertNull(GrowthCapture(before) { before.copy(habit = row.copy(uuid = uuid())) }.addition(read, 1, null))
        val attempt = request(CompanionVisit { true })
        live = false
        attempt.add(1)
        assertNull(attempt.autoGrowth)
    }

    @Test fun frozenCountRuleNeedsThisExactIncrementToTurnSevenIntoEight() {
        val counting = row.copy(habitType = HabitType.COUNTING, targetValue = 17)
        val identity = CountActionIdentity(session, row.id, row.uuid, device, plan, head)
        for (countdown in listOf(false, true)) {
            val policy = CountDayPolicy(8, countdown)
            val original = before.copy(habit = counting, challenge = ChallengeGrowth(counting, head, 1, false),
                quantity = 7L, latest = 8L, check = null, count = identity, policy = policy)
            val updated = original.copy(completed = true, quantity = 8L, latest = 9L,
                challenge = ChallengeGrowth(counting, head, 2, false))
            val capture = GrowthCapture(original) { updated }
            val projection = CountDisplayProjection(day, zone, 8L, policy, 9L, 2, false, head, identity)
            val snapshot = WidgetFactSnapshot(counting, claim.copy(countPolicy = policy.toJson()), null, true, 2,
                countDisplay = projection)
            val fact = requireNotNull(claim.completionUuid)
            assertNull(capture.addition(snapshot, 9, uuid()))
            assertNull(capture.addition(snapshot, 8, fact))
            assertNull(capture.addition(snapshot.copy(countDisplay = projection.copy(todayQuantity = 9)), 9, fact))
            assertNull(capture.addition(snapshot.copy(countDisplay = projection.copy(todayPolicy = policy.copy(
                isCountdown = !countdown))), 9, fact))
            // A remote correction qualified yesterday. Today's actual local add only reached 1/8.
            assertNull(GrowthCapture(original.copy(quantity = 0)) { original.copy(quantity = 0) }
                .addition(snapshot.copy(completed = false, countDisplay = projection.copy(todayQuantity = 1)), 9, fact))
            val visit = CompanionVisit { true }
            fun model(): CountButtonModel = mockk {
                every { commandId } returns uuid()
                every { kind } returns CountButtonModel.Kind.SAVED_ADD
            }
            val saved = request(visit, original, updated)
            saved.count(model(), fact, 9, snapshot)
            // No waiting for the later acknowledgement or a subsequent list refresh.
            assertEquals(GrowthStage.HALF, saved.autoGrowth)
            assertEquals("count_mark", saved.performancePose())
            saved.progress(snapshot)
            saved.finish()
            val repeat = request(visit, original, updated)
            repeat.count(model(), fact, 9, snapshot)
            assertNull(repeat.autoGrowth)
            assertTrue(repeat.hasSavedReceipt)
        }
    }

    @Test fun parentOnlyTurnsForTheSameMembersWithExactlyOneQualifiedChildChanging() {
        val parent = row.copy(id = 2, uuid = uuid(), habitType = HabitType.GOAL, completionPolicy = null)
        val child = row.copy(parentHabitId = parent.uuid, targetCycles = null)
        val a = TodayMember(child, head, true, false)
        val b = TodayMember(child.copy(id = 3, uuid = uuid()), null, true, true)
        fun page(vararg members: TodayMember) = TodayGrowth(parent, members.count { it.completed && it.eligible },
            members.count { it.eligible }, day, zone, members.toList())
        val initial = before.copy(habit = child, challenge = null, parent = page(a, b))
        val done = a.copy(completed = true)
        val post = checkSnapshot(31, 1).copy(habit = child)
        fun node(final: TodayGrowth): GrowthStage? {
            val newest = initial.copy(completed = true, quantity = 1, latest = 31, parent = final)
            return request(CompanionVisit { true }, initial, newest).run { add(31, post); autoGrowth }
        }
        assertEquals(GrowthStage.TODAY_ALL, node(page(b, done)))
        assertNull(node(page(done)))
        assertNull(node(page(done, b.copy(habit = b.habit.copy(uuid = uuid())))))
        assertNull(node(page(done, b.copy(completed = false))))
        assertNull(node(page(done, b.copy(eligible = false))))
        assertNull(node(page(done, b.copy(countPolicy = CountDayPolicy(3, true)))))
        assertNull(node(page(done, b).copy(today = day.plusDays(1))))
        assertNull(node(page(a, b)))
        val open = b.copy(completed = false)
        assertTrue(page(a, open).turnedPage(page(done, open), child, head))
        assertFalse(page(a, open).turnedPage(page(done, b), child, head))
    }

    @Test fun askTimerOrOverlapNeverDelaysTheReceiptOrPlaysALateTab() {
        val visit = CompanionVisit { true }
        val first = request(visit)
        val owner = Any()
        visit.ask(requireNotNull(visit.subject(row.uuid)), owner)
        visit.closeAnswer(owner)
        first.add(31)
        assertNull(first.autoGrowth)
        assertTrue(first.hasSavedReceipt)
        val timer = CompanionTimer(uuid(), uuid(), "Focus", true, source)
        visit.updateTimer(timer)
        val during = request(visit)
        visit.updateTimer(null)
        during.add(32)
        assertNull(during.autoGrowth)
        assertTrue(during.hasSavedReceipt)
        val a = request(visit)
        val b = request(visit, before.copy(habit = row.copy(id = 12, uuid = uuid())))
        a.add(33)
        b.add(34)
        assertTrue(a.hasSavedReceipt && b.hasSavedReceipt)
        assertNull(a.autoGrowth)
        assertNull(b.autoGrowth)
    }

    @Test fun stopContributionUsesOnlyQualifiedAllocationsLostWhenRemovingThisSession() {
        val timer = row.copy(habitType = HabitType.TIMER)
        val sourceTimer = TimerActionAuthority(session.authentication.userId, session.authentication.generation,
            session.serverInstanceId, session.syncEpoch, device, row.uuid, uuid(), 2, null, 1, head)
        val yesterday = day.minusDays(1)
        val sessionId = requireNotNull(sourceTimer.sessionUuid)
        val midnight = day.atStartOfDay(ZoneId.of(zone)).toInstant().toEpochMilli()
        fun allocations(a: Long, b: Long) = DurationDayAllocator.allocate(sessionId, row.id, zone,
            listOf(TimerSegmentEntity(sessionUuid = sessionId, sequence = 1, startedAt = midnight - a, endedAt = midnight + b)))
        fun settled(first: Long, second: Long) = TimerHistory(day, 60L, mapOf(yesterday to first, day to second),
            emptyList(), null, emptyList(), head)
        fun proof(history: TimerHistory, a: Long, b: Long) = TimerGrowthProof.from(timer, sourceTimer,
            history, allocations(a, b), ZoneId.of(zone))
        val split = allocations(1L, 59_999L)
        assertEquals(listOf(yesterday.toString(), day.toString()), split.map { it.localDate })
        assertEquals(midnight, split.last().localDateEpoch)
        for (bad in listOf(day.toEpochDay(), midnight + 1L)) {
            assertNull(TimerGrowthProof.from(timer, sourceTimer, settled(60_000, 60_000),
                listOf(split.first(), split.last().copy(localDateEpoch = bad)), ZoneId.of(zone)))
        }
        assertNull(proof(settled(1, 59_999), 1, 59_999))
        assertNull(proof(settled(120_000, 120_000), 60_000, 60_000))
        val once = requireNotNull(proof(settled(120_000, 60_000), 1, 59_999))
        assertTrue(once.qualifiedToday)
        assertEquals(1, once.contributedDays)
        assertEquals(2, once.after.days)
        assertEquals(2, requireNotNull(proof(settled(60_000, 60_000), 1, 59_999)).contributedDays)
        assertNull(proof(settled(60_000, 60_000).copy(targetSeconds = 300), 1, 59_999))
        assertNull(proof(settled(60_000, 60_000).copy(roundHead = ChallengeRoundHead(row.uuid, uuid(), 1)), 1, 59_999))
    }

    @Test fun dailyTimerWithoutAChallengeMayTidyOnlyItsVerifiedParentPage() {
        val parent = row.copy(id = 2, uuid = uuid(), habitType = HabitType.GOAL, completionPolicy = null)
        val clock = row.copy(parentHabitId = parent.uuid, habitType = HabitType.TIMER, targetCycles = null)
        val ticket = TimerActionAuthority(session.authentication.userId, session.authentication.generation,
            session.serverInstanceId, session.syncEpoch, device, row.uuid, uuid(), 2, null, 1, head)
        val sessionId = requireNotNull(ticket.sessionUuid)
        val start = day.atTime(12, 0).atZone(ZoneId.of(zone)).toInstant().toEpochMilli()
        val part = DurationDayAllocator.allocate(sessionId, clock.id, zone,
            listOf(TimerSegmentEntity(sessionUuid = sessionId, sequence = 1, startedAt = start, endedAt = start + 60_000L))).single()
        assertNull(TimerDayContribution.from(clock, ticket,
            listOf(part.copy(localDateEpoch = day.toEpochDay())), ZoneId.of(zone)))
        fun contribution(ms: Long) = requireNotNull(TimerDayContribution.from(clock, ticket,
            listOf(part.copy(durationMillis = ms)), ZoneId.of(zone)))
        val pending = TodayMember(clock, head, true, false, timerMillis = 1L)
        val complete = pending.copy(completed = true, timerMillis = 60_001L)
        fun page(member: TodayMember) = TodayGrowth(parent, if (member.completed) 1 else 0, 1,
            day, zone, listOf(member))
        val first = before.copy(habit = clock, check = null, challenge = null, parent = page(pending), timer = ticket)
        val last = first.copy(completed = true, quantity = 60, timer = null, parent = page(complete))
        fun terminal(ms: Long = 60_000) = TimerTerminalFeedback(ticket, null, sessionId, 2,
            TimerTerminalFeedback.Saved(60), contribution(ms))
        fun deliver(end: GrowthCard, event: TimerTerminalFeedback = terminal()): GrowthStage? {
            val visit = CompanionVisit { true }
            visit.updateTimer(CompanionTimer(row.uuid, sessionId, "Read", false, source))
            val attempt = request(visit, first, end, sessionId)
            attempt.terminal(event)
            assertTrue(attempt.hasSavedReceipt)
            assertNull(attempt.targetProgress)
            return attempt.autoGrowth
        }
        val event = terminal()
        assertEquals(GrowthStage.TODAY_ALL, deliver(last, event))
        assertNull(deliver(last, event))
        assertNull(deliver(first))
        assertNull(deliver(last, terminal(59_999)))
        // Also cover an ordinary replica. A single millisecond yesterday
        // must not be counted toward today's previously settled millisecond.
        val plain = ticket.copy(challengeContract = 0, challengeHead = null)
        val midnight = day.atStartOfDay(ZoneId.of(zone)).toInstant().toEpochMilli()
        val split = DurationDayAllocator.allocate(sessionId, clock.id, zone,
            listOf(TimerSegmentEntity(sessionUuid = sessionId, sequence = 1,
                startedAt = midnight - 1, endedAt = midnight + 59_999)))
        val daily = requireNotNull(TimerDayContribution.from(clock, plain, split, ZoneId.of(zone)))
        assertEquals(59_999L, daily.millis)
        val plainStart = first.copy(timer = plain, parent = page(pending.copy(roundHead = null)))
        val plainEnd = last.copy(parent = page(complete.copy(roundHead = null, timerMillis = 60_000L)))
        val plainSaved = TimerTerminalFeedback(plain, null, sessionId, 2, TimerTerminalFeedback.Saved(60), daily)
        val plainNode = GrowthCapture(plainStart) { plainEnd }.settlement(plainSaved)
        assertEquals(GrowthStage.TODAY_ALL, plainNode?.stage)
        assertEquals(parent.uuid, plainNode?.uuid)
        assertNull(deliver(last.copy(parent = null)))
        assertNull(deliver(last.copy(parent = page(complete.copy(timerMillis = 59_999)))))
        assertNull(deliver(last.copy(parent = page(complete.copy(roundHead = null)))))
        assertNull(deliver(last.copy(parent = page(complete.copy(habit = clock.copy(targetValue = 2))))))
        assertNull(TimerDayContribution.from(clock, ticket, listOf(part.copy(sessionUuid = uuid())), ZoneId.of(zone)))
        assertNull(TimerDayContribution.from(clock, ticket, listOf(part.copy(localDate = day.minusDays(1).toString())),
            ZoneId.of(zone)))
        assertNull(TimerDayContribution.from(clock.copy(parentHabitId = null), ticket, listOf(part), ZoneId.of(zone)))
        assertNull(TimerDayContribution.from(clock.copy(targetCycles = 4), ticket, listOf(part), ZoneId.of(zone)))
    }

    @Test fun onlyOneWindowCanMarkASettledStopAndOnlyTheOriginalPlanMayContributeDays() {
        val clock = row.copy(habitType = HabitType.TIMER)
        val sourceTimer = TimerActionAuthority(session.authentication.userId, session.authentication.generation,
            session.serverInstanceId, session.syncEpoch, device, row.uuid, uuid(), 2, null, 1, head)
        val original = before.copy(habit = clock, check = null, timer = sourceTimer,
            challenge = ChallengeGrowth(clock, head, 0, false))
        val sessionId = requireNotNull(sourceTimer.sessionUuid)
        val after = ChallengeGrowth(clock, head, 2, false)
        fun stop(value: ChallengeGrowth, days: Int) = TimerTerminalFeedback(sourceTimer, null, sessionId, 2,
            TimerTerminalFeedback.Saved(150), TimerGrowthProof(value, days, true))
        val delivery = stop(after, 2)
        fun deliver(value: TimerTerminalFeedback, switch: Boolean = false): CompanionAttempt {
            val visit = CompanionVisit { true }
            visit.updateTimer(CompanionTimer(row.uuid, sessionId, "Read", false, source))
            val input = request(visit, original, timer = sessionId)
            if (switch) visit.updateTimer(CompanionTimer(uuid(), uuid(), "Other", false, source))
            input.terminal(value)
            assertTrue(input.hasSavedReceipt)
            return input
        }
        assertNull(deliver(stop(after, 1)).autoGrowth)
        assertNull(deliver(stop(ChallengeGrowth(clock.copy(targetValue = 5), head, 2, false), 2)).autoGrowth)
        assertNull(deliver(stop(after, 2), switch = true).autoGrowth)
        assertEquals(GrowthStage.HALF, deliver(delivery).autoGrowth)
        assertNull(deliver(delivery).autoGrowth)
    }
}
