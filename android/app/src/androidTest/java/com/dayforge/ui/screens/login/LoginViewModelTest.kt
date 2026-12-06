package com.dayforge.ui.screens.login

import androidx.test.ext.junit.runners.AndroidJUnit4
import android.content.Context
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.test.core.app.ApplicationProvider
import com.dayforge.R
import com.dayforge.data.api.TrustedServer
import com.dayforge.data.api.VerifiedLogin
import com.dayforge.data.api.MaterialHttpRoute
import com.dayforge.data.api.ReplicaRecoveryEndpoint
import com.dayforge.data.api.dto.ServerIdentityResponse
import com.dayforge.data.api.dto.FIRST_RELEASE_CAPABILITY
import com.dayforge.data.api.EndpointResolver
import com.dayforge.data.api.dto.TokenResponse
import com.dayforge.data.local.PreferencesManager
import com.dayforge.data.local.PendingDeviceRegistration
import com.dayforge.data.local.TokenManager
import com.dayforge.data.local.TokenCipher
import com.dayforge.data.repository.HabitRepository
import com.dayforge.domain.service.AccountSessionCoordinator
import com.dayforge.domain.service.SyncManager
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import java.io.File
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(AndroidJUnit4::class)
class LoginViewModelTest {
    private lateinit var context: Context
    private lateinit var file: File
    private lateinit var tokenManager: TokenManager
    private lateinit var preferences: PreferencesManager
    private lateinit var testStore: androidx.datastore.core.DataStore<androidx.datastore.preferences.core.Preferences>
    private lateinit var repository: HabitRepository
    private lateinit var syncManager: SyncManager
    private lateinit var storeScope: CoroutineScope
    private lateinit var viewModel: LoginViewModel
    private lateinit var endpointResolver: EndpointResolver
    private var healthStatus = "ok"
    private var rejectCredentialWrite = false
    private val dispatcher = UnconfinedTestDispatcher()

    private val settings = TrustedServer.from("https://official.example/", null, "00000000-0000-4000-8000-000000000001")
    private val epoch = "00000000-0000-4000-8000-000000000002"
    private val newAccount = "00000000-0000-4000-8000-000000000003"
    private val oldAccount = "00000000-0000-4000-8000-000000000004"
    private val response = TokenResponse("access", "refresh", userId = newAccount, username = "member", isAdmin = true)
    private var loginResponse = response
    private var emptyReplica = true

    @Before
    fun setup() {
        Dispatchers.setMain(dispatcher)
        healthStatus = "ok"
        context = ApplicationProvider.getApplicationContext()
        file = File(context.cacheDir, "login_vm_v2_${UUID.randomUUID()}.preferences_pb")
        storeScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val store = PreferenceDataStoreFactory.create(scope = storeScope, produceFile = { file })
        testStore = store
        tokenManager = TokenManager(store, object : TokenCipher {
            override fun encrypt(value: String): String {
                check(!rejectCredentialWrite) { "credential storage unavailable" }
                return value
            }
            override fun decrypt(value: String) = value
        })
        preferences = PreferencesManager(store)
        repository = mockk(relaxed = true)
        syncManager = mockk(relaxed = true)
        endpointResolver = mockk(relaxed = true)
        coEvery { endpointResolver.loginAtVerifiedOrigin(any(), any(), any()) } coAnswers {
            check(healthStatus == "ok")
            val target = firstArg<TrustedServer>()
            check(target == settings)
            VerifiedLogin(target, ReplicaRecoveryEndpoint(MaterialHttpRoute(requireNotNull(target.local), null),
                ServerIdentityResponse(target.serverId, epoch, 5, listOf(FIRST_RELEASE_CAPABILITY), "2026-12-06T00:00:00Z")), loginResponse)
        }
        coEvery { endpointResolver.publishLoginOrigin(any()) } coAnswers {
            val login = firstArg<VerifiedLogin>()
            preferences.bindTrustedServer(login.settings, login.endpoint.route.origin)
        }
        coEvery { syncManager.requireEmptyFirstReleaseReplicaWhileAccountLocked() } coAnswers { check(emptyReplica) { "old data" } }
        coEvery { syncManager.confirmDeviceAndSync(any(), settings.serverId, epoch, any(), settings.local.toString()) } returns Result.success(Unit)
        coEvery { syncManager.firstReleaseReplicaReady(any()) } returns true
        coEvery { syncManager.syncForAuthentication(any()) } returns Result.success(Unit)
        viewModel = LoginViewModel(
            endpointResolver,
            tokenManager,
            syncManager,
            repository,
            preferences,
            AccountSessionCoordinator(),
            context
        )
        viewModel.onExpectedServerChange(settings.serverId)
        viewModel.onServerHostPortChange("official.example")
    }

