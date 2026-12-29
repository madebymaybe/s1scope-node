package com.olaha.service.companion

import com.google.protobuf.ByteString
import com.olaha.protocol.LiveTelemetryEnvelope
import com.olaha.protocol.ScooterId
import com.olaha.protocol.SodiumCrypto
import com.olaha.sync.v1.LiveTelemetryFrame
import com.olaha.sync.v1.ScooterFrame

/**
 * Builds and sends ephemeral live-telemetry frames (CONTRACT_SPEC §3.6) on an
 * already-authenticated relay stream.
 *
 * Semantics this class exists to protect:
 * - Latest-wins / ephemeral: a frame is handed to the transport once and is
 *   never queued, stored, retried, or acknowledged. If the stream is not
 *   usable the caller simply skips the tick; the durable [RecordQueue]
 *   remains the only source of history.
 * - No sync semantics: [LiveTelemetryFrame.latestSequence] is informational
 *   only (the newest queued sequence at publication time). Nothing here reads
 *   or advances `A_phone`, `A_relay`, or the reclaim watermark `W`, and no
 *   caller may treat a sent live frame as an ack or completeness evidence.
 * - Payload is opaque to the relay. When the paired phone has advertised
 *   envelope v2 (and the scooter identity key + phone identity public key are
 *   available) the payload is `nonce || ChaCha20-Poly1305(JSON)` under the
 *   static-static X25519-derived key ([LiveTelemetryEnvelope]) and
 *   `payload_version` is 2. Otherwise the legacy plaintext UTF-8 JSON
 *   (identical in shape to `GET /api/v1/state`, `payload_version` 1) is sent
 *   so an older phone app keeps working. The payload is never logged.
 *
 * Failure behaviour: [publishOnce] lets provider/transport failures propagate
 * to its caller. [CompanionSyncClient] is that caller and contains them per
 * tick (counts a drop and moves on), so a publisher failure can never cancel
 * batch uploads, command handling, the sampler, or CAN collection.
 *
 * Threading: the transport's `send` is safe to call concurrently with the
 * upload loop (the gRPC transport funnels frames through a channel); this
 * class itself is stateless.
 */
class LiveTelemetryPublisher(
    private val scooterId: ScooterId,
    /** Full state JSON, identical in shape to `GET /api/v1/state`. */
    private val stateJson: () -> String,
    /** Newest queued record sequence; informational only, never a watermark. */
    private val latestSequence: () -> Long,
    private val wallClock: () -> Long = System::currentTimeMillis,
    private val crypto: SodiumCrypto? = null,
    /** Scooter identity private key for live-frame encryption; null = plaintext only. */
    private val scooterIdentityPrivateKey: ByteArray? = null,
    /**
     * Phone identity public key to encrypt for, read per frame. Returns null
     * until the phone has advertised envelope v2 (or when unconfigured), so
     * old phones keep receiving plaintext v1 frames.
     */
    private val phoneIdentityPublicKey: () -> ByteArray? = { null },
) {
    // Lazy: native libsodium is only needed for encrypted frames, never for
    // constructing the publisher (see ConfiguredBatchEncoder).
    private val sodium: SodiumCrypto by lazy(LazyThreadSafetyMode.NONE) {
        crypto ?: SodiumCrypto()
    }

    /**
     * Builds one `ScooterFrame.live_telemetry`. A null/empty [phoneId] means
     * broadcast to every currently-connected phone registered for this
     * scooter (relay drops the frame when none is connected); a non-empty id
     * addresses only that phone. Encryption needs a single recipient, so a
     * broadcast (no phone id) always stays plaintext v1.
     */
    fun buildFrame(phoneId: ByteArray?, sentAtUnixMs: Long = wallClock()): ScooterFrame {
        val sentAt = sentAtUnixMs.coerceAtLeast(0L)
        val sequence = latestSequence().coerceAtLeast(0L)
        val recipient = phoneId ?: ByteArray(0)
        val json = stateJson().toByteArray(Charsets.UTF_8)
        val frame = LiveTelemetryFrame.newBuilder()
            .setScooterId(ByteString.copyFrom(scooterId.bytes))
            .setPhoneId(ByteString.copyFrom(recipient))
            .setSentAtUnixMs(sentAt)
            .setLatestSequence(sequence)
        val privateKey = scooterIdentityPrivateKey
        val phonePublicKey = phoneIdentityPublicKey()
        if (privateKey != null && phonePublicKey != null && recipient.size == 16) {
            val shared = sodium.x25519(privateKey, phonePublicKey)
            val key = LiveTelemetryEnvelope.key(sodium, shared, scooterId.bytes, recipient)
            val header = LiveTelemetryEnvelope.Header(
                payloadVersion = LiveTelemetryEnvelope.PAYLOAD_VERSION,
                scooterId = scooterId.bytes,
                phoneId = recipient,
                sentAtUnixMs = sentAt,
                latestSequence = sequence,
            )
            val payload = LiveTelemetryEnvelope.encrypt(sodium, header, key, json)
            frame
                .setPayload(ByteString.copyFrom(payload))
                .setPayloadVersion(LiveTelemetryEnvelope.PAYLOAD_VERSION)
        } else {
            frame
                .setPayload(ByteString.copyFrom(json))
                .setPayloadVersion(PAYLOAD_VERSION)
        }
        return ScooterFrame.newBuilder().setLiveTelemetry(frame.build()).build()
    }

    /**
     * Builds one frame and hands it to [connection] exactly once. No retry:
     * a newer tick supersedes a failed one (latest-wins). Returns the sent
     * frame so the caller can record its `sent_at_unix_ms` without re-reading
     * the clock.
     */
    suspend fun publishOnce(connection: RelayConnection, phoneId: ByteArray?): ScooterFrame {
        val frame = buildFrame(phoneId)
        connection.send(frame)
        return frame
    }

    companion object {
        /** Plaintext payload v1: UTF-8 JSON shaped like `GET /api/v1/state`. */
        const val PAYLOAD_VERSION = LiveTelemetryEnvelope.PLAINTEXT_PAYLOAD_VERSION
    }
}
