package com.dayforge

import android.app.Activity
import android.app.Application
import android.app.Instrumentation
import android.content.Context
import android.os.Bundle
import android.os.Process
import android.util.AtomicFile
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.room.Room
import androidx.test.platform.app.InstrumentationRegistry
import com.dayforge.data.local.*
import com.dayforge.data.local.entity.*
import com.dayforge.data.model.HabitSchedule
import com.dayforge.data.model.HabitType
import com.dayforge.data.repository.*
import com.dayforge.domain.service.AccountSessionCoordinator
import com.dayforge.domain.service.DurationDayAllocator
import com.dayforge.ui.components.MetricValueInput
import com.dayforge.ui.metrics.LinkedMetricCoordinator
import dagger.hilt.android.testing.HiltTestApplication
import java.io.File
import java.util.UUID
import kotlinx.coroutines.*
import org.junit.runner.Description
import org.junit.runners.model.Statement

/** Two complete instrumentation invocations. The second must have a new PID, same run-specific
 * SQLite file and same authenticated Keystore-backed preferences. No app database is replaced.
 */
class TimerMetricStopProcessDriver : Instrumentation() {
    private lateinit var input: Bundle
    override fun newApplication(cl: ClassLoader?, className: String?, context: Context?): Application =
        super.newApplication(cl, HiltTestApplication::class.java.name, context)

    override fun onCreate(arguments: Bundle?) {
        super.onCreate(arguments)
        input = Bundle(requireNotNull(arguments))
        InstrumentationRegistry.registerInstance(this, Bundle(input))
        start()
    }

    override fun onStart() {
        val result = Bundle()
        var success = false
        try {
            val run = requireNotNull(input.getString("run"))
            require(UUID.fromString(run).toString() == run)
            val phase = requireNotNull(input.getString("phase"))
            require(phase in setOf("prepare", "recover") && targetContext.packageName == "com.dayforge.testbed")
            result.putString("run", run); result.putString("phase", phase)
            val rule = com.dayforge.widget.IsolatedWidgetRefreshRule()
            rule.apply(object : Statement() {
                override fun evaluate() { runBlocking { withTimeout(150_000) { exercise(run, phase == "recover") } } }
            }, Description.createSuiteDescription("TimerMetricStopProcessDriver")).evaluate()
            result.putInt("pid", Process.myPid())
            result.putString("timer_metric_result", if (phase == "prepare") "PREPARED" else "RECOVERED")
            success = true
        } catch (failure: Throwable) {
            android.util.Log.e("TimerMetricStopDriver", "Isolated process assertion failed", failure)
            result.putString("timer_metric_failure", failure.javaClass.simpleName)
        } finally { finish(if (success) Activity.RESULT_OK else Activity.RESULT_CANCELED, result) }
    }