    @After
    fun teardown() {
        runBlocking {
            if (::viewModel.isInitialized) viewModel.viewModelScope.coroutineContext[Job]?.cancelAndJoin()
            storeScope.coroutineContext[Job]?.cancelAndJoin()
        }
        assertTrue(file.delete() || !file.exists())
        Dispatchers.resetMain()
    }

    private suspend fun login() {
        viewModel.onExpectedServerChange(settings.serverId)
        viewModel.onServerHostPortChange("official.example")
        viewModel.onUsernameChange("member")
        viewModel.onPasswordChange("password123")
        viewModel.onLoginClick()
        awaitNotLoading()
    }

    private suspend fun registered(user: String) {
        preferences.bindTrustedServer(settings, requireNotNull(settings.local))
        tokenManager.prepareSyncAccount(user)
        tokenManager.saveServerIdentity(settings.serverId, epoch)
        tokenManager.saveDeviceRegistration("00000000-0000-4000-8000-000000000005", setOf("sync.read","facts.write"), false, 7)
        tokenManager.saveSyncCursor(42)
        tokenManager.saveTokens("old-access", "old-refresh", "member", user, false)
    }

    @Test
    fun credentialsAndRegistrationRequireTheOriginalExplicitChoice() = runTest(dispatcher.scheduler) {
        login()
        assertEquals(settings.local.toString(), viewModel.registrationOrigin.first())
        assertNull(tokenManager.authenticationSnapshot())
        assertNull(preferences.trustedServer.first())
        coVerify(exactly = 0) { syncManager.confirmDeviceAndSync(any(), any(), any(), any(), any()) }
        viewModel.onSyncSkip()
        assertNull(viewModel.registrationOrigin.first())
        assertNull(tokenManager.syncAccountId.first())
        assertFalse(viewModel.canDeliverLoginSuccess())

        login()
        viewModel.onSyncConfirm()
        awaitNotLoading()
        assertEquals(newAccount, tokenManager.userId.first())
        assertEquals(newAccount, tokenManager.syncAccountId.first())
        assertTrue(tokenManager.isAdmin.first())
        assertEquals(settings, preferences.trustedServer.first())
        val session = requireNotNull(tokenManager.authenticationSnapshot()).session
        coVerify(exactly = 1) { syncManager.confirmDeviceAndSync(session, settings.serverId, epoch, any(), settings.local.toString()) }
        coVerify(exactly = 0) { syncManager.syncForAuthentication(any()) }
        assertTrue(viewModel.canDeliverLoginSuccess())
    }

    @Test
    fun unownedDevelopmentRowsStayIsolatedWithoutAnAdoptionOrDiscardAction() = runTest(dispatcher.scheduler) {
        emptyReplica = false
        seedLegacyHabitPreferences()
        login()
        assertNull(tokenManager.authenticationSnapshot())
        assertNull(preferences.trustedServer.first())
        assertNull(viewModel.localDataPrompt.value)
        assertNull(viewModel.registrationOrigin.first())
        viewModel.onDiscardLocalData()
        viewModel.onSyncConfirm()
        assertTrue(testStore.data.first()[booleanPreferencesKey("never_ask_metric_42")] == true)
        coVerify(exactly = 0) { repository.clearAllData(any()) }
        coVerify(exactly = 0) { syncManager.confirmDeviceAndSync(any(), any(), any(), any(), any()) }
    }

    @Test
    fun previousDevelopmentIdentityCannotBeClaimedByMatchingUsernameOrPassword() = runTest(dispatcher.scheduler) {
        tokenManager.prepareSyncAccount(newAccount)
        login()
        assertNull(tokenManager.authenticationSnapshot())
        assertNull(preferences.trustedServer.first())
        assertNull(viewModel.registrationOrigin.first())
        assertEquals(newAccount,tokenManager.syncAccountId.first())
        coVerify(exactly = 0) { repository.clearAllData(any()) }
    }

