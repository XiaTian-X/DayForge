package com.dayforge.data.repository

import com.dayforge.data.local.TokenManager
import com.dayforge.data.local.PreferencesManager
import com.dayforge.data.local.dao.CompletionDao
import com.dayforge.data.local.dao.HabitDao
import com.dayforge.data.local.dao.MetricDao
import com.dayforge.data.local.dao.SyncOutboxDao
import com.dayforge.data.local.dao.TimeLogDao
import com.dayforge.data.local.dao.SyncConflictDao
import com.dayforge.data.local.entity.SyncConflictEntity
import com.dayforge.data.local.entity.SyncOutboxEntity
import com.dayforge.domain.service.AccountSessionCoordinator
import java.util.UUID
import androidx.room.withTransaction
import kotlinx.coroutines.flow.Flow

/** Account-scoped local problem inspection and controlled resolution, without a sync uploader. */
class SyncProblemRepository(
    private val tokenManager: TokenManager,
    private val preferencesManager: PreferencesManager,
    private val habitDao: HabitDao,
    private val completionDao: CompletionDao,
    private val timeLogDao: TimeLogDao,
    private val metricDao: MetricDao,
    private val outboxDao: SyncOutboxDao,
    private val conflictDao: SyncConflictDao,
    private val merger: SyncV2Merger,
    private val accountSessionCoordinator: AccountSessionCoordinator,
    private val problemDatabase: com.dayforge.data.local.HabitDatabase
) {
    suspend fun hasPendingChanges(): Boolean =
        outboxDao.count() > 0 || outboxDao.countDeadLetters() > 0 ||
            conflictDao.countUnresolved() > 0 ||
            timeLogDao.countPendingTimerCommands() > 0 ||
            timeLogDao.countRejectedTimerCommands() > 0

    fun observeDeadLetters(): Flow<List<SyncOutboxEntity>> = outboxDao.observeDeadLetters()

    fun observeConflicts(): Flow<List<SyncConflictEntity>> = conflictDao.observeUnresolved()

    suspend fun resolveConflictUseServer(id: Long) = accountSessionCoordinator.exclusive {
        requireV4LocalState()
        check(merger.resolveConflictUseServer(id)) { "同步冲突已被处理" }
    }

    suspend fun resolveConflictUseLocal(id: Long) = accountSessionCoordinator.exclusive {
        requireV4LocalState()
        check(merger.resolveConflictUseLocal(id)) {
            "无法恢复已被服务器删除的数据，请保留服务器版本"
        }
    }

    fun observeRejectedTimerCommands(): Flow<List<com.dayforge.data.local.entity.TimerCommandEntity>> =
        timeLogDao.observeRejectedTimerCommands()

    suspend fun retryDeadLetter(id: Long) = accountSessionCoordinator.exclusive {
        requireV4LocalState()
        outboxDao.retryDeadLetter(id, UUID.randomUUID().toString())
    }

    suspend fun discardDeadLetter(id: Long) = accountSessionCoordinator.exclusive {
        requireV4LocalState()
        // Persist recovery intent first. A crash between these calls may cause
        // an unnecessary bootstrap, but can never leave silent divergence.
        tokenManager.requireSyncBootstrap()
        outboxDao.deleteDeadLetter(id)
    }

    private suspend fun refuseHistoricalTimerAction(id: Long) {
        requireV4LocalState()
        checkNotNull(timeLogDao.getRejectedTimerCommand(id)) { "SYNC_PROBLEM_CHANGED" }
        error("SYNC_CONTROLLED_REBUILD_REQUIRED")
    }

    suspend fun retryRejectedTimerCommand(id: Long): Unit =
        accountSessionCoordinator.exclusive { refuseHistoricalTimerAction(id) }

    suspend fun cancelRejectedTimerCommandAndUseServer(id: Long): Unit =
        accountSessionCoordinator.exclusive { refuseHistoricalTimerAction(id) }

    /** Source-bound UI variants. The original account lock, v4 refusal and writer remain;
     * complete original row equality is checked inside the actual local mutation transaction.
     * Fixed/manual ID variants above are retained for original engine/fixture callers.
     */
    private suspend fun <T> problemTransaction(session: com.dayforge.data.local.LocalDataSession,
        block: suspend () -> T): T = problemDatabase.withTransaction {
        val authority = requireNotNull(tokenManager.localCoreWriteAccess()) { "SYNC_ACCOUNT_CHANGED" }
        check(authority.session == session) { "SYNC_ACCOUNT_CHANGED" }
        requireV4LocalState()
        val result = block()
        check(tokenManager.localCoreWriteAccess() == authority) { "SYNC_ACCOUNT_CHANGED" }
        result
    }
    private suspend fun requireChange(original: com.dayforge.data.model.SyncProblemChange) {
        check(original.row.deadLetteredAt != null && outboxDao.getById(original.row.id) == original.row) { "SYNC_PROBLEM_CHANGED" }
    }
    private suspend fun requireTimer(original: com.dayforge.data.model.SyncProblemTimer) {
        check(original.row.deadLetteredAt != null && timeLogDao.getRejectedTimerCommand(original.row.id) == original.row) { "SYNC_PROBLEM_CHANGED" }
    }
    internal suspend fun retryDeadLetter(original: com.dayforge.data.model.SyncProblemChange) = accountSessionCoordinator.exclusive {
        problemTransaction(original.session) {
            requireChange(original)
            outboxDao.retryDeadLetter(original.row.id, UUID.randomUUID().toString())
        }
    }
    internal suspend fun discardDeadLetter(original: com.dayforge.data.model.SyncProblemChange) = accountSessionCoordinator.exclusive {
        problemTransaction(original.session) { requireChange(original) }
        // Original conservative bootstrap intent precedes local deletion, outside Room.
        // A later failure can require extra recovery but never silently discard divergence.
        tokenManager.requireSyncBootstrap()
        problemTransaction(original.session) { requireChange(original); outboxDao.deleteDeadLetter(original.row.id) }
    }
    internal suspend fun resolveConflictUseServer(original: com.dayforge.data.model.SyncProblemConflict) = accountSessionCoordinator.exclusive {
        problemTransaction(original.session) {
            check(conflictDao.getUnresolvedById(original.row.id) == original.row) { "SYNC_PROBLEM_CHANGED" }
            check(merger.resolveConflictUseServer(original.row.id)) { "同步冲突已被处理" }
        }
    }
    internal suspend fun resolveConflictUseLocal(original: com.dayforge.data.model.SyncProblemConflict) = accountSessionCoordinator.exclusive {
        problemTransaction(original.session) {
            check(conflictDao.getUnresolvedById(original.row.id) == original.row) { "SYNC_PROBLEM_CHANGED" }
            check(merger.resolveConflictUseLocal(original.row.id)) { "无法恢复已被服务器删除的数据，请保留服务器版本" }
        }
    }
    private suspend fun refuseHistoricalTimerAction(original: com.dayforge.data.model.SyncProblemTimer): Unit =
        accountSessionCoordinator.exclusive {
            problemTransaction(original.session) {
                requireTimer(original)
                error("SYNC_CONTROLLED_REBUILD_REQUIRED")
            }
        }

    internal suspend fun retryRejectedTimerCommand(original: com.dayforge.data.model.SyncProblemTimer) =
        refuseHistoricalTimerAction(original)

    internal suspend fun cancelRejectedTimerCommandAndUseServer(original: com.dayforge.data.model.SyncProblemTimer) =
        refuseHistoricalTimerAction(original)

    fun getLastSyncTime(): Flow<Long?> = preferencesManager.lastSyncTimestamp

    fun canEditStructure(): Flow<Boolean> = tokenManager.canEditStructure

    fun isPrimaryEditor(): Flow<Boolean> = tokenManager.isPrimaryEditor

    /** Staged v5 data must never be coalesced, rebased or restored by the legacy engine. */
    private suspend fun requireV4LocalState() {
        if (habitDao.hasProtocolNextState() || metricDao.hasProtocolNextState() || completionDao.hasProtocolNextIntents() ||
            outboxDao.hasOneTimeIntents() || outboxDao.hasProtocolNextRecovery() || outboxDao.hasProtocolNextRequests()) {
            throw ProtocolNextDataRequiresUpgradeException()
        }
    }

}
