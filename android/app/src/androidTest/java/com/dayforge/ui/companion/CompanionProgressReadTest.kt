package com.dayforge.ui.companion

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.dayforge.data.local.AuthenticationSession
import com.dayforge.data.local.DatabaseEpochPublication
import com.dayforge.data.local.DatabaseObjectSelection
import com.dayforge.data.local.LocalDataSession
import com.dayforge.data.local.entity.HabitEntity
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