    @Test
    fun switchingVerifiedAccountsRequiresSeparateCleanupAndRegistrationConsent() = runTest(dispatcher.scheduler) {
        registered(oldAccount)
        seedLegacyHabitPreferences()
        login()
        assertEquals("member", viewModel.localDataPrompt.value?.accountName)
        assertEquals(oldAccount, tokenManager.userId.first())
        viewModel.onCancelLocalDataDecision()
        assertNull(viewModel.localDataPrompt.value)
        login()
        viewModel.onDiscardLocalData()
        assertEquals(settings.local.toString(), viewModel.registrationOrigin.first())
        viewModel.onSyncSkip()
        coVerify(exactly = 0) { repository.clearAllData(any()) }
        assertEquals("old-access", tokenManager.accessToken.first())

        login()
        viewModel.onDiscardLocalData()
        viewModel.onSyncConfirm()
        awaitNotLoading()
        coVerify(exactly = 1) { repository.clearAllData(context) }
        assertNull(testStore.data.first()[booleanPreferencesKey("never_ask_metric_42")])
        assertEquals(newAccount, tokenManager.syncAccountId.first())
    }

    @Test
    fun sameAccountReloginPreservesReplicaProgressAndCanDeferSync() = runTest(dispatcher.scheduler) {
        registered(newAccount)
        val previous = tokenManager.authenticationSnapshot()!!.session
        login()
        assertNull(viewModel.registrationOrigin.first())
        assertEquals(LoginViewModel.SyncPrompt.OPTIONAL_SYNC, viewModel.syncPrompt.first())
        viewModel.onSyncSkip()
        awaitNotLoading()
        assertTrue(viewModel.canDeliverLoginSuccess())
        assertEquals(epoch, tokenManager.syncEpoch.first())
        assertEquals(42L, tokenManager.syncCursor.first())
        assertEquals(setOf("sync.read","facts.write"), tokenManager.deviceCapabilities.first())
        assertNotEquals(previous, tokenManager.authenticationSnapshot()?.session)
        coVerify(exactly = 0) { syncManager.confirmDeviceAndSync(any(), any(), any(), any(), any()) }
        coVerify(exactly = 0) { repository.clearAllData(any()) }
    }

    @Test
    fun registeredDeviceCannotSkipUncommittedBootstrapAndRetryDoesNotRegisterAgain() = runTest(dispatcher.scheduler) {
        registered(newAccount)
        login()
        assertEquals(LoginViewModel.SyncPrompt.OPTIONAL_SYNC, viewModel.syncPrompt.first())
        // A replica can cease being ready between displaying “later” and delivering success.
        coEvery { syncManager.firstReleaseReplicaReady(any()) } returns false
        viewModel.onSyncSkip()
        awaitNotLoading()
        assertFalse(viewModel.canDeliverLoginSuccess())
        assertEquals(LoginViewModel.SyncPrompt.REQUIRED_FIRST_SYNC, viewModel.syncPrompt.first())
        assertNotNull(viewModel.syncErrorMessage.value)
        coEvery { syncManager.firstReleaseReplicaReady(any()) } returns true
        viewModel.onSyncConfirm()
        awaitNotLoading()
        assertTrue(viewModel.canDeliverLoginSuccess())
        coVerify(exactly = 1) { syncManager.syncForAuthentication(any()) }
        coVerify(exactly = 0) { syncManager.confirmDeviceAndSync(any(), any(), any(), any(), any()) }
    }

    @Test
    fun reopenAfterRegistrationCanResumeBootstrapWithoutSendingAnotherPassword() = runTest(dispatcher.scheduler) {
        registered(newAccount)
        coEvery { syncManager.firstReleaseReplicaReady(any()) } returns false
        viewModel.viewModelScope.coroutineContext[Job]?.cancelAndJoin()
        viewModel = LoginViewModel(endpointResolver, tokenManager, syncManager, repository, preferences,
            AccountSessionCoordinator(), context)
        assertEquals(LoginViewModel.SyncPrompt.REQUIRED_FIRST_SYNC, viewModel.syncPrompt.first { it != null })
        assertFalse(viewModel.canDeliverLoginSuccess())
        assertNull(viewModel.registrationOrigin.first())
        val before = testStore.data.first()
        viewModel.onSyncSkip()
        assertEquals(before, testStore.data.first())
        assertNull(viewModel.syncPrompt.first())
        assertFalse(viewModel.canDeliverLoginSuccess())
        viewModel.viewModelScope.coroutineContext[Job]?.cancelAndJoin()
        viewModel = LoginViewModel(endpointResolver, tokenManager, syncManager, repository, preferences,
            AccountSessionCoordinator(), context)
        assertEquals(LoginViewModel.SyncPrompt.REQUIRED_FIRST_SYNC, viewModel.syncPrompt.first { it != null })
        assertEquals(before, testStore.data.first())
        coVerify(exactly = 0) { syncManager.syncForAuthentication(any()) }
        coEvery { syncManager.firstReleaseReplicaReady(any()) } returns true
        viewModel.onSyncConfirm()
        awaitNotLoading()
        assertTrue(viewModel.canDeliverLoginSuccess())
        coVerify(exactly = 0) { endpointResolver.loginAtVerifiedOrigin(any(), any(), any()) }
        coVerify(exactly = 0) { syncManager.confirmDeviceAndSync(any(), any(), any(), any(), any()) }
        coVerify(exactly = 1) { syncManager.syncForAuthentication(any()) }
    }

