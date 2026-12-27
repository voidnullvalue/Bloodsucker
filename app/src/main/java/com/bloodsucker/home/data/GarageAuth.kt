package com.bloodsucker.home.data

import android.security.keystore.KeyProperties
import android.security.keystore.KeyProtection
import java.security.KeyStore
import java.security.SecureRandom
import javax.crypto.Mac
import javax.crypto.SecretKey
import javax.crypto.spec.SecretKeySpec

internal object GarageAuth {
    private const val alias = "garage.manual.v1"
    private fun store() = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
    private fun ByteArray.hex() = joinToString("") { "%02x".format(it) }

    fun configured() = runCatching { store().containsAlias(alias) }.getOrDefault(false)

    fun importKey(text: String): Boolean = runCatching {
        require(text.matches(Regex("[0-9a-fA-F]{32}")))
        val bytes = text.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        val key = SecretKeySpec(bytes, "HmacSHA256")
        bytes.fill(0)
        val policy = KeyProtection.Builder(KeyProperties.PURPOSE_SIGN)
            .setDigests(KeyProperties.DIGEST_SHA256).build()
        store().setEntry(alias, KeyStore.SecretKeyEntry(key), policy)
        true
    }.getOrDefault(false)

    fun request(action: String, challenge: String): String {
        val nonce = ByteArray(16).also { SecureRandom().nextBytes(it) }.hex()
        return sign(action, challenge, nonce, store().getKey(alias, null) as SecretKey)
    }

    fun receipt(action: String, nonce: String, code: String, mac: String): String? {
        val key = store().getKey(alias, null) as SecretKey
        val body = "garage/door/result $action $nonce $code"
        val expected = Mac.getInstance("HmacSHA256").apply { init(key) }.doFinal(body.toByteArray()).hex()
        if (!java.security.MessageDigest.isEqual(expected.toByteArray(), mac.toByteArray())) return null
        return when (code) {
            "ACK" -> "$action acknowledged. Verify movement by sight."
            "DECLINED" -> "Controller declined $action."
            "ERROR" -> "Controller reported an error for $action."
            else -> null
        }
    }

    internal fun sign(action: String, challenge: String, nonce: String, key: SecretKey): String {
        require(action == "OPEN" || action == "CLOSE")
        require(challenge.matches(Regex("[0-9a-f]{32}")) && nonce.matches(Regex("[0-9a-f]{32}")))
        val body = "$action $challenge $nonce"
        val mac = Mac.getInstance("HmacSHA256").apply { init(key) }
        return "$body " + mac.doFinal("garage/door/set $body".toByteArray()).hex()
    }
}
