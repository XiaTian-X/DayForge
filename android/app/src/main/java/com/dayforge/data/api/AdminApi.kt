package com.dayforge.data.api

import com.dayforge.data.api.dto.AdminPasswordReset
import com.dayforge.data.api.dto.AdminUserResponse
import com.dayforge.data.api.dto.AdminUserCreate
import com.dayforge.data.api.dto.ApiTokenListResponse
import com.dayforge.data.api.dto.UserStatusUpdate
import com.dayforge.data.local.LocalSyncAccess
import retrofit2.http.Tag
import retrofit2.http.Body
import retrofit2.http.DELETE
import retrofit2.http.Header
import retrofit2.http.GET
import retrofit2.http.POST
import retrofit2.http.PUT
import retrofit2.http.Path

internal interface AdminApi {
    @POST("/api/v2/admin/users")
    suspend fun createUser(@Tag access: LocalSyncAccess, @Body request: AdminUserCreate): AdminUserResponse

    @GET("/api/v2/admin/users")
    suspend fun listUsers(@Tag access: LocalSyncAccess): List<AdminUserResponse>

    @POST("/api/v2/admin/users/{user_uuid}/reset-password")
    suspend fun resetPassword(
        @Tag access: LocalSyncAccess, @Path("user_uuid") userUuid: String,
        @Body request: AdminPasswordReset
    )

    @PUT("/api/v2/admin/users/{user_uuid}/status")
    suspend fun updateUserStatus(
        @Tag access: LocalSyncAccess, @Path("user_uuid") userUuid: String,
        @Body request: UserStatusUpdate
    ): AdminUserResponse

    @GET("/api/v2/admin/users/{user_uuid}/grants")
    suspend fun listUserTokens(@Tag access: LocalSyncAccess, @Path("user_uuid") userUuid: String): List<ApiTokenListResponse>

    @DELETE("/api/v2/admin/users/{user_uuid}/grants/{token_id}")
    suspend fun deleteUserToken(
        @Tag access: LocalSyncAccess, @Path("user_uuid") userUuid: String,
        @Path("token_id") tokenId: Int, @Header("X-DayForge-Grant-ID") revocationId: String
    )
}
