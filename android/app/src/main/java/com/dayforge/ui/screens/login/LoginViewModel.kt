package com.dayforge.ui.screens.login

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.dayforge.R
import com.dayforge.data.api.TrustedServer
import com.dayforge.data.api.VerifiedLogin
import com.dayforge.data.api.EndpointResolver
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
    private val endpointResolver: EndpointResolver,
    private val tokenManager: TokenManager,
    private val syncManager: SyncManager,
    private val fixedHabitRepository: HabitRepository?,
    private val preferencesManager: PreferencesManager,
    private val accountSessionCoordinator: AccountSessionCoordinator,
    @param:ApplicationContext private val context: Context,
    private val databaseHost: com.dayforge.data.local.DatabaseRuntimeHost?
) : ViewModel() {
    constructor(endpointResolver: EndpointResolver, tokenManager: TokenManager,
        syncManager: SyncManager, habitRepository: HabitRepository, preferencesManager: PreferencesManager,
        accountSessionCoordinator: AccountSessionCoordinator, context: Context) :
        this(endpointResolver, tokenManager, syncManager, habitRepository, preferencesManager,
            accountSessionCoordinator, context, null)
    @Inject internal constructor(endpointResolver: EndpointResolver, tokenManager: TokenManager,
        syncManager: SyncManager, preferencesManager: PreferencesManager, accountSessionCoordinator: AccountSessionCoordinator,
        @ApplicationContext context: Context, databaseHost: com.dayforge.data.local.DatabaseRuntimeHost) :
        this(endpointResolver, tokenManager, syncManager, null, preferencesManager,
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
    private val _syncErrorMessage = MutableStateFlow<String?>(null)
    val syncErrorMessage: StateFlow<String?> = _syncErrorMessage.asStateFlow()
    private val _localDataPrompt = MutableStateFlow<LocalDataPrompt?>(null)
    val localDataPrompt: StateFlow<LocalDataPrompt?> = _localDataPrompt.asStateFlow()

    private data class PendingLogin(val login: VerifiedLogin, val source: PersonalDataDisplayMemory.Stamp,
        val priorSettings: TrustedServer?, val discard: Boolean = false)
    private var pendingLoginResponse: PendingLogin? = null

    private val _serverUrl = MutableStateFlow("")
    val serverUrl: StateFlow<String> = _serverUrl.asStateFlow()
    private val _expectedServer = MutableStateFlow("")
    val expectedServer: StateFlow<String> = _expectedServer.asStateFlow()
    private val _serverHostPort = MutableStateFlow("")
    val serverHostPort: StateFlow<String> = _serverHostPort.asStateFlow()
    private val _remoteServerHostPort = MutableStateFlow("")
    val remoteServerHostPort: StateFlow<String> = _remoteServerHostPort.asStateFlow()
    private val _showServerSettings = MutableStateFlow(false)
    val showServerSettings: StateFlow<Boolean> = _showServerSettings.asStateFlow()

    private data class Registration(val server: String, val epoch: String, val installation: String, val origin: String)

    internal enum class SyncPrompt { REQUIRED_FIRST_SYNC, OPTIONAL_SYNC }

    private sealed interface Transition {
        data class AwaitingRegistration(val pending: PendingLogin) : Transition
        data object Activating : Transition
        data class Syncing(val session: AuthenticationSession) : Transition
        data class Saved(val session: AuthenticationSession, val stamp: PersonalDataDisplayMemory.Stamp,
            val readyToNavigate: Boolean, val registration: Registration? = null, val prompt: SyncPrompt? = null) : Transition
    }
    private val transition = MutableStateFlow<Transition?>(null)
    internal val syncPrompt = transition.map { (it as? Transition.Saved)?.prompt }.distinctUntilChanged()
    private fun Transition?.isBusy() = this == Transition.Activating || this is Transition.Syncing
    internal val isActivationBusy: Boolean get() = transition.value.isBusy()
    internal val activationBusy: Flow<Boolean> = transition.map { it.isBusy() }.distinctUntilChanged()
    internal val retainsLoginTransition: Boolean get() = transition.value != null

    internal fun canResumeLoginTransition(): Boolean = when (val current = transition.value) {
        Transition.Activating -> true
        is Transition.AwaitingRegistration -> tokenManager.isCurrentPersonalDisplayStamp(current.pending.source)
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

    internal val registrationOrigin = transition.map { state ->
        when (state) {
            is Transition.AwaitingRegistration -> state.pending.login.endpoint.route.origin.toString()
            is Transition.Saved -> state.registration?.origin?.takeUnless { state.readyToNavigate }
            else -> null
        }
    }.distinctUntilChanged()

    internal fun acknowledgeLoginSuccess() {
        val current = transition.value as? Transition.Saved ?: return
        if (current.readyToNavigate) transition.compareAndSet(current, null)
    }

    init {
        val openingStamp = tokenManager.capturePersonalDisplayStamp()
        viewModelScope.launch {
            val saved = try {
                preferencesManager.trustedServer.first()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                _errorMessage.value = parseLoginError(error)
                null
            }
            saved?.let { settings ->
                _expectedServer.value = settings.serverId
                fun host(url: okhttp3.HttpUrl?): String = url?.let { URI(it.toString()).rawAuthority }.orEmpty()
                _serverHostPort.value = host(settings.local)
                _remoteServerHostPort.value = host(settings.remote)
                if (openingStamp != null) {
                    try {
                        resumeIncompleteBootstrap(settings, openingStamp)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        _errorMessage.value = parseLoginError(error)
                    }
                }
            } ?: run { _showServerSettings.value = true }
        }
    }

    /** An acknowledged registration may survive process death before the first Room commit. */
    private suspend fun resumeIncompleteBootstrap(settings: TrustedServer, stamp: PersonalDataDisplayMemory.Stamp) {
        val actor = tokenManager.authenticationSnapshot()?.session ?: return
        val pending = tokenManager.pendingRegistration(actor.userId)
        if (pending != null && tokenManager.syncDeviceId.first() == null) {
            check(pending.serverInstanceId == settings.serverId && listOfNotNull(settings.local, settings.remote)
                .any { it.toString() == pending.origin } && pending.installationId == tokenManager.registeredInstallationId()) {
                "FORMAL_SERVER_CONFIGURATION_CHANGED"
            }
            accountSessionCoordinator.exclusive {
                if (!_isLoading.value && transition.value == null && tokenManager.authenticationSnapshot()?.session == actor)
                    tokenManager.publishPersonalDisplayStamp(stamp) {
                        transition.value = Transition.Saved(actor, stamp, false,
                            Registration(pending.serverInstanceId, pending.syncEpoch, pending.installationId, pending.origin))
                        true
                    }
            }
            return
        }
        val access = tokenManager.localSyncAccess() ?: return
        if (access.deviceId == null || access.session.serverInstanceId != settings.serverId ||
            !tokenManager.isCurrentPersonalDisplayStamp(stamp)) return
        val expected = access.session.authentication
        if (syncManager.firstReleaseReplicaReady(expected)) return
        accountSessionCoordinator.exclusive {
            if (!_isLoading.value && transition.value == null && tokenManager.authenticationSnapshot()?.session == expected)
                tokenManager.publishPersonalDisplayStamp(stamp) {
                    _syncErrorMessage.value = null
                    transition.value = Transition.Saved(expected, stamp, false, prompt = SyncPrompt.REQUIRED_FIRST_SYNC)
                    true
                }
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
                val settings = draftSettings()
                val previous = preferencesManager.trustedServer.first()
                if (previous != null) check(previous.serverId == settings.serverId) { "SERVER_IDENTITY_MISMATCH" }
                val login = endpointResolver.loginAtVerifiedOrigin(settings, username, password)
                _password.value = ""
                withControlGraph { accountSessionCoordinator.exclusive {
                    check(tokenManager.isCurrentPersonalDisplayStamp(source)) { "Login session expired" }
                    check(preferencesManager.trustedServer.first() == previous) { "FORMAL_SERVER_CONFIGURATION_CHANGED" }
                    val owner = tokenManager.syncAccountId.first()
                    val device = tokenManager.syncDeviceId.first()
                    val knownServer = tokenManager.serverInstanceId.first()
                    val knownEpoch = tokenManager.syncEpoch.first()
                    if (previous == null) {
                        check(owner == null && tokenManager.userId.first() == null && device == null &&
                            knownEpoch == null && knownServer == null) { "FORMAL_LOCAL_DATA_REQUIRES_ISOLATION" }
                        syncManager.requireEmptyFirstReleaseReplicaWhileAccountLocked()
                    }
                    if (knownServer != null) check(knownServer == settings.serverId) { "SERVER_IDENTITY_MISMATCH" }
                    if (knownEpoch != null) check(knownEpoch == login.endpoint.identity.syncEpoch) { "SYNC_EPOCH_MISMATCH" }
                    tokenManager.pendingRegistration(login.response.userId)?.let { witness ->
                        check(witness.serverInstanceId == settings.serverId && witness.syncEpoch == login.endpoint.identity.syncEpoch &&
                            witness.origin == login.endpoint.route.origin.toString() &&
                            witness.installationId == tokenManager.registeredInstallationId()) { "FORMAL_SERVER_CONFIGURATION_CHANGED" }
                    }
                    val pending = PendingLogin(login, source, previous)
                    if (owner != null && owner != login.response.userId) {
                        pendingLoginResponse = pending
                        _localDataPrompt.value = LocalDataPrompt(accountName = login.response.username)
                    } else if (device == null) {
                        if (previous != null) syncManager.requireEmptyFirstReleaseReplicaWhileAccountLocked()
                        transition.value = Transition.AwaitingRegistration(pending)
                    } else {
                        check(previous != null && owner == login.response.userId && knownServer == settings.serverId &&
                            knownEpoch == login.endpoint.identity.syncEpoch) { "FORMAL_LOCAL_DATA_REQUIRES_ISOLATION" }
                        activate(pending, null)
                    }
                } }
                val saved = transition.value as? Transition.Saved
                if (saved != null) presentExistingSyncChoice(saved)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (e: Exception) {
                _errorMessage.value = parseLoginError(e)
            } finally {
                _isLoading.value = false
            }
        }
    }

    /** The readiness check owns its own Room snapshot and non-reentrant account lock. */
    private suspend fun presentExistingSyncChoice(saved: Transition.Saved) {
        val ready = try {
            syncManager.firstReleaseReplicaReady(saved.session)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            transition.compareAndSet(saved, null)
            throw error
        }
        accountSessionCoordinator.exclusive {
            if (tokenManager.authenticationSnapshot()?.session != saved.session ||
                !tokenManager.publishPersonalDisplayStamp(saved.stamp) {
                    transition.compareAndSet(saved, saved.copy(prompt = if (ready) SyncPrompt.OPTIONAL_SYNC else SyncPrompt.REQUIRED_FIRST_SYNC))
                }) transition.compareAndSet(saved, null)
        }
    }

    fun onSyncConfirm() {
        val waiting = transition.value as? Transition.AwaitingRegistration
        if (waiting == null) { finishLogin(sync = true); return }
        if (_isLoading.value) return
        _isLoading.value = true
        viewModelScope.launch {
            try {
                endpointResolver.revalidateLoginOrigin(waiting.pending.login)
                withControlGraph { accountSessionCoordinator.exclusive {
                    val pending = waiting.pending
                    check(transition.value === waiting && tokenManager.isCurrentPersonalDisplayStamp(pending.source))
                    val identity = pending.login.endpoint.identity
                    val authority = Registration(identity.serverInstanceId, identity.syncEpoch, tokenManager.getOrCreateInstallationId(),
                        pending.login.endpoint.route.origin.toString())
                    activate(pending, authority)
                } }
                deliver(checkNotNull(transition.value as? Transition.Saved), sync = true)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                transition.value = null
                _errorMessage.value = parseLoginError(error)
            } finally {
                _isLoading.value = false
            }
        }
    }

    fun onSyncSkip() {
        if (_isLoading.value) return
        when (val state = transition.value) {
            is Transition.AwaitingRegistration -> transition.compareAndSet(state, null)
            is Transition.Saved -> {
                if (state.prompt == SyncPrompt.OPTIONAL_SYNC) {
                    finishLogin(sync = false)
                } else if (state.registration != null || state.prompt == SyncPrompt.REQUIRED_FIRST_SYNC) {
                    if (transition.compareAndSet(state, null)) _syncErrorMessage.value = null
                }
            }
            else -> Unit
        }
    }

    private fun finishLogin(sync: Boolean) {
        val saved = transition.value as? Transition.Saved ?: return
        if (_isLoading.value || saved.readyToNavigate || saved.registration == null && saved.prompt == null) return
        _isLoading.value = true
        viewModelScope.launch {
            try {
                deliver(saved, sync)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                transition.value = null
                _errorMessage.value = parseLoginError(error)
            } finally {
                _isLoading.value = false
            }
        }
    }

    private suspend fun deliver(saved: Transition.Saved, sync: Boolean) {
        _syncErrorMessage.value = null
        val valid = accountSessionCoordinator.exclusive {
            tokenManager.authenticationSnapshot()?.session == saved.session &&
                tokenManager.publishPersonalDisplayStamp(saved.stamp) {
                    if (sync) transition.value = Transition.Syncing(saved.session)
                    true
                }
        }
        if (!valid) {
            transition.value = null
            return
        }
        val registration = saved.registration
        val operation = when {
            sync && registration != null -> syncManager.confirmDeviceAndSync(saved.session,
                registration.server, registration.epoch, registration.installation, registration.origin)
            sync -> syncManager.syncForAuthentication(saved.session)
            else -> Result.success(Unit)
        }
        // Registration can be durable while the first challenge GET/commit is still pending.
        // This check uses only the local authenticated snapshot and works during an offline reopen.
        val ready = syncManager.firstReleaseReplicaReady(saved.session)
        val result = if (operation.isSuccess && !ready)
            Result.failure(IllegalStateException(context.getString(R.string.login_bootstrap_required))) else operation
        accountSessionCoordinator.exclusive {
            // Initial registration can change the device's display stamp during this same login.
            // Rebind the result only to its original, freshly authenticated session.
            val stamp = if (sync) tokenManager.capturePersonalDisplayStamp() else saved.stamp
            val currentSession = tokenManager.authenticationSnapshot()?.session
            val error = result.exceptionOrNull()?.let {
                context.getString(R.string.login_sync_failed, it.message?.takeIf(String::isNotBlank)
                    ?: context.getString(R.string.common_error))
            }
            val retryRegistration = registration.takeIf { result.isFailure && tokenManager.syncDeviceId.first() == null }
            if (stamp == null || currentSession != saved.session ||
                !tokenManager.publishPersonalDisplayStamp(stamp) {
                    _syncErrorMessage.value = error
                    val prompt = when {
                        result.isSuccess || retryRegistration != null -> null
                        ready -> SyncPrompt.OPTIONAL_SYNC
                        else -> SyncPrompt.REQUIRED_FIRST_SYNC
                    }
                    transition.value = Transition.Saved(saved.session, stamp, result.isSuccess, retryRegistration, prompt)
                    true
                }) transition.value = null
        }
    }

    /** Account switching can clear only a previously verified formal account, at explicit consent. */
    fun onDiscardLocalData() {
        if (_isLoading.value) return
        val pending = pendingLoginResponse ?: return
        pendingLoginResponse = null
        _localDataPrompt.value = null
        if (tokenManager.isCurrentPersonalDisplayStamp(pending.source)) {
            transition.value = Transition.AwaitingRegistration(pending.copy(discard = true))
        }
    }

    fun onCancelLocalDataDecision() {
        if (_isLoading.value) return
        pendingLoginResponse = null
        _localDataPrompt.value = null
    }

    /** Called inside the coordinator after the original display identity has been rechecked. */
    private suspend fun activate(pending: PendingLogin, registration: Registration?) {
        val login = pending.login
        transition.value = Transition.Activating
        try {
            check(preferencesManager.trustedServer.first() == pending.priorSettings &&
                tokenManager.isCurrentPersonalDisplayStamp(pending.source)) { "FORMAL_SERVER_CONFIGURATION_CHANGED" }
            if (pending.discard) clearLocalAccountData()
            if (registration != null) syncManager.requireEmptyFirstReleaseReplicaWhileAccountLocked()
            endpointResolver.publishLoginOrigin(login)
            saveCredentials(login.response)
            _serverUrl.value = login.endpoint.route.origin.toString()
            _password.value = ""
            _username.value = ""
            pendingLoginResponse = null
            _localDataPrompt.value = null
            val stamp = checkNotNull(tokenManager.capturePersonalDisplayStamp())
            val session = checkNotNull(tokenManager.authenticationSnapshot()).session
            check(session.userId == login.response.userId && tokenManager.publishPersonalDisplayStamp(stamp) {
                _syncErrorMessage.value = null
                transition.value = Transition.Saved(session, stamp, false, registration)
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
        error.message == "FORMAL_SERVER_CONFIGURATION_REQUIRED" -> context.getString(R.string.login_formal_server_id_hint)
        error.message == "FORMAL_SERVER_HTTPS_ORIGIN_REQUIRED" -> context.getString(R.string.login_server_address_hint)
        error.message in setOf("SYNC_RECOVERY_ENDPOINT_MISMATCH", "SERVER_IDENTITY_MISMATCH", "FORMAL_SERVER_CHANGED",
            "FORMAL_SERVER_CONFIGURATION_CHANGED", "SYNC_EPOCH_MISMATCH", "SYNC_REGISTRATION_TARGET_CHANGED",
            "SYNC_REGISTRATION_TARGET_AMBIGUOUS", "SYNC_REGISTRATION_WITNESS_INVALID", "FORMAL_LOGIN_ACCOUNT_CHANGED") -> context.getString(R.string.login_formal_server_changed)
        error.message in setOf("FORMAL_LOCAL_DATA_REQUIRES_ISOLATION", "SYNC_CONTROLLED_REBUILD_REQUIRED") -> context.getString(R.string.login_formal_data_isolation)
        error.message in setOf("FORMAL_SERVER_NOT_READY", "FORMAL_SERVER_UNAVAILABLE") -> context.getString(R.string.login_error_network)
        error.message?.contains("401") == true -> context.getString(R.string.login_error_wrong_credentials)
        error.message?.contains("403") == true -> context.getString(R.string.login_error_wrong_credentials)
        error.message?.contains("address", ignoreCase = true) == true -> context.getString(R.string.server_error_invalid_address)
        error.message?.contains("network", ignoreCase = true) == true -> context.getString(R.string.login_error_network)
        else -> error.message ?: context.getString(R.string.common_error)
    }

    fun toggleServerSettings() {
        _showServerSettings.value = !_showServerSettings.value
    }

    fun onExpectedServerChange(value: String) {
        if (!_isLoading.value && !canResumeLoginTransition()) _expectedServer.value = value.trim()
    }

    fun onServerHostPortChange(hostPort: String) {
        if (!_isLoading.value && !canResumeLoginTransition()) _serverHostPort.value = hostPort
    }

    fun onRemoteServerHostPortChange(hostPort: String) {
        if (!_isLoading.value && !canResumeLoginTransition()) _remoteServerHostPort.value = hostPort
    }

    private fun draftSettings(): TrustedServer {
        fun origin(input: String) = input.trim().takeIf { it.isNotEmpty() }?.let {
            require(!it.contains("://") && it.none { c -> c in "/?#@\\" }) { "Invalid server address" }
            "https://$it/"
        }
        return TrustedServer.from(origin(_serverHostPort.value), origin(_remoteServerHostPort.value), _expectedServer.value)
    }

    sealed class LoginEvent {
        data object Success : LoginEvent()
    }

    data class LocalDataPrompt(
        val accountName: String
    )
}
