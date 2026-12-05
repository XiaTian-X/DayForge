package com.dayforge.ui.screens.token

import com.dayforge.data.api.dto.ApiTokenCreateRequest
import com.dayforge.data.api.dto.ApiTokenListResponse
import com.dayforge.data.api.dto.ApiTokenResponse
import androidx.lifecycle.viewModelScope
import androidx.test.ext.junit.runners.AndroidJUnit4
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
        val listed = ApiTokenListResponse(1, "synthetic", "prefix", created_at = "now",
            active = true, revocation_id = "a".repeat(64))
        coEvery { api.listTokens() } returnsMany listOf(emptyList(), listOf(listed))
        coEvery { api.createToken(any()) } throws java.io.IOException("response lost")
        val model = TokenViewModel(api)
        try {
            runCurrent()
            model.createToken(ApiTokenCreateRequest("synthetic", 1, "source", "metric", "automation"))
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
        val listed = ApiTokenListResponse(1, "synthetic", "prefix", created_at = "now",
            active = true, revocation_id = "a".repeat(64))
        coEvery { api.listTokens() } returns listOf(listed)
        val model = TokenViewModel(api)
        try {
            assertTrue(model.isLoading.value)
            runCurrent()
            val release = CompletableDeferred<Unit>()
            val request = ApiTokenCreateRequest("synthetic", 1, "source", "metric", "automation")
            coEvery { api.createToken(request) } coAnswers {
                release.await()
                ApiTokenResponse(1, "synthetic", "prefix", "synthetic", created_at = "now", expires_at = "later",
                    active = true, revocation_id = "a".repeat(64), scope = "metric_observation.append", device_id = "source",
                    metric_uuid = "metric", source_type = "automation")
            }
            repeat(20) { model.createToken(request) }
            assertTrue(model.isLoading.value) // Immediate admission; no waiting for I/O/dispatch.
            runCurrent()
            coVerify(exactly = 1) { api.createToken(any()) }
            release.complete(Unit); runCurrent()
            assertFalse(model.isLoading.value)
            assertNotNull(model.createdToken.value)
            val deletion = CompletableDeferred<Unit>()
            coEvery { api.deleteToken(1, "a".repeat(64)) } coAnswers { deletion.await(); error("synthetic failure") }
            repeat(20) { model.deleteToken(1, "a".repeat(64)) }
            assertTrue(model.isLoading.value); runCurrent()
            coVerify(exactly = 1) { api.deleteToken(1, "a".repeat(64)) }
            deletion.complete(Unit); runCurrent()
            assertFalse(model.isLoading.value); assertNotNull(model.error.value)
            coVerify(exactly = 3) { api.listTokens() } // Initial load, issuance, uncertain revocation.
            assertEquals(listOf(listed), model.tokens.value)
            coEvery { api.deleteToken(1, "a".repeat(64)) } returns Unit
            model.deleteToken(1, "a".repeat(64)); runCurrent()
            coVerify(exactly = 2) { api.deleteToken(1, "a".repeat(64)) }
            assertTrue(model.tokens.value.isEmpty())
        } finally { model.viewModelScope.cancel(); Dispatchers.resetMain() }
    }
}
