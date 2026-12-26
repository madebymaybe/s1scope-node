package com.olaha.service.companion

import com.google.protobuf.ByteString
import com.olaha.protocol.DevEnvelope
import com.olaha.protocol.RecordCodec
import com.olaha.protocol.RecordKind
import com.olaha.protocol.TelemetryRecord
import com.olaha.sync.v1.BatchKind
import com.olaha.sync.v1.PhoneStored

/**
 * Reads queued records for upload. Implemented by [QueueRecordSource]; faked in
 * tests so batching and watermark logic can be tested without disk I/O.
 */
interface RecordSource {
    /**
     * Returns the next uploadable records after [fromExclusive], in sequence
     * order, bounded by both [maxRecords] and [maxBytes] (at least one record is
     * returned when one is available). Records are contiguous and all of one
     * [RecordKind].
     */
    fun readBatch(fromExclusive: Long, maxRecords: Int, maxBytes: Long): List<TelemetryRecord>

    /** Deletes records with sequence <= [sequence]. Returns the effective watermark. */
    fun ackThrough(sequence: Long): Long

    /**
     * Newest queued record sequence, or 0 when nothing was ever queued.
     * Informational only (live telemetry `latest_sequence`): reading it must
     * never advance, or be treated as, any ack/reclaim watermark.
     */
    fun newestSequence(): Long = 0

    fun depth(): Long = 0
}

/** Adapts the durable [RecordQueue] to [RecordSource]. */
class QueueRecordSource(private val queue: RecordQueue) : RecordSource {

    override fun readBatch(
        fromExclusive: Long,
        maxRecords: Int,
        maxBytes: Long
    ): List<TelemetryRecord> {
        if (maxRecords <= 0) return emptyList()
        val raw = queue.readRecords(fromExclusive, maxRecords)
        if (raw.isEmpty()) return emptyList()
        val selected = ArrayList<TelemetryRecord>(raw.size)
        var bytes = 0L
        var kind: RecordKind? = null
        var previous = 0L
        for (record in raw) {
            val size = RecordCodec.encodeFrame(record).size
            if (selected.isNotEmpty()) {
                // One batch carries one kind and one contiguous range so the
                // outer [first_sequence, last_sequence] is honest (B14/B10).
                if (record.kind != kind) break
                if (record.sequence != previous + 1) break
                if (bytes + size > maxBytes) break
            }
            kind = record.kind
            previous = record.sequence
            bytes += size
            selected.add(record)
        }
        return selected
    }

    override fun ackThrough(sequence: Long): Long = queue.ackThrough(sequence)

    override fun newestSequence(): Long = queue.newestSequence()

    override fun depth(): Long = queue.depth()
}

/**
 * Verifies the phone's end-to-end acknowledgement authenticator (ADR-0004 T1).
 *
 * No authenticator construction exists yet (pending security review), so the
 * default never accepts an ack. A real implementation is added together with
 * the phone-side signing work; it must verify the tag under the phone's
 * identity key for `(scooter_id, phone_id, through_sequence)`.
 */
fun interface AckVerifier {
    fun verify(ack: PhoneStored): Boolean

    companion object {
        val Unverifiable = AckVerifier { false }
    }
}

internal data class AckOutcome(
    val verified: Boolean = false,
    val retained: Boolean = false,
    val deleted: Boolean = false,
    val ignored: Boolean = false
)

/**
 * Applies a relay-forwarded `PhoneStored` to the reclaim watermark.
 *
 * Default policy: an ack that cannot be authenticated is **retained** as
 * advisory only and the queue is untouched (ADR-0004 T3/C11). Deletion of
 * unverified acks is possible only when the caller enables the documented
 * dev-only flag, which deliberately violates that invariant.
 */
