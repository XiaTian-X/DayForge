package com.dayforge.data.api.dto

import kotlinx.serialization.Serializable

@Serializable
data class ApiTokenCreateRequest(
    val name: String,
    val expires_in_days: Int,
    val device_id: String,
    val metric_uuid: String,
    val source_type: String
)

@Serializable
data class ApiTokenResponse(
    val id: Int,
    val name: String,
    val prefix: String,
    val token: String? = null,
    val last_used_at: String? = null,
    val created_at: String,
    val expires_at: String? = null,
    val active: Boolean,
    val revocation_id: String,
    val scope: String? = null,
    val device_id: String? = null,
    val metric_uuid: String? = null,
    val source_type: String? = null
)

@Serializable
data class ApiTokenListResponse(
    val id: Int,
    val name: String,
    val prefix: String,
    val last_used_at: String? = null,
    val created_at: String,
    val expires_at: String? = null,
    val active: Boolean,
    val revocation_id: String,
    val scope: String? = null,
    val device_id: String? = null,
    val metric_uuid: String? = null,
    val source_type: String? = null
)

@Serializable
data class TokenDevice(val device_id: String, val name: String, val source_type: String)

@Serializable
data class TokenMetric(val metric_uuid: String, val name: String, val unit: String)

@Serializable
data class TokenTargets(val devices: List<TokenDevice>, val metrics: List<TokenMetric>)
