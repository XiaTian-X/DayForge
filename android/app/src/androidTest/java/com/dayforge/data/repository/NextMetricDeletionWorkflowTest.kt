package com.dayforge.data.repository

import androidx.room.withTransaction
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.dayforge.data.api.NextSyncHttp
import com.dayforge.data.local.entity.SyncOutboxEntity
import com.dayforge.data.model.*
import com.dayforge.domain.model.*
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Actual repositories, Room, retained IDs and round-bound ACK barriers. */
@RunWith(AndroidJUnit4::class)
class NextMetricDeletionWorkflowTest : NextDeletionRoundFixture() {
    private suspend fun accept(http: NextSyncHttp, row: SyncOutboxEntity) {
        assertEquals(NextOperationAcceptance.COMMITTED, sender(http).sendAndAcceptOperation(access(), row.operationId))
    }

    private suspend fun publish(http: NextSyncHttp) {
        val row = editMetric("Weight", "Published baseline")
        accept(http, row)
        metric = db.metricDao().getMetricById(metric.id)!!
    }

    private suspend fun blocked(http: NextSyncHttp, row: SyncOutboxEntity) {
        assertEquals(NextRequestException.Reason.CAUSAL_PREDECESSOR_PENDING,
            (rejected { sender(http).sendOperation(access(), row.operationId) } as NextRequestException).reason)
        assertNull(db.nextRequestDao().transmission(NEXT_OPERATION, row.operationId))
    }

    private suspend fun mainImage() = db.withTransaction { NextReplicaStorageProof(db).readInTransaction().contents }

    private fun reopen() {
        storage.reopen()
        editor = NextObjectEditor(db, tokens, sessions, icons)
        creator = NextObjectCreator(db, tokens, sessions, icons)
    }

    @Test fun stagedDeleteKeepsOriginalRowsFactsAndIdsButHidesEveryPublicSelectionAndRejectsStaleWrites() = runBlocking<Unit> {
        val repo = creatingMetrics()
        repo.recordValue(metric.id, 12.25, "retained")
        repo.linkHabits(metric, setOf(habit.id))
        val links = db.habitMetricLinkDao().getAllLinksForMetric(metric.id)
        val logs = db.metricLogDao().getAllLogsForMetric(metric.id)
        val ticket = repo.getMetricForEditing(metric.id)
        repo.deleteMetric(metric, ticket.authority)
        val queue = db.syncOutboxDao().getAll()
        repo.deleteMetric(metric, ticket.authority)
        assertEquals(queue, db.syncOutboxDao().getAll())
        assertEquals(metric, db.metricDao().getMetricById(metric.id)); assertEquals(logs, db.metricLogDao().getAllLogsForMetric(metric.id))
        assertEquals(links, db.habitMetricLinkDao().getAllLinksForMetric(metric.id))
        assertNull(db.metricDao().getVisibleMetricById(metric.id)); assertNull(db.metricDao().observeMetricById(metric.id).first())
        assertNull(repo.getMetricForEditing(metric.id).value); assertNull(db.metricDao().getMetricByName(metric.name))
        assertTrue(repo.observeActiveMetrics().first().isEmpty()); assertTrue(db.metricDao().getAllMetrics().first().isEmpty())
        assertTrue(db.metricDao().getVisibleMetricsOnce().isEmpty())
        assertTrue(db.habitMetricLinkDao().getVisibleLinksForHabit(habit.id).isEmpty())
        assertTrue(db.habitMetricLinkDao().getLinksByHabit(habit.id).first().isEmpty())
        assertTrue(db.habitMetricLinkDao().getLinksByMetric(metric.id).first().isEmpty())
        assertTrue(db.habitMetricLinkDao().getAllActiveLinks().isEmpty())
        assertTrue(db.habitMetricLinkDao().observeLinkedMetricSnapshots().first().isEmpty())
        assertTrue(withContext(Dispatchers.IO) { db.habitMetricLinkDao().getLinksByHabitSync(habit.id) }.isEmpty())
        rejected { repo.updateMetric(metric.copy(description = "stale"), ticket.authority) }
        rejected { repo.recordValue(metric.id, 1.0, "stale", authority = ticket.authority) }
        rejected { repo.updateAggregationType(metric.id, "sum") }
        rejected { repo.linkHabits(metric, setOf(timerHabit.id), ticket.authority) }
        rejected { producer().write(local()) { db.metricDao().update(metric.copy(unit = "g")) } }
        assertEquals(queue, db.syncOutboxDao().getAll()); assertEquals(metric, db.metricDao().getMetricById(metric.id))
        assertFalse(queue.any { it.recordType == "metric_log" && it.action == "delete" })
        // A visible name is released, but identity is never reused and old pending work survives.
        val freshId = repo.createMetric(metric.copy(id = 0, uuid = id(880)), creationAuthority = creator.capture())
        assertNotEquals(metric.id, freshId); assertEquals(id(880), db.metricDao().getMetricByName(metric.name)!!.uuid)
        reopen(); assertEquals(logs, db.metricLogDao().getAllLogsForMetric(metric.id))
        assertNull(db.metricDao().getVisibleMetricById(metric.id)); assertEquals(links, db.habitMetricLinkDao().getAllLinksForMetric(metric.id))
    }

