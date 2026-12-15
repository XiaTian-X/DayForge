package com.dayforge.data.api

import java.io.IOException
import okhttp3.Call
import okhttp3.OkHttpClient

private val grantPath = Regex("/api/v2/(grants|admin/users/[^/]+/grants)(/.*)?")

/** Select before BaseUrlInterceptor replaces the origin. Other APIs keep the shared client. */
internal fun grantAwareCalls(shared: OkHttpClient): Call.Factory {
    val grants = shared.newBuilder()
        .cache(null)
        .followRedirects(false)
        .followSslRedirects(false)
        .retryOnConnectionFailure(false)
        .addNetworkInterceptor { chain ->
            // Check each exchange before OkHttp can replay a write on 401 or Retry-After: 0.
            // A failed write is reconciled by listing grants. Only reads may refresh credentials.
            val request = chain.request()
            val response = chain.proceed(request)
            val accepted = when (request.method) {
                "GET" -> response.code == 200 || response.code == 401
                "POST" -> response.code == 201
                "DELETE" -> response.code == 204
                else -> false
            }
            if (!accepted) {
                response.close()
                throw IOException("GRANT_RESPONSE_UNCONFIRMED")
            }
            response
        }
        .build()
    return object : Call.Factory {
        override fun newCall(request: okhttp3.Request): Call {
            val client = if (grantPath.matches(request.url.encodedPath)) grants else shared
            return client.newCall(request)
        }
    }
}
