package com.olaha.service.companion

import com.olaha.protocol.BatchEnvelope
import com.olaha.protocol.DevEnvelope
import com.olaha.protocol.SodiumCrypto

/** The sealed payload of one queued batch plus its `envelope_version`. */
data class EncodedBatch(val envelopeVersion: Int, val ciphertext: ByteArray)

/**
 * Turns one batch's plaintext record container into the bytes carried in
 * `EncryptedBatch.ciphertext`.
 */
fun interface BatchEncoder {
    fun encode(
        batchId: ByteArray,
        scooterId: ByteArray,
        firstSequence: Long,
        lastSequence: Long,
        kind: Int,
        plaintext: ByteArray,
    ): EncodedBatch
}

/** Legacy plaintext development container; used before the phone advertises v2. */
object DevBatchEncoder : BatchEncoder {
    override fun encode(
        batchId: ByteArray,
        scooterId: ByteArray,
        firstSequence: Long,
        lastSequence: Long,
        kind: Int,
        plaintext: ByteArray,
    ): EncodedBatch = EncodedBatch(DevEnvelope.VERSION, plaintext)
}

/**
 * Encrypts batches end-to-end for the paired phone with
 * [BatchEnvelope] (v2) once provisioning has told the node that the phone
 * understands it ([CompanionConfig.phoneEnvelopeV2]); otherwise falls back to
 * [DevBatchEncoder] so an older phone app keeps syncing.
 *
 * Each new batch gets a fresh ephemeral X25519 keypair and nonce. The planner
 * persists the sealed bytes with the batch, so a retry resends the exact same
 * ciphertext instead of re-encrypting (the contract requires identical
 * retries).
 */
class ConfiguredBatchEncoder(
    private val crypto: SodiumCrypto? = null,
    private val scooterIdentityPrivateKey: ByteArray?,
    private val config: () -> CompanionConfig,
) : BatchEncoder {
    // Lazy: the native libsodium bridge is only needed once a v2-capable phone
    // is configured. Constructing the sync client must never depend on the
    // native library loading successfully.
    private val sodium: SodiumCrypto by lazy(LazyThreadSafetyMode.NONE) {
        crypto ?: SodiumCrypto()
    }
    override fun encode(
        batchId: ByteArray,
        scooterId: ByteArray,
        firstSequence: Long,
        lastSequence: Long,
        kind: Int,
        plaintext: ByteArray,
    ): EncodedBatch {
        val cfg = config()
        val phoneId = cfg.phoneIdBytes()
        val phonePublicKey = cfg.phoneIdentityPublicKeyBytes()
        val privateKey = scooterIdentityPrivateKey
        if (!cfg.phoneEnvelopeV2 || privateKey == null || phoneId == null || phonePublicKey == null) {
            return EncodedBatch(DevEnvelope.VERSION, plaintext)
        }
        val header = BatchEnvelope.Header(
            envelopeVersion = BatchEnvelope.VERSION,
            scooterId = scooterId,
            phoneId = phoneId,
            batchId = batchId,
            firstSequence = firstSequence,
            lastSequence = lastSequence,
            kind = kind,
        )
        val sealed = BatchEnvelope.encrypt(
            crypto = sodium,
            header = header,
            scooterIdentityPrivateKey = privateKey,
            phoneIdentityPublicKey = phonePublicKey,
            plaintext = plaintext,
        )
        return EncodedBatch(BatchEnvelope.VERSION, sealed.toBytes())
    }
}
