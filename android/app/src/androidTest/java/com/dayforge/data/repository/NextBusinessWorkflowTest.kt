package com.dayforge.data.repository

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.dayforge.data.local.entity.MetricEntity
import com.dayforge.data.model.FailMode
import com.dayforge.domain.service.CountActionGate
import com.dayforge.ui.screens.habitdetail.HabitDetailUiState
import com.dayforge.ui.screens.habitdetail.HabitDetailViewModel
import com.dayforge.ui.screens.metricdetail.MetricDetailViewModel
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Real formal repositories/ViewModels, file Room, DataStore and original HTTP acceptance. */
@RunWith(AndroidJUnit4::class)
class NextBusinessWorkflowTest : NextObjectEditorFixture() {
    private fun reopenEditors() {
        storage.reopen()
        // A real cold process reconstructs repositories; never keep an editor on the closed DB.
        editor = NextObjectEditor(db, tokens, sessions, icons)
        creator = NextObjectCreator(db, tokens, sessions, icons)
    }
    @Test fun actualHabitDetailRecordsAndUndoesWithOriginalFactRequestsAndColdReopen() = runBlocking<Unit> {
        register()
        val (http, _) = channel { fixtureRoundSuccessReply(it) }
        establishFixtureRounds(http)
        val repo = creatingHabits()
        val actions = CountActionGate(tokens)
        val vm = withContext(Dispatchers.Main) { own(HabitDetailViewModel(app, repo, preferences,
            db.timeLogDao(), db.completionDao(), db.habitDao(), db.habitMetricLinkDao(), db.metricDao(), db.metricLogDao(),
            countActions = actions)) }
        val countWindow = DetailUiWindows(listOf("local_count"), "HabitDetailWorkflowGate")
        suspend fun awaitDetail(stage: String, submit: suspend () -> Unit = {},
            ready: (HabitDetailUiState) -> Boolean): HabitDetailUiState {
            val started = android.os.SystemClock.elapsedRealtime()
            try {
                suspend fun observe(): HabitDetailUiState {
                    submit()
                    return vm.uiState.first { it.readError || it.errorMessage != null || ready(it) }
                }
                val result = if (stage == "local_count") {
                    countWindow.await(stage, accepted = { state: HabitDetailUiState ->
                        !state.readError && state.errorMessage == null
                    }) { observe() }
                } else withTimeout(5000) { observe() }
                assertFalse("Detail rejected $stage", result.readError || result.errorMessage != null)
                return result
            } catch (failure: Throwable) {
                val state = vm.uiState.value
                android.util.Log.i("HabitDetailWorkflowGate", "stage=$stage elapsed_ms=${android.os.SystemClock.elapsedRealtime() - started} " +
                    "loading=${state.isLoading} authority=${state.writeAuthority != null} identity=${state.countActionIdentity != null} " +
                    "busy=${habit.id in actions.busyHabitIds.value} completion=${state.lastCompletionId != null} " +
                    "visible_count=${state.completions.size} read_error=${state.readError} error=${state.errorMessage != null}")
                throw failure
            }
        }
        withContext(Dispatchers.Main) { vm.loadHabit(habit.id) }
        val displayed = awaitDetail("initial_authority") { !it.isLoading && it.writeAuthority != null && it.countActionIdentity != null }
        withContext(Dispatchers.Main) { vm.logCompletion(3, displayed) }
        val state = awaitDetail("local_count") { it.lastCompletionId != null }
        val fact = db.completionDao().getCompletionById(state.lastCompletionId!!)!!
        assertEquals(3, fact.value)
        val queued = db.syncOutboxDao().getAll().single()
        val origin = originalIntent(queued)
        val countSource = requireNotNull(roundOperationIntent(origin.intentJson))
        val head = requireNotNull(countSource.context.head)
        assertEquals(habit.uuid, head.activityUuid)
        assertEquals("count_snapshot", countSource.operation.payload.getValue("event_type").jsonPrimitive.content)
        assertEquals(NextOperationAcceptance.COMMITTED, sender(http).sendAndAcceptOperation(access(), queued.operationId))
        awaitDetail("undo_result", submit = {
            actions.busyHabitIds.first { habit.id !in it }
            withContext(Dispatchers.Main) { vm.undoCompletion() }
        }) { it.lastCompletionId == null && it.completions.isEmpty() }
        val undo = db.syncOutboxDao().getAll().single()
        val undoSource = requireNotNull(roundOperationIntent(originalIntent(undo).intentJson))
        assertEquals(head, undoSource.context.head)
        val payload = undoSource.operation.payload
        assertEquals("revert", payload.getValue("event_type").jsonPrimitive.content)
        assertEquals(fact.uuid, payload.getValue("reverts_event_uuid").jsonPrimitive.content)
        assertEquals(NextOperationAcceptance.COMMITTED, sender(http).sendAndAcceptOperation(access(), undo.operationId))
        withTimeout(5000) { withContext(Dispatchers.Main) { vm.viewModelScope.coroutineContext[Job]!!.cancelAndJoin() } }
        reopenEditors()
        assertTrue(db.completionDao().getByHabitOnce(habit.id).isEmpty())
        assertEquals(origin, db.nextRequestDao().origin(NEXT_OPERATION, queued.operationId))
        assertEquals(0, db.syncOutboxDao().count())
        countWindow.assertBudgetsAfterFunctionalTail("count_undo_acks_and_cold_reopen=complete")
    }

