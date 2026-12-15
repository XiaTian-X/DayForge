package com.dayforge.data.local

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.KeyStore
import java.security.MessageDigest
import java.util.UUID
import javax.crypto.KeyGenerator
import javax.crypto.Mac
import javax.crypto.SecretKey

/** This device attests only to terminal evidence previously admitted by the application. */
internal class RemoteTimerTerminalHmac private constructor(private val alias: String) {
    constructor() : this("com.dayforge.remote-timer-terminal.hmac.v1")

    // The distinct test namespace cannot address a shipping alias or rotate another test's key.
    constructor(isolated: UUID) : this("com.dayforge.test.remote-timer-terminal.hmac.v1.$isolated")

    private fun key(allowCreation: Boolean): SecretKey = synchronized(creation) {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        val retained = store.getKey(alias, null)
        if (retained != null) {
            require(retained is SecretKey && retained.algorithm.equals(KeyProperties.KEY_ALGORITHM_HMAC_SHA256, ignoreCase = true)) {
                "REMOTE_TIMER_EVIDENCE_KEY_INVALID"
            }
            retained
        } else {
            check(allowCreation && !store.containsAlias(alias)) { "REMOTE_TIMER_EVIDENCE_KEY_MISSING" }
            KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_HMAC_SHA256, "AndroidKeyStore").run {
                init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_SIGN or KeyProperties.PURPOSE_VERIFY)
                    .setKeySize(256).setDigests(KeyProperties.DIGEST_SHA256).build())
                generateKey()
            }
        }
    }

    private fun tag(raw: ByteArray, allowCreation: Boolean): ByteArray {
        val digest = MessageDigest.getInstance("SHA-256").digest(raw)
        return Mac.getInstance("HmacSHA256").run {
            init(key(allowCreation))
            update(domain)
            doFinal(digest)
        }
    }

    fun verify(raw: ByteArray, expected: String) {
        require(expected.length == 64 && expected.all { it in '0'..'9' || it in 'a'..'f' }) { "REMOTE_TIMER_EVIDENCE_CHANGED" }
        val supplied = ByteArray(32) { i -> expected.substring(i * 2, i * 2 + 2).toInt(16).toByte() }
        require(MessageDigest.isEqual(supplied, tag(raw, allowCreation = false))) { "REMOTE_TIMER_EVIDENCE_CHANGED" }
    }

    fun signFirstInsert(raw: ByteArray, emptyStore: Boolean): String =
        tag(raw, allowCreation = emptyStore).joinToString("") { "%02x".format(it.toInt() and 255) }

    private companion object {
        val creation = Any()
        val domain = "DayForge Android remote timer terminal evidence HMAC-SHA256 v1\u0000".toByteArray(Charsets.US_ASCII)
    }
}
