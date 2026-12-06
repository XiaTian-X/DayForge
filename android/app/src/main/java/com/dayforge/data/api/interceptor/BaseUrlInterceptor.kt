package com.dayforge.data.api.interceptor

import com.dayforge.data.local.PreferencesManager
import com.dayforge.data.api.MaterialHttpRoute
import java.io.IOException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl
import okhttp3.Interceptor
import okhttp3.Response
import javax.inject.Inject

/** Route ordinary services to the same verified HTTPS origin used to establish the session. */
class BaseUrlInterceptor @Inject constructor(
    private val preferencesManager: PreferencesManager
) : Interceptor {

    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()

        if (request.url.pathSegments.take(2) == listOf("api", "v1")) throw IOException("API_ROUTE_RETIRED")
        val access = request.tag(com.dayforge.data.local.LocalSyncAccess::class.java)
        val route = request.tag(MaterialHttpRoute::class.java)
        val customBaseUrl = try {
            runBlocking {
                if (route?.preserveReplicaOrigin == true) {
                    val approved = preferencesManager.trustedServer.first()
                    if (approved?.contains(route.origin) != true || !route.matches(request.url)) throw IOException("MATERIAL_ROUTE_CHANGED")
                    route.origin
                } else preferencesManager.trustedActiveOrigin(access?.session?.serverInstanceId)
            }
        } catch (error: IllegalArgumentException) {
            throw IOException("FORMAL_SERVER_CONFIGURATION_REQUIRED", error)
        } catch (error: IllegalStateException) {
            throw IOException("FORMAL_SERVER_CONFIGURATION_CHANGED", error)
        }
        if (route != null && !route.matches(customBaseUrl)) throw IOException("MATERIAL_ROUTE_CHANGED")
        val newUrl = rebuildUrl(request.url, customBaseUrl)

        val newRequest = request.newBuilder()
            .url(newUrl)
            .build()

        return chain.proceed(newRequest)
    }

    internal fun rebuildUrl(originalUrl: HttpUrl, customBaseUrl: HttpUrl): HttpUrl {
        return originalUrl.newBuilder()
            .scheme(customBaseUrl.scheme)
            .host(customBaseUrl.host)
            .port(customBaseUrl.port)
            .build()
    }
}
