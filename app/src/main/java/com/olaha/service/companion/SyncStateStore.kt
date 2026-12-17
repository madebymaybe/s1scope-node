package com.olaha.service.companion

import com.olaha.sync.v1.BatchKind
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.Properties

/**
 * Durable upload state for one `(scooter_id, phone_id)` pair.
 *
 * The queue keeps records until the phone acknowledges them, so this store only
 * tracks *progress*:
 *
 * - [State.uploadedThrough]: highest sequence the relay confirmed with
 *   `RelayStored`. It stops retransmission; it never authorizes deletion.
 * - [State.ackedThrough]: highest sequence covered by an acknowledgement the
 *   client accepted for the reclaim watermark. With the authenticator pending
 *   it only moves when the caller explicitly allows unverified acks.
 * - [State.pending]: the one batch currently in flight. Its `batch_id` and
 *   ciphertext are persisted *before* the first send so every retry is
 *   byte-identical (CONTRACT_SPEC B4) even across a process restart.
 *
 * Layout under [directory]:
 * ```
 * sync-state.properties   counters + pending batch metadata
 * pending-batch.bin       the exact ciphertext of the pending batch
 * ```
 *
 * Writes are crash-safe: the ciphertext is fsynced and atomically renamed
 * before the metadata that references it, and metadata is written through a
 * temp file plus atomic move. A state file that does not parse, or that belongs
 * to a different `(scooter_id, phone_id)`, is ignored: the client restarts from
 * sequence 0 rather than mixing two identities' progress.
 */
