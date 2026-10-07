package com.motovoice.signaling

import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Mac
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

object PasswordAuth {
    private const val ITERATIONS = 210_000
    private const val KEY_BITS = 256
    private val random = SecureRandom()

    data class HostSecret(val salt: ByteArray, val key: ByteArray) {
        fun saltBase64(): String = salt.toBase64()
    }

    fun createHostSecret(password: String): HostSecret {
        val salt = ByteArray(16).also(random::nextBytes)
        return HostSecret(salt, deriveKey(password, salt))
    }

    fun nonce(): String = ByteArray(24).also(random::nextBytes).toBase64()

    fun createProof(
        password: String,
        saltBase64: String,
        nonce: String,
        participantId: String,
        name: String,
    ): String {
        val key = deriveKey(password, saltBase64.fromBase64())
        return proof(key, nonce, participantId, name)
    }

    fun verifyProof(
        hostSecret: HostSecret,
        nonce: String,
        participantId: String,
        name: String,
        candidate: String,
    ): Boolean {
        val expected = proof(hostSecret.key, nonce, participantId, name).fromBase64()
        val actual = runCatching { candidate.fromBase64() }.getOrElse { return false }
        return MessageDigest.isEqual(expected, actual)
    }

    private fun deriveKey(password: String, salt: ByteArray): ByteArray {
        val spec = PBEKeySpec(password.toCharArray(), salt, ITERATIONS, KEY_BITS)
        return try {
            SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
        } finally {
            spec.clearPassword()
        }
    }

    private fun proof(
        key: ByteArray,
        nonce: String,
        participantId: String,
        name: String,
    ): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        return mac.doFinal("$nonce:$participantId:$name".toByteArray()).toBase64()
    }

    private fun ByteArray.toBase64(): String =
        Base64.getUrlEncoder().withoutPadding().encodeToString(this)

    private fun String.fromBase64(): ByteArray =
        Base64.getUrlDecoder().decode(this)
}