    @Test fun pendingMetricEditAndObservationAndLinkHaveRealResultsBeforeDeleteAndItsBaseIsRebased() = runBlocking<Unit> {
        register(); val (http, server) = deletionChannel(); publish(http)
        val repo = creatingMetrics()
        val ticket = repo.getMetricForEditing(metric.id)
        repo.updateMetric(metric.copy(description = "pending"), ticket.authority)
        metric = db.metricDao().getMetricById(metric.id)!!
        repo.recordValue(metric.id, 3.0, "pending"); repo.linkHabits(metric, setOf(habit.id))
        val before = db.syncOutboxDao().getAll()
        val logs = db.metricLogDao().getAllLogsForMetric(metric.id)
        repo.deleteMetric(metric, repo.getMetricForEditing(metric.id).authority)
        val deletes = db.syncOutboxDao().getAll().filter { it.action == "delete" }
        val root = deletes.single { it.recordType == "metric" }
        val original = originalIntent(root)
        for (row in deletes) blocked(http, row)
        assertEquals(1, server.requests.count { it.path.endsWith("/push") })
        for (row in before) accept(http, row)
        val acceptedLogs = db.metricLogDao().getAllLogsForMetric(metric.id)
        assertEquals(logs.map { it.copy(createdAt = 0, updatedAt = 0) }, acceptedLogs.map { it.copy(createdAt = 0, updatedAt = 0) })
        blocked(http, root)
        accept(http, deletes.single { it.recordType == "link" })
        assertEquals(acceptedLogs, db.metricLogDao().getAllLogsForMetric(metric.id))
        accept(http, root)
        val replacement = db.nextStructuralCausalDao().supersession(root.operationId)!!
        assertNotEquals(root.operationId, replacement.replacementId)
        assertEquals(original, db.nextRequestDao().origin(NEXT_OPERATION, root.operationId))
        // The formal baseline is revision 1, publication is 2, and the accepted pending edit is 3.
        assertEquals(JsonPrimitive(3), wireOperation(server.requests.last()).getValue("base_revision"))
        assertNull(db.metricDao().getMetricById(metric.id)); assertEquals(0, db.metricLogDao().countAll())
        assertTrue(db.syncOutboxDao().getAll().isEmpty()); assertNotNull(db.habitDao().getHabitById(habit.id))
        reopen(); assertEquals(NextOperationAcceptance.REPLAYED, sender(http).sendAndAcceptOperation(access(), root.operationId))
    }

