package com.olaha.service.companion

import com.olaha.protocol.BatchEnvelope
import com.olaha.protocol.DevEnvelope
import com.olaha.protocol.RelayAuth
import com.olaha.protocol.SodiumCrypto
import com.olaha.sync.v1.BatchKind
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

class BatchEncodingTest {

    private val crypto = SodiumCrypto()
    private val phone = RelayAuth.generateKeyPair()
    private val scooter = RelayAuth.generateKeyPair()
    private val phoneId = ByteArray(16) { 3 }

    private fun config(envelopeV2: Boolean) = CompanionConfig(
        phoneIdHex = CompanionEncoding.toHex(phoneId),
        phoneIdentityPublicKeyHex = CompanionEncoding.toHex(phone.publicKey),
        phoneEnvelopeV2 = envelopeV2,
    )

    private val scooterId = ByteArray(16) { 7 }
    private val batchId = ByteArray(16) { 9 }
    private val plaintext = "queued record container".toByteArray()

    @Test
    fun `v2-capable phone gets a BatchEnvelope that only its identity key can open`() {
        val encoder = ConfiguredBatchEncoder(crypto, scooter.privateKey) { config(envelopeV2 = true) }

        val encoded = encoder.encode(
            batchId = batchId,
            scooterId = scooterId,
            firstSequence = 1,
            lastSequence = 4,
            kind = BatchKind.BATCH_KIND_TELEMETRY_VALUE,
            plaintext = plaintext,
        )

        assertEquals(BatchEnvelope.VERSION, encoded.envelopeVersion)
        val header = BatchEnvelope.Header(
            envelopeVersion = BatchEnvelope.VERSION,
            scooterId = scooterId,
            phoneId = phoneId,
            batchId = batchId,
            firstSequence = 1,
            lastSequence = 4,
            kind = BatchKind.BATCH_KIND_TELEMETRY_VALUE,
        )
        val opened = BatchEnvelope.decrypt(
            crypto, header, phone.privateKey, scooter.publicKey, encoded.ciphertext,
        )
        assertArrayEquals(plaintext, opened)
    }

    @Test
    fun `legacy phone keeps the plaintext dev envelope until it advertises v2`() {
        val encoder = ConfiguredBatchEncoder(crypto, scooter.privateKey) { config(envelopeV2 = false) }

        val encoded = encoder.encode(
            batchId = batchId,
            scooterId = scooterId,
            firstSequence = 1,
            lastSequence = 4,
            kind = BatchKind.BATCH_KIND_TELEMETRY_VALUE,
            plaintext = plaintext,
        )

        assertEquals(DevEnvelope.VERSION, encoded.envelopeVersion)
        assertArrayEquals(plaintext, encoded.ciphertext)
    }

    @Test
    fun `missing scooter identity key falls back to the dev envelope`() {
        val encoder = ConfiguredBatchEncoder(crypto, scooterIdentityPrivateKey = null) {
            config(envelopeV2 = true)
        }

        val encoded = encoder.encode(
            batchId, scooterId, 1, 4, BatchKind.BATCH_KIND_TELEMETRY_VALUE, plaintext,
        )

        assertEquals(DevEnvelope.VERSION, encoded.envelopeVersion)
    }
}
