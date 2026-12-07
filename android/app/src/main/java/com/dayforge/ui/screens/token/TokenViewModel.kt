package com.dayforge.ui.screens.token

import androidx.lifecycle.ViewModel
import com.dayforge.R
import androidx.lifecycle.viewModelScope
import com.dayforge.data.api.AccountManagementScope
import com.dayforge.data.local.TokenManager
import com.dayforge.data.api.TokenApi
import com.dayforge.data.api.dto.ApiTokenCreateRequest
import com.dayforge.data.api.dto.ApiTokenListResponse
import com.dayforge.data.api.dto.ApiTokenResponse
import com.dayforge.data.api.dto.TokenTargets
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import javax.inject.Inject

@HiltViewModel
class TokenViewModel @Inject internal constructor(
    private val tokenApi: TokenApi, authority: TokenManager
) : ViewModel() {

    private val _tokens = MutableStateFlow<List<ApiTokenListResponse>>(emptyList())
    val tokens: StateFlow<List<ApiTokenListResponse>> = _tokens.asStateFlow()

    private val _createdToken = MutableStateFlow<ApiTokenResponse?>(null)
    val createdToken: StateFlow<ApiTokenResponse?> = _createdToken.asStateFlow()

    private val _isLoading = MutableStateFlow(false)
    val isLoading: StateFlow<Boolean> = _isLoading.asStateFlow()

    private val _error = MutableStateFlow<Int?>(null)
    val error = _error.asStateFlow()
    private val _listAvailable = MutableStateFlow(false)
    val listAvailable = _listAvailable.asStateFlow()

    private val _targets = MutableStateFlow<TokenTargets?>(null)
    val targets = _targets.asStateFlow()
    private val scope = AccountManagementScope(authority) {
        _tokens.value = emptyList()
        _listAvailable.value = false
        _targets.value = null
        _createdToken.value = null
    }

    private suspend fun refresh(): Boolean {
        return try {
            val result = scope.call(tokenApi::listTokens)
            scope.publish {
                _tokens.value = result
                _listAvailable.value = true
            }
            true
        } catch (failure: Exception) {
            if (failure is kotlinx.coroutines.CancellationException) throw failure
            _tokens.value = emptyList()
            _listAvailable.value = false
            false
        }
    }

    init {
        loadTokens()
    }

    fun loadTokens() {
        if (_isLoading.value) return
        _isLoading.value = true
        viewModelScope.launch {
            _error.value = null
            try {
                if (!refresh()) _error.value = R.string.token_unavailable
            } finally {
                _isLoading.value = false
            }
        }
    }

    fun loadTargets() {
        if (_isLoading.value) return
        _isLoading.value = true
        _targets.value = null
        viewModelScope.launch {
            try {
                val result = scope.call(tokenApi::targets)
                scope.publish { _targets.value = result }
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                _error.value = R.string.token_unavailable
            } finally {
                _isLoading.value = false
            }
        }
    }

    fun createToken(request: ApiTokenCreateRequest) {
        if (_isLoading.value) return
        _isLoading.value = true
        viewModelScope.launch {
            _error.value = null
            try {
                val issued = scope.call { access ->
                    val targets = checkNotNull(_targets.value)
                    check(targets.devices.any { it.device_id == request.device_id && it.source_type == request.source_type } &&
                        targets.metrics.any { it.metric_uuid == request.metric_uuid }) { "GRANT_TARGET_CHANGED" }
                    tokenApi.createToken(access, request)
                }
                check(issued.active && issued.scope == "metric_observation.append" &&
                    issued.device_id == request.device_id && issued.metric_uuid == request.metric_uuid &&
                    issued.source_type == request.source_type && !issued.expires_at.isNullOrBlank() &&
                    !issued.token.isNullOrBlank()) { "Unexpected authorization. Review and revoke the new token." }
                scope.publish { _createdToken.value = issued }
                if (!refresh()) _error.value = R.string.token_unavailable
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                // A response can be lost after COMMIT. Never retry issuance implicitly.
                refresh()
                _error.value = R.string.token_issue_unknown
            } finally {
                _isLoading.value = false
            }
        }
    }

    fun deleteToken(tokenId: Int, revocationId: String) {
        if (_isLoading.value) return
        _isLoading.value = true
        viewModelScope.launch {
            _error.value = null
            try {
                scope.call { access ->
                    check(_listAvailable.value && _tokens.value.any { it.id == tokenId && it.revocation_id == revocationId }) { "GRANT_TARGET_CHANGED" }
                    tokenApi.deleteToken(access, tokenId, revocationId)
                }
                scope.publish { _tokens.value = _tokens.value.filter { it.revocation_id != revocationId } }
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                refresh()
                _error.value = R.string.token_revoke_unknown
            } finally {
                _isLoading.value = false
            }
        }
    }

    fun clearCreatedToken() {
        _createdToken.value = null
    }

    fun clearError() {
        _error.value = null
    }
}
