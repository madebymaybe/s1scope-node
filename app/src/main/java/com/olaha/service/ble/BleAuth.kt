package com.olaha.service.ble

import java.nio.ByteBuffer
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Cryptographic primitives for the experimental BLE unlock feature.
 *
 * Pure JVM (no Android types) so the protocol can be unit-tested with known
 * answers. The shared secret is a 32-byte value provisioned on the scooter
 * (see [BleConfig]) and on the phone; it is never transmitted. Both flows
 * prove knowledge of the secret with HMAC-SHA256 instead of revealing it, so
 * link-layer encryption is not required for secrecy of the secret itself.
 *
 * Connection flow: the scooter issues a fresh 32-byte nonce per device and
 * the phone answers with `HMAC(secret, "unlock-v1" || nonce)`. Nonces are
 * single-use ([ConnectionAuthenticator] consumes a nonce on *any* verify
 * attempt, success or failure), so a captured proof cannot be replayed
 * against a later nonce.
 *
 * Proximity flow: the phone advertises a monotonically increasing counter
 * together with a truncated token
 * `HMAC(secret, "prox-v1" || counter)[0..12)`. Verification is stateful: a
 * token is accepted (and the accepted counter advanced) only when its
 * counter is greater than the last accepted counter persisted by the caller.
 *
 * Why a counter and not time windows: the scooter's wall clock is unreliable
 * (it boots without network time and can drift or jump), so time-based
 * token validity windows cannot be trusted here. A persisted monotonic
 * counter gives replay protection that depends only on state both sides
 * control. Gaps in the counter are fine (advertisements are lossy); only
 * strictly increasing counters are accepted, so an old captured
 * advertisement is rejected once any newer one has been seen. The residual
 * risk is a *first-seen* replay: an attacker who captures a not-yet-seen
 * advertisement can replay it once until the legitimate phone's newer
 * advertisement advances the counter. See docs/BLE_UNLOCK_PROTOCOL.md.
 */
object BleAuth {
    const val SECRET_BYTES = 32
    const val NONCE_BYTES = 32
    const val PROOF_BYTES = 32
    const val TOKEN_BYTES = 12
    const val COUNTER_BYTES = 8

    private const val CONNECTION_DOMAIN = "unlock-v1"
    private const val LOCK_DOMAIN = "lock-v1"
    private const val PROXIMITY_DOMAIN = "prox-v1"

    private val secureRandom = SecureRandom()

    fun randomBytes(count: Int): ByteArray {
        require(count > 0) { "count must be positive" }
        return ByteArray(count).also { secureRandom.nextBytes(it) }
    }

    fun generateSecret(): ByteArray = randomBytes(SECRET_BYTES)

    fun generateNonce(): ByteArray = randomBytes(NONCE_BYTES)

