package com.dayforge.data.api

import com.dayforge.data.api.dto.RefreshRequest
import com.dayforge.data.api.dto.TokenResponse
import java.io.IOException
import kotlinx.serialization.Serializable
import okhttp3.Request
import retrofit2.http.Body
import retrofit2.http.POST

internal const val LOGIN_PATH = "/api/v2/auth/login"
internal const val REFRESH_PATH = "/api/v2/auth/refresh"

/** Match the same wire operations declared by Retrofit after the configured origin is selected. */
internal fun Request.isAccountCredentialExchange(): Boolean {
    if (url.encodedPath != LOGIN_PATH && url.encodedPath != REFRESH_PATH) return false
    if (method != "POST" || url.encodedQuery != null || url.encodedFragment != null) {
        throw IOException("AUTHENTICATION_ROUTE_INVALID")
    }
    return true
}

/** Credential-only refresh client. Passwords are sent exclusively on the publicly verified frozen route. */
interface AuthApi {
    @POST(REFRESH_PATH)
    suspend fun refreshToken(@Body request: RefreshRequest): TokenResponse
}

@Serializable
internal data class HealthResponse(val status: String)