internal class SyncAckHandler(
    private val state: SyncStateStore,
    private val records: RecordSource,
    private val verifier: AckVerifier,
    private val allowUnverifiedDeletion: () -> Boolean,
    /**
     * Advance the delivery cursor (never the reclaim watermark, never a
     * deletion) on an unverified ack. Only the local LAN server enables it:
     * its peer is the phone itself, with no untrusted relay in between.
     */
    private val advanceDeliveryOnUnverifiedAck: Boolean = false
) {
    fun handle(ack: PhoneStored, phoneId: ByteArray): AckOutcome {
        // Single-phone fleet for now: anything for another recipient is ignored.
        if (!ack.phoneId.isEmpty && !ack.phoneId.equals(ByteString.copyFrom(phoneId))) {
            return AckOutcome(ignored = true)
        }
        if (ack.throughSequence <= state.ackedThrough) return AckOutcome()

        if (verifier.verify(ack)) {
            state.markAcked(ack.throughSequence)
            records.ackThrough(ack.throughSequence)
            return AckOutcome(verified = true)
        }
        if (!allowUnverifiedDeletion()) {
            if (advanceDeliveryOnUnverifiedAck) {
                // Delivery bookkeeping only: stops resending a batch the
                // phone says it stored, without reclaiming any record.
                state.markDeliveryProgress(ack.throughSequence)
            }
            return AckOutcome(retained = true)
        }

        // DEV ONLY: bound the damage an untrusted relay can do by never
        // deleting past what this client actually uploaded.
        val bounded = minOf(ack.throughSequence, state.uploadedThrough)
        if (bounded <= state.ackedThrough) return AckOutcome(retained = true)
        state.markAcked(bounded)
        records.ackThrough(bounded)
        return AckOutcome(deleted = true)
    }
}

/**
 * Chooses the next batch to upload: resumes the persisted in-flight batch when
 * there is one, otherwise reads from the queue and persists the new batch
 * (with its stable `batch_id`) before it is ever sent.
 */
internal class SyncBatchPlanner(
    private val records: RecordSource,
    private val state: SyncStateStore,
    private val randomBytes: (Int) -> ByteArray,
    /** Seals the plaintext record container; default keeps the legacy dev envelope. */
    private val encoder: BatchEncoder = DevBatchEncoder,
) {
    fun next(maxRecords: Int, maxBytes: Long): SyncStateStore.PendingBatch? {
        val pending = state.pending()
        if (pending != null) {
            if (pending.lastSequence <= state.ackedThrough) {
                state.clearPending()
            } else {
                return pending
            }
        }
        val from = maxOf(state.uploadedThrough, state.ackedThrough)
        val selected = records.readBatch(from, maxRecords, maxBytes)
        if (selected.isEmpty()) return null
        val first = selected.first()
        val batchId = randomBytes(BATCH_ID_BYTES)
        val isGap = first.kind == RecordKind.GAP
        val kind = if (isGap) BatchKind.BATCH_KIND_GAP else BatchKind.BATCH_KIND_TELEMETRY
        val kindNumber = if (isGap) BatchKind.BATCH_KIND_GAP_VALUE else BatchKind.BATCH_KIND_TELEMETRY_VALUE
        val plaintext = DevEnvelope.encode(selected)
        val encoded = encoder.encode(
            batchId = batchId,
            scooterId = first.scooterId.bytes,
            firstSequence = first.sequence,
            lastSequence = selected.last().sequence,
            kind = kindNumber,
            plaintext = plaintext,
        )
        val batch = SyncStateStore.PendingBatch(
            batchId = batchId,
            firstSequence = first.sequence,
            lastSequence = selected.last().sequence,
            kind = kind,
            envelopeVersion = encoded.envelopeVersion,
            recordCount = selected.size,
            ciphertext = encoded.ciphertext
        )
        state.savePending(batch)
        return batch
    }

    companion object {
        /** 16 random bytes, as recommended by CONTRACT_SPEC B3 (no length is assumed). */
        const val BATCH_ID_BYTES = 16
    }
}