    @Test fun actualMetricDetailRecordsChangesAggregationAndLinksThroughTypedAuthority() = runBlocking<Unit> {
        register()
        val (http, _) = channel { fixtureRoundSuccessReply(it) }
        establishFixtureRounds(http)
        val repo = creatingMetrics()
        val vm = withContext(Dispatchers.Main) { own(MetricDetailViewModel(app, db.metricDao(), db.metricLogDao(),
            db.habitMetricLinkDao(), db.habitDao(), repo, SavedStateHandle(mapOf("metricId" to metric.id)))) }
        suspend fun awaitState(stage: String,
            ready: (com.dayforge.ui.screens.metricdetail.MetricDetailUiState) -> Boolean) {
            val started = android.os.SystemClock.elapsedRealtimeNanos()
            var completed = false
            try {
                withTimeout(5000) { vm.uiState.first { ready(it) } }
                completed = true
            } finally {
                if (!completed) {
                    // Passive failure-stage diagnostics only: no SQL/auth/extra collector, no
                    // displayed content, IDs, metric values, notes or error text are logged.
                    val state = vm.uiState.value
                    android.util.Log.i("MetricDetailWorkflowGate", "stage=$stage completed=false " +
                        "elapsed_ns=${android.os.SystemClock.elapsedRealtimeNanos() - started} " +
                        "loading=${state.isLoading} metric=${state.metric != null} authority=${state.writeAuthority != null} " +
                        "input=${state.showValueInput} recording=${state.isRecording} mutating=${state.isMutating} " +
                        "logs=${state.logs.size} links=${state.links.size} error=${state.errorMessage != null} " +
                        "sum=${state.metric?.aggregationType == "sum"} unlink=${state.showUnlinkConfirm != null}")
                }
            }
        }
        awaitState("initial_authority") { !it.isLoading && it.writeAuthority != null }
        withContext(Dispatchers.Main) {
            assertFalse(vm.uiState.value.showValueInput)
            vm.toggleValueInput()
            assertTrue("Follow the actual detail input -> confirm workflow", vm.uiState.value.showValueInput)
            vm.recordValue(4.25, "real entry")
        }
        awaitState("recorded_log") { it.logs.size == 1 }
        val queue = db.syncOutboxDao().getAll().single()
        assertEquals(5, originalIntent(queue).protocol)
        assertEquals(NextOperationAcceptance.COMMITTED, sender(http).sendAndAcceptOperation(access(), queue.operationId))
        withContext(Dispatchers.Main) { vm.updateAggregationType("sum") }
        awaitState("aggregation_sum") { it.metric?.aggregationType == "sum" }
        val changed = db.metricDao().getMetricById(metric.id)!!
        repo.linkHabits(changed, setOf(habit.id), repo.getMetricForEditing(metric.id).authority)
        awaitState("linked_habit") { it.links.size == 1 }
        val link = vm.uiState.value.links.single().link
        withContext(Dispatchers.Main) { vm.showUnlinkConfirm(link.id); vm.unlinkHabit() }
        awaitState("unlinked_habit") { it.links.isEmpty() && it.showUnlinkConfirm == null }
        assertTrue(db.syncOutboxDao().getAll().all { originalIntent(it).protocol == 5 })
        assertEquals(1, db.metricLogDao().countAll())
        assertNull(vm.uiState.value.errorMessage)
    }

    @Test fun retainedMetricDeletionClearsActualDetailAuthorityAndOpenEditingDialogs() = runBlocking<Unit> {
        val repo = creatingMetrics()
        val vm = withContext(Dispatchers.Main) { own(MetricDetailViewModel(app, db.metricDao(), db.metricLogDao(),
            db.habitMetricLinkDao(), db.habitDao(), repo, SavedStateHandle(mapOf("metricId" to metric.id)))) }
        withTimeout(5000) { vm.uiState.first { !it.isLoading && it.writeAuthority != null } }
        withContext(Dispatchers.Main) { vm.toggleValueInput(); vm.toggleDeleteConfirm() }
        repo.deleteMetric(metric, repo.getMetricForEditing(metric.id).authority)
        val state = withTimeout(5000) { vm.uiState.first { it.metric == null && it.errorMessage != null } }
        assertNull(state.writeAuthority); assertFalse(state.showValueInput); assertFalse(state.showDeleteConfirm)
        assertFalse(state.showLinkHabit); assertNull(state.showUnlinkConfirm); assertTrue(state.selectedHabitIds.isEmpty())
        val rows = db.syncOutboxDao().getAll()
        withContext(Dispatchers.Main) { vm.recordValue(7.0, "stale detail") }
        assertEquals(rows, db.syncOutboxDao().getAll()); assertEquals(0, db.metricLogDao().countAll())
        assertEquals(metric, db.metricDao().getMetricById(metric.id))
    }

