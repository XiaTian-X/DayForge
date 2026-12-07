package com.dayforge.data.api

import com.dayforge.data.api.dto.ApiTokenCreateRequest
import com.dayforge.data.api.dto.ApiTokenListResponse
import com.dayforge.data.api.dto.ApiTokenResponse
import com.dayforge.data.local.LocalSyncAccess
import retrofit2.http.Tag
import retrofit2.http.Body
import retrofit2.http.DELETE
import retrofit2.http.Header
import retrofit2.http.GET
import retrofit2.http.POST
import retrofit2.http.Path

internal interface TokenApi {
    @GET("/api/v2/grants/targets")
    suspend fun targets(@Tag access: LocalSyncAccess): com.dayforge.data.api.dto.TokenTargets

    @POST("/api/v2/grants")
    suspend fun createToken(@Tag access: LocalSyncAccess, @Body request: ApiTokenCreateRequest): ApiTokenResponse

    @GET("/api/v2/grants")
    suspend fun listTokens(@Tag access: LocalSyncAccess): List<ApiTokenListResponse>

    @DELETE("/api/v2/grants/{token_id}")
    suspend fun deleteToken(@Tag access: LocalSyncAccess, @Path("token_id") tokenId: Int, @Header("X-DayForge-Grant-ID") revocationId: String)
}
