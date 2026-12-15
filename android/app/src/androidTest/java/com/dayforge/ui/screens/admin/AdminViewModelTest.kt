package com.dayforge.ui.screens.admin

import android.content.Context
import androidx.lifecycle.viewModelScope
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.dayforge.data.api.AdminApi
import com.dayforge.data.api.GrantFixture
import com.dayforge.data.api.dto.AdminUserResponse
import io.mockk.*
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(AndroidJUnit4::class)
class AdminViewModelTest {
    private fun user(uuid: String, name: String) = AdminUserResponse(uuid, name, isActive = true, isVerified = true,
        isAdmin = false, status = "active", createdAt = "2026-12-06T00:00:00Z", updatedAt = "2026-12-06T00:00:00Z")

    @Test fun userCreationAndPasswordResetRejectRepeatedClicksAndUnlockAfterFailure() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val api = mockk<AdminApi>()
        val first = user(GrantFixture.member, "synthetic")
        val second = user(GrantFixture.other, "other")
        coEvery { api.listUsers(any()) } returns listOf(first, second)
        val model = AdminViewModel(api, GrantFixture.Authority().tokens, ApplicationProvider.getApplicationContext<Context>())
        try {
            runCurrent()
            val created = CompletableDeferred<Unit>()
            coEvery { api.createUser(any(), any()) } coAnswers { created.await(); first }
            repeat(20) { model.createUser("synthetic", "test-password", false) }
            assertTrue(model.isLoading.value); runCurrent()
            coVerify(exactly = 1) { api.createUser(any(), any()) }
            created.complete(Unit); runCurrent(); assertFalse(model.isLoading.value)
            val user = first
            model.showResetPasswordDialog(user); model.onResetPasswordInputChange("new-password")
            val reset = CompletableDeferred<Unit>()
            coEvery { api.resetPassword(GrantFixture.access, GrantFixture.member, any()) } coAnswers { reset.await(); error("synthetic failure") }
            repeat(20) { model.confirmResetPassword() }
            assertTrue(model.isLoading.value); runCurrent()
            coVerify(exactly = 1) { api.resetPassword(GrantFixture.access, GrantFixture.member, any()) }
            reset.complete(Unit); runCurrent(); assertFalse(model.isLoading.value)
            assertSame(user, model.resetPasswordDialog.value)
            coEvery { api.resetPassword(GrantFixture.access, GrantFixture.member, any()) } returns Unit
            model.confirmResetPassword(); runCurrent()
            assertNull(model.resetPasswordDialog.value)
        } finally { model.viewModelScope.cancel(); Dispatchers.resetMain() }
    }

    @Test fun tokenRevocationHasImmediateFeedbackAndKeepsCapturedUserUntilFinished() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val api = mockk<AdminApi>()
        val first = user(GrantFixture.member, "synthetic")
        val second = user(GrantFixture.other, "other")
        coEvery { api.listUsers(any()) } returns listOf(first, second)
        val listed = GrantFixture.listed(7)
        coEvery { api.listUserTokens(GrantFixture.access, GrantFixture.member) } returns listOf(listed)
        coEvery { api.listUserTokens(GrantFixture.access, GrantFixture.other) } returns emptyList()
        val model = AdminViewModel(api, GrantFixture.Authority().tokens, ApplicationProvider.getApplicationContext<Context>())
        try {
            runCurrent()
            model.selectUser(first); runCurrent()
            coEvery { api.deleteUserToken(GrantFixture.access, GrantFixture.member, 7, listed.revocation_id) } throws java.io.IOException("unconfirmed")
            model.deleteUserToken(GrantFixture.member, 7, listed.revocation_id); runCurrent()
            coVerify(exactly = 2) { api.listUserTokens(GrantFixture.access, GrantFixture.member) }
            assertNotNull(model.errorMessage.value)
            assertEquals(listOf(listed), model.userTokens.value)
            val release = CompletableDeferred<Unit>()
            coEvery { api.deleteUserToken(GrantFixture.access, GrantFixture.member, 7, listed.revocation_id) } coAnswers { release.await(); Unit }
            repeat(20) { model.deleteUserToken(GrantFixture.member, 7, listed.revocation_id) }
            assertTrue(model.tokensLoading.value)
            model.selectUser(second); model.dismissSelectedUser()
            assertSame(first, model.selectedUser.value)
            runCurrent(); coVerify(exactly = 2) { api.deleteUserToken(GrantFixture.access, GrantFixture.member, 7, listed.revocation_id) }
            release.complete(Unit); runCurrent(); assertFalse(model.tokensLoading.value)
            assertTrue(model.userTokens.value.isEmpty())
            model.selectUser(second); runCurrent(); assertSame(second, model.selectedUser.value)
            model.deleteUserToken(GrantFixture.member, 7, listed.revocation_id)
            runCurrent()
            coVerify(exactly = 2) { api.deleteUserToken(GrantFixture.access, GrantFixture.member, 7, listed.revocation_id) }
            coVerify(exactly = 0) { api.deleteUserToken(GrantFixture.access, GrantFixture.other, 7, listed.revocation_id) }
        } finally { model.viewModelScope.cancel(); Dispatchers.resetMain() }
    }

    @Test fun replacementGrantAtSamePositionCannotBeRevokedFromAnOldConfirmation() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val api = mockk<AdminApi>()
        val account = user(GrantFixture.member, "member")
        val former = GrantFixture.listed(7)
        val replacement = former.copy(revocation_id = "e".repeat(64))
        coEvery { api.listUsers(GrantFixture.access) } returns listOf(account)
        coEvery { api.listUserTokens(GrantFixture.access, account.publicId) } returnsMany listOf(listOf(former), listOf(replacement))
        val model = AdminViewModel(api, GrantFixture.Authority().tokens, ApplicationProvider.getApplicationContext<Context>())
        try {
            runCurrent(); model.selectUser(account); runCurrent()
            model.loadUserTokens(account.publicId); runCurrent()
            model.deleteUserToken(account.publicId, former.id, former.revocation_id)
            runCurrent()
            coVerify(exactly = 0) { api.deleteUserToken(any(), any(), any(), any()) }
            assertEquals(listOf(replacement), model.userTokens.value)
        } finally { model.viewModelScope.cancel(); Dispatchers.resetMain() }
    }

    @Test fun replacedSessionCannotPublishAnInflightAdminDirectory() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val api = mockk<AdminApi>()
        val authority = GrantFixture.Authority()
        val reply = CompletableDeferred<Unit>()
        coEvery { api.listUsers(GrantFixture.access) } coAnswers { reply.await(); listOf(user(GrantFixture.other, "other")) }
        val model = AdminViewModel(api, authority.tokens, ApplicationProvider.getApplicationContext<Context>())
        try {
            runCurrent()
            authority.memory.begin(); authority.memory.end()
            reply.complete(Unit); runCurrent()
            assertTrue(model.users.value.isEmpty())
            assertNull(model.selectedUser.value)
            assertTrue(model.userTokens.value.isEmpty())
        } finally { model.viewModelScope.cancel(); Dispatchers.resetMain() }
    }

}
