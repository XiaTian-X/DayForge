package com.dayforge.data.local

import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.stringPreferencesKey
import com.dayforge.domain.model.isContractUuid
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/** Original target of a possibly sent registration. Reading this record confers no authority. */
@Serializable
internal data class PendingDeviceRegistration(
    val accountId: String,
    val installationId: String,
    val serverInstanceId: String,
    val syncEpoch: String,
    val origin: String
) {
    init {
        require(listOf(accountId, installationId, serverInstanceId, syncEpoch).all(::isContractUuid))
        val url = requireNotNull(origin.toHttpUrlOrNull())
        require(url.isHttps && url.username.isEmpty() && url.password.isEmpty() &&
            url.encodedPath == "/" && url.query == null && url.fragment == null &&
            url.toString() == origin) { "SYNC_REGISTRATION_TARGET_CHANGED" }
    }

    @Serializable
    private data class NamedTarget(val username: String, val target: PendingDeviceRegistration) {
        init { require(username.isNotBlank()) { "SYNC_REGISTRATION_WITNESS_INVALID" } }
    }

    fun encodeFor(username: String): String = Json.encodeToString(NamedTarget(username, this))

    companion object {
        private const val PREFIX = "first_release_pending_registration_v1_"

        // Switching accounts leaves the former account's unresolved receipt untouched.
        fun key(accountId: String): Preferences.Key<String> {
            require(isContractUuid(accountId))
            return stringPreferencesKey("$PREFIX$accountId")
        }

        private fun entry(values: Preferences, accountId: String): NamedTarget? {
            val stored = values[key(accountId)] ?: return null
            val decoded = try {
                Json.decodeFromString<NamedTarget>(stored)
            } catch (error: IllegalArgumentException) {
                throw IllegalStateException("SYNC_REGISTRATION_WITNESS_INVALID", error)
            }
            check(decoded.target.accountId == accountId && decoded.target.encodeFor(decoded.username) == stored) {
                "SYNC_REGISTRATION_WITNESS_INVALID"
            }
            return decoded
        }

        fun read(values: Preferences, accountId: String): PendingDeviceRegistration? = entry(values, accountId)?.target

        /** Exact server username only narrows the password destination. The login must still prove the public account. */
        fun forUsername(values: Preferences, username: String): PendingDeviceRegistration? {
            val matches = values.asMap().keys.asSequence().map { it.name }.filter { it.startsWith(PREFIX) }
                .map { requireNotNull(entry(values, it.removePrefix(PREFIX))) }
                .filter { it.username == username }.toList()
            check(matches.size <= 1) { "SYNC_REGISTRATION_TARGET_AMBIGUOUS" }
            return matches.singleOrNull()?.target
        }
    }
}

internal data class LoginRouteConstraints(val recordedServer: String?, val recordedEpoch: String?,
    val user: String?, val loginGeneration: String?, val pending: PendingDeviceRegistration?)