    @Test fun standaloneUnlinkRemainsHiddenAndRetainedUntilExactAckWithoutDeletingMetricHistory() = runBlocking<Unit> {
        register(); val (http, _) = deletionChannel()
        creatingMetrics().linkHabits(metric, setOf(habit.id))
        val create = db.syncOutboxDao().getAll().single()
        val link = db.habitMetricLinkDao().getAllLinksForMetric(metric.id).single()
        creatingMetrics().unlinkHabit(link.id, link.uuid)
        val deletion = db.syncOutboxDao().getAll().single { it.action == "delete" }
        assertEquals(link, db.habitMetricLinkDao().getLinkByUuid(link.uuid))
        assertTrue(db.habitMetricLinkDao().getVisibleLinksForHabit(habit.id).isEmpty())
        val queue = db.syncOutboxDao().getAll()
        rejected { creatingMetrics().linkHabits(metric, setOf(habit.id)) }
        rejected { producer().write(local()) { db.habitMetricLinkDao().update(link.copy(promptOnComplete = !link.promptOnComplete)) } }
        assertEquals(queue, db.syncOutboxDao().getAll()); blocked(http, deletion)
        accept(http, create); accept(http, deletion)
        assertNull(db.habitMetricLinkDao().getLinkByUuid(link.uuid)); assertEquals(metric, db.metricDao().getMetricById(metric.id))
        reopen(); assertEquals(NextOperationAcceptance.REPLAYED, sender(http).sendAndAcceptOperation(access(), deletion.operationId))
        assertTrue(db.syncOutboxDao().getAll().isEmpty())
        creatingMetrics().linkHabits(metric, setOf(habit.id))
        val fresh = db.habitMetricLinkDao().getVisibleLinksForHabit(habit.id).single()
        assertNotEquals(link.uuid, fresh.uuid); assertNotEquals(link.id, fresh.id)
        assertTrue(db.syncOutboxDao().getState("activity_metric_link", link.uuid)!!.deleted)
        accept(http, db.syncOutboxDao().getAll().single())
        assertEquals(fresh.uuid, db.habitMetricLinkDao().getVisibleLinksForHabit(habit.id).single().uuid)
        assertTrue(db.syncOutboxDao().getAll().isEmpty()); assertEquals(metric, db.metricDao().getMetricById(metric.id))
    }

    @Test fun planAndMetricDeletionReuseOneRetainedLinkIdentityAndBothWaitItsRealAck() = runBlocking<Unit> {
        register(); val (http, _) = deletionChannel(); publish(http)
        writeFixtureSource { habits().updateHabit(habit.copy(description = "Published plan")) }
        accept(http, db.syncOutboxDao().getAll().single())
        habit = db.habitDao().getHabitById(habit.id)!!
        creatingMetrics().linkHabits(metric, setOf(habit.id))
        accept(http, db.syncOutboxDao().getAll().single())
        creatingHabits().deleteHabit(habit, app)
        val linkDelete = db.syncOutboxDao().getAll().single { it.recordType == "link" }
        creatingMetrics().deleteMetric(metric)
        val queue = db.syncOutboxDao().getAll()
        assertEquals(linkDelete, queue.single { it.recordType == "link" })
        for (row in queue.filter { it.recordType != "link" }) blocked(http, row)
        accept(http, linkDelete)
        for (row in queue.filter { it.recordType != "link" }) accept(http, row)
        assertNull(db.metricDao().getMetricById(metric.id)); assertNull(db.habitDao().getHabitById(habit.id))
        assertNotNull(db.habitDao().getHabitById(timerHabit.id)); assertTrue(db.syncOutboxDao().getAll().isEmpty())
    }

