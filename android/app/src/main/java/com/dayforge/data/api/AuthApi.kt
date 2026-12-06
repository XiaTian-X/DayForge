package com.dayforge.data.api

import com.dayforge.data.api.dto.LoginRequest
import com.dayforge.data.api.dto.RefreshRequest
import com.dayforge.data.api.dto.TokenResponse
import java.io.IOException
import kotlinx.serialization.Serializable
import okhttp3.Request
import retrofit2.http.Body
import retrofit2.http.GET
import retrofit2.http.POST

internal const val LOGIN_PATH = "/api/v1/auth/login"
internal const val REFRESH_PATH = "/api/v1/auth/refresh"

/** Match the same wire operations declared by Retrofit after the configured origin is selected. */
internal fun Request.isAccountCredentialExchange(): Boolean {
    if (url.encodedPath != LOGIN_PATH && url.encodedPath != REFRESH_PATH) return false
    if (method != "POST" || url.encodedQuery != null || url.encodedFragment != null) {
        throw IOException("AUTHENTICATION_ROUTE_INVALID")
    }
    return true
}

/**
 * Retrofit interface for authentication API endpoints.
 */
interface AuthApi {
    /**
     * Login with username and password.
     * Returns access and refresh tokens.
     */
    @POST(LOGIN_PATH)
    suspend fun login(@Body request: LoginRequest): TokenResponse

    /**
     * Refresh an expired access token.
     * Uses the refresh token to obtain new tokens.
     */
    @POST(REFRESH_PATH)
    suspend fun refreshToken(@Body request: RefreshRequest): TokenResponse

    @GET("/health")
    suspend fun health(): HealthResponse
}

@Serializable
data class HealthResponse(val status: String)