    @Test
    fun failedFirstSyncReturnsToFormAndCanRetryAtACorrectedAddressWithoutRegisteringAgain() = runTest(dispatcher.scheduler) {
        registered(newAccount)
        coEvery { syncManager.firstReleaseReplicaReady(any()) } returns false
        coEvery { syncManager.syncForAuthentication(any()) } returns Result.failure(IllegalStateException("offline"))
        login()
        assertEquals(LoginViewModel.SyncPrompt.REQUIRED_FIRST_SYNC, viewModel.syncPrompt.first())
        viewModel.onSyncConfirm()
        awaitNotLoading()
        assertTrue(viewModel.syncErrorMessage.value!!.contains("offline"))
        val before = testStore.data.first()
        viewModel.onSyncSkip()
        viewModel.onSyncConfirm()
        assertNull(viewModel.syncPrompt.first())
        assertNull(viewModel.syncErrorMessage.value)
        assertFalse(viewModel.canDeliverLoginSuccess())
        assertFalse(viewModel.canResumeLoginTransition())
        assertEquals(before, testStore.data.first())
        coVerify(exactly = 1) { syncManager.syncForAuthentication(any()) }

        val corrected = TrustedServer.from("https://corrected.example/", null, settings.serverId)
        coEvery { endpointResolver.loginAtVerifiedOrigin(corrected, "member", "second-password") } returns VerifiedLogin(
            corrected, ReplicaRecoveryEndpoint(MaterialHttpRoute(requireNotNull(corrected.local), null),
                ServerIdentityResponse(settings.serverId, epoch, 5, listOf(FIRST_RELEASE_CAPABILITY), "2026-12-06T00:00:00Z")), response)
        viewModel.onServerHostPortChange("corrected.example")
        viewModel.onPasswordChange("second-password")
        // The previous activation cleared both fields. A blank username must leave the pinned route untouched.
        assertEquals("", viewModel.username.value)
        viewModel.onLoginClick()
        assertEquals(context.getString(R.string.login_error_enter_username), viewModel.errorMessage.value)
        assertEquals(settings, preferences.trustedServer.first())
        coVerify(exactly = 0) { endpointResolver.loginAtVerifiedOrigin(corrected, any(), any()) }
        viewModel.onUsernameChange("member")
        viewModel.onLoginClick()
        awaitNotLoading()
        coVerify(exactly = 1) { endpointResolver.loginAtVerifiedOrigin(corrected, "member", "second-password") }
        assertEquals(corrected, preferences.trustedServer.first())
        assertFalse(viewModel.canDeliverLoginSuccess())
        assertEquals(LoginViewModel.SyncPrompt.REQUIRED_FIRST_SYNC, viewModel.syncPrompt.first())
        coEvery { syncManager.syncForAuthentication(any()) } returns Result.success(Unit)
        coEvery { syncManager.firstReleaseReplicaReady(any()) } returns true
        viewModel.onSyncConfirm()
        awaitNotLoading()
        assertTrue(viewModel.canDeliverLoginSuccess())
        coVerify(exactly = 2) { syncManager.syncForAuthentication(any()) }
        coVerify(exactly = 0) { syncManager.confirmDeviceAndSync(any(), any(), any(), any(), any()) }
        coVerify(exactly = 0) { repository.clearAllData(any()) }
    }