    @Test fun existingPromptKeepsItsInputButExplicitMetricDeleteRefusesSubmissionAndWaitsDismissal() = runBlocking<Unit> {
        val repo = onceHabits(onceRepository())
        val taskId = repo.createHabit("Draft task", "", HabitType.CHECK_IN, 0, "#123456", HabitSchedule.Once(),
            failMode = FailMode.LOOSE, appearance = ObjectAppearance(IconReference.Role("task.default"), "#123456", "theme"),
            completionPolicy = "one_and_done", selectedMetricIds = setOf(metric.id), creationAuthority = creator.capture())
        repo.logCompletion(app, taskId)
        val once = onceRepository()
        val prompt = once.saveDraft(once.prompt(taskId)!!, mapOf(metric.id to ("12.250" to "keep input")))
        val fresh = repo.createHabit("No hidden prompt", "", HabitType.CHECK_IN, 0, "#123456", HabitSchedule.Once(),
            failMode = FailMode.LOOSE, appearance = ObjectAppearance(IconReference.Role("task.default"), "#123456", "theme"),
            completionPolicy = "one_and_done", selectedMetricIds = setOf(metric.id), creationAuthority = creator.capture())
        assertEquals(metric.uuid, db.habitMetricLinkDao().getAllLinksForHabit(fresh).single().metricUuid)
        creatingMetrics().deleteMetric(metric)
        val queue = db.syncOutboxDao().getAll()
        assertEquals(CompletionMetricPromptException.Reason.TARGET_MISSING,
            (rejected { once.submit(prompt) } as CompletionMetricPromptException).reason)
        assertEquals(prompt.snapshot.row, db.completionFollowUpDao().prompt(prompt.eventUuid))
        assertEquals(queue, db.syncOutboxDao().getAll()); assertEquals(0, db.metricLogDao().countAll())
        once.dismiss(prompt); assertEquals("dismissed", db.completionFollowUpDao().prompt(prompt.eventUuid)!!.state)
        // A later completed task must not generate a prompt for the retained, hidden metric.
        repo.logCompletion(app, fresh); assertNull(once.prompt(fresh))
        assertEquals(1, db.habitMetricLinkDao().getAllLinksForHabit(fresh).size)
        assertTrue(db.habitMetricLinkDao().getVisibleLinksForHabit(fresh).isEmpty())
    }

