package com.dayforge.data.api

import okhttp3.Authenticator
import okhttp3.OkHttpClient
import okhttp3.RequestBody
import okio.BufferedSink

/** A password or refresh token belongs to one explicit HTTP exchange on the selected origin. */
internal fun OkHttpClient.Builder.directCredentialCalls(): OkHttpClient.Builder =
    authenticator(Authenticator.NONE)
        .followRedirects(false)
        .followSslRedirects(false)
        .retryOnConnectionFailure(false)
        .addInterceptor { chain ->
            val request = chain.request()
            val body = request.body
            if (body == null) {
                chain.proceed(request)
            } else {
                // OkHttp can follow a 503 Retry-After: 0 even with connection retries disabled.
                val oneShot = object : RequestBody() {
                    override fun contentType() = body.contentType()
                    override fun contentLength() = body.contentLength()
                    override fun isOneShot() = true
                    override fun writeTo(sink: BufferedSink) = body.writeTo(sink)
                }
                chain.proceed(request.newBuilder().method(request.method, oneShot).build())
            }
        }
