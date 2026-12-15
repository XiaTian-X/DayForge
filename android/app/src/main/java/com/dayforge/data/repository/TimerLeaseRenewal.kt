package com.dayforge.data.repository

import com.dayforge.data.api.NextSyncHttp
import com.dayforge.data.api.NextSyncHttpFailure
import com.dayforge.data.local.LocalSyncAccess

internal enum class TimerLeaseResult { ACKNOWLEDGED, REFRESH_REQUIRED, OBSOLETE }

/** A heartbeat is a lease acknowledgement. Its response cannot write timer facts or take control. */
internal suspend fun renewTimerLease(http: NextSyncHttp, access: LocalSyncAccess, habit: String, session: String,
    generation: Int, paused: Boolean, stillCurrent: suspend () -> Boolean): TimerLeaseResult {
    return try {
        http.session(access, requireFirstRelease = true) { wire ->
            if (!stillCurrent()) return@session TimerLeaseResult.OBSOLETE
            val result = wire.heartbeat(session, generation)
            if (!stillCurrent()) return@session TimerLeaseResult.OBSOLETE
            check(result.session.activityUuid == habit) { "TIMER_HEARTBEAT_CHANGED" }
            val expected = if (paused) "paused" else "running"
            if (result.accepted && result.session.state == expected) TimerLeaseResult.ACKNOWLEDGED
            else TimerLeaseResult.REFRESH_REQUIRED
        } ?: TimerLeaseResult.OBSOLETE
    } catch (error: NextSyncHttpFailure) {
        if (error.status != 409) throw error
        if (stillCurrent()) TimerLeaseResult.REFRESH_REQUIRED else TimerLeaseResult.OBSOLETE
    }
}