    @Test fun lateDeleteOriginFailureAndCancellationRollbackRowsQueuesAndMarkersAndReadOnlyTicketFails() = runBlocking<Unit> {
        val native = NextPlanDeletionNativeFault()
        native.installOnNextOpen()
        storage.isolatedBuilder = { context -> buildDiagnosticFaultDatabase(context, native, storage.queryCallback) }
        reopen()
        assertTrue(db.openHelper.writableDatabase.isOpen)
        creatingMetrics().linkHabits(metric, setOf(habit.id))
        val queue = db.syncOutboxDao().getAll(); val links = db.habitMetricLinkDao().getAllLinksForMetric(metric.id)
        val before = mainImage()
        native.armMetricOrigin(metric.uuid, metric.id)
        native.requireTriggered(rejected { creatingMetrics().deleteMetric(metric) })
        assertEquals(before, mainImage())
        reopen()
        assertTrue(db.openHelper.writableDatabase.isOpen)
        native.requireColdFaultAbsent()
        assertEquals(before, mainImage())
        assertEquals(metric, db.metricDao().getVisibleMetricById(metric.id))
        assertEquals(links, db.habitMetricLinkDao().getVisibleLinksForHabit(habit.id)); assertEquals(queue, db.syncOutboxDao().getAll())
        suspend fun stagedDeletes(): List<SyncOutboxEntity> {
            val rows = db.syncOutboxDao().getAll()
            val deletes = rows.filter { it.action == "delete" }
            assertEquals(queue, rows - deletes.toSet())
            assertEquals(2, deletes.size)
            assertEquals(setOf("link" to links.single().uuid, "metric" to metric.uuid),
                deletes.map { it.recordType to it.entityUuid }.toSet())
            deletes.forEach { assertNotNull(NextMetricDeletionStore.payload(it)) }
            return deletes
        }

        // Keep the original cancellation inside the producer callback. Outbox markers
        // alone cannot hide a metric or link before the producer binds their origins.
        var cancellationReached = false
        val early = launch {
            writeFixtureSource {
                NextMetricDeletionStore(db).stageMetric(metric)
                for (row in stagedDeletes()) assertNull(db.nextRequestDao().origin(NEXT_OPERATION, row.operationId))
                assertEquals(metric, db.metricDao().getVisibleMetricById(metric.id))
                assertEquals(links, db.habitMetricLinkDao().getVisibleLinksForHabit(habit.id))
                cancellationReached = true
                cancel(); currentCoroutineContext().ensureActive()
            }
        }
        early.join()
        assertTrue(cancellationReached && early.isCancelled)
        assertEquals(before, mainImage())

        // A second cancellation holds the outer Room transaction open after the real
        // editor + producer have written both origins. Visibility must now be filtered.
        val repo = creatingMetrics()
        val ticket = requireNotNull(repo.getMetricForEditing(metric.id).authority)
        var hiddenBeforeCancellation = false
        val late = launch {
            db.withTransaction {
                repo.deleteMetric(metric, ticket)
                for (row in stagedDeletes()) {
                    val origin = originalIntent(row)
                    assertEquals(5, origin.protocol)
                    assertEquals(row.id, origin.queueId)
                    assertEquals(row.operationId, origin.requestId)
                    assertEquals(NextRequestSql.sourceHash(row), origin.sourceHash)
                    assertEquals("delete", decodeNextOperationIntent(origin.intentJson).action)
                }
                assertNull(db.metricDao().getVisibleMetricById(metric.id))
                assertEquals(metric, db.metricDao().getMetricById(metric.id))
                assertTrue(db.habitMetricLinkDao().getVisibleLinksForHabit(habit.id).isEmpty())
                assertEquals(links, db.habitMetricLinkDao().getAllLinksForMetric(metric.id))
                hiddenBeforeCancellation = true
                cancel(); currentCoroutineContext().ensureActive()
            }
        }
        late.join()
        assertTrue(hiddenBeforeCancellation && late.isCancelled)
        assertEquals(before, mainImage())
        assertEquals(queue, db.syncOutboxDao().getAll()); assertEquals(metric, db.metricDao().getVisibleMetricById(metric.id))
        assertEquals(links, db.habitMetricLinkDao().getVisibleLinksForHabit(habit.id))
        val closed = db
        reopen()
        assertFalse(closed.isOpen)
        assertNotSame(closed, db)
        assertEquals(before, mainImage())
        assertEquals(metric, db.metricDao().getVisibleMetricById(metric.id))
        assertEquals(links, db.habitMetricLinkDao().getVisibleLinksForHabit(habit.id))
        assertEquals(queue, db.syncOutboxDao().getAll())
        register(permissions = setOf("sync.read"))
        val coldRepo = creatingMetrics()
        val readOnly = requireNotNull(coldRepo.getMetricForEditing(metric.id).authority)
        val denied = rejected { coldRepo.deleteMetric(metric, readOnly) }
        assertEquals(NextRequestException.Reason.PERMISSION_DENIED, (denied as NextRequestException).reason)
        assertEquals(before, mainImage())
        assertEquals(queue, db.syncOutboxDao().getAll()); assertEquals(metric, db.metricDao().getVisibleMetricById(metric.id))
    }

