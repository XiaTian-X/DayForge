package com.dayforge

import android.Manifest
import android.app.NotificationManager
import android.content.ComponentName
import android.content.Intent
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.view.WindowManager
import androidx.annotation.RequiresApi
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.lifecycleScope
import androidx.room.withTransaction
import androidx.test.platform.app.InstrumentationRegistry
import com.dayforge.data.companion.CompanionActor
import com.dayforge.data.companion.CompanionCast
import com.dayforge.data.companion.CompanionLibrary
import com.dayforge.data.companion.CompanionMode
import com.dayforge.data.companion.CompanionTemperament
import com.dayforge.data.local.DataStoreProvider
import com.dayforge.data.local.PhysicalDatabaseEpochFixture
import com.dayforge.data.local.PreferencesManager
import com.dayforge.data.local.entity.TimeLogEntity
import com.dayforge.data.local.entity.TimerCommandEntity
import com.dayforge.data.model.HabitSchedule
import com.dayforge.data.model.HabitType
import com.dayforge.data.repository.CheckHouseholdNativeTrace
import com.dayforge.data.repository.CountCommandInputs
import com.dayforge.data.repository.CountCommandOutcome
import com.dayforge.data.repository.CountCommandRecords
import com.dayforge.data.repository.CountCommandStore
import com.dayforge.data.repository.NEXT_OPERATION
import com.dayforge.data.repository.NEXT_TIMER
import com.dayforge.data.repository.NextRequestSql
import com.dayforge.domain.model.IconReference
import com.dayforge.domain.model.ObjectAppearance
import com.dayforge.domain.service.DeviceThemeController
import com.dayforge.domain.service.TimerElapsedCalculator
import com.dayforge.domain.service.TimerService
import com.dayforge.sync.AutoSyncCoordinator
import dagger.hilt.android.testing.BindValue
import dagger.hilt.android.testing.HiltAndroidRule
import dagger.hilt.android.testing.HiltAndroidTest
import io.mockk.mockk
import java.io.File
import java.util.UUID
import javax.inject.Inject
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.junit.runners.model.MultipleFailureException

/** The phone runs the real countdown. All waits read its original monotonic anchor.
 * No helper writes a timer row or posts a control Intent. */
@RequiresApi(31)
@HiltAndroidTest
class CompanionLongReadingFixture {
    private val trace = CheckHouseholdNativeTrace(observeCompanionJourney = true)
    internal val epochs = PhysicalDatabaseEpochFixture().also { it.nativeFactory = trace }
    internal val hilt = HiltAndroidRule(this)
    @BindValue @JvmField val scheduler: AutoSyncCoordinator = mockk(relaxUnitFun = true)
    @Inject internal lateinit var preferences: PreferencesManager
    @Inject internal lateinit var library: CompanionLibrary
    @Inject internal lateinit var themes: DeviceThemeController
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app get() = instrumentation.targetContext
    private val user = UUID.randomUUID().toString()
    private val timerUuid = UUID.randomUUID().toString()
    private val countUuid = UUID.randomUUID().toString()
    private val title = "Reading"
    private val targetMs = 1_500_000L
    private var timerId = 0L
    private var originalFilter: String? = null
    private var originalBattery: Boolean? = null
    private var ownerDirectory: File? = null
    private lateinit var activity: MainActivity
    private lateinit var ui: CompanionLongReadingWindow
    private lateinit var proof: ReadingEvidence
    private var session: String? = null
    private val commands = mutableListOf<TimerCommandEntity>()
    private val samples = mutableListOf<Long>()

