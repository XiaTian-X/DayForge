package com.dayforge.ui.screens.admin

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.dayforge.R
import com.dayforge.data.api.AccountManagementScope
import com.dayforge.data.local.TokenManager
import com.dayforge.data.api.AdminApi
import com.dayforge.data.api.dto.AdminPasswordReset
import com.dayforge.data.api.dto.AdminUserResponse
import com.dayforge.data.api.dto.AdminUserCreate
import com.dayforge.data.api.dto.ApiTokenListResponse
import com.dayforge.data.api.dto.UserStatusUpdate
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import javax.inject.Inject

@HiltViewModel
class AdminViewModel @Inject internal constructor(
    private val adminApi: AdminApi, tokens: TokenManager,
    @param:ApplicationContext private val context: Context
) : ViewModel() {

    private val _users = MutableStateFlow<List<AdminUserResponse>>(emptyList())
    val users: StateFlow<List<AdminUserResponse>> = _users.asStateFlow()

    private val _isLoading = MutableStateFlow(false)
    val isLoading: StateFlow<Boolean> = _isLoading.asStateFlow()

    private val _errorMessage = MutableStateFlow<String?>(null)
    val errorMessage: StateFlow<String?> = _errorMessage.asStateFlow()

    private val _resetPasswordDialog = MutableStateFlow<AdminUserResponse?>(null)
    val resetPasswordDialog: StateFlow<AdminUserResponse?> = _resetPasswordDialog.asStateFlow()

    private val _resetPasswordInput = MutableStateFlow("")
    val resetPasswordInput: StateFlow<String> = _resetPasswordInput.asStateFlow()

    // Token management state
    private val _selectedUser = MutableStateFlow<AdminUserResponse?>(null)
    val selectedUser: StateFlow<AdminUserResponse?> = _selectedUser.asStateFlow()

    private val _userTokens = MutableStateFlow<List<ApiTokenListResponse>>(emptyList())
    val userTokens: StateFlow<List<ApiTokenListResponse>> = _userTokens.asStateFlow()

    private val _tokensLoading = MutableStateFlow(false)
    val tokensLoading: StateFlow<Boolean> = _tokensLoading.asStateFlow()


    private val _tokenListAvailable = MutableStateFlow(false)
    val tokenListAvailable = _tokenListAvailable.asStateFlow()
    private val scope = AccountManagementScope(tokens) {
        _users.value = emptyList()
        _resetPasswordDialog.value = null
        _resetPasswordInput.value = ""
        _selectedUser.value = null
        _userTokens.value = emptyList()
        _tokenListAvailable.value = false
    }
    private val _event = MutableSharedFlow<AdminEvent>(extraBufferCapacity = 1)
    val event: SharedFlow<AdminEvent> = _event.asSharedFlow()

    init {
        loadUsers()
    }

    fun loadUsers() {
        userOperation { refreshUsers() }
    }

    private suspend fun refreshUsers() {
        val result = scope.call(adminApi::listUsers)
        val identities = result.mapTo(mutableSetOf()) { it.publicId }
        check(identities.size == result.size) { "INVALID_PUBLIC_USER_ID" }
        scope.publish {
            _users.value = result
            if (_selectedUser.value?.publicId !in identities) {
                _selectedUser.value = null
                _userTokens.value = emptyList()
                _tokenListAvailable.value = false
            }
            if (_resetPasswordDialog.value?.publicId !in identities) {
                _resetPasswordDialog.value = null
                _resetPasswordInput.value = ""
            }
        }
    }

    private fun present(user: AdminUserResponse) = _users.value.any { it.publicId == user.publicId }

    fun clearError() {
        _errorMessage.value = null
    }

    fun createUser(username: String, password: String, isAdmin: Boolean) {
        val normalizedUsername = username.trim()
        if (!Regex("^[a-zA-Z0-9_]{3,32}$").matches(normalizedUsername)) {
            _errorMessage.value = context.getString(R.string.admin_error_invalid_username)
            return
        }
        if (password.length < 8) {
            _errorMessage.value = context.getString(R.string.admin_error_password_min_length)
            return
        }
        userOperation {
            val created = scope.call { adminApi.createUser(it, AdminUserCreate(normalizedUsername, password, isAdmin)) }
            check(created.username == normalizedUsername) { "ADMIN_TARGET_CHANGED" }
            scope.publish { _event.tryEmit(AdminEvent.UserCreated(normalizedUsername)) }
            refreshUsers()
        }
    }

    fun toggleUserStatus(user: AdminUserResponse) {
        userOperation {
            val updated = scope.call { access ->
                check(_users.value.any { it.publicId == user.publicId && it.isActive == user.isActive }) { "ADMIN_TARGET_CHANGED" }
                adminApi.updateUserStatus(access, user.publicId, UserStatusUpdate(!user.isActive))
            }
            check(updated.publicId == user.publicId && updated.isActive != user.isActive) { "ADMIN_TARGET_CHANGED" }
            refreshUsers()
        }
    }

    fun showResetPasswordDialog(user: AdminUserResponse) {
        if (_isLoading.value || !present(user)) return
        _resetPasswordDialog.value = user
        _resetPasswordInput.value = ""
    }

    fun dismissResetPasswordDialog() {
        if (_isLoading.value) return
        _resetPasswordDialog.value = null
        _resetPasswordInput.value = ""
    }

    fun onResetPasswordInputChange(password: String) {
        if (_isLoading.value) return
        _resetPasswordInput.value = password
    }

    fun confirmResetPassword() {
        val user = _resetPasswordDialog.value ?: return
        val newPassword = _resetPasswordInput.value

        if (newPassword.length < 8) {
            _errorMessage.value = context.getString(R.string.admin_error_password_min_length)
            return
        }

        userOperation {
            scope.call {
                check(present(user) && _resetPasswordDialog.value?.publicId == user.publicId) { "ADMIN_TARGET_CHANGED" }
                adminApi.resetPassword(it, user.publicId, AdminPasswordReset(newPassword))
            }
            scope.publish {
                _resetPasswordDialog.value = null
                _resetPasswordInput.value = ""
                _event.tryEmit(AdminEvent.PasswordResetSuccess(user.username))
            }
        }
    }

    // Token management

    fun selectUser(user: AdminUserResponse) {
        if (_isLoading.value || _tokensLoading.value || !present(user)) return
        if (_selectedUser.value?.publicId == user.publicId) {
            _selectedUser.value = null
            _userTokens.value = emptyList()
        } else {
            _selectedUser.value = user
            loadUserTokens(user.publicId)
        }
    }

    fun dismissSelectedUser() {
        if (_tokensLoading.value) return
        _selectedUser.value = null
        _userTokens.value = emptyList()
    }

    fun loadUserTokens(userUuid: String) {
        if (_selectedUser.value?.publicId != userUuid) return
        tokenOperation { refreshGrants(userUuid) }
    }

    private suspend fun refreshGrants(userUuid: String) {
        _tokenListAvailable.value = false
        _userTokens.value = emptyList()
        val rows = scope.call { adminApi.listUserTokens(it, userUuid) }
        scope.publish {
            if (_selectedUser.value?.publicId == userUuid) {
                _userTokens.value = rows
                _tokenListAvailable.value = true
            }
        }
    }

    fun deleteUserToken(userUuid: String, tokenId: Int, revocationId: String) {
        fun selected() = _selectedUser.value?.publicId == userUuid && _tokenListAvailable.value &&
            _userTokens.value.any { it.id == tokenId && it.revocation_id == revocationId }
        if (!selected()) return
        tokenOperation {
            try {
                scope.call { access ->
                    check(selected()) { "ADMIN_TARGET_CHANGED" }
                    adminApi.deleteUserToken(access, userUuid, tokenId, revocationId)
                }
                scope.publish {
                    if (selected()) _userTokens.value = _userTokens.value.filter { it.revocation_id != revocationId }
                }
            } catch (error: Exception) {
                if (error is kotlinx.coroutines.CancellationException) throw error
                if (_selectedUser.value?.publicId == userUuid) {
                    try { refreshGrants(userUuid) } catch (retry: Exception) {
                        if (retry is kotlinx.coroutines.CancellationException) throw retry
                        _tokenListAvailable.value = false
                        _userTokens.value = emptyList()
                    }
                    _errorMessage.value = context.getString(R.string.token_revoke_unknown)
                }
            }
        }
    }

    private fun userOperation(action: suspend () -> Unit) = operation(_isLoading, action)
    private fun tokenOperation(action: suspend () -> Unit) = operation(_tokensLoading, action)

    private fun operation(busy: MutableStateFlow<Boolean>, action: suspend () -> Unit) {
        if (busy.value) return
        busy.value = true // Admission and feedback precede coroutine dispatch.
        _errorMessage.value = null
        viewModelScope.launch {
            try { action() }
            catch (error: Exception) {
                if (error is kotlinx.coroutines.CancellationException) throw error
                _errorMessage.value = parseError(error)
            } finally { busy.value = false }
        }
    }

    private fun parseError(e: Exception): String {
        return when {
            e.message?.contains("403") == true -> context.getString(R.string.admin_error_forbidden)
            e.message?.contains("404") == true -> context.getString(R.string.admin_error_user_not_found)
            e.message?.contains("409") == true -> context.getString(R.string.admin_error_username_exists)
            e.message?.contains("network", ignoreCase = true) == true -> context.getString(R.string.login_error_network)
            else -> context.getString(R.string.admin_error_unknown, e.message ?: "")
        }
    }

    sealed class AdminEvent {
        data class PasswordResetSuccess(val username: String) : AdminEvent()
        data class UserCreated(val username: String) : AdminEvent()
    }
}
