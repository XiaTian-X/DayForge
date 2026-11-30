package com.dayforge.ui.screens.login

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.dayforge.R
import com.dayforge.data.api.AuthApi
import com.dayforge.data.api.EndpointResolver
import com.dayforge.data.api.dto.LoginRequest
import com.dayforge.data.api.dto.TokenResponse
import com.dayforge.data.local.PreferencesManager
import com.dayforge.data.local.AuthenticationSession
import com.dayforge.data.local.PersonalDataDisplayMemory
import com.dayforge.data.local.TokenManager
import com.dayforge.data.repository.HabitRepository
import com.dayforge.domain.service.AccountSessionCoordinator
import com.dayforge.domain.service.AccountLocalStateCleaner
import com.dayforge.domain.service.SyncManager
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import java.net.URI
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import javax.inject.Inject

/** Handles login to an administrator-managed DayForge server account. */
@HiltViewModel
class LoginViewModel private constructor(
    private val authApi: AuthApi,
    private val endpointResolver: EndpointResolver,
    private val tokenManager: TokenManager,
    private val syncManager: SyncManager,
    private val fixedHabitRepository: HabitRepository?,
    private val preferencesManager: PreferencesManager,
    private val accountSessionCoordinator: AccountSessionCoordinator,
    @param:ApplicationContext private val context: Context,
    private val databaseHost: com.dayforge.data.local.DatabaseRuntimeHost?
) : ViewModel() {
    constructor(authApi: AuthApi, endpointResolver: EndpointResolver, tokenManager: TokenManager,
        syncManager: SyncManager, habitRepository: HabitRepository, preferencesManager: PreferencesManager,
        accountSessionCoordinator: AccountSessionCoordinator, context: Context) :
        this(authApi, endpointResolver, tokenManager, syncManager, habitRepository, preferencesManager,
            accountSessionCoordinator, context, null)
    @Inject internal constructor(authApi: AuthApi, endpointResolver: EndpointResolver, tokenManager: TokenManager,
        syncManager: SyncManager, preferencesManager: PreferencesManager, accountSessionCoordinator: AccountSessionCoordinator,
        @ApplicationContext context: Context, databaseHost: com.dayforge.data.local.DatabaseRuntimeHost) :
        this(authApi, endpointResolver, tokenManager, syncManager, null, preferencesManager,
            accountSessionCoordinator, context, databaseHost)
    private val habitRepository get() = fixedHabitRepository ?: requireNotNull(databaseHost).boundGraph().habitRepository
    private suspend fun <T> withControlGraph(block: suspend () -> T): T = if (databaseHost == null) block()
        else databaseHost.withGraph(com.dayforge.data.local.DatabaseRuntimeHost.Work.CONTROL) { block() }

    private val _username = MutableStateFlow("")
    val username: StateFlow<String> = _username.asStateFlow()
    private val _password = MutableStateFlow("")
    val password: StateFlow<String> = _password.asStateFlow()
    private val _isLoading = MutableStateFlow(false)
    val isLoading: StateFlow<Boolean> = _isLoading.asStateFlow()
    private val _errorMessage = MutableStateFlow<String?>(null)
    val errorMessage: StateFlow<String?> = _errorMessage.asStateFlow()
    private val _showSyncPrompt = MutableStateFlow(false)
    val showSyncPrompt: StateFlow<Boolean> = _showSyncPrompt.asStateFlow()
    private val _syncErrorMessage = MutableStateFlow<String?>(null)
    val syncErrorMessage: StateFlow<String?> = _syncErrorMessage.asStateFlow()
    private val _localDataPrompt = MutableStateFlow<LocalDataPrompt?>(null)
    val localDataPrompt: StateFlow<LocalDataPrompt?> = _localDataPrompt.asStateFlow()

    private data class PendingLogin(val response: TokenResponse, val source: PersonalDataDisplayMemory.Stamp)
    private var pendingLoginResponse: PendingLogin? = null

    private val _serverUrl = MutableStateFlow("")
    val serverUrl: StateFlow<String> = _serverUrl.asStateFlow()
    private val _serverProtocol = MutableStateFlow("https")
    val serverProtocol: StateFlow<String> = _serverProtocol.asStateFlow()
    private val _serverHostPort = MutableStateFlow("")
    val serverHostPort: StateFlow<String> = _serverHostPort.asStateFlow()
    private val _remoteServerHostPort = MutableStateFlow("")
    val remoteServerHostPort: StateFlow<String> = _remoteServerHostPort.asStateFlow()
    private val _showServerSettings = MutableStateFlow(false)
    val showServerSettings: StateFlow<Boolean> = _showServerSettings.asStateFlow()

    private sealed interface Transition {
        data object Activating : Transition
        data class Syncing(val session: AuthenticationSession) : Transition
        data class Saved(val session: AuthenticationSession, val stamp: PersonalDataDisplayMemory.Stamp,
            val readyToNavigate: Boolean) : Transition
    }
    private val transition = MutableStateFlow<Transition?>(null)
    private fun Transition?.isBusy() = this == Transition.Activating || this is Transition.Syncing
    internal val isActivationBusy: Boolean get() = transition.value.isBusy()
    internal val activationBusy: Flow<Boolean> = transition.map { it.isBusy() }.distinctUntilChanged()
    internal val retainsLoginTransition: Boolean get() = transition.value != null

    internal fun canResumeLoginTransition(): Boolean = when (val current = transition.value) {
        Transition.Activating -> true
        is Transition.Syncing -> true // No private fields are rendered while this session-bound operation finishes.
        is Transition.Saved -> tokenManager.isCurrentPersonalDisplayStamp(current.stamp)
        null -> false
    }

    internal fun canDeliverLoginSuccess(): Boolean {
        val current = transition.value as? Transition.Saved ?: return false
        return current.readyToNavigate && tokenManager.isCurrentPersonalDisplayStamp(current.stamp)
    }

    val loginEvent: Flow<LoginEvent> = transition.mapNotNull { state ->
        if (state is Transition.Saved && state.readyToNavigate && tokenManager.isCurrentPersonalDisplayStamp(state.stamp))
            LoginEvent.Success else null
    }

    internal fun acknowledgeLoginSuccess() {
        val current = transition.value as? Transition.Saved ?: return
        if (current.readyToNavigate) transition.compareAndSet(current, null)
    }

    init {
        viewModelScope.launch {
            preferencesManager.serverUrl.collect { savedUrl ->
                _serverUrl.value = savedUrl.orEmpty()
                if (savedUrl.isNullOrBlank()) {
                    _serverProtocol.value = "https"
                    _serverHostPort.value = ""
                } else {
                    parseStoredUrl(savedUrl)
                }
            }
        }
        viewModelScope.launch {
            preferencesManager.remoteServerUrl.collect { savedUrl ->
                _remoteServerHostPort.value = savedUrl?.let { url ->
                    runCatching { URI(url) }.getOrNull()?.let { uri ->
                        if (uri.port > 0) "${uri.host}:${uri.port}" else uri.host.orEmpty()
                    }
                }.orEmpty()
            }
        }
    }

    private fun parseStoredUrl(url: String) {
        runCatching { URI(url) }.onSuccess { uri ->
            _serverProtocol.value = uri.scheme ?: "https"
            val host = uri.host.orEmpty()
            _serverHostPort.value = if (uri.port > 0) "$host:${uri.port}" else host
        }.onFailure {
            _serverProtocol.value = "https"
            _serverHostPort.value = ""
        }
    }

    fun onUsernameChange(value: String) {
        if (canResumeLoginTransition()) return
        _username.value = value
        _errorMessage.value = null
    }

    fun onPasswordChange(value: String) {
        if (canResumeLoginTransition()) return
        _password.value = value
        _errorMessage.value = null
    }

    fun onLoginClick() {
        if (_isLoading.value) return
        if (canResumeLoginTransition()) return
        val source = tokenManager.capturePersonalDisplayStamp() ?: return
        transition.value = null
        _showSyncPrompt.value = false
        _localDataPrompt.value = null
        pendingLoginResponse = null
        val username = _username.value.trim()
        val password = _password.value
        if (username.isEmpty()) {
            _errorMessage.value = context.getString(R.string.login_error_enter_username)
            return
        }
        if (password.isEmpty()) {
            _errorMessage.value = context.getString(R.string.login_error_enter_password)
            return
        }

        _isLoading.value = true
        viewModelScope.launch {
            _errorMessage.value = null
            try {
                persistServerSelection()
                endpointResolver.resolve()
                val health = authApi.health()
                check(health.status == "ok") { "Server is not ready" }
                val response = authApi.login(LoginRequest(username, password))

                withControlGraph { accountSessionCoordinator.exclusive {
                    check(tokenManager.isCurrentPersonalDisplayStamp(source)) { "Login session expired" }
                    val localDataOwner = tokenManager.syncAccountId.first()
                    val accountChanged = localDataOwner != response.userId
                    if (accountChanged && syncManager.hasLocalData()) {
                        pendingLoginResponse = PendingLogin(response, source)
                        _localDataPrompt.value = LocalDataPrompt(
                            accountName = response.username,
                            canMerge = localDataOwner == null
                        )
                    } else {
                        activate(response, clearLocal = accountChanged)
                    }
                }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (e: Exception) {
                _errorMessage.value = parseLoginError(e)
            } finally {
                _isLoading.value = false
            }
        }
    }

    fun onSyncConfirm() = finishLogin(sync = true)

    fun onSyncSkip() = finishLogin(sync = false)

    private fun finishLogin(sync: Boolean) {
        val saved = transition.value as? Transition.Saved ?: return
        if (_isLoading.value || saved.readyToNavigate || !_showSyncPrompt.value) return
        _isLoading.value = true
        viewModelScope.launch {
            _showSyncPrompt.value = false
            _syncErrorMessage.value = null
            try {
                val valid = accountSessionCoordinator.exclusive {
                    tokenManager.authenticationSnapshot()?.session == saved.session &&
                        tokenManager.publishPersonalDisplayStamp(saved.stamp) {
                            if (sync) transition.value = Transition.Syncing(saved.session)
                            true
                        }
                }
                if (!valid) {
                    transition.value = null
                    return@launch
                }
                val result = if (sync) syncManager.syncForAuthentication(saved.session) else Result.success(Unit)
                accountSessionCoordinator.exclusive {
                    // Initial registration can change the device's display stamp during this same login.
                    // Rebind the result only to its original, freshly authenticated session.
                    val stamp = if (sync) tokenManager.capturePersonalDisplayStamp() else saved.stamp
                    val currentSession = tokenManager.authenticationSnapshot()?.session
                    val error = result.exceptionOrNull()?.let {
                        context.getString(R.string.login_sync_failed, it.message?.takeIf(String::isNotBlank)
                            ?: context.getString(R.string.common_error))
                    }
                    if (stamp == null || currentSession != saved.session ||
                        !tokenManager.publishPersonalDisplayStamp(stamp) {
                            _syncErrorMessage.value = error
                            _showSyncPrompt.value = result.isFailure
                            transition.value = Transition.Saved(saved.session, stamp, result.isSuccess)
                            true
                        }) transition.value = null
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                transition.value = null
                _errorMessage.value = context.getString(R.string.common_error)
            } finally {
                _isLoading.value = false
            }
        }
    }

    /** Assign legacy, previously unowned local changes to the newly authenticated account. */
    fun onMergeLocalData() {
        val prompt = _localDataPrompt.value
        if (prompt?.canMerge != true) return
        continuePendingLogin(discardLocalData = false)
    }

    /** Explicitly discard pending local changes before activating the new account. */
    fun onDiscardLocalData() {
        if (_localDataPrompt.value == null) return
        continuePendingLogin(discardLocalData = true)
    }

    /** Keep the current local account and its data; the new credentials are not stored. */
    fun onCancelLocalDataDecision() {
        if (_isLoading.value) return
        pendingLoginResponse = null
        _localDataPrompt.value = null
    }

    private fun continuePendingLogin(discardLocalData: Boolean) {
        if (_isLoading.value) return
        _isLoading.value = true
        viewModelScope.launch {
            _errorMessage.value = null
            try {
                withControlGraph { accountSessionCoordinator.exclusive {
                    val pending = checkNotNull(pendingLoginResponse) {
                        "Login session expired"
                    }
                    check(tokenManager.isCurrentPersonalDisplayStamp(pending.source)) { "Login session expired" }
                    if (!discardLocalData) {
                        check(tokenManager.syncAccountId.first() == null) {
                            "Local data is already assigned to another account"
                        }
                    }
                    activate(pending.response, clearLocal = discardLocalData)
                    pendingLoginResponse = null
                    _localDataPrompt.value = null
                }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (e: Exception) {
                _errorMessage.value = parseLoginError(e)
            } finally {
                _isLoading.value = false
            }
        }
    }

    /** Only called within the control graph and account lock, after any required user consent. */
    private suspend fun activate(response: TokenResponse, clearLocal: Boolean) {
        transition.value = Transition.Activating
        try {
            if (clearLocal) clearLocalAccountData()
            saveCredentials(response)
            _password.value = ""
            _username.value = ""
            pendingLoginResponse = null
            _localDataPrompt.value = null
            val stamp = checkNotNull(tokenManager.capturePersonalDisplayStamp())
            val session = checkNotNull(tokenManager.authenticationSnapshot()).session
            check(session.userId == response.userId && tokenManager.publishPersonalDisplayStamp(stamp) {
                _syncErrorMessage.value = null
                _showSyncPrompt.value = true
                transition.value = Transition.Saved(session, stamp, false)
                true
            }) { "Login session expired" }
        } finally {
            transition.compareAndSet(Transition.Activating, null)
        }
    }

    private suspend fun clearLocalAccountData() {
        if (databaseHost == null) clearLocalAccountDataInGraph()
        else databaseHost.withLocalDataReset { clearLocalAccountDataInGraph() }
    }
    private suspend fun clearLocalAccountDataInGraph() {
        // Invalidate any previous session before its cache is removed. If a later
        // persistence step fails, the app stays safely logged out instead of exposing
        // an empty cache under stale credentials.
        tokenManager.clearAuthenticationTokens()
        AccountLocalStateCleaner.clear(context) {
            habitRepository.clearAllData(context)
            preferencesManager.clearAccountScopedPreferences()
        }
        preferencesManager.clearLastSyncTimestamp()
        tokenManager.clearSyncState()
        syncManager.resetProgress()
    }

    private suspend fun saveCredentials(response: TokenResponse) {
        // Activate only after cache cleanup/consent. Bind the owner atomically with
        // credentials: skipping initial sync must not leave new offline data unowned.
        tokenManager.saveLoginSession(
            accessToken = response.accessToken,
            refreshToken = response.refreshToken,
            email = response.username,
            userId = response.userId,
            isAdmin = response.isAdmin
        )
    }

    private fun parseLoginError(error: Exception): String = when {
        error.message?.contains("401") == true -> context.getString(R.string.login_error_wrong_credentials)
        error.message?.contains("403") == true -> context.getString(R.string.login_error_wrong_credentials)
        error.message?.contains("address", ignoreCase = true) == true -> context.getString(R.string.server_error_invalid_address)
        error.message?.contains("network", ignoreCase = true) == true -> context.getString(R.string.login_error_network)
        else -> error.message ?: context.getString(R.string.common_error)
    }

    fun toggleServerSettings() {
        _showServerSettings.value = !_showServerSettings.value
    }

    fun onServerProtocolChange(protocol: String) {
        _serverProtocol.value = protocol
        _errorMessage.value = null
    }

    fun onServerHostPortChange(hostPort: String) {
        _serverHostPort.value = hostPort
        _errorMessage.value = null
    }

    fun onRemoteServerHostPortChange(hostPort: String) {
        _remoteServerHostPort.value = hostPort
        _errorMessage.value = null
    }

    fun saveServerUrl() {
        if (_isLoading.value) return
        _isLoading.value = true
        viewModelScope.launch {
            try { persistServerSelection() }
            catch (error: Exception) {
                if (error is kotlinx.coroutines.CancellationException) throw error
                _errorMessage.value = context.getString(R.string.server_error_invalid_address)
            } finally { _isLoading.value = false }
        }
    }

    private suspend fun persistServerSelection() {
        val hostPort = _serverHostPort.value.trim()
        if (hostPort.isEmpty()) {
            preferencesManager.setServerUrl(null)
            _serverUrl.value = ""
        } else {
            val url = validatedServerUrl(_serverProtocol.value, hostPort)
            preferencesManager.setServerUrl(url)
            _serverUrl.value = url
        }

        val remoteHostPort = _remoteServerHostPort.value.trim()
        val remoteUrl = if (remoteHostPort.isEmpty()) null
        else validatedServerUrl("https", remoteHostPort)
        preferencesManager.setRemoteServerUrl(remoteUrl)
    }

    private fun validatedServerUrl(protocol: String, hostPort: String): String {
        require(Regex("^[a-zA-Z0-9.-]+(:[0-9]{1,5})?$").matches(hostPort)) {
            "Invalid server address"
        }
        val url = "$protocol://$hostPort"
        val uri = URI(url)
        require(uri.host != null && uri.path.isNullOrEmpty() && uri.userInfo == null) {
            "Invalid server address"
        }
        if (uri.port > 65535) throw IllegalArgumentException("Invalid server address")
        return url
    }

    fun resetServerUrl() {
        if (_isLoading.value) return
        _isLoading.value = true
        viewModelScope.launch {
            try {
                preferencesManager.setServerUrl(null)
                preferencesManager.setRemoteServerUrl(null)
                _serverUrl.value = ""
                _serverProtocol.value = "https"
                _serverHostPort.value = ""
                _remoteServerHostPort.value = ""
            } catch (error: Exception) {
                if (error is kotlinx.coroutines.CancellationException) throw error
                _errorMessage.value = context.getString(R.string.server_error_invalid_address)
            } finally { _isLoading.value = false }
        }
    }

    sealed class LoginEvent {
        data object Success : LoginEvent()
    }

    data class LocalDataPrompt(
        val accountName: String,
        val canMerge: Boolean
    )
}
