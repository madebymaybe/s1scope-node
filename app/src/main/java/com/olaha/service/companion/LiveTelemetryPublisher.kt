package com.olaha.service.companion

import com.google.protobuf.ByteString
import com.olaha.protocol.ScooterId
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
 * - Payload v1 is opaque to the relay: UTF-8 JSON identical in shape to
 *   `GET /api/v1/state`, i.e. exactly what `StateStore.json()` produces
 *   (including GPS `latitude`/`longitude` when a fix has been applied).
 *   The payload is never logged.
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
    private val wallClock: () -> Long = System::currentTimeMillis
) {
    /**
     * Builds one `ScooterFrame.live_telemetry`. A null/empty [phoneId] means
     * broadcast to every currently-connected phone registered for this
     * scooter (relay drops the frame when none is connected); a non-empty id
     * addresses only that phone.
     */
    fun buildFrame(phoneId: ByteArray?, sentAtUnixMs: Long = wallClock()): ScooterFrame =
        ScooterFrame.newBuilder()
            .setLiveTelemetry(
                LiveTelemetryFrame.newBuilder()
                    .setScooterId(ByteString.copyFrom(scooterId.bytes))
                    .setPhoneId(ByteString.copyFrom(phoneId ?: ByteArray(0)))
                    .setSentAtUnixMs(sentAtUnixMs.coerceAtLeast(0L))
                    .setLatestSequence(latestSequence().coerceAtLeast(0L))
                    .setPayload(ByteString.copyFrom(stateJson().toByteArray(Charsets.UTF_8)))
                    .setPayloadVersion(PAYLOAD_VERSION)
                    .build()
            )
            .build()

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
        /** Payload v1: UTF-8 JSON shaped like `GET /api/v1/state`. */
        const val PAYLOAD_VERSION = 1
    }
}