    @Test fun lateFactOriginFailureRollsBackCompletionReactivationAndAllNewQueueRows() = runBlocking<Unit> {
        val fault = OnceExistingFixtureFault()
        storage.isolatedBuilder = { buildDiagnosticFaultDatabase(it, fault, storage.queryCallback) }
        reopenEditors()
        val repo = creatingHabits()
        repo.updateIsActive(habit.id, false, app)
        val inactive = db.habitDao().getHabitById(habit.id)!!
        val before = db.syncOutboxDao().getAll()
        fault.arm(OnceExistingFixtureFault.Kind.REACTIVATED_COUNT_ORIGIN_ABORT,
            OnceExistingFixtureFault.Targets(activityUuid = habit.uuid, habitId = habit.id))
        fault.requireFailure(rejected { repo.logCompletion(app, habit.id, 2) })
        assertEquals(inactive, db.habitDao().getHabitById(habit.id))
        assertEquals(before, db.syncOutboxDao().getAll())
        assertTrue(db.completionDao().getByHabitOnce(habit.id).isEmpty())
        reopenEditors()
        assertEquals(inactive, db.habitDao().getHabitById(habit.id))
        fault.requireColdRollback()
        assertEquals(before, db.syncOutboxDao().getAll())
        assertTrue(db.completionDao().getByHabitOnce(habit.id).isEmpty())
        creatingHabits().logCompletion(app, habit.id, 2)
        assertTrue(db.habitDao().getHabitById(habit.id)!!.isActive)
        assertEquals(1, db.completionDao().getByHabitOnce(habit.id).size)
        assertTrue(db.syncOutboxDao().getAll().all { originalIntent(it).protocol == 5 })
    }

    @Test fun metricBatchRejectsMixedProtocolAndLateOriginFailureWithoutPartialObservations() = runBlocking<Unit> {
        val fault = NextCoreRequestNativeFault()
        fault.installOnNextOpen()
        storage.isolatedBuilder = { buildDiagnosticFaultDatabase(it, fault, storage.queryCallback) }
        reopenEditors()
        val repo = creatingMetrics()
        val otherId = repo.createMetric(metric.copy(id = 0, uuid = id(211), name = "Second"), creationAuthority = creator.capture())
        val oldId = db.metricDao().insert(MetricEntity(name = "Legacy", unit = "kg", iconResId = 1, colorHex = "#000000"))
        val before = db.syncOutboxDao().getAll()
        rejected { repo.recordValues(listOf(MetricValueDraft(metric.id, 1.0), MetricValueDraft(oldId, 2.0))) }
        assertEquals(0, db.metricLogDao().countAll()); assertEquals(before, db.syncOutboxDao().getAll())
        val second = requireNotNull(db.metricDao().getMetricById(otherId))
        val values = listOf(MetricValueDraft(metric.id, 1.0), MetricValueDraft(otherId, 2.0))
        val recordedAt = System.currentTimeMillis()
        fault.arm(NextCoreRequestNativeFault.Kind.ORIGIN_ABORT,
            NextCoreRequestNativeFault.Targets(metricId = otherId, metricUuid = second.uuid, accountId = id(1),
                expectedDate = recordedAt, expectedValue = 2.0, expectedNote = "", expectedUnit = second.unit))
        fault.requireTriggered(rejected { repo.recordValues(values, recordedAt) })
        fault.requireWarmRollback()
        assertEquals(0, db.metricLogDao().countAll()); assertEquals(before, db.syncOutboxDao().getAll())
        reopenEditors()
        assertEquals(0, db.metricLogDao().countAll())
        fault.requireColdFaultAbsent()
        assertEquals(before, db.syncOutboxDao().getAll())
        assertEquals(2, creatingMetrics().recordValues(values, recordedAt).size)
        assertEquals(1.0, db.metricLogDao().getAllLogsForMetric(metric.id).single().value, 0.0)
        assertEquals(2.0, db.metricLogDao().getAllLogsForMetric(otherId).single().value, 0.0)
        assertEquals(2, db.metricLogDao().countAll())
    }

