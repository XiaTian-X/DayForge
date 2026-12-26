package com.dayforge.data.repository

import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.window.Dialog
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.room.withTransaction
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.dayforge.R
import com.dayforge.data.api.dto.RoundSyncPullResponse
import com.dayforge.data.api.dto.SyncV2Change
import com.dayforge.data.companion.*
import com.dayforge.data.local.DatabaseEpochPublication
import com.dayforge.data.local.DatabaseEpochValue
import com.dayforge.data.local.DatabaseObjectSelection
import com.dayforge.data.local.entity.TimerCommandEntity
import com.dayforge.data.local.entity.TimerSegmentEntity
import com.dayforge.data.model.CheckFactChange
import com.dayforge.data.model.CheckInResult
import com.dayforge.data.model.HabitType
import com.dayforge.domain.model.ChallengeRestartIntent
import com.dayforge.domain.model.ChallengeRoundHead
import com.dayforge.domain.model.TimerActionAuthority
import com.dayforge.domain.model.advanceChallenge
import com.dayforge.domain.service.AccountIconController
import com.dayforge.domain.service.ActiveTimerStateProvider
import com.dayforge.domain.service.CheckInService
import com.dayforge.domain.service.HabitCompletionOutcome
import com.dayforge.ui.companion.*
import com.dayforge.ui.components.CompletionButton
import com.dayforge.widget.IsolatedWidgetRefreshRule
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** One real Android window and the ordinary Room/HTTPS path with a controlled, authenticated
 * peer. This does not claim simultaneous physical-device input or replace the dual cold read. */
@RunWith(AndroidJUnit4::class)
class CompanionRemoteTimerWindowTest : RemoteTimerRoundFixture() {
    @get:Rule(order = -2) val widgets = IsolatedWidgetRefreshRule()
    @get:Rule(order = 1) val compose = createAndroidComposeRule<ComponentActivity>()
    private val live = mutableStateOf(true)
    private val publication = DatabaseEpochPublication(Any(), { live.value },
        { if (live.value) { it(); true } else false }, { live.value && it() })
    private val covered = mutableStateOf(false)
    private val hideTimerFrame = mutableStateOf(false)
    private val showTimerCard = mutableStateOf(true)
    private val timerRounds = mutableStateOf<Map<Long, ChallengeRoundHead>>(emptyMap())
    private val checkInputs = AtomicInteger()
    private val remoteSubscriptions = AtomicInteger()
    private val localTerminals = AtomicInteger()
    @Volatile private var lastActor: CompanionStageFrame? = null
    @Volatile private var watchResume = false
    private val firstResumedActor = AtomicReference<CompanionStageFrame?>()
    private lateinit var sourceCleared: () -> Boolean
    @Volatile private var localStopDrawn = false
    @Volatile private var pending: CompanionAttempt? = null
    private lateinit var visit: CompanionVisit
    private lateinit var source: TimerActionAuthority
    private lateinit var startProof: List<String>

    // Close the window and detach its collectors before the inherited database/peer teardown.
    @After fun closeWindow() = runBlocking<Unit> {
        storage.recoveryCleanup { compose.activityRule.scenario.close() }
    }

    private fun tag(key: String) = compose.onNodeWithTag(key, useUnmergedTree = true)
    private fun tap(key: String) = tag(key).assertIsDisplayed().performTouchInput { click(center) }
    private fun answer(timer: Boolean, fact: Int) {
        val row = if (timer) timerHabit else habit
        tag("companion-answer-${row.uuid}").assertIsDisplayed()
            .assertContentDescriptionEquals("${row.name} · " + compose.activity.getString(fact))
    }

