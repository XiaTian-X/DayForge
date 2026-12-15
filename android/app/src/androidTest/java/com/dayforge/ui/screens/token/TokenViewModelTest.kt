package com.dayforge.ui.screens.token

import androidx.lifecycle.viewModelScope
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.dayforge.data.api.GrantFixture
import com.dayforge.data.api.TokenApi
import io.mockk.*
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(AndroidJUnit4::class)
class TokenViewModelTest {
    @Test fun uncertainIssuanceReconcilesWithoutPublishingASecretOrResending() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val api = mockk<TokenApi>()
        val listed = GrantFixture.listed(1)
        coEvery { api.listTokens(GrantFixture.access) } returnsMany listOf(emptyList(), listOf(listed))
        coEvery { api.createToken(GrantFixture.access, any()) } throws java.io.IOException("response lost")
        coEvery { api.targets(GrantFixture.access) } returns GrantFixture.targets
        val model = TokenViewModel(api, GrantFixture.Authority().tokens)
        try {
            runCurrent()
            model.loadTargets(); runCurrent()
            model.createToken(GrantFixture.request)
            runCurrent()
            coVerify(exactly = 1) { api.createToken(GrantFixture.access, any()) }
            coVerify(exactly = 2) { api.listTokens(GrantFixture.access) }
            assertEquals(listOf(listed), model.tokens.value)
            assertNull(model.createdToken.value)
            assertEquals(com.dayforge.R.string.token_issue_unknown, model.error.value)
            assertFalse(model.isLoading.value)
        } finally { model.viewModelScope.cancel(); Dispatchers.resetMain() }
    }

    @Test fun createAndDeleteAdmitOnceBeforeDispatchAndReleaseOnFailure() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val api = mockk<TokenApi>()
        val listed = GrantFixture.listed(1)
        coEvery { api.listTokens(GrantFixture.access) } returnsMany listOf(emptyList(), listOf(listed), listOf(listed))
        coEvery { api.targets(GrantFixture.access) } returns GrantFixture.targets
        val model = TokenViewModel(api, GrantFixture.Authority().tokens)
        try {
            assertTrue(model.isLoading.value)
            runCurrent()
            model.loadTargets(); runCurrent()
            val release = CompletableDeferred<Unit>()
            val request = GrantFixture.request
            coEvery { api.createToken(GrantFixture.access, request) } coAnswers {
                release.await()
                GrantFixture.issued()
            }
            repeat(20) { model.createToken(request) }
            assertTrue(model.isLoading.value) // Immediate admission; no waiting for I/O/dispatch.
            runCurrent()
            coVerify(exactly = 1) { api.createToken(GrantFixture.access, any()) }
            release.complete(Unit); runCurrent()
            assertFalse(model.isLoading.value)
            assertNotNull(model.createdToken.value)
            val deletion = CompletableDeferred<Unit>()
            coEvery { api.deleteToken(GrantFixture.access, 1, listed.revocation_id) } coAnswers { deletion.await(); error("synthetic failure") }
            repeat(20) { model.deleteToken(1, listed.revocation_id) }
            assertTrue(model.isLoading.value); runCurrent()
            coVerify(exactly = 1) { api.deleteToken(GrantFixture.access, 1, listed.revocation_id) }
            deletion.complete(Unit); runCurrent()
            assertFalse(model.isLoading.value); assertNotNull(model.error.value)
            coVerify(exactly = 3) { api.listTokens(GrantFixture.access) } // Initial load, issuance, uncertain revocation.
            assertEquals(listOf(listed), model.tokens.value)
            coEvery { api.deleteToken(GrantFixture.access, 1, listed.revocation_id) } returns Unit
            model.deleteToken(1, listed.revocation_id); runCurrent()
            coVerify(exactly = 2) { api.deleteToken(GrantFixture.access, 1, listed.revocation_id) }
            assertTrue(model.tokens.value.isEmpty())
        } finally { model.viewModelScope.cancel(); Dispatchers.resetMain() }
    }

    @Test fun authorityChangeWhileIssuanceIsUnconfirmedNeverPublishesTheSecretOrRetries() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val authority = GrantFixture.Authority()
        val api = mockk<TokenApi>()
        val reply = CompletableDeferred<Unit>()
        coEvery { api.listTokens(GrantFixture.access) } returns emptyList()
        coEvery { api.targets(GrantFixture.access) } returns GrantFixture.targets
        coEvery { api.createToken(GrantFixture.access, GrantFixture.request) } coAnswers { reply.await(); GrantFixture.issued() }
        val model = TokenViewModel(api, authority.tokens)
        try {
            runCurrent(); model.loadTargets(); runCurrent()
            model.createToken(GrantFixture.request); runCurrent()
            authority.memory.begin(); authority.memory.end()
            reply.complete(Unit); runCurrent()
            assertNull(model.createdToken.value)
            assertNull(model.targets.value)
            assertTrue(model.tokens.value.isEmpty())
            coVerify(exactly = 1) { api.createToken(any(), any()) }
            coVerify(exactly = 1) { api.listTokens(any()) }
        } finally { model.viewModelScope.cancel(); Dispatchers.resetMain() }
    }

}