    @Test fun lostResponseAndRealDeferredAckCommitFailurePreserveRowAndSourceThenColdExactReplayRemovesIt() = runBlocking<Unit> {
        register(); val lose = AtomicBoolean(false)
        val (http, server) = deletionChannel(lose)
        publish(http); creatingMetrics().deleteMetric(metric)
        val deletion = db.syncOutboxDao().getAll().single(); val original = originalIntent(deletion)
        lose.set(true); rejected { sender(http).sendAndAcceptOperation(access(), deletion.operationId) }
        val frozen = transmission(NEXT_OPERATION, deletion.operationId).wireBytes.copyOf()
        val native = NextCoreRequestNativeFault()
        native.installOnNextOpen()
        storage.isolatedBuilder = { context -> buildDiagnosticFaultDatabase(context, native, storage.queryCallback) }
        reopen()
        assertTrue(db.openHelper.writableDatabase.isOpen)
        val delivery = requireNotNull(sender(http).sendOperation(access(), deletion.operationId))
        assertArrayEquals(frozen, transmission(NEXT_OPERATION, deletion.operationId).wireBytes)
        val beforeAck = mainImage()
        val requestsBeforeAck = server.requests.size
        native.arm(NextCoreRequestNativeFault.Kind.ACCEPTANCE_END,
            NextCoreRequestNativeFault.Targets(requestId = deletion.operationId, queueId = deletion.id))
        val failure = rejected { sender(http).acceptOperation(delivery) }
        native.requireTriggered(failure)
        reopen()
        assertTrue(db.openHelper.writableDatabase.isOpen)
        native.requireColdFaultAbsent()
        assertEquals(beforeAck, mainImage())
        assertEquals(metric, db.metricDao().getMetricById(metric.id)); assertNull(db.metricDao().getVisibleMetricById(metric.id))
        assertNull(db.nextRequestDao().acceptance(NEXT_OPERATION, deletion.operationId)); assertEquals(deletion, db.syncOutboxDao().getById(deletion.id))
        assertEquals(original, originalIntent(deletion))
        assertEquals(NextOperationAcceptance.COMMITTED, sender(http).acceptOperation(delivery))
        assertNull(db.metricDao().getMetricById(metric.id)); assertTrue(db.syncOutboxDao().getAll().isEmpty())
        val receipt = requireNotNull(db.nextRequestDao().acceptance(NEXT_OPERATION, deletion.operationId))
        assertEquals(NextOperationAcceptance.REPLAYED, sender(http).sendAndAcceptOperation(access(), deletion.operationId))
        assertEquals(receipt, db.nextRequestDao().acceptance(NEXT_OPERATION, deletion.operationId))
        assertEquals(requestsBeforeAck, server.requests.size)
        val requests = server.requests.filter { it.path.endsWith("/push") && wireOperation(it)["action"] == JsonPrimitive("delete") }
        assertEquals(2, requests.size); requests.forEach { assertArrayEquals(frozen, it.body) }
    }

    @Test fun damagedDeleteOriginCannotReopenMetricOrLinkWrites() = runBlocking<Unit> {
        val repo = creatingMetrics()
        repo.linkHabits(metric, setOf(habit.id))
        val link = db.habitMetricLinkDao().getAllLinksForMetric(metric.id).single()
        val ticket = repo.getMetricForEditing(metric.id)
        repo.deleteMetric(metric, ticket.authority)
        val queue = db.syncOutboxDao().getAll()
        for (row in queue.filter { it.action == "delete" }) db.openHelper.writableDatabase.execSQL(
            "UPDATE next_request_origins SET protocol=4 WHERE requestId=?", arrayOf(row.operationId))
        // A broken origin no longer satisfies the display join; it cannot confer write authority.
        assertFalse(db.metricDao().hasPendingNextDeletion(metric.uuid))
        assertFalse(db.habitMetricLinkDao().hasPendingNextDeletion(link.uuid))
        rejected { NextMetricDeletionStore(db).requireWritable(metric.uuid) }
        rejected { NextMetricDeletionStore(db).requireLinkWritable(link) }
        rejected { repo.recordValue(metric.id, 2.0, "corrupt origin", authority = ticket.authority) }
        assertEquals(queue, db.syncOutboxDao().getAll()); assertEquals(0, db.metricLogDao().countAll())
        assertEquals(metric, db.metricDao().getMetricById(metric.id)); assertEquals(link, db.habitMetricLinkDao().getLinkByUuid(link.uuid))
        reopen(); rejected { NextMetricDeletionStore(db).requireWritable(metric.uuid) }
        assertEquals(queue, db.syncOutboxDao().getAll())
    }

    @Test fun internalMarkerRejectsDuplicateOrCoercedLocalIdentityAndNeverLeaksToWire() {
        val row = SyncOutboxEntity(operationId = id(889), recordType = "metric", entityUuid = id(11), wireEntityUuid = id(11), action = "delete",
            referenceUuid = "next-metric-delete:{\"local_id\":1}")
        assertEquals(buildJsonObject {}, NextMetricDeletionStore.payload(row))
        for (body in listOf("{\"local_id\":1,\"local_id\":2}", "{\"local_id\":\"1\"}", "{\"local_id\":0}",
            "{\"local_id\":1.5}", "{\"local_id\":1,\"extra\":true}")) {
            assertTrue(body, runCatching { NextMetricDeletionStore.payload(row.copy(referenceUuid = "next-metric-delete:$body")) }.isFailure)
        }
    }
}