    /** Raw HMAC-SHA256. Callers are responsible for domain separation. */
    fun hmacSha256(secret: ByteArray, message: ByteArray): ByteArray {
        require(secret.isNotEmpty()) { "secret must not be empty" }
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(secret, "HmacSHA256"))
        return mac.doFinal(message)
    }

    /** Constant-time comparison; never use `==`/`contentEquals` for proofs. */
    fun constantTimeEquals(expected: ByteArray, actual: ByteArray): Boolean =
        MessageDigest.isEqual(expected, actual)

    fun connectionProof(secret: ByteArray, nonce: ByteArray): ByteArray =
        proofFor(CONNECTION_DOMAIN, secret, nonce)

    /**
     * `HMAC(secret, "lock-v1" || nonce)`: the proof for a lock command.
     * A separate domain from [connectionProof] means a captured unlock
     * proof can never authorize a lock (or vice versa).
     */
    fun lockProof(secret: ByteArray, nonce: ByteArray): ByteArray =
        proofFor(LOCK_DOMAIN, secret, nonce)

    private fun proofFor(domainText: String, secret: ByteArray, nonce: ByteArray): ByteArray {
        require(secret.size == SECRET_BYTES) { "secret must be $SECRET_BYTES bytes" }
        require(nonce.size == NONCE_BYTES) { "nonce must be $NONCE_BYTES bytes" }
        val domain = domainText.toByteArray(Charsets.US_ASCII)
        return hmacSha256(secret, domain + nonce)
    }

    /**
     * Verifies a phone unlock proof against a nonce. Returns false (rather
     * than throwing) for malformed sizes so callers can treat every failure
     * path uniformly.
     */
    fun verifyConnectionProof(secret: ByteArray, nonce: ByteArray, proof: ByteArray): Boolean =
        verifyProof(CONNECTION_DOMAIN, secret, nonce, proof)

    /** Verifies a phone lock proof against a nonce; same failure stance as [verifyConnectionProof]. */
    fun verifyLockProof(secret: ByteArray, nonce: ByteArray, proof: ByteArray): Boolean =
        verifyProof(LOCK_DOMAIN, secret, nonce, proof)

    private fun verifyProof(
        domainText: String,
        secret: ByteArray,
        nonce: ByteArray,
        proof: ByteArray
    ): Boolean {
        if (secret.size != SECRET_BYTES || nonce.size != NONCE_BYTES || proof.size != PROOF_BYTES) {
            return false
        }
        return constantTimeEquals(proofFor(domainText, secret, nonce), proof)
    }

    /** Compares a computed expected proof with a presented one, in constant time. */
    fun verifyExpectedProof(expectedProof: ByteArray, presentedProof: ByteArray): Boolean =
        constantTimeEquals(expectedProof, presentedProof)

    /** First [TOKEN_BYTES] of HMAC(secret, "prox-v1" || counter as 8-byte BE). */
    fun proximityToken(secret: ByteArray, counter: Long): ByteArray {
        require(secret.size == SECRET_BYTES) { "secret must be $SECRET_BYTES bytes" }
        require(counter >= 0L) { "counter must not be negative" }
        val counterBytes = ByteBuffer.allocate(COUNTER_BYTES).putLong(counter).array()
        val domain = PROXIMITY_DOMAIN.toByteArray(Charsets.US_ASCII)
        return hmacSha256(secret, domain + counterBytes).copyOf(TOKEN_BYTES)
    }

    /**
     * Pure, stateless token check for a single [counter]: recomputes the
     * expected truncated HMAC for that counter (via [proximityToken]) and
     * compares it to [token] in constant time. Returns false (rather than
     * throwing) for a malformed secret/token size or a negative counter.
     *
     * This does not advance or persist any counter, and by itself grants
     * nothing: callers must only use it for advertisements whose counter is
     * already the last accepted counter (genuine duplicates of the current
     * advertisement), never to accept a new counter — that remains
     * [verifyProximityToken]'s job.
     */
    fun matchesProximityToken(secret: ByteArray, counter: Long, token: ByteArray): Boolean {
        if (secret.size != SECRET_BYTES || token.size != TOKEN_BYTES) return false
        if (counter < 0L) return false
        val expected = proximityToken(secret, counter)
        return constantTimeEquals(expected, token)
    }

    /**
     * Stateful proximity verification. Returns the new last-accepted counter
     * (i.e. [counter] itself) on success, or null when the counter does not
     * advance past [lastAcceptedCounter] or the token does not match. The
     * caller persists the returned value before feeding the proximity gate,
     * so the same advertisement can never be accepted twice.
     */
    fun verifyProximityToken(
        secret: ByteArray,
        counter: Long,
        token: ByteArray,
        lastAcceptedCounter: Long
    ): Long? {
        if (secret.size != SECRET_BYTES || token.size != TOKEN_BYTES) return null
        if (counter <= lastAcceptedCounter || counter < 0L) return null
        return if (matchesProximityToken(secret, counter, token)) counter else null
    }
}

/**
 * Holds the current single-use connection nonce per device (BLE address).
 *
 * [issueChallenge] replaces any previous nonce for the device: only the most
 * recently issued challenge is valid. [verifyAndConsume] removes the nonce
 * before checking the proof, so it is consumed on any attempt — a failed or
 * malformed proof cannot be retried against the same nonce, and a successful
 * proof cannot be replayed.
 */
class ConnectionAuthenticator(
    private val nonceGenerator: () -> ByteArray = { BleAuth.generateNonce() }
) {
    private val pendingNonces = mutableMapOf<String, ByteArray>()

    /** Issues a fresh nonce for [deviceId], invalidating any previous one. */
    @Synchronized
    fun issueChallenge(deviceId: String): ByteArray {
        val nonce = nonceGenerator()
        require(nonce.size == BleAuth.NONCE_BYTES) {
            "nonce must be ${BleAuth.NONCE_BYTES} bytes"
        }
        pendingNonces[deviceId] = nonce.copyOf()
        return nonce.copyOf()
    }

    @Synchronized
    fun hasPendingChallenge(deviceId: String): Boolean = pendingNonces.containsKey(deviceId)

    @Synchronized
    fun clearChallenge(deviceId: String) {
        pendingNonces.remove(deviceId)
    }

    @Synchronized
    fun clearAllChallenges() {
        pendingNonces.clear()
    }

    /**
     * Consumes the nonce for [deviceId] (on any attempt) and verifies
     * [proof] against it, in the [lock] domain when [lock] is true and the
     * unlock domain otherwise. Returns false when there is no pending nonce,
     * the secret is missing, or the proof does not match.
     */
    fun verifyAndConsume(
        deviceId: String,
        secret: ByteArray?,
        proof: ByteArray,
        lock: Boolean = false
    ): Boolean {
        val nonce = synchronized(this) { pendingNonces.remove(deviceId) } ?: return false
        if (secret == null) return false
        return if (lock) {
            BleAuth.verifyLockProof(secret, nonce, proof)
        } else {
            BleAuth.verifyConnectionProof(secret, nonce, proof)
        }
    }
}
