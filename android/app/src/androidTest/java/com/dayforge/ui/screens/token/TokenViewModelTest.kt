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
        coEvery { api.listTokens() } returnsMany listOf(emptyList(), listOf(listed))
        coEvery { api.createToken(any()) } throws java.io.IOException("response lost")
        val model = TokenViewModel(api)
        try {
            runCurrent()
            model.createToken(GrantFixture.request)
            runCurrent()
            coVerify(exactly = 1) { api.createToken(any()) }
            coVerify(exactly = 2) { api.listTokens() }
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
        coEvery { api.listTokens() } returnsMany listOf(emptyList(), listOf(listed), listOf(listed))
        val model = TokenViewModel(api)
        try {
            assertTrue(model.isLoading.value)
            runCurrent()
            val release = CompletableDeferred<Unit>()
            val request = GrantFixture.request
            coEvery { api.createToken(request) } coAnswers {
                release.await()
                GrantFixture.issued()
            }
            repeat(20) { model.createToken(request) }
            assertTrue(model.isLoading.value) // Immediate admission; no waiting for I/O/dispatch.
            runCurrent()
            coVerify(exactly = 1) { api.createToken(any()) }
            release.complete(Unit); runCurrent()
            assertFalse(model.isLoading.value)
            assertNotNull(model.createdToken.value)
            val deletion = CompletableDeferred<Unit>()
            coEvery { api.deleteToken(1, listed.revocation_id) } coAnswers { deletion.await(); error("synthetic failure") }
            repeat(20) { model.deleteToken(1, listed.revocation_id) }
            assertTrue(model.isLoading.value); runCurrent()
            coVerify(exactly = 1) { api.deleteToken(1, listed.revocation_id) }
            deletion.complete(Unit); runCurrent()
            assertFalse(model.isLoading.value); assertNotNull(model.error.value)
            coVerify(exactly = 3) { api.listTokens() } // Initial load, issuance, uncertain revocation.
            assertEquals(listOf(listed), model.tokens.value)
            coEvery { api.deleteToken(1, listed.revocation_id) } returns Unit
            model.deleteToken(1, listed.revocation_id); runCurrent()
            coVerify(exactly = 2) { api.deleteToken(1, listed.revocation_id) }
            assertTrue(model.tokens.value.isEmpty())
        } finally { model.viewModelScope.cancel(); Dispatchers.resetMain() }
    }
}