    @Test
    fun leavingFirstSyncAllowsANewAccountChoiceAndDoesNotAdoptOrErasePreviousReplica() = runTest(dispatcher.scheduler) {
        registered(oldAccount)
        loginResponse = response.copy(userId = oldAccount)
        coEvery { syncManager.firstReleaseReplicaReady(any()) } returns false
        login()
        val before = testStore.data.first()
        viewModel.onSyncSkip()
        loginResponse = response.copy(username = "other")
        viewModel.onUsernameChange("other")
        viewModel.onPasswordChange("other-password")
        viewModel.onLoginClick()
        awaitNotLoading()
        assertEquals("other", viewModel.localDataPrompt.value?.accountName)
        assertFalse(viewModel.canDeliverLoginSuccess())
        viewModel.onCancelLocalDataDecision()
        assertEquals(before, testStore.data.first())
        coVerify(exactly = 0) { repository.clearAllData(any()) }
        coVerify(exactly = 0) { syncManager.syncForAuthentication(any()) }
        coVerify(exactly = 0) { syncManager.confirmDeviceAndSync(any(), any(), any(), any(), any()) }
    }

    @Test
    fun staleFirstSyncChoiceCannotStartWorkForAReplacementSession() = runTest(dispatcher.scheduler) {
        registered(newAccount)
        coEvery { syncManager.firstReleaseReplicaReady(any()) } returns false
        login()
        assertEquals(LoginViewModel.SyncPrompt.REQUIRED_FIRST_SYNC, viewModel.syncPrompt.first())
        tokenManager.saveLoginSession("replacement", "replacement-refresh", "other", oldAccount, false)
        val replacement = testStore.data.first()
        viewModel.onSyncConfirm()
        awaitNotLoading()
        assertNull(viewModel.syncPrompt.first())
        assertFalse(viewModel.canDeliverLoginSuccess())
        assertEquals(replacement, testStore.data.first())
        coVerify(exactly = 0) { syncManager.syncForAuthentication(any()) }
        coVerify(exactly = 0) { syncManager.confirmDeviceAndSync(any(), any(), any(), any(), any()) }
    }

    @Test
    fun unresolvedRegistrationAfterReopenRequiresAnotherChoiceForTheSameInstallationAndOrigin() = runTest(dispatcher.scheduler) {
        viewModel.viewModelScope.coroutineContext[Job]?.cancelAndJoin()
        preferences.bindTrustedServer(settings, requireNotNull(settings.local))
        tokenManager.saveLoginSession("access", "refresh", "member", newAccount, false)
        val install = tokenManager.getOrCreateInstallationId()
        val original = PendingDeviceRegistration(newAccount, install, settings.serverId, epoch, settings.local.toString())
        tokenManager.recordPendingRegistration(requireNotNull(tokenManager.localCoreWriteAccess()), original)
        fun reopen() = LoginViewModel(endpointResolver, tokenManager, syncManager, repository, preferences, AccountSessionCoordinator(), context)
        viewModel = reopen()
        assertEquals(original.origin, viewModel.registrationOrigin.first { it != null })
        coVerify(exactly = 0) { syncManager.confirmDeviceAndSync(any(), any(), any(), any(), any()) }
        viewModel.onSyncSkip()
        assertNull(viewModel.registrationOrigin.first())
        assertEquals(original, tokenManager.pendingRegistration(newAccount))
        viewModel.viewModelScope.coroutineContext[Job]?.cancelAndJoin()
        viewModel = reopen()
        viewModel.registrationOrigin.first { it != null }
        viewModel.onSyncConfirm()
        awaitNotLoading()
        val session = requireNotNull(tokenManager.authenticationSnapshot()).session
        coVerify(exactly = 1) { syncManager.confirmDeviceAndSync(session, original.serverInstanceId, original.syncEpoch, install, original.origin) }
        coVerify(exactly = 0) { endpointResolver.loginAtVerifiedOrigin(any(), any(), any()) }
    }

