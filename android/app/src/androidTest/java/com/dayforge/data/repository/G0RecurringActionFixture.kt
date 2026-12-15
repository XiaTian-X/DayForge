package com.dayforge.data.repository

import androidx.room.Room
import androidx.room.withTransaction
import com.dayforge.data.api.NextSyncHttp
import com.dayforge.data.local.CountTrustOpenHelperFactory
import com.dayforge.data.local.CountTrustRuntime
import com.dayforge.data.local.HabitDatabase
import com.dayforge.data.local.SyncSchemaCallback
import com.dayforge.data.local.entity.HabitEntity
import com.dayforge.data.model.CheckInResult
import com.dayforge.data.model.HabitType
import com.dayforge.domain.service.AccountIconController
import com.dayforge.domain.service.CheckInService
import com.dayforge.domain.service.CompletionActionTiming
import com.dayforge.domain.service.afterCommittedAction
import com.dayforge.domain.service.readCurrentHabitSnapshot
import org.junit.After
import org.junit.Assert.*

/** G0 historical comparisons require empty production witness tables. Service command
 * tests opt into the controlled owner before the physical database is created. */
abstract class G0RecurringActionFixture:G0SealedDomainFixture() {
    @get:org.junit.Rule(order=-2) val widgetRefresh=com.dayforge.widget.IsolatedWidgetRefreshRule()
    private val iconOwners=mutableListOf<AccountIconController>()
    internal data class Actions(val repository:HabitRepository,val service:CheckInService)
    internal fun actions():Actions {
        // Existing fact mutations preserve appearance and never require file/material access.
        // Any unexpected attempt fails, rather than supplying permissive mocked authorization.
        val icons=AccountIconController({ error("G0_FACT_ACTION_UNEXPECTED_ICON_ACCESS") },tokens)
        iconOwners+=icons
        val editor=NextObjectEditor(db,tokens,sessions,icons)
        val counts=CountHistoryReader(db,tokens,sessions)
        val checks=CheckHistoryReader(db,tokens,sessions)
        val repository=HabitRepository(db.habitDao(),db.completionDao(),db.timeLogDao(),db,
            nextObjectEditor=editor,countHistoryReader=counts,checkHistoryReader=checks,
            recurringHabitReader=RecurringHabitReader(db,tokens,sessions,editor,counts,checks),
            widgetFactReader=WidgetFactReader(db,tokens,sessions,preferences,counts,checks),
            countActions=CountActionReader(db,tokens,sessions))
        return Actions(repository,CheckInService(repository,db.completionDao(),db.timeLogDao()))
    }
    @After fun closeActionIcons() { iconOwners.forEach { it.close() } }
    internal suspend fun configureAction(check:Boolean=false,countdown:Boolean=false,target:Int=10) {
        register()
        // Synthetic fixture construction, before any measured or sealed operation.
        habit=habit.copy(habitType=if(check) HabitType.CHECK_IN else HabitType.COUNTING,
            targetValue=if(check) 1 else target,isCountdown=countdown)
        db.withTransaction {
            val sql=db.openHelper.writableDatabase
            sql.execSQL("UPDATE sync_control SET suppressOutbox=1 WHERE id=1")
            db.habitDao().update(habit)
            sql.execSQL("UPDATE sync_control SET suppressOutbox=0 WHERE id=1")
        }
    }
    /** The same ordinary participant as G0CountJourney. Never issue a command receipt
     * for a reference image that will later be opened by the isolated SQL gate. */
    internal suspend fun increment(actions:Actions, row:HabitEntity=habit):RecurringCompletionSnapshot =
        CompletionActionTiming.withOperation(CompletionActionTiming.Operation.COUNT_INCREMENT) {
            check(CountTrustRuntime.forDatabase(db) == null)
            val repository = actions.repository
            val captured = CompletionActionTiming.measure(CompletionActionTiming.Stage.PREPARE) {
                repository.prepareCompletion(row.id, includeHistory = false)
            }
            val current = requireNotNull(repository.getHabitById(row.id))
            check(current.uuid == row.uuid && current.uuid == captured.edit.value?.uuid &&
                current.habitType == HabitType.COUNTING && current.completionPolicy == "recurring")
            val id = CompletionActionTiming.measure(CompletionActionTiming.Stage.WRITE_CALL) {
                repository.logCompletion(app, row.id, authority = requireNotNull(captured.edit.authority),
                    expectedHabitUuid = row.uuid)
            }
            assertTrue("Reference increment must write one fact", id > 0L)
            CompletionActionTiming.mark(CompletionActionTiming.Stage.COMMIT_OBSERVED)
            afterCommittedAction { readCurrentHabitSnapshot {
                CompletionActionTiming.measure(CompletionActionTiming.Stage.AFTER_READ) {
                    repository.readCompletionAfterProjected(captured, allowActivation = true, recordedCompletionId = id)
                }
            } }.also {
                assertEquals(row.uuid, it.followUp.claim.habitUuid)
                assertNotNull(it.followUp.claim.completionUuid)
            }
        }

