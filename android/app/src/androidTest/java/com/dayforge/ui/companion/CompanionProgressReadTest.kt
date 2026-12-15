package com.dayforge.ui.companion

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.dayforge.data.local.AuthenticationSession
import com.dayforge.data.local.DatabaseEpochPublication
import com.dayforge.data.local.DatabaseObjectSelection
import com.dayforge.data.local.LocalDataSession
import com.dayforge.data.local.entity.HabitEntity
import com.dayforge.R
import com.dayforge.data.model.CheckFactChange
import com.dayforge.domain.service.HabitCompletionOutcome
import com.dayforge.data.model.HabitSchedule
import com.dayforge.data.model.HabitType
import com.dayforge.domain.model.ChallengeRoundHead
import com.dayforge.domain.model.CheckActionIdentity
import com.dayforge.domain.model.CountActionIdentity
import com.dayforge.domain.model.IconReference
import com.dayforge.domain.model.ObjectAppearance
import com.dayforge.domain.model.initialChallengeRoundUuid
import com.dayforge.domain.service.CommittedActionRefreshFailed
import com.dayforge.ui.DataReadMonitor
import com.dayforge.ui.ProgressReadSource
import java.util.UUID
import com.dayforge.ui.ProgressReadRequest
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CompanionProgressReadTest {
    private val owner = Any()
    private var epoch = 1
    private fun publication(host: Any = owner): DatabaseEpochPublication {
        val captured = epoch
        return DatabaseEpochPublication(host, { epoch == captured },
            { assign -> (epoch == captured).also { if (it) assign() } }, { assign -> epoch == captured && assign() })
    }
    private val habit = HabitEntity(id = 7, name = "Reading", habitType = HabitType.CHECK_IN,
        iconResId = 1, colorHex = "#123456", schedule = HabitSchedule.Daily, completionPolicy = "recurring",
        appearance = ObjectAppearance(IconReference.Role("task.reading"), "#123456", "object"))
    private val session = LocalDataSession(AuthenticationSession("original", "first login"), "server", "replica")
    private val head = ChallengeRoundHead(habit.uuid, initialChallengeRoundUuid(habit.uuid), 0)
    private val check = CheckActionIdentity(session, habit.id, habit.uuid, "device", buildJsonObject {}, head)
    private val selection = DatabaseObjectSelection.habit(habit, publication())
    private val source = requireNotNull(ProgressReadSource.from(selection, habit, null, check))
    private val monitor = DataReadMonitor("ProgressReadTest")
    private var pageCurrent = true
    private val visit = CompanionVisit(belongsHere = { pageCurrent }) { pageCurrent }
    private lateinit var requested: ProgressReadRequest
    private var retries = 0
    private fun issue() = requireNotNull(visit.request(selection, habit.name, CompanionActivity.CHECK, head.roundUuid,
        refresh = { retries++; requireNotNull(monitor.retryProgress(owner, source)).also { requested = it } }) {}).also {
        it.admitted()
        it.failed(CommittedActionRefreshFailed(IllegalStateException("progress")))
        it.finish()
    }

    @Test fun onlyTheNamedIssueInItsOriginalVisitCanConsumeTheMatchingPublishedRead() {
        val first = issue()
        val second = issue()
        first.refresh()
        val originalGeneration = requested.generation
        val request = requireNotNull(monitor.takeProgressRead(originalGeneration))
        assertNull(monitor.takeProgressRead(originalGeneration))
        assertTrue(request.matches(habit, null, check))
        val current = DatabaseObjectSelection.habit(habit, publication())
        visit.progressObserved(0L, current)
        visit.progressObserved(request.generation, DatabaseObjectSelection.metric(habit.id, habit.uuid, publication()))
        visit.progressObserved(request.generation, DatabaseObjectSelection.habit(9, habit.uuid, publication()))
        visit.progressObserved(request.generation, DatabaseObjectSelection.habit(habit.id, "other", publication()))
        visit.progressObserved(request.generation, DatabaseObjectSelection.habit(habit, publication(Any())))
        pageCurrent = false
        visit.progressObserved(request.generation, current)
        assertEquals(listOf(first, second), visit.problems.toList())
        pageCurrent = true
        visit.progressObserved(request.generation, current)
        visit.progressObserved(request.generation, current)
        assertEquals(listOf(second), visit.problems.toList())
        assertSame(second, visit.current)
        assertEquals(1, retries)
        assertFalse(request.outstanding)
    }

    @Test fun unrelatedSuccessFailedReadSupersessionAndRevokedPagesNeverResolveAnIssue() = runTest {
        val problem = issue()
        problem.refresh()
        val old = requireNotNull(monitor.takeProgressRead(requested.generation))
        val row = DatabaseObjectSelection.habit(habit, publication())
        assertNull(monitor.read<String?>(null) { error("synthetic failed projection") })
        monitor.publicationSucceeded() // An unrelated DAO succeeded, without producing a marked row.
        visit.progressObserved(0L, row)
        assertTrue(problem in visit.problems)
        problem.refresh()
        val second = requireNotNull(monitor.takeProgressRead(requested.generation))
        visit.progressObserved(old.generation, row)
        monitor.retry()
        visit.progressObserved(second.generation, row)
        assertTrue(problem in visit.problems)
        problem.refresh()
        val third = requireNotNull(monitor.takeProgressRead(requested.generation))
        visit.obscure()
        visit.progressObserved(third.generation, row)
        assertTrue(problem in visit.problems)
        problem.refresh()
        val fourth = requireNotNull(monitor.takeProgressRead(requested.generation))
        epoch++
        visit.progressObserved(fourth.generation, DatabaseObjectSelection.habit(habit, publication()))
        assertTrue(problem in visit.problems)
        problem.refresh()
        assertEquals(4, retries)
        visit.leave()
        assertTrue(visit.problems.isEmpty())
        assertFalse(fourth.outstanding)
    }

    @Test fun onlyAConfirmedCompanionOwnsAnAdmittedFailureAcrossOcclusion() {
        val context = androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().targetContext
        val bad = IllegalStateException("original result unavailable")
        val fallback = mutableListOf<String>()
        val source = publication()
        var foreground = true
        var onPage = true
        val page = CompletionFeedbackPage { onPage }
        val revision = 1L
        val mode = CompanionModeRead(revision) { revision }
        val screen = CompanionVisit(belongsHere = { onPage && mode.current() }, handlesProblems = mode::explicitCompanion) { foreground && onPage }
        fun request(): Pair<CompanionAttempt, CompletionFailureFeedback> {
            val attempt = requireNotNull(screen.request(selection, habit.name, CompanionActivity.CHECK) {})
            return attempt to CompletionFailureFeedback(page, source, attempt)
        }
        val (pending, cold) = request()
        cold.admit()
        cold.failed(context, bad, fallback::add)
        assertEquals(listOf(context.getString(com.dayforge.R.string.companion_verify)), fallback)
        assertTrue(screen.problems.isEmpty())
        mode.resolve(null, com.dayforge.data.companion.CompanionMode.COMPACT)
        pending.finish()
        assertTrue(screen.problems.isEmpty())

        val (unadmitted, before) = request()
        before.failed(context, IllegalStateException("DATABASE_EPOCH_SELECTION_CHANGED"), fallback::add)
        assertEquals(context.getString(com.dayforge.R.string.database_view_expired), fallback.last())
        assertFalse(unadmitted in screen.problems)
        val (rejected, decline) = request()
        decline.admit(); decline.rejected(context) { fail("Duplicate refusal: $it") }
        assertEquals(CompanionPhase.NOT_RECORDED, rejected.phase)
        val (unknown, original) = request()
        original.admit(); foreground = false; screen.obscure()
        original.failed(context, bad) { fail("Obscured active visit lost its issue: $it") }
        unknown.finish()
        assertEquals(CompanionPhase.UNKNOWN, unknown.phase)
        foreground = true
        assertTrue(screen.canInspect(unknown)); assertTrue(screen.canInspect(rejected))

        // A pending read can resolve to a legacy-only choice or OFF while this operation is running.
        for (choice in listOf(null, com.dayforge.data.companion.CompanionMode.OFF)) {
            val read = CompanionModeRead(2L) { 2L }
            val visit = CompanionVisit(handlesProblems = read::explicitCompanion) { true }
            val item = requireNotNull(visit.request(selection, habit.name, CompanionActivity.CHECK) {})
            val original = CompletionFailureFeedback(page, source, item)
            original.admit()
            read.resolve(null, choice)
            val count = fallback.size
            original.failed(context, bad, fallback::add)
            assertEquals(count + 1, fallback.size)
            assertEquals(context.getString(com.dayforge.R.string.companion_verify), fallback.last())
            assertTrue(visit.problems.isEmpty())
        }

        val plain = CompletionFailureFeedback(page, source, null)
        plain.admit(); plain.failed(context, bad, fallback::add)
        plain.rejected(context, fallback::add)
        assertEquals(listOf(context.getString(com.dayforge.R.string.companion_verify),
            context.getString(com.dayforge.R.string.companion_not_recorded)), fallback.takeLast(2))
        val emitted = fallback.toList()
        onPage = false
        plain.failed(context, bad, fallback::add)
        onPage = true
        page.leave(); screen.leave()
        original.failed(context, bad, fallback::add)
        assertEquals(emitted, fallback); assertTrue(screen.problems.isEmpty())
        val restored = CompletionFailureFeedback(CompletionFeedbackPage { true }, source, null)
        restored.admit(); epoch++
        restored.failed(context, bad, fallback::add)
        assertEquals(emitted, fallback)
    }

    @Test fun originalCheckReportsItsDirectionBeforeProgressWithoutStealingAnotherCardsTurn() {
        val first = requireNotNull(visit.request(selection, habit.name, CompanionActivity.CHECK) {})
        var sameRound = true
        first.bindCheck { sameRound }
        first.admitted()
        val other = DatabaseObjectSelection.habit(11, "other", publication())
        val second = requireNotNull(visit.request(other, "Other", CompanionActivity.CHECK) {})
        second.admitted()
        val added = CheckFactChange(CheckFactChange.Kind.ADDED, 31)
        first.localCheck(added)
        assertSame(second, visit.current)
        assertSame(second, visit.cardStatus(other.uuid))
        assertSame(first, visit.cardStatus(habit.uuid))
        assertEquals(CompanionPhase.CHECK_ADD_READING, first.phase)
        assertFalse(first.hasSavedReceipt)
        assertNull(first.weekCandidate)
        assertNull(first.remainingDays)
        assertNull(first.targetProgress)
        sameRound = false
        assertNull(visit.cardStatus(habit.uuid))
        first.finish()
        assertSame(second, visit.current)
        assertNull(visit.cardStatus(habit.uuid))

        second.localCheck(added)
        second.check(HabitCompletionOutcome(goalProgress = 7, checkChange = added))
        second.finish()
        assertSame(second, visit.current)
        assertEquals(CompanionPhase.SAVED, second.phase)
        assertEquals(7, second.targetProgress)
        assertTrue(second.hasSavedReceipt)
        val duplicate = requireNotNull(visit.request(other, "Other", CompanionActivity.CHECK) {})
        duplicate.admitted()
        duplicate.localCheck(added)
        assertEquals(CompanionPhase.WRITING, duplicate.phase)
        duplicate.check(HabitCompletionOutcome(checkChange = added))
        duplicate.finish()
        assertNull(visit.current)
        assertNull(visit.cardStatus(other.uuid))
    }

    @Test fun checkReadFailuresKeepTheReturnedFactAcrossFocusLossAndInPlainFeedback() {
        val context = androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().targetContext
        val page = CompletionFeedbackPage { pageCurrent }
        val error = IllegalStateException("progress unavailable")
        val changes = listOf(
            CheckFactChange(CheckFactChange.Kind.ADDED, 7),
            CheckFactChange(CheckFactChange.Kind.REMOVED, 7),
            CheckFactChange(CheckFactChange.Kind.NO_CHANGE, null)
        )
        val reading = listOf(CompanionPhase.CHECK_ADD_READING, CompanionPhase.CHECK_UNDO_READING,
            CompanionPhase.CHECK_UNCHANGED_READING)
        val failed = listOf(CompanionPhase.REFRESH_FAILED, CompanionPhase.UNDO_REFRESH_FAILED,
            CompanionPhase.UNCHANGED_REFRESH_FAILED)
        val words = listOf(R.string.record_saved_refresh_failed, R.string.companion_undo_refresh, R.string.companion_unchanged_refresh)
        changes.forEachIndexed { i, change ->
            val item = requireNotNull(visit.request(selection, habit.name, CompanionActivity.CHECK,
                refresh = { retries++; null }) {})
            val original = CompletionFailureFeedback(page, selection.publication, item)
            original.admit()
            original.checkReturned(change)
            assertEquals(reading[i], item.phase)
            assertFalse(item.hasSavedReceipt)
            visit.obscure()
            original.failed(context, error) { fail("Duplicate notice: $it") }
            item.finish()
            assertEquals(failed[i], item.phase)
            assertTrue(visit.canInspect(item))
            assertTrue(item.canRefresh)
            assertNull(visit.current)
            item.refresh()
            assertEquals(i + 1, retries)

            val plain = CompletionFailureFeedback(page, selection.publication, null)
            val messages = mutableListOf<String>()
            plain.admit()
            plain.failed(context, CommittedActionRefreshFailed(error, change), messages::add)
            plain.checkReturned(change)
            plain.failed(context, error, messages::add)
            pageCurrent = false
            plain.failed(context, error, messages::add)
            pageCurrent = true
            assertEquals(List(2) { context.getString(words[i]) }, messages)
        }
    }

    @Test fun filteringKeepsTheOriginalIssueButAnObservedNewRoundRetiresItPermanently() {
        val context = androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().targetContext
        var row: CheckActionIdentity? = check
        var opens = 0
        val attempt = requireNotNull(visit.request(selection, habit.name, CompanionActivity.CHECK, head.roundUuid,
            refresh = { requireNotNull(monitor.retryProgress(owner, source)).also { requested = it } }) { opens++ })
        val feedback = CompletionFailureFeedback(CompletionFeedbackPage.Standalone, selection.publication, attempt)
        feedback.bindCheck { row?.let { source.matches(habit, null, it) } ?: true }
        feedback.admit()
        feedback.checkReturned(CheckFactChange(CheckFactChange.Kind.ADDED, 21))
        row = null
        visit.discardExpiredChecks()
        feedback.failed(context, IllegalStateException("progress")) { fail(it) }
        attempt.finish()
        attempt.inspect()
        assertEquals(1, opens)
        attempt.refresh()
        assertTrue(requested.outstanding)
        row = check.copy(roundHead = ChallengeRoundHead(habit.uuid, UUID.randomUUID().toString(), 1))
        visit.discardExpiredChecks()
        row = check
        visit.discardExpiredChecks()
        assertFalse(requested.outstanding)
        assertNull(visit.current)
        assertTrue(visit.problems.isEmpty())
        assertFalse(visit.canInspect(attempt))
        attempt.inspect()
        feedback.failed(context, IllegalStateException("late")) { fail(it) }
        assertEquals(1, opens)
        assertTrue(visit.problems.isEmpty())
    }

    @Test fun explicitUndoNeverAddsOrCelebratesAndLateCallbacksCannotReviveAnExpiredSource() {
        fun start() = requireNotNull(visit.request(selection, habit.name, CompanionActivity.CHECK) {}).also { it.admitted() }
        val undo = start()
        undo.removing()
        assertEquals(CompanionPhase.REMOVING, undo.phase)
        val removed = CheckFactChange(CheckFactChange.Kind.REMOVED, 21)
        undo.check(HabitCompletionOutcome(checkChange = removed))
        undo.finish()
        assertEquals(CompanionPhase.UNDONE, undo.phase)
        assertFalse(undo.hasSavedReceipt)
        assertNull(undo.weekCandidate)
        val missing = start()
        missing.removing()
        missing.check(HabitCompletionOutcome(checkChange = CheckFactChange(CheckFactChange.Kind.NO_CHANGE, null)))
        missing.finish()
        assertEquals(CompanionPhase.NO_CHANGE, missing.phase)
        assertFalse(missing.hasSavedReceipt)
        val expired = start()
        epoch++
        expired.localCheck(removed)
        expired.failed(CommittedActionRefreshFailed(IllegalStateException("progress"), removed))
        expired.finish()
        assertNull(visit.cardStatus(habit.uuid))
        assertTrue(visit.problems.isEmpty())
    }

    @Test fun failedExplicitReadCanWakeMaintenanceOnceWithoutReplayingTheRead() = runTest {
        var wakes = 0
        var reads = 0
        suspend fun refuse() = monitor.read(false) { reads++; error("read unavailable") }
        assertFalse(refuse())
        assertEquals(0, wakes)
        monitor.retry { wakes++ }
        assertFalse(refuse())
        assertEquals(1, wakes)
        assertFalse(refuse())
        assertEquals(1, wakes)
        monitor.retry { wakes++ }
        assertTrue(monitor.read(false) { reads++; true })
        assertFalse(refuse())
        assertEquals(1, wakes)
        assertEquals(5, reads)
    }

    @Test fun sourceProjectionRejectsChangedSessionDeviceRoundKindOrMissingAuthority() {
        val request = requireNotNull(monitor.retryProgress(owner, source))
        val restarted = ChallengeRoundHead(habit.uuid, UUID.randomUUID().toString(), 1)
        assertTrue(request.matches(habit, null, check))
        for (changed in listOf(check.copy(session = session.copy(authentication = AuthenticationSession("new", "new login"))),
            check.copy(session = session.copy(syncEpoch = "next")), check.copy(session = session.copy(serverInstanceId = "new")),
            check.copy(deviceId = "other"), check.copy(roundHead = restarted), check.copy(habitId = habit.id + 1),
            check.copy(habitUuid = "other"))) assertFalse(request.matches(habit, null, changed))
        assertFalse(request.matches(habit.copy(completionPolicy = "one_and_done"), null, check))
        assertFalse(request.matches(habit.copy(id = habit.id + 1), null, check))
        assertFalse(request.matches(habit.copy(uuid = "other"), null, check))
        assertFalse(request.matches(habit.copy(appearance = null), null, null))
        assertNull(ProgressReadSource.from(selection, habit, null, null))
        assertNull(monitor.retryProgress(Any(), source))
        val legacy = habit.copy(appearance = null)
        val legacyCheck = requireNotNull(ProgressReadSource.from(selection, legacy, null, null))
        assertTrue(legacyCheck.matches(legacy, null, null))
        val counter = legacy.copy(habitType = HabitType.COUNTING)
        val count = CountActionIdentity(session, counter.id, counter.uuid, "device", null, null, counter)
        val legacyCount = requireNotNull(ProgressReadSource.from(selection, counter, count, null))
        assertTrue(legacyCount.matches(counter, count, null))
        assertFalse(legacyCount.matches(counter, count.copy(deviceId = "other"), null))
        assertFalse(legacyCount.matches(legacy, null, null))
    }
}
