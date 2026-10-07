package com.motovoice.signaling

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PasswordAuthTest {
    @Test
    fun correctPasswordProducesValidProof() {
        val secret = PasswordAuth.createHostSecret("дорога")
        val nonce = PasswordAuth.nonce()
        val proof = PasswordAuth.createProof("дорога", secret.saltBase64(), nonce, "rider-1", "Макс")

        assertTrue(PasswordAuth.verifyProof(secret, nonce, "rider-1", "Макс", proof))
    }

    @Test
    fun wrongPasswordAndReplayAreRejected() {
        val secret = PasswordAuth.createHostSecret("верный")
        val nonce = PasswordAuth.nonce()
        val wrong = PasswordAuth.createProof("неверный", secret.saltBase64(), nonce, "rider-1", "Макс")
        val validForOldNonce = PasswordAuth.createProof(
            "верный",
            secret.saltBase64(),
            PasswordAuth.nonce(),
            "rider-1",
            "Макс",
        )

        assertFalse(PasswordAuth.verifyProof(secret, nonce, "rider-1", "Макс", wrong))
        assertFalse(PasswordAuth.verifyProof(secret, nonce, "rider-1", "Макс", validForOldNonce))
    }
}
