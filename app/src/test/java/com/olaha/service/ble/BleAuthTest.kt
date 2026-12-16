package com.olaha.service.ble

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BleAuthTest {

    // Known-answer vectors, computed independently with Python hmac/hashlib:
    //   secret = bytes 0x00..0x1F, nonce = bytes 0x20..0x3F
    //   proof  = HMAC_SHA256(secret, b"unlock-v1" + nonce)
    //   token  = HMAC_SHA256(secret, b"prox-v1" + be64(42))[:12]
    private val secret = ByteArray(32) { it.toByte() }
    private val nonce = ByteArray(32) { (0x20 + it).toByte() }
    private val expectedProofHex =
        "f71eaeb71328f047c87dc07b108a7c439e4bce809e49b1c785864e5f4d39dde1"
    private val expectedToken42Hex = "aa001407e9a36eb8ad5cb965"

    @Test
    fun connectionProofMatchesKnownAnswer() {
        val proof = BleAuth.connectionProof(secret, nonce)
        assertEquals(BleAuth.PROOF_BYTES, proof.size)
        assertEquals(expectedProofHex, toHex(proof))
    }

    @Test
    fun lockProofMatchesKnownAnswerAndIsDomainSeparatedFromUnlock() {
        // proof = HMAC_SHA256(secret, b"lock-v1" + nonce), computed
        // independently with Python hmac/hashlib.
        val lockProof = BleAuth.lockProof(secret, nonce)
        assertEquals(
            "b43726c1b573f89effbb69ec29963246ee50d3c9e1b52b6ab85bc15177e37082",
            toHex(lockProof)
        )
        assertFalse(lockProof.contentEquals(BleAuth.connectionProof(secret, nonce)))

        assertTrue(BleAuth.verifyLockProof(secret, nonce, lockProof))
        // An unlock proof never authorizes a lock, and vice versa.
        assertFalse(BleAuth.verifyLockProof(secret, nonce, BleAuth.connectionProof(secret, nonce)))
        assertFalse(BleAuth.verifyConnectionProof(secret, nonce, lockProof))
    }

    @Test
    fun proximityTokenMatchesKnownAnswer() {
        val token = BleAuth.proximityToken(secret, 42L)
        assertEquals(BleAuth.TOKEN_BYTES, token.size)
        assertEquals(expectedToken42Hex, toHex(token))
    }

    @Test
    fun correctProofVerifiesTamperedProofAndWrongNonceDoNot() {
        val proof = BleAuth.connectionProof(secret, nonce)
        assertTrue(BleAuth.verifyConnectionProof(secret, nonce, proof))
        assertTrue(BleAuth.verifyExpectedProof(proof, proof.copyOf()))

        val tampered = proof.copyOf().also { it[it.size - 1] = (it[it.size - 1] + 1).toByte() }
        assertFalse(BleAuth.verifyConnectionProof(secret, nonce, tampered))

        val otherNonce = nonce.copyOf().also { it[0] = (it[0] + 1).toByte() }
        assertFalse(BleAuth.verifyConnectionProof(secret, otherNonce, proof))
    }

    @Test
    fun wrongSecretDoesNotVerify() {
        val proof = BleAuth.connectionProof(secret, nonce)
        val wrongSecret = ByteArray(32) { (31 - it).toByte() }
        assertFalse(BleAuth.verifyConnectionProof(wrongSecret, nonce, proof))
        assertTrue(BleAuth.constantTimeEquals(proof, proof.copyOf()))
        assertFalse(BleAuth.constantTimeEquals(proof, ByteArray(31)))
    }

    @Test
    fun malformedSizesAreRejectedRatherThanThrowing() {
        val proof = BleAuth.connectionProof(secret, nonce)
        assertFalse(BleAuth.verifyConnectionProof(secret, nonce, proof.copyOf(31)))
        assertFalse(BleAuth.verifyConnectionProof(ByteArray(31), nonce, proof))
        assertFalse(BleAuth.verifyConnectionProof(secret, ByteArray(16), proof))
    }

    @Test
    fun nonceIsConsumedOnSuccessfulVerify() {
        val auth = ConnectionAuthenticator { nonce.copyOf() }
        auth.issueChallenge(DEVICE)
        val proof = BleAuth.connectionProof(secret, nonce)
        assertTrue(auth.hasPendingChallenge(DEVICE))
        assertTrue(auth.verifyAndConsume(DEVICE, secret, proof))
        // Replay of the same proof against the consumed nonce must fail.
        assertFalse(auth.hasPendingChallenge(DEVICE))
        assertFalse(auth.verifyAndConsume(DEVICE, secret, proof))
    }

    @Test
    fun nonceIsConsumedOnFailedVerify() {
        val auth = ConnectionAuthenticator { nonce.copyOf() }
        auth.issueChallenge(DEVICE)
        val wrongProof = ByteArray(32)
        assertFalse(auth.verifyAndConsume(DEVICE, secret, wrongProof))
        // Even the correct proof no longer works: the nonce was consumed.
        assertFalse(auth.verifyAndConsume(DEVICE, secret, BleAuth.connectionProof(secret, nonce)))
    }

    @Test
    fun missingNonceAndMissingSecretAreRejected() {
        val auth = ConnectionAuthenticator { nonce.copyOf() }
        val proof = BleAuth.connectionProof(secret, nonce)
        assertFalse(auth.verifyAndConsume(DEVICE, secret, proof))
        auth.issueChallenge(DEVICE)
        assertFalse(auth.verifyAndConsume(DEVICE, null, proof))
    }

    @Test
    fun newChallengeReplacesPreviousNonceForDevice() {
        val secondNonce = ByteArray(32) { (0x40 + it).toByte() }

        // Only the most recently issued nonce is valid.
        val authLatest = ConnectionAuthenticator(
            sequenceOf(nonce, secondNonce).iterator()::next
        )
        authLatest.issueChallenge(DEVICE)
        authLatest.issueChallenge(DEVICE)
        assertTrue(
            authLatest.verifyAndConsume(
                DEVICE, secret, BleAuth.connectionProof(secret, secondNonce)
            )
        )

        // A proof for the superseded nonce is rejected.
        val authSuperseded = ConnectionAuthenticator(
            sequenceOf(nonce, secondNonce).iterator()::next
        )
        authSuperseded.issueChallenge(DEVICE)
        authSuperseded.issueChallenge(DEVICE)
        assertFalse(
            authSuperseded.verifyAndConsume(
                DEVICE, secret, BleAuth.connectionProof(secret, nonce)
            )
        )
    }

    @Test
    fun proximityAcceptAndAdvance() {
        val token42 = BleAuth.proximityToken(secret, 42L)
        assertEquals(42L, BleAuth.verifyProximityToken(secret, 42L, token42, 41L))
    }

    @Test
    fun proximityReplayOfSameCounterIsRejected() {
        val token42 = BleAuth.proximityToken(secret, 42L)
        assertNull(BleAuth.verifyProximityToken(secret, 42L, token42, 42L))
    }

    @Test
    fun proximityStaleCounterIsRejected() {
        val token41 = BleAuth.proximityToken(secret, 41L)
        assertNull(BleAuth.verifyProximityToken(secret, 41L, token41, 42L))
    }

    @Test
    fun proximityGapsAreAccepted() {
        val token100 = BleAuth.proximityToken(secret, 100L)
        assertEquals(100L, BleAuth.verifyProximityToken(secret, 100L, token100, 42L))
    }

    @Test
    fun matchesProximityTokenAcceptsValidToken() {
        val token42 = BleAuth.proximityToken(secret, 42L)
        assertTrue(BleAuth.matchesProximityToken(secret, 42L, token42))
    }

    @Test
    fun matchesProximityTokenRejectsWrongTokenWrongCounterAndWrongSecret() {
        val token42 = BleAuth.proximityToken(secret, 42L)
        val tampered = token42.copyOf().also { it[0] = (it[0] + 1).toByte() }
        assertFalse(BleAuth.matchesProximityToken(secret, 42L, tampered))
        // Token minted for counter 41 must not match when presented as 42.
        assertFalse(
            BleAuth.matchesProximityToken(secret, 42L, BleAuth.proximityToken(secret, 41L))
        )
        assertFalse(
            BleAuth.matchesProximityToken(ByteArray(32) { 0x55 }, 42L, token42)
        )
    }

    @Test
    fun matchesProximityTokenRejectsMalformedSizesAndNegativeCounter() {
        val token42 = BleAuth.proximityToken(secret, 42L)
        assertFalse(BleAuth.matchesProximityToken(secret, 42L, token42.copyOf(11)))
        assertFalse(BleAuth.matchesProximityToken(ByteArray(31), 42L, token42))
        assertFalse(BleAuth.matchesProximityToken(secret, -1L, token42))
    }

    @Test
    fun proximityWrongTokenWrongSecretAndBadSizesAreRejected() {
        val token42 = BleAuth.proximityToken(secret, 42L)
        val tampered = token42.copyOf().also { it[0] = (it[0] + 1).toByte() }
        assertNull(BleAuth.verifyProximityToken(secret, 42L, tampered, 41L))
        assertNull(BleAuth.verifyProximityToken(ByteArray(32) { 0x55 }, 42L, token42, 41L))
        assertNull(BleAuth.verifyProximityToken(secret, 42L, token42.copyOf(11), 41L))
        assertNull(BleAuth.verifyProximityToken(secret, -1L, token42, 41L))
    }

    private fun toHex(bytes: ByteArray): String =
        bytes.joinToString("") { "%02x".format(it.toInt() and 0xff) }

    private companion object {
        const val DEVICE = "AA:BB:CC:DD:EE:FF"
    }
}