    internal fun installCommandOwner(observeSql: Boolean = false) {
        storage.isolatedBuilder = { context ->
            // Time Room's calls outside the controlled factory. Its lifecycle callbacks
            // and helper accessors must observe the very same native connection.
            // The optional SQL ledger uses a fresh unsealed observer with the default
            // framework driver. Its callbacks and getters share the same wrapped handle.
            val factory = if (observeSql) CountTrustOpenHelperFactory(context, G0DomainSqlGate().factory)
                else CountTrustOpenHelperFactory(context)
            Room.databaseBuilder(context, HabitDatabase::class.java, "habit_database")
                .openHelperFactory(G0TimingFactory(factory)).addCallback(SyncSchemaCallback).build()
                .also { CountTrustRuntime.attach(it, factory) }
        }
    }

    internal suspend fun startCommandRounds():NextSyncHttp {
        requireNotNull(CountTrustRuntime.forDatabase(db)).requireUsable()
        val (http, _) = channel { fixtureRoundSuccessReply(it) }
        establishFixtureRounds(http)
        return http
    }

    internal suspend fun commandIncrement(actions:Actions):CheckInResult.Success =
        CompletionActionTiming.withOperation(CompletionActionTiming.Operation.COUNT_INCREMENT) {
            val result=actions.service.incrementCount(app,habit.id)
            assertTrue(result is CheckInResult.Success)
            (result as CheckInResult.Success).also {
                val followUp = requireNotNull(it.followUp)
                val receipt = requireNotNull(it.command)
                val claim = followUp.claim
                assertEquals(1, claim.challengeContract)
                val namespace = CountCommandRecords.Namespace(claim.accountId, claim.serverInstanceId,
                    claim.syncEpoch, claim.deviceId, requireNotNull(claim.storageId), receipt.datasetId)
                assertEquals(receipt.namespaceHash, namespace.hash)
                assertEquals(it.recorded, receipt.recorded)
                if (it.recorded) assertEquals(requireNotNull(receipt.factUuid), followUp.claim.completionUuid)
                else assertNull(receipt.factUuid)
            }
        }
    internal suspend fun currentCount(actions:Actions):Long {
        val current=requireNotNull(actions.repository.getHabitById(habit.id))
        assertEquals(habit.uuid,current.uuid)
        assertEquals(HabitType.COUNTING,current.habitType)
        return actions.repository.getCountHistory(current).todayQuantity
    }
    internal suspend fun rejectWithoutChanges(block:suspend ()->Unit):Throwable {
        val before=pageNativeState()
        val failure=try { block();null } catch(error:Exception) { error }
        assertNotNull("Original operation unexpectedly accepted",failure)
        assertEquals(before,pageNativeState())
        return requireNotNull(failure)
    }
    internal suspend fun ackOnlyOperation(commandHttp: NextSyncHttp? = null) {
        val row=db.syncOutboxDao().getAll().single()
        assertEquals("completion",row.recordType)
        assertNotNull(db.nextRequestDao().origin(NEXT_OPERATION,row.operationId))
        val http = commandHttp ?: channel { successReply(it) }.first
        val requests=sender(http)
        val delivery = requireNotNull(if (commandHttp != null) requests.sendOperation(access(), row.operationId)
            else historicalReference(http).sendOperation(access(), row.operationId))
        assertEquals(NextOperationAcceptance.COMMITTED,requests.acceptOperation(delivery))
        assertEquals(NextOperationAcceptance.REPLAYED,requests.acceptOperation(delivery))
        assertTrue(db.syncOutboxDao().getAll().isEmpty())
        assertNotNull(db.nextRequestDao().acceptance(NEXT_OPERATION,row.operationId))
    }
}