    private suspend fun exercise(run: String, recovering: Boolean) {
        val app = targetContext
        val dir = File(app.filesDir, "timer-stop-recovery/$run")
        val name = "timer-stop-$run.db"
        val marker = AtomicFile(File(dir, "prepared"))
        if (recovering) {
            check(dir.isDirectory && app.getDatabasePath(name).isFile && marker.baseFile.isFile)
            check(marker.readFully().decodeToString().lineSequence().first().toInt() != Process.myPid())
        } else check(!dir.exists() && !app.getDatabasePath(name).exists() && dir.mkdirs())
        val authScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val data = PreferenceDataStoreFactory.create(scope = authScope, produceFile = { File(dir, "auth.preferences_pb") })
        val tokens = TokenManager(data, AndroidKeystoreTokenCipher("dayforge.test.timer-stop.$run"))
        val prefs = PreferencesManager(data, tokens = tokens)
        val factory = CountTrustOpenHelperFactory(app, androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory())
        val db = Room.databaseBuilder(app, HabitDatabase::class.java, name).openHelperFactory(factory)
            .addCallback(SyncSchemaCallback).build().also { CountTrustRuntime.attach(it, factory) }
        try {
            if (!recovering) tokens.saveLoginSession("fixture-access", "fixture-refresh", "member", id(1), false)
            val account = requireNotNull(tokens.localCoreWriteAccess())
            val sessions = AccountSessionCoordinator()
            val writer = NextTimerWriter(db, tokens, sessions)
            val replica = ReplicaPresentationRepository(db, tokens, sessions)
            val preferences = HabitPreferenceRepository(db, tokens, sessions, prefs, replica, LegacyWidgetIdentityVerifier(db, tokens, replica))
            val metrics = MetricRepository(db, db.metricDao(), db.metricLogDao(), db.habitDao(), db.habitMetricLinkDao(), timerWriter = writer)
            val habits = HabitRepository(db.habitDao(), db.completionDao(), db.timeLogDao(), db, timerWriter = writer)
            val coordinator = LinkedMetricCoordinator(app, prefs, metrics, habits, timerWriter = writer, habitPreferences = preferences)
            if (!recovering) {
                val habit = HabitEntity(uuid = id(2), name = "Timer fixture", habitType = HabitType.TIMER,
                    iconResId = 1, colorHex = "#123456", schedule = HabitSchedule.Daily)
                val habitId = db.habitDao().insert(habit)
                val metric = MetricEntity(uuid = id(3), name = "Test weight", unit = "kg", iconResId = 1, colorHex = "#123456")
                val metricId = db.metricDao().insert(metric)
                db.habitMetricLinkDao().insert(HabitMetricLinkEntity(habitId = habitId, habitUuid = habit.uuid, metricId = metricId,
                    metricUuid = metric.uuid, promptOnComplete = true))
                complete(db, writer, habitId, habit.uuid, 10)
                complete(db, writer, habitId, habit.uuid, 20)
                val original = requireNotNull(writer.metricStop(habitId, id(20)))
                val claim = preferences.read(original.habit, expectedSession = account.session).claim
                val target = requireNotNull(db.metricDao().getMetricById(metricId))
                metrics.recordLegacyPromptValues(listOf(MetricValueDraft(metricId, 4.0, "original")), 60_000L, claim,
                    preferences, original.habit, listOf(target), original)
                val failure = runCatching { writer.deliverMetricStop(original) { error("INJECTED_DELIVERY_UNAVAILABLE") } }.exceptionOrNull()
                check(failure?.message == "INJECTED_DELIVERY_UNAVAILABLE")
                val first = requireNotNull(db.timerMetricStopDao().get(id(10)))
                val other = requireNotNull(db.timerMetricStopDao().get(id(20)))
                check(first.metricStage == "pending" && other.metricStage == "saved" && db.metricLogDao().countAll() == 1)
                val queue = db.syncOutboxDao().getAll().single { it.recordType == "metric_log" }
                val output = marker.startWrite()
                try {
                    output.write(listOf(Process.myPid(), first.storageId, queue.entityUuid, queue.operationId).joinToString("\n").toByteArray())
                    marker.finishWrite(output)
                } catch (error: Throwable) { marker.failWrite(output); throw error }
            } else {
                val witness = marker.readFully().decodeToString().lines()
                val habit = requireNotNull(db.habitDao().getHabitByUuid(id(2)))
                val metric = requireNotNull(db.metricDao().getMetricByUuid(id(3)))
                val stops = writer.pendingMetricStops(habit.id)
                check(stops.map { it.sessionUuid to it.metricStage } == listOf(id(10) to "pending", id(20) to "saved"))
                check(stops.all { it.row.storageId == witness[1] && it.ownerSession == account.session })
                val oldQueue = db.syncOutboxDao().getAll().single { it.recordType == "metric_log" }
                check(oldQueue.entityUuid == witness[2] && oldQueue.operationId == witness[3])
                coordinator.showTimerStopEntry(habit.id, id(20))
                val saved = requireNotNull(coordinator.postCheckInState.value)
                check(saved.timerReview != null && saved.linkedMetrics.isEmpty())
                coordinator.finishSavedTimer(saved, null)
                check(db.syncOutboxDao().getAll().single { it.recordType == "metric_log" } == oldQueue)
                coordinator.showTimerStopEntry(habit.id, id(10))
                val pending = requireNotNull(coordinator.postCheckInState.value)
                check(pending.timerReview == null && pending.linkedMetrics.single().metricId == metric.id)
                withContext(Dispatchers.Main) {
                    check(coordinator.recordMetricValues(habit.id, listOf(MetricValueInput(metric.id, 4.0, "original")),
                        expectedPreferenceClaim = requireNotNull(pending.preferenceClaim)))
                }
                check(writer.pendingMetricStops().isEmpty() && db.metricLogDao().countAll() == 2)
                val queues = db.syncOutboxDao().getAll().filter { it.recordType == "metric_log" }
                check(queues.size == 2 && oldQueue in queues && queues.distinctBy { it.entityUuid }.size == 2)
                check(listOf(10, 20).all { db.timerMetricStopDao().get(id(it))?.metricStage == "delivered" })
            }
        } finally {
            withTimeout(5_000) { authScope.coroutineContext[Job]!!.cancelAndJoin() }
            db.close()
        }
    }

    private fun id(n: Int) = "da000000-0000-4000-8000-${n.toString(16).padStart(12, '0')}"

    private suspend fun complete(db: HabitDatabase, writer: NextTimerWriter, habitId: Long, habitUuid: String, number: Int) {
        val start = number * 60_000L
        val session = id(number)
        val log = writer.write(habitId, null) { writer.applyTransition(TimerTransition.Start(
            TimeLogEntity(habitId = habitId, startTime = start, endTime = null, date = start, durationSeconds = 0, uuid = session,
                timerControlGeneration = 1, timerNextCommandSequence = 2, timerLastCommandAt = start, timerTimezone = "UTC"),
            TimerCommandEntity(commandId = id(number + 1), sessionUuid = session, sequence = 1, commandType = "start",
                occurredAt = start, expectedControlGeneration = 0, activityUuid = habitUuid, timezone = "UTC"),
            TimerSegmentEntity(sessionUuid = session, sequence = 1, startedAt = start))) }
        writer.write(habitId, null) { writer.applyTransition(TimerTransition.Stop(log, start + 60_000L, 60, 0, 3, 60_000,
            TimerCommandEntity(commandId = id(number + 2), sessionUuid = session, sequence = 2, commandType = "stop",
                occurredAt = start + 60_000L, expectedControlGeneration = 1, activeElapsedMillis = 60_000), false)) }
    }
}
