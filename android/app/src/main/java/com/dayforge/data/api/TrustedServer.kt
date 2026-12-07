package com.dayforge.data.api

import com.dayforge.data.api.dto.TokenResponse
import com.dayforge.domain.model.isContractUuid
import java.net.URI
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/** The expected UUID and HTTPS origins are supplied independently of discovery. */
internal data class TrustedServer(val serverId: String, val local: HttpUrl?, val remote: HttpUrl?) {
    init {
        require(isContractUuid(serverId) && (local != null || remote != null)) { "FORMAL_SERVER_CONFIGURATION_REQUIRED" }
        require(listOfNotNull(local, remote).all {
            it.isHttps && it.username.isEmpty() && it.password.isEmpty() && it.encodedPath == "/" &&
                it.query == null && it.fragment == null
        }) { "FORMAL_SERVER_HTTPS_ORIGIN_REQUIRED" }
    }

    fun contains(origin: HttpUrl): Boolean = origin == local || origin == remote

    companion object {
        fun from(local: String?, remote: String?, expected: String): TrustedServer {
            fun parse(value: String?): HttpUrl? = value?.let {
                val uri = runCatching { URI(it) }.getOrNull()
                require(uri != null && uri.scheme == "https" && !uri.rawAuthority.isNullOrBlank() &&
                    uri.rawUserInfo == null && uri.rawPath in setOf("", "/") &&
                    uri.rawQuery == null && uri.rawFragment == null) { "FORMAL_SERVER_HTTPS_ORIGIN_REQUIRED" }
                requireNotNull(it.toHttpUrlOrNull()) { "FORMAL_SERVER_HTTPS_ORIGIN_REQUIRED" }
            }
            return TrustedServer(expected, parse(local), parse(remote))
        }
    }
}

internal class VerifiedLogin(
    val settings: TrustedServer,
    val endpoint: ReplicaRecoveryEndpoint,
    val response: TokenResponse
)