    internal suspend fun exercise(evidence: ReadingEvidence) {
        proof = evidence
        val errors = mutableListOf<Throwable>()
        try {
            prepare()
            read()
        } catch (failure: Throwable) {
            errors += failure
        } finally {
            withContext(NonCancellable) {
                suspend fun clean(block: suspend () -> Unit) {
                    try { block() } catch (failure: Throwable) { errors += failure }
                }
                if (::ui.isInitialized) clean { ui.close() }
                if (::activity.isInitialized) clean {
                    val lifetime = withContext(Dispatchers.Main.immediate) {
                        val job = requireNotNull(activity.lifecycleScope.coroutineContext[Job])
                        activity.window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                        if (!activity.isFinishing && !activity.isDestroyed) activity.finish()
                        job
                    }
                    withTimeout(5_000L) { lifetime.join() }
                    withContext(Dispatchers.Main.immediate) { check(activity.lifecycle.currentState == Lifecycle.State.DESTROYED) }
                }
                clean {
                    app.stopService(Intent(app, TimerService::class.java))
                    withTimeout(15_000L) {
                        while (shell("dumpsys activity services ${app.packageName}/com.dayforge.domain.service.TimerService")
                                .contains("ServiceRecord{")) delay(150L)
                    }
                    app.getSystemService(NotificationManager::class.java).cancel(TimerService.COUNTDOWN_COMPLETE_NOTIFICATION_ID)
                }
                clean {
                    originalFilter?.let { filter ->
                        preferences.setFilterMode(filter)
                        DataStoreProvider.get(app).edit {
                            val key = booleanPreferencesKey("battery_guidance_shown")
                            originalBattery?.let { previous -> it[key] = previous } ?: it.remove(key)
                        }
                    }
                }
                if (::themes.isInitialized) clean { withTimeout(5_000L) { themes.close() } }
                clean { ownerDirectory?.let { check(it.deleteRecursively()) } }
            }
        }
        MultipleFailureException.assertEmpty(errors)
    }

