package com.wangzexiang.quncang.probe

import android.content.Context
import android.util.Base64
import java.security.SecureRandom
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/** Install-local HMAC: stable across process restarts but useless for recovering Telegram IDs. */
class AndroidCanonicalTargetIdentity(context: Context) : CanonicalTargetIdentity {
    private val preferences = context.applicationContext.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
    private val secret: ByteArray by lazy {
        synchronized(INITIALIZATION_LOCK) {
            decodeSecret(preferences.getString(KEY_SECRET, null)) ?: ByteArray(SECRET_BYTES).also { generated ->
                SecureRandom().nextBytes(generated)
                val encoded = Base64.encodeToString(generated, Base64.NO_WRAP)
                check(preferences.edit().putString(KEY_SECRET, encoded).commit())
                // commit() is synchronous, but read back and compare so a failed/corrupt write can
                // never create an identity that changes after process recreation.
                check(decodeSecret(preferences.getString(KEY_SECRET, null))?.contentEquals(generated) == true)
            }
        }
    }

    override fun fromServerTarget(chatId: Long, messageId: Long): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(secret, "HmacSHA256"))
        val payload = "$chatId:$messageId".encodeToByteArray()
        return mac.doFinal(payload).joinToString("") { "%02x".format(it) }
    }

    private fun decodeSecret(encoded: String?): ByteArray? = runCatching {
        encoded?.let { Base64.decode(it, Base64.NO_WRAP) }
            ?.takeIf { it.size == SECRET_BYTES }
    }.getOrNull()

    private companion object {
        val INITIALIZATION_LOCK = Any()
        const val SECRET_BYTES = 32
        const val PREFERENCES = "gate_c_identity_v1"
        const val KEY_SECRET = "install_hmac_secret"
    }
}