class SyncStateStore(
    private val directory: File,
    scooterIdHex: String,
    phoneIdHex: String
) {
    data class PendingBatch(
        val batchId: ByteArray,
        val firstSequence: Long,
        val lastSequence: Long,
        val kind: BatchKind,
        val envelopeVersion: Int,
        val recordCount: Int,
        val ciphertext: ByteArray
    )

    data class State(
        val uploadedThrough: Long = 0,
        val ackedThrough: Long = 0,
        val pending: PendingBatch? = null,
        /** Wall-clock time of the last relay-confirmed upload; 0 when never. */
        val lastUploadedAtMillis: Long = 0,
        /** Wall-clock time of the last accepted phone ack; 0 when never. */
        val lastAckedAtMillis: Long = 0
    )

    private val lock = Any()
    private val identity = "$scooterIdHex/$phoneIdHex"
    private val metaFile = File(directory, META_FILE)
    private val pendingFile = File(directory, PENDING_FILE)
    private var state: State = readLocked()

    val uploadedThrough: Long get() = synchronized(lock) { state.uploadedThrough }

    val ackedThrough: Long get() = synchronized(lock) { state.ackedThrough }

    /** Wall-clock time of the last relay-confirmed upload, or 0 when never. */
    val lastUploadedAtMillis: Long get() = synchronized(lock) { state.lastUploadedAtMillis }

    /** Wall-clock time of the last accepted phone ack, or 0 when never. */
    val lastAckedAtMillis: Long get() = synchronized(lock) { state.lastAckedAtMillis }

    fun pending(): PendingBatch? = synchronized(lock) { state.pending }

    /** Persists the batch payload first, then the metadata that points at it. */
    fun savePending(batch: PendingBatch) = synchronized(lock) {
        directory.mkdirs()
        writeFileAtomically(pendingFile, batch.ciphertext)
        state = state.copy(pending = batch)
        persistLocked()
    }

    /**
     * `RelayStored` received: the relay durably holds this batch. This is not a
     * phone acknowledgement, so the queue is untouched.
     */
    fun markUploaded(
        lastSequence: Long,
        atMillis: Long = System.currentTimeMillis()
    ) = synchronized(lock) {
        if (lastSequence <= state.uploadedThrough && state.pending == null) return@synchronized
        state = state.copy(
            uploadedThrough = maxOf(state.uploadedThrough, lastSequence),
            pending = null,
            lastUploadedAtMillis = atMillis
        )
        persistLocked()
        pendingFile.delete()
    }

    /** Advances the reclaim watermark. Never moves backwards. */
    fun markAcked(
        throughSequence: Long,
        atMillis: Long = System.currentTimeMillis()
    ) = synchronized(lock) {
        if (throughSequence <= state.ackedThrough) return@synchronized
        state = state.copy(
            ackedThrough = throughSequence,
            lastAckedAtMillis = atMillis
        )
        persistLocked()
    }

    /**
     * Advances only the *delivery* cursor on an acknowledgement that is
     * trustworthy enough to stop retransmission but not to reclaim records.
     *
     * Used by the local LAN server: its peer is the paired phone itself
     * (API-key authenticated, no relay in between), but the end-to-end ack
     * authenticator does not exist yet, so the reclaim watermark must not
     * move. Raising `uploadedThrough` stops the planner from re-reading the
     * same range forever, and a covered pending batch is cleared. No
     * ciphertext is ever deleted here.
     */
    fun markDeliveryProgress(throughSequence: Long) = synchronized(lock) {
        if (throughSequence <= state.uploadedThrough && state.pending == null) {
            return@synchronized
        }
        val covered = state.pending?.takeIf { it.lastSequence <= throughSequence }
        state = state.copy(
            uploadedThrough = maxOf(state.uploadedThrough, throughSequence),
            pending = if (covered != null) null else state.pending
        )
        persistLocked()
        if (covered != null) pendingFile.delete()
    }

    fun clearPending() = synchronized(lock) {
        if (state.pending == null) return@synchronized
        state = state.copy(pending = null)
        persistLocked()
        pendingFile.delete()
    }

    // --- persistence ------------------------------------------------------

    private fun readLocked(): State {
        if (!metaFile.exists()) return State()
        return try {
            val properties = Properties()
            FileInputStream(metaFile).use { properties.load(it) }
            if (properties.getProperty(KEY_IDENTITY) != identity) return State()
            val uploaded = properties.getProperty(KEY_UPLOADED)?.toLongOrNull() ?: 0L
            val acked = properties.getProperty(KEY_ACKED)?.toLongOrNull() ?: 0L
            val pending = if (properties.getProperty(KEY_PENDING) == "1") {
                readPendingLocked(properties)
            } else {
                null
            }
            State(
                uploadedThrough = maxOf(0L, uploaded),
                ackedThrough = maxOf(0L, acked),
                pending = pending,
                lastUploadedAtMillis = maxOf(
                    0L,
                    properties.getProperty(KEY_LAST_UPLOADED_AT)?.toLongOrNull() ?: 0L
                ),
                lastAckedAtMillis = maxOf(
                    0L,
                    properties.getProperty(KEY_LAST_ACKED_AT)?.toLongOrNull() ?: 0L
                )
            )
        } catch (_: Exception) {
            // Corrupt state is recoverable: re-upload from the queue.
            State()
        }
    }

    private fun readPendingLocked(properties: Properties): PendingBatch? {
        val batchId = try {
            CompanionEncoding.fromHex(properties.getProperty(KEY_BATCH_ID) ?: return null)
        } catch (_: IllegalArgumentException) {
            return null
        }
        val first = properties.getProperty(KEY_FIRST)?.toLongOrNull() ?: return null
        val last = properties.getProperty(KEY_LAST)?.toLongOrNull() ?: return null
        val kindValue = properties.getProperty(KEY_KIND)?.toIntOrNull() ?: return null
        val envelope = properties.getProperty(KEY_ENVELOPE)?.toIntOrNull() ?: return null
        val count = properties.getProperty(KEY_RECORD_COUNT)?.toIntOrNull() ?: return null
        val expectedBytes = properties.getProperty(KEY_CIPHERTEXT_BYTES)?.toLongOrNull() ?: return null
        if (!pendingFile.isFile || pendingFile.length() != expectedBytes) return null
        val ciphertext = try {
            pendingFile.readBytes()
        } catch (_: Exception) {
            return null
        }
        if (ciphertext.size.toLong() != expectedBytes) return null
        return PendingBatch(
            batchId = batchId,
            firstSequence = first,
            lastSequence = last,
            kind = BatchKind.forNumber(kindValue) ?: BatchKind.BATCH_KIND_TELEMETRY,
            envelopeVersion = envelope,
            recordCount = count,
            ciphertext = ciphertext
        )
    }

    private fun persistLocked() {
        try {
            directory.mkdirs()
            val properties = Properties()
            properties.setProperty(KEY_IDENTITY, identity)
            properties.setProperty(KEY_UPLOADED, state.uploadedThrough.toString())
            properties.setProperty(KEY_ACKED, state.ackedThrough.toString())
            properties.setProperty(KEY_LAST_UPLOADED_AT, state.lastUploadedAtMillis.toString())
            properties.setProperty(KEY_LAST_ACKED_AT, state.lastAckedAtMillis.toString())
            val pending = state.pending
            if (pending == null) {
                properties.setProperty(KEY_PENDING, "0")
            } else {
                properties.setProperty(KEY_PENDING, "1")
                properties.setProperty(KEY_BATCH_ID, CompanionEncoding.toHex(pending.batchId))
                properties.setProperty(KEY_FIRST, pending.firstSequence.toString())
                properties.setProperty(KEY_LAST, pending.lastSequence.toString())
                properties.setProperty(KEY_KIND, pending.kind.number.toString())
                properties.setProperty(KEY_ENVELOPE, pending.envelopeVersion.toString())
                properties.setProperty(KEY_RECORD_COUNT, pending.recordCount.toString())
                properties.setProperty(KEY_CIPHERTEXT_BYTES, pending.ciphertext.size.toString())
            }
            val temp = File(directory, "$META_FILE.tmp")
            FileOutputStream(temp).use { out ->
                properties.store(out, "ola companion sync state")
                out.fd.sync()
            }
            moveAtomically(temp, metaFile)
        } catch (_: Exception) {
            // Metadata is a recovery aid. Failing to persist it must not stop
            // uploads; the next successful write repairs it.
        }
    }

    private fun writeFileAtomically(target: File, bytes: ByteArray) {
        val temp = File(target.parentFile, "${target.name}.tmp")
        FileOutputStream(temp).use { out ->
            out.write(bytes)
            out.fd.sync()
        }
        moveAtomically(temp, target)
    }

    private fun moveAtomically(source: File, target: File) {
        try {
            Files.move(
                source.toPath(), target.toPath(),
                StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE
            )
        } catch (_: Exception) {
            Files.move(source.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
    }

    companion object {
        private const val META_FILE = "sync-state.properties"
        private const val PENDING_FILE = "pending-batch.bin"
        private const val KEY_IDENTITY = "identity"
        private const val KEY_UPLOADED = "uploaded_through"
        private const val KEY_ACKED = "acked_through"
        private const val KEY_LAST_UPLOADED_AT = "last_uploaded_at"
        private const val KEY_LAST_ACKED_AT = "last_acked_at"
        private const val KEY_PENDING = "pending"
        private const val KEY_BATCH_ID = "pending_batch_id"
        private const val KEY_FIRST = "pending_first_sequence"
        private const val KEY_LAST = "pending_last_sequence"
        private const val KEY_KIND = "pending_kind"
        private const val KEY_ENVELOPE = "pending_envelope_version"
        private const val KEY_RECORD_COUNT = "pending_record_count"
        private const val KEY_CIPHERTEXT_BYTES = "pending_ciphertext_bytes"
    }
}