    private suspend fun prepare() {
        check(app.packageName == "com.dayforge.testbed")
        CompanionLongReadingWindow.requireNormalMotion(app)
        // The original card shows a daily target. Do not mistake an ordinary date
        // rollover for a lost completion, or force a different clock or zone.
        val now = java.time.ZonedDateTime.now()
        check(now.plusMinutes(35).toLocalDate() == now.toLocalDate()) { "Choose a full reading window before midnight" }
        hilt.inject()
        themes.current()
        epochs.connect()
        epochs.prepareOfflineReplica(user)
        epochs.current { graph ->
            suspend fun seed(name: String, kind: HabitType, target: Int, uuid: String) =
                graph.habitRepository.createHabit(name, "", kind, 0, "#476476", HabitSchedule.Daily,
                    targetValue = target, isCountdown = true, predefinedUuid = uuid, completionPolicy = "recurring",
                    appearance = ObjectAppearance(IconReference.Role("habit.custom"), "#476476", "object"),
                    creationAuthority = graph.nextObjectCreator.capture())
            timerId = seed(title, HabitType.TIMER, 25, timerUuid)
            seed("Water", HabitType.COUNTING, 3, countUuid)
            check(graph.completionDao.getAllCompletionsOnce().isEmpty())
            check(graph.timeLogDao.getAllTimeLogsForHabit(timerId).isEmpty())
            check(graph.timeLogDao.getPendingTimerCommands().isEmpty())
        }
        originalBattery = DataStoreProvider.get(app).data.first()[booleanPreferencesKey("battery_guidance_shown")]
        originalFilter = preferences.filterMode.first()
        preferences.setFilterMode("all")
        preferences.setBatteryGuidanceShown()
        val original = requireNotNull(epochs.tokens.localFactAccess()).session
        check(original.authentication.userId == user)
        val access = library.capture(original) { true }
        ownerDirectory = File(File(app.noBackupFilesDir, "companion-library-v1"), access.owner).also { check(!it.exists()) }
        check(library.selection(access) == null)
        val cast = CompanionCast().withActor(CompanionActor.CAT).withTemperament(CompanionTemperament.CALM)
        val applied = library.apply(access, library.catalog(access).generation, null, null, CompanionMode.FULL, autonomousMotion = true, cast = cast)
        check(applied.cast == cast && applied.autonomousMotion && applied == library.selection(access))
        proof.result.put("actor", CompanionActor.CAT.name).put("temperament", CompanionTemperament.CALM.name)
        if (Build.VERSION.SDK_INT >= 33) {
            instrumentation.uiAutomation.grantRuntimePermission(app.packageName, Manifest.permission.POST_NOTIFICATIONS)
        }
        proof.progress("launch")
        val launch = Intent.makeMainActivity(ComponentName(app, MainActivity::class.java))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
        activity = instrumentation.startActivitySync(launch) as MainActivity
        withContext(Dispatchers.Main.immediate) {
            activity.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
        ui = CompanionLongReadingWindow(activity, proof, timerUuid, countUuid, title)
        ui.observe()
        trace.arm()
        ui.frame("idle", running = false)
    }

    private suspend fun read() {
        proof.progress("start")
        val began = SystemClock.elapsedRealtime()
        val started = transition("start", R.string.action_start_timer)
        proof.result.put("session", started.uuid)
        ui.frame("focus", running = true)
        ui.ask("start", twice = true)
        proof.progress("quiet")
        ui.interruptMotion()
        sample(started)

        proof.progress("filter")
        ui.filter(true)
        ui.ask("filtered", listing = true)
        ui.frame("filtered", running = true)
        ui.tab(true)
        ui.ask("goals", listing = true)
        ui.frame("goals", running = true)
        ui.tab(false)
        ui.filter(false)
        sample(started)

        proof.progress("count")
        insertCount()
        ui.frame("returned", running = true)
        verifyCount()
        sample(started)

        waitUntil(started, 735_000L)
        proof.progress("middle")
        ui.ask("middle", leaveOpen = true)
        // Sample the settled pose during the answer, outside an autonomous ear movement.
        ui.frame("middle", running = true)
        val paused = transition("pause", R.string.action_pause)
        check(paused.timerActiveElapsedMillis in 735_000L..805_000L)
        ui.pausedReply()
        ui.ask("paused", paused = true)
        ui.frame("paused", running = false)
        check(TimerElapsedCalculator.elapsedMillis(paused, app) == paused.timerActiveElapsedMillis)
        assertSameSession(paused)

        proof.progress("resume")
        val resumed = transition("resume", R.string.action_resume)
        check(resumed.timerActiveElapsedMillis == paused.timerActiveElapsedMillis)
        check(resumed.accumulatedPauseMillis == requireNotNull(resumed.timerLastCommandAt) - requireNotNull(paused.pausedAt))
        check(resumed.accumulatedPauseMillis > 0)
        ui.ask("resumed")
        ui.frame("resumed", running = true)
        sample(resumed)
        proof.progress("background")
        returnToOriginalTask(resumed)
        sample(resumed)
        waitUntil(resumed, targetMs - 60_000L)
        proof.progress("end")
        ui.ask("end")
        ui.frame("end", running = true)
        sample(resumed)

        // Only the real ticker may submit this Stop. No manual fallback or retried touch.
        proof.progress("expiry")
        val due = requireNotNull(resumed.timerElapsedRealtimeAnchor) + targetMs - resumed.timerActiveElapsedMillis
        delay((due - SystemClock.elapsedRealtime()).coerceAtLeast(0L))
        proof.progress("automatic-stop")
        val (terminal, stop) = withTimeout(15_000L) {
            // A concurrent Room reader can observe END just before the trace
            // listener appends it. Wait for both under one timeout.
            while (timerCommits().size <= commands.size) delay(40L)
            val event = timerCommits().single { it.timerCommands.single() !in commands.map { cmd -> cmd.commandId } }
            var row = epochs.current { it.timeLogDao.getTimeLogByUuid(resumed.uuid) }
            while (row?.endTime == null) {
                delay(120L)
                row = epochs.current { it.timeLogDao.getTimeLogByUuid(resumed.uuid) }
            }
            requireNotNull(row) to event
        }
        val elapsed = SystemClock.elapsedRealtime() - began
        check(elapsed >= targetMs + resumed.accumulatedPauseMillis)
        proof.result.put("elapsed_ms", elapsed).put("samples", JSONArray(samples))
        check(stop.beginAt / 1_000_000L >= due && stop.endAt / 1_000_000L <= due + 15_000L)
        val left = stop.endAt + 12_000_000_000L - SystemClock.elapsedRealtimeNanos()
        check(left > 0)
        withTimeout((left + 999_999L) / 1_000_000L) { ui.completed() }
        val shown = SystemClock.elapsedRealtimeNanos()
        check(shown - stop.endAt in 0L..12_000_000_000L)
        proof.result.put("due_ms", due).put("stop_end_ns", stop.endAt).put("stop_shown_ns", shown)
        ui.frame("stopped", running = false)
        verifyTerminal(terminal, due)
        verifyCount()
        check(trace.observationFailures.isEmpty())
    }

    private suspend fun insertCount() {
        val down = ui.count()
        proof.progress("count-commit")
        var firstChange: Long? = null
        val commit = withTimeout(15_000L) {
            while (trace.ends.none { it.kind == CheckHouseholdNativeTrace.Kind.COUNT }) {
                if (firstChange == null) firstChange = ui.firstCountChange()
                delay(60)
            }
            trace.ends.single { it.kind == CheckHouseholdNativeTrace.Kind.COUNT }
        }
        // Use the real SQLite business END. The prepared intent and the later
        // delivery acknowledgement cannot start or refresh the projection window.
        check(commit.beginAt >= down && commit.beginAt <= commit.acquiredAt && commit.acquiredAt <= commit.endAt)
        check(commit.endAt - down in 0L..15_000_000_000L)
        firstChange?.let { check(it >= commit.endAt) { "The counter changed before the original write committed" } }
        check(commit.factUuids.size == 1 && commit.originRequests.size == 1)
        proof.progress("count-display")
        val left = commit.endAt + 12_000_000_000L - SystemClock.elapsedRealtimeNanos()
        check(left > 0)
        withTimeout((left + 999_999L) / 1_000_000L) {
            ui.countSaved()
            ui.controls(false)
        }
        val shown = SystemClock.elapsedRealtimeNanos()
        check(shown - commit.endAt in 0L..12_000_000_000L)
        proof.result.put("count_end_ns", commit.endAt).put("count_shown_ns", shown)
    }

    private suspend fun transition(type: String, control: Int): TimeLogEntity {
        val previous = commands.size
        val down = ui.timerAction(type, control)
        val row = withTimeout(15_000L) {
            suspend fun expected() = epochs.current { graph ->
                graph.timeLogDao.getActiveTimeLogForHabit(timerId)?.takeIf { it.timerNextCommandSequence == previous + 2 }
            }
            var current = expected()
            while (current == null) { delay(100L); current = expected() }
            while (timerCommits().size <= previous) delay(40L)
            current
        }
        check(row.habitId == timerId && row.isPaused == (type == "pause") && row.endTime == null)
        if (session == null) session = row.uuid
        check(row.uuid == session)
        val now = epochs.current { it.timeLogDao.getPendingTimerCommands() }
        check(now.size == previous + 1 && now.dropLast(1) == commands)
        val cmd = now.last()
        check(cmd.sessionUuid == session && cmd.commandType == type && cmd.sequence == previous + 1)
        check(cmd.occurredAt == row.timerLastCommandAt)
        val end = timerCommits().single { cmd.commandId in it.timerCommands }
        check(end.originRequests == listOf(cmd.commandId) && end.beginAt >= down)
        check(end.endAt - down in 0L..15_000_000_000L)
        when (type) {
            "start" -> check(cmd.activityUuid == timerUuid && row.startTime == cmd.occurredAt &&
                row.timerActiveElapsedMillis == 0L && row.timerElapsedRealtimeAnchor != null)
            "pause" -> check(cmd.occurredAt == row.pausedAt && cmd.activeElapsedMillis == row.timerActiveElapsedMillis &&
                row.timerElapsedRealtimeAnchor == null)
            "resume" -> check(row.pausedAt == null && row.timerElapsedRealtimeAnchor != null)
        }
        commands += cmd
        ui.controls(row.isPaused)
        check(SystemClock.elapsedRealtimeNanos() - end.endAt in 0L..12_000_000_000L)
        ui.readout(row.isPaused) { TimerElapsedCalculator.elapsedSeconds(row, app) }
        assertSameSession(row)
        return row
    }

    private fun timerCommits() = trace.ends.filter { it.kind == CheckHouseholdNativeTrace.Kind.TIMER }

    private suspend fun assertSameSession(expected: TimeLogEntity) {
        check(expected.uuid == session && !activity.isDestroyed)
        epochs.current { graph ->
            check(graph.timeLogDao.getActiveTimeLog() == expected)
            check(graph.timeLogDao.getPendingTimerCommands() == commands)
            check(graph.database.timerMetricStopDao().get(expected.uuid) == null)
        }
        check(timerCommits().map { it.timerCommands.single() } == commands.map { it.commandId })
    }

    private suspend fun sample(expected: TimeLogEntity) {
        assertSameSession(expected)
        ui.controls(false)
        ui.readout(false) { TimerElapsedCalculator.elapsedSeconds(expected, app) }
        val elapsed = TimerElapsedCalculator.elapsedMillis(expected, app)
        check(elapsed in 1L until targetMs && elapsed > (samples.lastOrNull() ?: -1L))
        samples += elapsed
    }

    private suspend fun waitUntil(row: TimeLogEntity, at: Long) {
        while (true) {
            val remaining = at - TimerElapsedCalculator.elapsedMillis(row, app)
            if (remaining <= 0L) return
            delay(minOf(remaining, 60_000L))
            sample(row)
            proof.progress("reading-${samples.last() / 60_000L}")
        }
    }

    private suspend fun shell(command: String): String = runInterruptible(Dispatchers.IO) {
        val descriptor = instrumentation.uiAutomation.executeShellCommand(command)
        ParcelFileDescriptor.AutoCloseInputStream(descriptor).bufferedReader().use { it.readText() }
    }

    private suspend fun returnToOriginalTask(row: TimeLogEntity) {
        val stopped = CompletableDeferred<Long>()
        val resumed = CompletableDeferred<Long>()
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) stopped.complete(SystemClock.elapsedRealtime())
            if (event == Lifecycle.Event.ON_RESUME && stopped.isCompleted) resumed.complete(SystemClock.elapsedRealtime())
        }
        try {
            val task = withContext(Dispatchers.Main.immediate) {
                activity.lifecycle.addObserver(observer)
                check(activity.moveTaskToBack(true))
                activity.taskId
            }
            val left = withTimeout(12_000L) { stopped.await() }
            delay(2_000L)
            check(!resumed.isCompleted)
            assertSameSession(row)
            val back = withTimeout(12_000L) {
                val output = shell("am start -W --activity-reorder-to-front --activity-single-top " +
                    "-a android.intent.action.MAIN -c android.intent.category.LAUNCHER -n " +
                    "${app.packageName}/com.dayforge.MainActivity")
                check("Status: ok" in output)
                resumed.await()
            }
            check(back - left >= 2_000L)
            proof.result.put("background_ms", back - left)
            withContext(Dispatchers.Main.immediate) { check(activity.taskId == task) }
            ui.controls(false)
            assertSameSession(row)
        } finally {
            withContext(Dispatchers.Main.immediate) { activity.lifecycle.removeObserver(observer) }
        }
    }

    /** The timer must neither consume the unrelated count nor let an inquiry submit it again. */
    private suspend fun verifyCount() = epochs.current { graph ->
        val db = graph.database
        val intent = db.withTransaction {
            db.openHelper.writableDatabase.query("SELECT intentJson FROM count_command_intents").use { cursor ->
                check(cursor.moveToFirst())
                val bytes = cursor.getString(0).encodeToByteArray()
                check(!cursor.moveToNext())
                CountCommandRecords.Intent.decode(bytes, bytes.size) {}
            }
        }
        val access = requireNotNull(epochs.tokens.localCoreWriteAccess())
        check(access.session.authentication.userId == user)
        val ns = CountCommandInputs.locator(db, access.session, access.capturedDeviceId)
        check(intent.namespace == ns && intent.action == CountCommandRecords.Action.COUNT_ADD)
        val ref = CountCommandStore.Reference(intent.commandId, intent.inputHash, ns.hash, ns.dataset)
        val located = CountCommandStore(db, epochs.tokens, epochs.sessions).resolve(ref)
        check(located.scope == CountCommandStore.LocationScope.CURRENT)
        val status = located.historical.status
        check(status.execution == CountCommandRecords.Execution.APPLIED)
        check(status.delivery == CountCommandRecords.Delivery.CLOSED)
        val outcome = requireNotNull(located.historical.outcome)
        check(outcome.kind == CountCommandOutcome.Kind.APPLIED && !status.pending)
        check(outcome.followUp == CountCommandOutcome.FollowUp.RECHECK_ORIGINAL_RULES)
        val stages = trace.countStatusEnds.map {
            val bytes = it.stateJson.encodeToByteArray()
            CountCommandRecords.Status.decode(bytes, bytes.size) {}
        }
        check(stages.map { it.revision } == listOf(1L, 2L, 3L))
        check(stages.map { "${it.execution}/${it.delivery}" } ==
            listOf("PREPARED/PENDING_RESOLUTION", "APPLIED/FOLLOW_UP_PENDING", "APPLIED/CLOSED"))
        check(stages.all { it.commandId == intent.commandId && it.inputHash == intent.inputHash && it.reason == null })
        check(stages.last() == status && trace.countStatusEnds.map { it.wroteBusinessRows } == listOf(false, true, false))
        db.withTransaction {
            val facts = graph.completionDao.getAllCompletionsOnce()
            val fact = facts.single()
            check(fact.habitUuid == countUuid && fact.value == 1 && outcome.primaryFactUuid == fact.uuid)
            val pending = graph.syncOutboxDao.getAll().filter { it.recordType == "completion" }
            val item = pending.single()
            check(item.action == "upsert" && item.entityUuid == fact.uuid && item.referenceUuid == countUuid)
            val origin = requireNotNull(db.nextRequestDao().origin(NEXT_OPERATION, item.operationId))
            check(origin.accountId == user && origin.requestId == outcome.primaryRequestId && origin.queueId == item.id)
            check(origin.sourceHash == NextRequestSql.sourceHash(item) && graph.syncOutboxDao.countDeadLetters() == 0)
            val commit = trace.ends.single { it.kind == CheckHouseholdNativeTrace.Kind.COUNT }
            check(commit.factUuids == listOf(fact.uuid) && commit.originRequests == listOf(item.operationId))
            check(commit.sequence == trace.countStatusEnds[1].sequence)
            check(commit.endAt == proof.result.getLong("count_end_ns"))
            val recorded = outcome.origins.single()
            check(recorded.requestId == origin.requestId && recorded.operationId == item.operationId &&
                recorded.entityUuid == fact.uuid && recorded.immutableOriginHash == NextRequestSql.immutableOriginHash(origin))
            proof.result.put("count_facts", facts.size).put("count_outbox", pending.size)
                .put("count_command", intent.commandId).put("count_fact", fact.uuid).put("count_request", item.operationId)
        }
        Unit
    }

    private suspend fun verifyTerminal(log: TimeLogEntity, due: Long) = epochs.current { graph ->
        graph.database.withTransaction {
            val dao = graph.timeLogDao
            check(log.uuid == session && log.habitId == timerId && log.endTime != null)
            check(log.durationSeconds == 1_500 && log.timerActiveElapsedMillis == targetMs)
            check(dao.getAllTimeLogsForHabit(timerId) == listOf(log) && dao.getActiveTimeLog() == null)
            val pending = dao.getPendingTimerCommands()
            check(dao.countRejectedTimerCommands() == 0 && pending.dropLast(1) == commands)
            check(pending.map { it.commandType } == listOf("start", "pause", "resume", "stop"))
            check(pending.map { it.sequence } == listOf(1, 2, 3, 4))
            check(pending.map { it.commandId }.distinct().size == 4 && pending.all { it.sessionUuid == log.uuid })
            val commits = timerCommits()
            check(commits.map { it.timerCommands.single() } == pending.map { it.commandId })
            for ((command, commit) in pending.zip(commits)) {
                val origin = requireNotNull(graph.database.nextRequestDao().origin(NEXT_TIMER, command.commandId))
                check(origin.accountId == user && command.id == origin.queueId)
                check(commit.originRequests == listOf(command.commandId))
                check(commit.beginAt <= commit.acquiredAt && commit.acquiredAt <= commit.endAt)
            }
            check(commits.last().beginAt / 1_000_000L >= due)
            check(commits.last().endAt == proof.result.getLong("stop_end_ns"))
            val stop = pending.last()
            check(stop.activeElapsedMillis == targetMs && stop.occurredAt == log.endTime)
            val receipt = requireNotNull(graph.database.timerMetricStopDao().get(log.uuid))
            check(receipt.origin == "AUTOMATIC" && receipt.accountId == user && receipt.habitUuid == timerUuid)
            check(receipt.goalStage == "none" && receipt.metricStage == "inactive" && receipt.submission == null)
            check(receipt.stopCommandId == stop.commandId && receipt.stopSequence == stop.sequence)
            check(receipt.sessionUuid == log.uuid && receipt.stoppedAt == log.endTime)
            val segments = dao.getTimerSegments(log.uuid)
            check(segments.map { it.sequence } == listOf(1, 3))
            check(segments.map { it.startedAt } == listOf(pending[0].occurredAt, pending[2].occurredAt))
            check(segments.map { it.endedAt } == listOf(pending[1].occurredAt, stop.occurredAt))
            val lengths = segments.map { requireNotNull(it.endedAt) - it.startedAt }
            check(lengths.all { it > 0 } && lengths.sum() == targetMs)
            val paused = segments[1].startedAt - requireNotNull(segments[0].endedAt)
            check(paused == log.accumulatedPauseMillis && paused > 0)
            val allocations = dao.getDayAllocations(log.uuid)
            check(allocations.all { it.timezone == log.timerTimezone && it.habitId == timerId && it.durationMillis > 0L })
            val total = allocations.sumOf { it.durationMillis }
            check(total == targetMs)
            proof.result.put("commands", JSONArray(pending.map { it.commandType }))
                .put("command_ids", JSONArray(pending.map { it.commandId }))
                .put("segments_ms", JSONArray(lengths)).put("paused_ms", paused)
                .put("active_ms", log.timerActiveElapsedMillis).put("allocated_ms", total).put("stop", receipt.origin)
        }
        Unit
    }
}
