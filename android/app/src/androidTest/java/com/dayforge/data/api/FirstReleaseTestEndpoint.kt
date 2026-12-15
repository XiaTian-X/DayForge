package com.dayforge.data.api

import com.dayforge.data.local.PreferencesManager
import okhttp3.HttpUrl

/** Supplies the trusted origin and UUID that a deployment administrator delivers to a new phone. */
internal suspend fun PreferencesManager.pinTestServer(origin: HttpUrl, instance: String, remote: HttpUrl? = null,
    active: HttpUrl = origin) {
    bindTrustedServer(TrustedServer(instance, origin, remote), active)
}