    @Test
    fun lostRegistrationResponseRetriesOnlyOnExplicitConfirmationWithSameInstallation() = runTest(dispatcher.scheduler) {
        val installs = mutableListOf<String>()
        coEvery { syncManager.confirmDeviceAndSync(any(), settings.serverId, epoch, capture(installs), settings.local.toString()) } answers {
            if (installs.size == 1) Result.failure(IllegalStateException("offline")) else Result.success(Unit)
        }
        login()
        viewModel.onSyncConfirm()
        awaitNotLoading()
        assertFalse(viewModel.canDeliverLoginSuccess())
        assertNotNull(viewModel.syncErrorMessage.value)
        assertNotNull(viewModel.registrationOrigin.first())
        viewModel.onSyncConfirm()
        awaitNotLoading()
        assertEquals(2, installs.size)
        assertEquals(installs.first(), installs.last())
        assertEquals(installs.last(),tokenManager.registeredInstallationId())
        assertTrue(viewModel.canDeliverLoginSuccess())
        assertEquals(LoginViewModel.LoginEvent.Success, viewModel.loginEvent.first())
        viewModel.acknowledgeLoginSuccess()
        assertFalse(viewModel.canDeliverLoginSuccess())
        val later = async(start = CoroutineStart.UNDISPATCHED) { viewModel.loginEvent.first() }
        try { assertFalse(later.isCompleted) } finally { later.cancelAndJoin() }
    }

    @Test
    fun staleRegistrationPromptCannotActivateAfterAnotherLogin() = runTest(dispatcher.scheduler) {
        login()
        tokenManager.saveLoginSession("replacement", "refresh", "member", newAccount, false)
        val replacement = requireNotNull(tokenManager.authenticationSnapshot()).session
        viewModel.onSyncConfirm()
        awaitNotLoading()
        assertFalse(viewModel.canDeliverLoginSuccess())
        assertEquals(replacement, tokenManager.authenticationSnapshot()?.session)
        coVerify(exactly=0) { syncManager.confirmDeviceAndSync(any(), any(), any(), any(), any()) }
    }

    @Test
    fun confirmedRegistrationSurvivesItsOwnDisplayInvalidation() = runTest(dispatcher.scheduler) {
        login()
        coEvery { syncManager.confirmDeviceAndSync(any(), settings.serverId, epoch, any(), settings.local.toString()) } coAnswers {
            tokenManager.withLocalReplicaDisplayTransition {
                assertTrue(viewModel.isActivationBusy)
                assertFalse(viewModel.canDeliverLoginSuccess())
                assertEquals("",viewModel.password.value)
            }
            Result.success(Unit)
        }
        viewModel.onSyncConfirm()
        awaitNotLoading()
        assertTrue(viewModel.canDeliverLoginSuccess())
    }

    @Test
    fun unhealthyDestinationAndCipherFailureLeaveNoUsableCredentials() = runTest(dispatcher.scheduler) {
        healthStatus = "starting"
        login()
        assertNull(tokenManager.authenticationSnapshot())
        assertNull(viewModel.registrationOrigin.first())
        healthStatus = "ok"
        login()
        rejectCredentialWrite = true
        viewModel.onSyncConfirm()
        awaitNotLoading()
        assertNull(tokenManager.authenticationSnapshot())
        assertNull(tokenManager.syncAccountId.first())
        assertFalse(viewModel.canDeliverLoginSuccess())
        coVerify(exactly=0) { syncManager.confirmDeviceAndSync(any(),any(),any(),any(),any()) }
    }

    @Test
    fun failedFormalAccountCleanupCannotActivateNewAuthority() = runTest(dispatcher.scheduler) {
        registered(oldAccount)
        seedLegacyHabitPreferences()
        var tokenAtClear: String? = "not-called"
        coEvery { repository.clearAllData(context) } coAnswers {
            tokenAtClear = tokenManager.accessToken.first()
            throw IllegalStateException("cache unavailable")
        }
        login()
        viewModel.onDiscardLocalData()
        viewModel.onSyncConfirm()
        awaitNotLoading()
        assertNull(tokenAtClear)
        assertNull(tokenManager.authenticationSnapshot())
        assertEquals(oldAccount, tokenManager.syncAccountId.first())
        assertTrue(testStore.data.first()[booleanPreferencesKey("never_ask_metric_42")] == true)
        coVerify(exactly=0) { syncManager.confirmDeviceAndSync(any(),any(),any(),any(),any()) }
    }

    /** The cleanup contract also removes inert, untrusted pre-UUID test preferences. */
    private suspend fun seedLegacyHabitPreferences() = testStore.edit {
        it[booleanPreferencesKey("never_ask_metric_42")] = true
        it[booleanPreferencesKey("habit_notification_42")] = false
        it[stringPreferencesKey("pending_metric_habits")] = "42"
    }

    private suspend fun awaitNotLoading() {
        viewModel.isLoading.first { !it }
    }
}