    @Test fun staleDisplayedMetricAuthorityCannotRecordAfterAuthenticationReplacement() = runBlocking<Unit> {
        val repo = creatingMetrics()
        val vm = withContext(Dispatchers.Main) { own(MetricDetailViewModel(app, db.metricDao(), db.metricLogDao(),
            db.habitMetricLinkDao(), db.habitDao(), repo, SavedStateHandle(mapOf("metricId" to metric.id)))) }
        withTimeout(5000) { vm.uiState.first { !it.isLoading && it.writeAuthority != null } }
        tokens.saveLoginSession("replacement", "replacement-refresh", "member", id(1), false)
        withContext(Dispatchers.Main) { vm.toggleValueInput(); vm.recordValue(9.0, "stale") }
        val failed = withTimeout(5000) { vm.uiState.first { it.errorMessage != null } }
        assertTrue(failed.showValueInput)
        assertEquals(0, db.metricLogDao().countAll()); assertEquals(0, db.syncOutboxDao().count())
    }

    @Test fun factOnlyPermissionWorksWhileStructuralChangesAndManualTimerResultsRollBack() = runBlocking<Unit> {
        register(permissions = setOf("sync.read", "facts.append"))
        creatingHabits().logCompletion(app, habit.id, 2)
        creatingMetrics().recordValue(metric.id, -1.25, "negative permitted")
        val before = db.syncOutboxDao().getAll()
        rejected { creatingMetrics().updateAggregationType(metric.id, "sum") }
        rejected { creatingHabits().updateFailMode(habit.id, FailMode.STRICT, app) }
        rejected { creatingHabits().logCompletion(app, timerHabit.id, 1) }
        assertEquals(metric, db.metricDao().getMetricById(metric.id))
        assertEquals(before, db.syncOutboxDao().getAll())
        assertTrue(db.completionDao().getByHabitOnce(timerHabit.id).isEmpty())
    }

    @Test fun metricDeleteRetainsObservationsAndLinksUntilTheirRealResultsAtomically() = runBlocking<Unit> {
        val repo = creatingMetrics()
        repo.recordValue(metric.id, 2.0, "history")
        repo.linkHabits(metric, setOf(habit.id))
        val prior = db.syncOutboxDao().getAll()
        repo.deleteMetric(metric, repo.getMetricForEditing(metric.id).authority)
        assertEquals(metric, db.metricDao().getMetricById(metric.id)); assertEquals(1, db.metricLogDao().countAll())
        assertNull(db.metricDao().getVisibleMetricById(metric.id))
        assertEquals(1, db.habitMetricLinkDao().getAllLinksForHabit(habit.id).size)
        assertTrue(db.habitMetricLinkDao().getVisibleLinksForHabit(habit.id).isEmpty())
        val rows = db.syncOutboxDao().getAll()
        assertTrue(rows.containsAll(prior))
        assertEquals(setOf("metric", "link"), rows.filter { it.action == "delete" }.map { it.recordType }.toSet())
        assertFalse(rows.any { it.recordType == "metric_log" && it.action == "delete" })
        assertTrue(rows.all { originalIntent(it).protocol == 5 })
        reopenEditors()
        assertEquals(metric, db.metricDao().getMetricById(metric.id)); assertEquals(rows, db.syncOutboxDao().getAll())
        assertNull(db.metricDao().getVisibleMetricById(metric.id)); assertEquals(1, db.metricLogDao().countAll())
    }

    @Test fun racingOrdinaryUndoKeepsItsNoOpSemanticsAndDoesNotCreateASecondRevert() = runBlocking<Unit> {
        val repo = creatingHabits()
        val completion = repo.logCompletion(app, habit.id, 2)
        val actual = db.completionDao()
        val reads = java.util.concurrent.atomic.AtomicInteger()
        val captured = CompletableDeferred<Unit>()
        val gated = object : com.dayforge.data.local.dao.CompletionDao by actual {
            override suspend fun getCompletionById(id: Long): com.dayforge.data.local.entity.CompletionEntity? {
                val row = actual.getCompletionById(id)
                if (!db.inTransaction() && reads.incrementAndGet() <= 2) {
                    if (reads.get() == 2) captured.complete(Unit)
                    withTimeout(5000) { captured.await() }
                }
                return row
            }
        }
        val concurrent = HabitRepository(db.habitDao(), gated, db.timeLogDao(), db,
            nextObjectEditor = editor, nextObjectCreator = creator)
        withTimeout(5000) {
            listOf(async { concurrent.undoCompletion(app, completion) },
                async { concurrent.undoCompletion(app, completion) }).awaitAll()
        }
        assertNull(actual.getCompletionById(completion))
        val rows = db.syncOutboxDao().getAll()
        assertEquals(2, rows.size)
        assertEquals(1, rows.count { it.action == "delete" })
        assertTrue(rows.all { originalIntent(it).protocol == 5 })
    }
}
