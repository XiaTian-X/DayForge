package com.dayforge.data.api.interceptor

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.dayforge.data.api.MaterialHttpRoute
import com.dayforge.data.api.TrustedServer
import com.dayforge.data.local.PreferencesManager
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import java.io.IOException
import kotlinx.coroutines.flow.flowOf
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Interceptor
import okhttp3.Request
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class BaseUrlInterceptorTest {
    private val preferences = mockk<PreferencesManager>()
    private val interceptor = BaseUrlInterceptor(preferences)

    @Test fun selectedHttpsOriginPreservesBusinessPathAndQuery() {
        val original = "https://placeholder.invalid/api/v2/sync/changes?cursor=12".toHttpUrl()
        val selected = "https://family.example:9443/".toHttpUrl()
        val result = interceptor.rebuildUrl(original, selected)
        assertEquals("https://family.example:9443/api/v2/sync/changes?cursor=12", result.toString())
    }

    @Test fun missingPinNeverSendsRequestsToRetrofitPlaceholder() {
        val chain = mockk<Interceptor.Chain>()
        every { chain.request() } returns Request.Builder().url("https://placeholder.invalid/api/v2/test").build()
        coEvery { preferences.trustedActiveOrigin() } throws IllegalArgumentException("No verified server")
        assertThrows(IOException::class.java) { interceptor.intercept(chain) }
        verify(exactly = 0) { chain.proceed(any()) }
    }

    @Test fun recoveryCannotSendToAnOriginOutsideThePersistedApproval() {
        val approved = "https://family.example/".toHttpUrl()
        val other = "https://other.invalid/".toHttpUrl()
        val route = MaterialHttpRoute(other, null).forReplicaRecovery()
        every { preferences.trustedServer } returns flowOf(TrustedServer("00000000-0000-4000-8000-000000000001", approved, null))
        val chain = mockk<Interceptor.Chain>()
        every { chain.request() } returns Request.Builder().url(other).tag(MaterialHttpRoute::class.java, route).build()
        assertThrows(IOException::class.java) { interceptor.intercept(chain) }
        verify(exactly = 0) { chain.proceed(any()) }
    }

    @Test fun retiredV1RequestIsRejectedBeforeReadingTheDestinationOrAttachingCredentials() {
        val chain = mockk<Interceptor.Chain>()
        every { chain.request() } returns Request.Builder().url("https://placeholder.invalid/api/v1/auth/login").build()
        assertEquals("API_ROUTE_RETIRED", assertThrows(IOException::class.java) { interceptor.intercept(chain) }.message)
        verify(exactly = 0) { chain.proceed(any()) }
    }

}
