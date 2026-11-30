package com.dayforge.data.repository

import androidx.room.withTransaction
import com.dayforge.data.local.HabitDatabase
import com.dayforge.data.local.LocalDataSession
import com.dayforge.data.local.PreferencesManager
import com.dayforge.data.local.TokenManager
import com.dayforge.data.local.entity.HabitEntity
import com.dayforge.domain.model.isContractUuid
import com.dayforge.domain.service.AccountSessionCoordinator
import com.dayforge.domain.service.CompletionActionTiming
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext

/** Short-lived UI ownership proof. Unlike a stored binding it expires on login or replica change. */
class HabitPreferenceClaim internal constructor(internal val session: LocalDataSession,
    val habitId: Long, val habitUuid: String,
    internal val widgetIdentity: LegacyWidgetRestartClaim? = null)

/** The stable format can promote a provisional login and stores pending epochs as contract UUIDs. */
internal fun LocalDataSession.supportsHabitPreferences(habitUuid: String): Boolean =
    (serverInstanceId == null) == (syncEpoch == null) &&
        listOfNotNull(authentication.userId, authentication.generation, serverInstanceId, syncEpoch, habitUuid).all(::isContractUuid)

data class HabitPreferenceSnapshot(val claim: HabitPreferenceClaim, val notificationEnabled: Boolean,
    val neverAsk: Boolean)

/** Resolves current UUIDs under the existing account/read fence; never upgrades an old Long preference. */
@Singleton
class HabitPreferenceRepository @Inject constructor(private val database: HabitDatabase,
    private val tokens: TokenManager, private val sessions: AccountSessionCoordinator,
    private val preferences: PreferencesManager, private val replica: ReplicaPresentationRepository,
    private val widgetVerifier: LegacyWidgetIdentityVerifier? = null) {
    val changes: Flow<Unit> = combine(preferences.habitPreferenceChanges, replica.changes) { _, _ -> Unit }

    val pendingHabitIds: Flow<Set<Long>> = combine(changes, database.habitDao().getAllHabits()) { _, _ -> Unit }
        .map {
            try {
                withContext(Dispatchers.IO) { sessions.exclusive {
                    if (!replica.isOpenWhileAccountLocked()) return@exclusive emptySet()
                    val session = tokens.localFactAccess()?.session ?: return@exclusive emptySet()
                    val rows = database.withTransaction {
                        if (CompletionActionTiming.enabled) CompletionActionTiming.markReadCaller(CompletionActionTiming.ReadCaller.PENDING_LEGACY)
                        database.habitDao().getVisibleHabitsOnce()
                    }
                    val pending = preferences.pendingMetricHabitUuids(session, rows.map { it.uuid }.toSet()).first()
                    check(tokens.localFactAccess()?.session == session) { "HABIT_PREFERENCE_SESSION_CHANGED" }
                    rows.filter { it.uuid in pending }.mapTo(mutableSetOf()) { it.id }
                } }
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                emptySet() // A hint is not permission; unavailable/frozen sources publish no identity.
            }
        }

    internal suspend fun read(expected: HabitEntity, expectedSession: LocalDataSession? = null,
        widgetIdentity: LegacyWidgetRestartClaim? = null): HabitPreferenceSnapshot =
        withCurrentClaim(expected, expectedSession, widgetIdentity) { claim ->
            val values = preferences.readHabitPreferences(claim.session, claim.habitUuid)
            HabitPreferenceSnapshot(claim, values.notifications, values.neverAsk)
        }

    /** The original visible row and live login suffice to review a stop. No persistent preference is created. */
    internal suspend fun timerReviewClaim(expected: HabitEntity, expectedSession: LocalDataSession?,
        widgetIdentity: LegacyWidgetRestartClaim?): HabitPreferenceClaim {
        require(expected.habitType == com.dayforge.data.model.HabitType.TIMER)
        return withCurrentClaim(expected, expectedSession, widgetIdentity) { it }
    }

    private suspend fun <T> withCurrentClaim(expected: HabitEntity, expectedSession: LocalDataSession?,
        widgetIdentity: LegacyWidgetRestartClaim?, read: suspend (HabitPreferenceClaim) -> T): T = withContext(Dispatchers.IO) {
        sessions.exclusive(AccountSessionCoordinator.Work.PROMPT_PREFERENCE_READ) {
            check(replica.isOpenWhileAccountLocked()) { "HABIT_PREFERENCE_RECOVERY_PENDING" }
            val session = requireNotNull(tokens.localFactAccess()?.session) { "HABIT_PREFERENCE_LOGIN_REQUIRED" }
            check(expectedSession == null || session == expectedSession) { "HABIT_PREFERENCE_SESSION_CHANGED" }
            widgetIdentity?.let {
                check(it.session() == session && it.habitId == expected.id && it.habitUuid == expected.uuid)
                database.withTransaction { requireNotNull(widgetVerifier).requireIdentity(it, requirePlan = false) }
            }
            requireRow(expected.id, expected.uuid)
            val result = read(HabitPreferenceClaim(session, expected.id, expected.uuid, widgetIdentity))
            check(tokens.localFactAccess()?.session == session) { "HABIT_PREFERENCE_SESSION_CHANGED" }
            result
        }
    }

    suspend fun setNotification(claim: HabitPreferenceClaim, enabled: Boolean) = publish(claim) {
        preferences.setHabitNotificationEnabled(claim.session, claim.habitUuid, enabled)
    }

    suspend fun setNeverAskAgain(claim: HabitPreferenceClaim, value: Boolean) = publish(claim) {
        preferences.setNeverAskAgain(claim.session, claim.habitUuid, value)
    }

    suspend fun removePending(claim: HabitPreferenceClaim) = publish(claim) {
        preferences.removePendingMetricHabit(claim.session, claim.habitUuid)
    }

    /** Only for callers outside an existing account lock (UI/legacy prompt boundaries). */
    internal suspend fun <T> publish(claim: HabitPreferenceClaim, block: suspend () -> T): T = withContext(Dispatchers.IO) {
        sessions.exclusive {
            check(replica.isOpenWhileAccountLocked()) { "HABIT_PREFERENCE_RECOVERY_PENDING" }
            check(tokens.localFactAccess()?.session == claim.session) { "HABIT_PREFERENCE_SESSION_CHANGED" }
            requireRow(claim.habitId, claim.habitUuid)
            claim.widgetIdentity?.let {
                database.withTransaction { requireNotNull(widgetVerifier).requireIdentity(it, requirePlan = false) }
            }
            block()
        }
    }

    /** Already inside publish's account mutex and the actual business write transaction. */
    internal suspend fun requireWidgetWriteInTransaction(claim: HabitPreferenceClaim) {
        check(database.inTransaction())
        claim.widgetIdentity?.let {
            requireNotNull(widgetVerifier).requireIdentity(it, requirePlan = false, permission = "facts.append")
        }
    }

    private suspend fun requireRow(id: Long, uuid: String) = database.withTransaction {
        check(database.habitDao().getVisibleHabitByIdSync(id)?.uuid == uuid) { "HABIT_PREFERENCE_IDENTITY_CHANGED" }
    }
}
