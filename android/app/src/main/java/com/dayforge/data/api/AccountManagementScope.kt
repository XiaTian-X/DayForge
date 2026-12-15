package com.dayforge.data.api

import com.dayforge.data.local.LocalSyncAccess
import com.dayforge.data.local.PersonalDataDisplayMemory
import com.dayforge.data.local.TokenManager

/** A management screen keeps its original account, login generation, device and replica. */
internal class AccountManagementScope(private val tokens: TokenManager, private val clear: () -> Unit) :
    PersonalDataDisplayMemory.Listener {
    private val stamp = tokens.capturePersonalDisplayStamp()
    private var opened: LocalSyncAccess? = null

    init { tokens.registerPersonalDisplay(this) }

    override fun transition(blocked: Boolean) {
        if (blocked) clear()
    }

    suspend fun <T> call(action: suspend (LocalSyncAccess) -> T): T {
        val source = checkNotNull(stamp) { "AUTHENTICATION_SESSION_CHANGED" }
        check(tokens.isCurrentPersonalDisplayStamp(source)) { "AUTHENTICATION_SESSION_CHANGED" }
        val access = checkNotNull(tokens.localSyncAccess()) { "AUTHENTICATION_SESSION_CHANGED" }
        check(access.deviceId != null && (opened == null || opened == access)) { "AUTHENTICATION_SESSION_CHANGED" }
        tokens.requireOrdinaryReplicaAccess()
        check(tokens.isCurrentPersonalDisplayStamp(source)) { "AUTHENTICATION_SESSION_CHANGED" }
        opened = access
        val result = action(access)
        tokens.requireOrdinaryReplicaAccess()
        check(tokens.isCurrentSyncAuthority(access) && tokens.isCurrentPersonalDisplayStamp(source)) { "AUTHENTICATION_SESSION_CHANGED" }
        return result
    }

    fun publish(update: () -> Unit) {
        check(stamp != null && tokens.publishPersonalDisplayStamp(stamp) { update(); true }) { "AUTHENTICATION_SESSION_CHANGED" }
    }
}
