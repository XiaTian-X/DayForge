package com.dayforge.domain.service

import com.dayforge.data.model.CheckFactChange
import com.dayforge.data.repository.HabitReadSnapshotChanged
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.yield

/** The original operation returned, but reading its follow-up failed. A CHECK may also
 * have confirmed no change. Preserve that distinction without replaying the operation. */
internal class CommittedActionRefreshFailed(cause: Exception, val checkChange: CheckFactChange? = null) :
    Exception("COMMITTED_ACTION_REFRESH_FAILED", cause)

internal suspend fun <T> afterCommittedAction(checkChange: CheckFactChange? = null, block: suspend () -> T): T = try {
    block()
} catch (error: Exception) {
    if (error is CancellationException) throw error
    if (error is CommittedActionRefreshFailed && (checkChange == null || error.checkChange == checkChange)) throw error
    throw CommittedActionRefreshFailed(error, checkChange)
}

/** Read-only retry; authentication, identity changes and corrupt evidence fail immediately. */
internal suspend fun <T> readCurrentHabitSnapshot(block: suspend () -> T): T {
    var failures = 0
    while (true) {
        try { return block() }
        catch (error: HabitReadSnapshotChanged) {
            if (failures++ >= 3) throw error
            yield()
        }
    }
}