    private suspend fun open(page: String) {
        storage.ownRecoveryMethod(requireNotNull(currentCoroutineContext()[Job]))
        habit = habit.copy(habitType = HabitType.CHECK_IN, name = "Stretch", targetValue = 1)
        db.withTransaction {
            val sql = db.openHelper.writableDatabase
            sql.execSQL("UPDATE sync_control SET suppressOutbox=1 WHERE id=1")
            db.habitDao().update(habit)
            sql.execSQL("UPDATE sync_control SET suppressOutbox=0 WHERE id=1")
        }
        initialize()
        runtime().syncRounds()
        assertUncommitted()
        startProof = original()
        val writer = NextTimerWriter(db, tokens, sessions)
        source = requireNotNull(writer.capture(timerHabit.id))
        assertEquals(session, source.sessionUuid)
        timerRounds.value = mapOf(timerHabit.id to requireNotNull(source.challengeHead))
        val history = TimerHistoryReader(db, tokens, sessions)
        assertEquals(CompanionTimerProof.PENDING, history.observeCompanionRemoteEnd(timerHabit.id, source).first())
        val active = ActiveTimerStateProvider(db.timeLogDao(), habits(), app, writer).observe(scope)
        // Inspect state without subscribing. Like the page's epoch-wrapped flow, this
        // producer has a one-second subscription grace and expires its replay at Stop.
        sourceCleared = { active.value == null }
        val terminals = writer.terminalResults.map {
            localTerminals.incrementAndGet()
            DatabaseEpochValue(it, publication)
        }
        val selection = DatabaseObjectSelection.habit(habit.id, habit.uuid, publication)
        val access = CompanionLibraryAccess(local()) { true }
        val library = mockk<CompanionLibrary> { coEvery { position(access, page) } returns null }
        val actor = if (page == "goals") CompanionActor.PANDA else CompanionActor.CAT
        val cast = CompanionCast().withActor(actor).withTemperament(CompanionTemperament.CALM)
        val display = CompanionDisplay(false, { true }, access, CompanionMode.FULL, cast = cast)
        val model = mockk<CompanionDisplayModel>()
        every { model.library } returns library
        every { model.display } returns kotlinx.coroutines.flow.MutableStateFlow(display)
        val probe = CompanionFrameProbe { part, frame ->
            if (frame.pose == "timer_saved" || frame.owner?.activity == CompanionActivity.TIMER ||
                frame.bubbleOwners.any { it.activity == CompanionActivity.TIMER }) localStopDrawn = true
            if (part == "actor") {
                if (watchResume) firstResumedActor.compareAndSet(null, frame)
                lastActor = frame
            }
        }
        val activity = compose.activity
        compose.runOnUiThread { activity.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
        compose.setContent {
            MaterialTheme {
                CompositionLocalProvider(LocalCompanionFrameProbe provides probe) {
                    CompanionHost(model, page, Unit, { true }, Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing)) {
                        val current = currentCompanionVisit()
                        SideEffect { if (current != null) visit = current }
                        val running by active.collectAsStateWithLifecycle()
                        val frame = DatabaseEpochValue(running.takeUnless { hideTimerFrame.value }, publication)
                        val visible = showTimerCard.value
                        ObserveTimerCompanion(current, frame.value, frame.timerSelection(), timerHabit.name.takeIf { visible },
                            terminals, publication, rounds = if (visible) timerRounds.value else emptyMap(),
                            remoteEnd = { original, observed ->
                                remoteSubscriptions.incrementAndGet()
                                history.observeCompanionRemoteEnd(original.id, observed)
                            }) { fail("An inquiry must not navigate or issue a command") }
                        Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.Center) {
                            CompanionInquiryHeader { CompanionInProgressButton(reserveHeight = true) }
                            CompletionButton(completed = false, undoAvailable = false,
                                modifier = Modifier.testTag("stretch").companionBounds(), onUndo = { fail("Unexpected undo") },
                                onCheckIn = {
                                    checkInputs.incrementAndGet()
                                    val input = requireNotNull(current).request(selection, habit.name,
                                        CompanionActivity.CHECK, intent = CompanionIntent.ADD) { fail("Unexpected check history") }
                                    pending = requireNotNull(input).also { it.admitted() }
                                }, textColor = MaterialTheme.colorScheme.onSurface)
                            CompanionCardInquiry(habit.uuid)
                            if (visible) CompanionCardInquiry(timerHabit.uuid)
                        }
                    }
                    if (covered.value) Dialog(onDismissRequest = {}) { Text("Other decision") }
                }
            }
        }
        compose.waitUntil(10_000) { lastActor?.timerSession == session && lastActor?.pose == "timer_focus" }
        assertEquals(0, statusRequests())
    }

    private suspend fun peerStop() {
        publishCompletion = true
        runtime().syncRounds()
        assertEquals(22L, db.nextSyncStateDao().rows().single().cursor)
        val log = requireNotNull(db.timeLogDao().getTimeLogByUuid(session))
        assertEquals(2, log.timerControlGeneration)
        assertEquals(4, log.timerNextCommandSequence)
        assertNotNull(log.endTime)
        assertEquals(CompanionTimerProof.ENDED_ELSEWHERE,
            TimerHistoryReader(db, tokens, sessions).observeCompanionRemoteEnd(timerHabit.id, source).first())
    }

    private suspend fun noLocalStop() {
        assertEquals(1, statusRequests())
        assertFalse(socket.requests.any { it.path.endsWith("/heartbeat") })
        assertEquals(startProof, original())
        assertTrue(db.timeLogDao().getPendingTimerCommands().isEmpty())
        assertEquals(0, localTerminals.get())
        assertFalse(localStopDrawn)
        compose.runOnIdle {
            assertNull(visit.timerSession)
            assertTrue(visit.problems.isEmpty())
            assertNull(visit.relief)
        }
    }

    /** Hold the admitted input before entering the ordinary writer, never inside a DB lock. */
    private suspend fun completeOnce(input: CompanionAttempt) {
        assertTrue(db.completionDao().getAllCompletionsOnce().isEmpty())
        val icons = AccountIconController(app, tokens, sessions)
        try {
            val editor = NextObjectEditor(db, tokens, sessions, icons)
            val repo = HabitRepository(db.habitDao(), db.completionDao(), db.timeLogDao(), db,
                nextObjectEditor = editor, checkHistoryReader = CheckHistoryReader(db, tokens, sessions),
                recurringHabitReader = RecurringHabitReader(db, tokens, sessions, editor))
            val service = CheckInService(repo, db.completionDao(), db.timeLogDao())
            val changes = mutableListOf<CheckFactChange>()
            val result = service.toggleCheckIn(app, habit.id, habit.uuid, captureChange = true, onlyIfIncomplete = true,
                onLocalCheck = { changes.add(it) })
            val added = changes.single()
            assertEquals(CheckFactChange.Kind.ADDED, added.kind)
            assertEquals(added, (result as CheckInResult.Success).checkChange)
            compose.runOnIdle { input.localCheck(added) }
            answer(false, R.string.companion_count_saved_reading)
            compose.runOnIdle {
                input.check(HabitCompletionOutcome(checkChange = added))
                input.finish()
            }
            answer(false, R.string.companion_confirmed)
            assertEquals(added.factId, db.completionDao().getAllCompletionsOnce().single().id)
            assertEquals(1, db.syncOutboxDao().getAll().count { it.recordType == "completion" })
            assertEquals(1, checkInputs.get())
        } finally { icons.close() }
    }

    @Test(timeout = 150_000) fun peerStopDoesNotReplaceAskedCheckOrResubmitAfterWindowCover() = runBlocking<Unit> {
        open("habits")
        tap("stretch")
        val original = requireNotNull(pending)
        tap("companion-ask-${habit.uuid}")
        answer(false, R.string.companion_recording)
        val owner = compose.runOnIdle { requireNotNull(visit.question) }
        val button = tag("companion-ask-${habit.uuid}").fetchSemanticsNode().id
        peerStop()
        compose.waitUntil(10_000) { lastActor?.let { it.owner === original && it.timerSession == null } == true }
        assertEquals(button, tag("companion-ask-${habit.uuid}").fetchSemanticsNode().id)
        answer(false, R.string.companion_recording)
        compose.runOnIdle {
            assertSame(owner, visit.question)
            assertSame(original, visit.waitingAttempt())
            covered.value = true
        }
        compose.waitUntil(5_000) { !visit.mayDraw() }
        tag("companion-answer-${habit.uuid}").assertDoesNotExist()
        compose.runOnIdle { covered.value = false }
        compose.waitUntil(5_000) { visit.mayDraw() && visit.waitingAttempt() === original }
        tag("companion-ask-${timerHabit.uuid}").assertDoesNotExist()
        tap("companion-ask-${habit.uuid}")
        answer(false, R.string.companion_recording)
        completeOnce(original)
        assertEquals(0, remoteSubscriptions.get())
        noLocalStop()
    }

    @Test(timeout = 150_000) fun timerAnswerRequiresCurrentPeerOriginalAndRechecksOnRevert() = runBlocking<Unit> {
        open("goals")
        tap("companion-ask-${timerHabit.uuid}")
        answer(true, R.string.companion_focusing)
        val question = compose.runOnIdle { requireNotNull(visit.question) }
        compose.runOnIdle { hideTimerFrame.value = true }
        compose.waitUntil(5_000) { remoteSubscriptions.get() == 1 }
        answer(true, R.string.companion_timer_verifying)
        assertUncommitted()
        compose.runOnIdle { hideTimerFrame.value = false }
        compose.waitUntil(5_000) { visit.timerSession == session }
        answer(true, R.string.companion_focusing)
        peerStop()
        compose.waitUntil(10_000) { visit.activeAnswer()?.endedElsewhere == true && lastActor?.pose == "idle" }
        answer(true, R.string.companion_timer_ended_elsewhere)
        compose.runOnIdle {
            assertEquals(question.input, visit.question?.input)
            assertSame(question.owner, visit.question?.owner)
            assertTrue(visit.hasEnded(session))
        }
        val reader = TimerHistoryReader(db, tokens, sessions)
        for (wrong in listOf(source.copy(storageId = id(301)), source.copy(authenticationGeneration = id(302)),
                source.copy(deviceId = peerDevice), source.copy(nextSequence = 3), source.copy(sessionUuid = id(303)),
                source.copy(accountId = id(304)), source.copy(serverInstanceId = id(305)), source.copy(syncEpoch = id(306)),
                source.copy(challengeHead = ChallengeRoundHead(timerHabit.uuid, id(307), 1)))) {
            assertEquals(CompanionTimerProof.PENDING, reader.observeCompanionRemoteEnd(timerHabit.id, wrong).first())
        }
        tap("companion-ask-${timerHabit.uuid}")
        answer(true, R.string.companion_timer_ended_elsewhere)
        assertEquals(2, remoteSubscriptions.get())
        removal = revert()
        runtime().syncRounds()
        compose.waitUntil(10_000) { visit.activeAnswer()?.verifyingTimer == true }
        answer(true, R.string.companion_timer_verifying)
        assertEquals(23L, db.nextSyncStateDao().rows().single().cursor)
        assertEquals(CompanionTimerProof.PENDING, reader.observeCompanionRemoteEnd(timerHabit.id, source).first())
        compose.runOnIdle { live.value = false }
        tag("companion-answer-${timerHabit.uuid}").assertDoesNotExist()
        noLocalStop()
    }

    @Test(timeout = 150_000) fun removingTheSourceRetiresThePeerAnswerEvenInTheHeader() = runBlocking<Unit> {
        open("goals")
        tap("companion-ask-${timerHabit.uuid}")
        val deleted = parentTombstone()
        peerStop()
        compose.waitUntil(10_000) { visit.activeAnswer()?.endedElsewhere == true }
        compose.runOnIdle { showTimerCard.value = false }
        val header = tag("companion-list-answer-${timerHabit.uuid}")
        header.assertIsDisplayed()
        removal = deleted
        runtime().syncRounds()
        assertEquals(23L, db.nextSyncStateDao().rows().single().cursor)
        assertNull(db.habitDao().getVisibleHabitById(timerHabit.id))
        assertEquals(CompanionTimerProof.RETIRED,
            TimerHistoryReader(db, tokens, sessions).observeCompanionRemoteEnd(timerHabit.id, source).first())
        compose.waitUntil(10_000) { visit.question == null }
        header.assertDoesNotExist()
        noLocalStop()
    }

    /** Control just the published card head; no synthetic round is written into Room. */
    private fun publishReplacementRound() {
        val before = requireNotNull(source.challengeHead)
        val intent = ChallengeRestartIntent(before.activityUuid, id(811), before.roundUuid, before.generation, 1)
        timerRounds.value = mapOf(timerHabit.id to advanceChallenge(before, intent, 1))
    }

    @Test(timeout = 150_000) fun newRoundBeforeTimerRemovalCannotKeepOrReviveTheOldFrame() = runBlocking<Unit> {
        open("habits")
        tap("stretch")
        val check = requireNotNull(pending)
        tap("companion-ask-${timerHabit.uuid}")
        compose.runOnIdle {
            assertEquals(session, visit.timerSession)
            assertEquals(session, visit.question?.subject?.key)
            publishReplacementRound()
        }
        compose.waitUntil(5_000) { visit.timerSession == null && visit.question == null }
        tag("companion-ask-${timerHabit.uuid}").assertDoesNotExist()
        compose.runOnIdle {
            assertFalse(sourceCleared())
            assertSame(check, visit.waitingAttempt())
            assertTrue(visit.hasEnded(session))
            showTimerCard.value = false
        }
        compose.waitForIdle()
        compose.runOnIdle {
            assertFalse(sourceCleared())
            assertNull(visit.timerSession)
            assertTrue(visit.inProgress().none { it.key == session })
            assertSame(check, visit.waitingAttempt())
        }
        tap("companion-ask-${habit.uuid}")
        peerStop()
        answer(false, R.string.companion_recording)
        completeOnce(check)
        noLocalStop()
    }

    @Test(timeout = 150_000) fun publishedRestartRetiresConfirmedPeerAnswerPermanently() = runBlocking<Unit> {
        open("goals")
        tap("companion-ask-${timerHabit.uuid}")
        peerStop()
        compose.waitUntil(10_000) { visit.activeAnswer()?.endedElsewhere == true }
        answer(true, R.string.companion_timer_ended_elsewhere)
        compose.runOnIdle { publishReplacementRound() }
        compose.waitUntil(5_000) { visit.question == null }
        tag("companion-answer-${timerHabit.uuid}").assertDoesNotExist()
        compose.runOnIdle { showTimerCard.value = false }
        tag("companion-list-answer-${timerHabit.uuid}").assertDoesNotExist()
        compose.runOnIdle { showTimerCard.value = true }
        tag("companion-answer-${timerHabit.uuid}").assertDoesNotExist()
        noLocalStop()
    }

    @Test(timeout = 150_000) fun publishedRestartRetiresPendingTimerButLeavesCheckAndItsAnswer() = runBlocking<Unit> {
        open("habits")
        tap("stretch")
        val check = requireNotNull(pending)
        tap("companion-ask-${timerHabit.uuid}")
        compose.runOnIdle { hideTimerFrame.value = true }
        compose.waitUntil(5_000) { remoteSubscriptions.get() == 1 }
        answer(true, R.string.companion_timer_verifying)
        compose.runOnIdle { publishReplacementRound() }
        compose.waitUntil(5_000) { visit.question == null }
        tag("companion-answer-${timerHabit.uuid}").assertDoesNotExist()
        compose.runOnIdle { assertSame(check, visit.waitingAttempt()) }
        tap("companion-ask-${habit.uuid}")
        val asked = compose.runOnIdle { requireNotNull(visit.question) }
        peerStop()
        compose.runOnIdle { assertSame(asked, visit.question) }
        answer(false, R.string.companion_recording)
        completeOnce(check)
        noLocalStop()
    }

    @Test(timeout = 150_000) fun filterTransfersSameQuestionToHeaderAndPeerCanStillResolveIt() = runBlocking<Unit> {
        open("goals")
        tap("companion-ask-${timerHabit.uuid}")
        val input = compose.runOnIdle { requireNotNull(visit.question).input }
        compose.runOnIdle { hideTimerFrame.value = true }
        compose.waitUntil(5_000) { remoteSubscriptions.get() == 1 }
        answer(true, R.string.companion_timer_verifying)
        compose.runOnIdle { showTimerCard.value = false }
        val header = tag("companion-list-answer-${timerHabit.uuid}")
        header.assertIsDisplayed().assertContentDescriptionEquals("${timerHabit.name} · " +
            compose.activity.getString(R.string.companion_timer_verifying))
        peerStop()
        compose.waitUntil(10_000) { visit.activeAnswer()?.endedElsewhere == true }
        header.assertIsDisplayed().assertContentDescriptionEquals("${timerHabit.name} · " +
            compose.activity.getString(R.string.companion_timer_ended_elsewhere))
        compose.runOnIdle {
            assertEquals(input, visit.question?.input)
            assertSame(visit.inquiryPanel, visit.question?.owner)
        }
        assertEquals(1, remoteSubscriptions.get())
        // Keep the card filtered. A later challenge checkpoint now has to retire the
        // answer from the real, committed Room snapshot, with no rendered-head hint.
        val body = JsonObject(NextStructureMapper.writePlan(timerHabit) + mapOf(
            "public_id" to JsonPrimitive(timerHabit.uuid), "revision" to JsonPrimitive(2),
            "created_at" to JsonPrimitive(time), "updated_at" to JsonPrimitive(end), "deleted_at" to JsonNull))
        val plan = SyncV2Change(23, "plan_node", timerHabit.uuid, "upsert", 2, body, end, peerDevice)
        val page = RoundSyncPullResponse(listOf(plan), 23, false, end, 1, laterAccountStatus().checkpoints, emptyList())
        val after = exactReplay(db.nextSyncStateDao().rows().single(), page)
        assertEquals(23L, after.cursor)
        assertEquals(CompanionTimerProof.RETIRED,
            TimerHistoryReader(db, tokens, sessions).observeCompanionRemoteEnd(timerHabit.id, source).first())
        assertEquals(CompanionTimerProof.RETIRED,
            TimerHistoryReader(db, tokens, sessions).observeCompanionRemoteEnd(timerHabit.id, source.copy(nextSequence = 3)).first())
        compose.waitUntil(10_000) { visit.question == null }
        header.assertDoesNotExist()
        noLocalStop()
    }

    @Test(timeout = 150_000) fun afterCheckReturnToProvenPauseThenResumeAndRetireRevokedPublication() = runBlocking<Unit> {
        open("goals")
        tap("stretch")
        tap("companion-ask-${habit.uuid}")
        answer(false, R.string.companion_recording)
        val writer = NextTimerWriter(db, tokens, sessions)
        val log = requireNotNull(db.timeLogDao().getActiveTimeLog())
        writer.write(timerHabit.id, source) {
            writer.applyTransition(TimerTransition.Pause(log.id, true, millis + 30_000, 0, 3, millis + 30_000,
                30_000, null, null, TimerCommandEntity(commandId = id(52), sessionUuid = session, sequence = 2,
                    commandType = "pause", occurredAt = millis + 30_000, expectedControlGeneration = 1,
                    activeElapsedMillis = 30_000)))
        }
        compose.waitUntil(10_000) { visit.timerPose == "timer_pause" }
        answer(false, R.string.companion_recording)
        completeOnce(requireNotNull(pending))
        tap("companion-close-${habit.uuid}")
        compose.waitUntil(5_000) { lastActor?.pose == "timer_pause" }
        tap("companion-ask-${timerHabit.uuid}")
        answer(true, R.string.companion_resting)
        writer.write(timerHabit.id, requireNotNull(writer.capture(timerHabit.id))) {
            writer.applyTransition(TimerTransition.Pause(log.id, false, null, 10_000, 4, millis + 40_000,
                30_000, null, null, TimerCommandEntity(commandId = id(53), sessionUuid = session, sequence = 3,
                    commandType = "resume", occurredAt = millis + 40_000, expectedControlGeneration = 1),
                TimerSegmentEntity(sessionUuid = session, sequence = 3, startedAt = millis + 40_000)))
        }
        compose.waitUntil(10_000) { lastActor?.pose == "timer_focus" }
        answer(true, R.string.companion_focusing)
        compose.runOnIdle { live.value = false }
        tag("companion-answer-${timerHabit.uuid}").assertDoesNotExist()
        assertEquals(session, db.timeLogDao().getActiveTimeLog()?.uuid)
        assertEquals(listOf("pause", "resume"), db.timeLogDao().getPendingTimerCommands().sortedBy { it.sequence }
            .map { it.commandType })
        assertEquals(0, statusRequests())
        assertEquals(0, localTerminals.get())
        assertFalse(localStopDrawn)
    }

    @Test(timeout = 150_000) fun backgroundCompletionReturnsToIdleWithoutOldAnswerOrStopAction() = runBlocking<Unit> {
        open("habits")
        tap("companion-ask-${timerHabit.uuid}")
        answer(true, R.string.companion_focusing)
        compose.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
        // Wait for the real replay eviction before the peer writes. Do not modify the
        // collected Compose state or inject any foreground frame into this test.
        withTimeout(5_000) { while (!sourceCleared()) delay(25) }
        peerStop()
        watchResume = true
        compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        compose.waitUntil(10_000) { firstResumedActor.get() != null &&
            lastActor?.let { it.pose == "idle" && it.timerSession == null } == true }
        val first = requireNotNull(firstResumedActor.get())
        assertEquals("First rendered actor after background peer completion", "idle", first.pose)
        assertNull(first.timerSession)
        assertNull(first.answerKey)
        tag("companion-answer-${timerHabit.uuid}").assertDoesNotExist()
        tag("companion-ask-${timerHabit.uuid}").assertDoesNotExist()
        assertEquals(0, checkInputs.get())
        noLocalStop()
    }
}
