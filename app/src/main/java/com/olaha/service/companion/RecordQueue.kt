package com.olaha.service.companion

import com.olaha.protocol.GapReason
import com.olaha.protocol.RecordCodec
import com.olaha.protocol.RecordFormat
import com.olaha.protocol.RecordFormatException
import com.olaha.protocol.RecordKind
import com.olaha.protocol.RecordPayload
import com.olaha.protocol.ScooterId
import com.olaha.protocol.TelemetryRecord
import java.io.BufferedInputStream
import java.io.Closeable
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.Properties
import java.util.zip.CRC32

/** Inclusive range of sequence numbers. */
data class SequenceRange(val first: Long, val last: Long) {
    init {
        require(first >= 1) { "sequence ranges start at 1" }
        require(last >= first) { "range end must be >= range start" }
    }

    val count: Long get() = last - first + 1

    fun isAdjacentOrOverlapping(other: SequenceRange): Boolean =
        other.first <= last + 1 && first <= other.last + 1
}

sealed class AppendResult {
    data class Stored(val sequence: Long, val bytes: Int) : AppendResult()
    /** The record did not fit; a gap record accounts for its sequence instead. */
    data class Dropped(val sequence: Long) : AppendResult()
    data class Failed(val reason: String) : AppendResult()
}

/** Where the sampler writes. Implemented by [RecordQueue]; faked in tests. */
interface RecordSink {
    fun append(
        kind: RecordKind,
        payload: RecordPayload,
        wallClockMillis: Long,
        monotonicNanos: Long
    ): AppendResult

    fun depth(): Long = 0
}

data class QueueStatus(
    val bytes: Long,
    val recordCount: Long,
    /** Records still stored but not yet acknowledged by the phone. */
    val pendingRecords: Long,
    val segmentCount: Int,
    val oldestSequence: Long?,
    val newestSequence: Long,
    val oldestWallClockMillis: Long?,
    val oldestRecordAgeMillis: Long?,
    val ackThrough: Long,
    val evictedRanges: List<SequenceRange>,
    val droppedRanges: List<SequenceRange>,
    val pendingGap: SequenceRange?,
    val appendFailures: Long,
    val closed: Boolean
)

/**
 * Append-only segmented record store with restart recovery.
 *
 * Layout under [directory]:
 * ```
 * seg-000001.log   frames as produced by RecordCodec.encodeFrame
 * seg-000002.log
 * queue.meta       next sequence, ack watermark, outstanding gap ranges
 * ```
 *
 * Invariants:
 * - Sequences are assigned here, start at 1, and are never reused for a
 *   different record. `queue.meta.nextSequence` is persisted before any
 *   segment is deleted so recovery can never move the counter backwards.
 * - A partial tail frame (power loss, failed write) is truncated on recovery.
 * - At the cap the oldest whole segments are evicted and an explicit gap record
 *   is queued for the lost range. With eviction disabled, a sample is dropped
 *   and accounted for with a gap record instead of crashing.
 * - When [retentionMillis] is positive, whole segments whose newest record is
 *   older than the retention window are evicted through the same path, with a
 *   `retention_expired` gap record. Nothing is ever dropped without a gap.
 * - All I/O happens on the caller's thread inside this lock. Callers
 *   (the sampler) run on a background dispatcher, never on the CAN collector.
 */
class RecordQueue(
    private val directory: File,
    private val scooterId: ScooterId,
    private val capBytes: Long = CompanionConfig.DEFAULT_QUEUE_CAP_BYTES,
    private val evictionAllowed: Boolean = true,
    /** Retention window; [NO_RETENTION] keeps records until the byte cap evicts them. */
    private val retentionMillis: Long = NO_RETENTION,
    private val fsyncOnAppend: Boolean = true,
    private val maxSegmentBytes: Long = DEFAULT_SEGMENT_BYTES,
    private val wallClock: () -> Long = System::currentTimeMillis,
    private val monotonicClock: () -> Long = System::nanoTime,
    private val openWriter: (File) -> SegmentWriter = { FileSegmentWriter(it) }
) : RecordSink, Closeable {

    private val lock = Any()
    private val segments = ArrayList<Segment>()
    private var active: Segment? = null
    private var activeWriter: SegmentWriter? = null
    private var nextSequence = 1L
    private var ackThrough = 0L
    private var totalBytes = 0L
    private var totalRecords = 0L
    private val evictedRanges = ArrayList<SequenceRange>()
    private val droppedRanges = ArrayList<SequenceRange>()
    private val pendingGaps = ArrayList<PendingGap>()
    private var appendFailures = 0L
    private var closed = false
    private var nextSegmentIndex = 1
    /** Records at or below [ackThrough] that still sit in a partly acked segment. */
    private var ackedStoredRecords = 0L

    private val metaFile get() = File(directory, META_FILE)

    init {
        require(capBytes > 0) { "cap must be positive" }
        require(maxSegmentBytes > 0) { "segment size must be positive" }
        recoverLocked()
    }

    // --- public API -------------------------------------------------------

    override fun append(
        kind: RecordKind,
        payload: RecordPayload,
        wallClockMillis: Long,
        monotonicNanos: Long
    ): AppendResult = synchronized(lock) {
        if (closed) return AppendResult.Failed("queue is closed")
        try {
            // Retry gaps left over from an earlier eviction/drop first. This may
            // consume sequence numbers, so read the counter only afterwards.
            flushPendingGapsLocked()
            // Enforce the time-based retention before the byte cap: both evict
            // through the same path and both leave explicit gap records.
            if (retentionMillis > NO_RETENTION) {
                enforceRetentionLocked()
                flushPendingGapsLocked()
            }

            var sequence = nextSequence
            var frame = encode(sequence, kind, payload, wallClockMillis, monotonicNanos)

            // Keep GAP_RESERVE_BYTES free so an explicit gap record always fits
            // even when eviction is disabled.
            if (totalBytes + frame.size + GAP_RESERVE_BYTES > capBytes) {
                if (evictionAllowed) {
                    evictLocked(frame.size + GAP_RESERVE_BYTES)
                    flushPendingGapsLocked()
                }
                sequence = nextSequence
                frame = encode(sequence, kind, payload, wallClockMillis, monotonicNanos)
                if (totalBytes + frame.size + GAP_RESERVE_BYTES > capBytes) {
                    addRange(droppedRanges, SequenceRange(sequence, sequence))
                    addPendingGap(SequenceRange(sequence, sequence), GapReason.BACKPRESSURE_DROP)
                    if (!flushPendingGapsLocked()) persistMetaLocked()
                    return AppendResult.Dropped(sequence)
                }
            }

            writeRecordLocked(sequence, wallClockMillis, frame)
            nextSequence = sequence + 1
            AppendResult.Stored(sequence, frame.size)
        } catch (error: IOException) {
            appendFailures++
            AppendResult.Failed(error.message ?: "I/O error")
        } catch (error: RecordFormatException) {
            appendFailures++
            AppendResult.Failed(error.message ?: "encoding error")
        } catch (error: IllegalArgumentException) {
            appendFailures++
            AppendResult.Failed(error.message ?: "invalid record")
        }
    }

    override fun depth(): Long = synchronized(lock) { totalRecords }

    /**
     * Newest sequence ever assigned to a stored record (0 when none), matching
     * [QueueStatus.newestSequence]. Read-only and informational: it advances
     * no watermark and authorizes no deletion.
     */
    fun newestSequence(): Long = synchronized(lock) {
        segments.lastOrNull { !it.isEmpty }?.lastSequence ?: (nextSequence - 1)
    }

    /**
     * Records with sequence <= [sequence] are acknowledged and deleted.
     * Only whole segments are deleted; a partially acknowledged segment stays
     * until a later acknowledgement or eviction covers it.
     *
     * @return the effective watermark.
     */
    fun ackThrough(sequence: Long): Long = synchronized(lock) {
        if (sequence <= ackThrough) return ackThrough
        ackThrough = minOf(sequence, nextSequence - 1)
        // Persist the counter before deleting anything: a crash between the
        // two must not allow sequence reuse after restart.
        persistMetaLocked()
        val iterator = segments.iterator()
        while (iterator.hasNext()) {
            val segment = iterator.next()
            if (segment.isEmpty || segment.lastSequence > ackThrough) continue
            if (segment === active) {
                closeActiveWriterLocked()
                active = null
            }
            iterator.remove()
            totalBytes -= segment.bytes
            totalRecords -= segment.recordCount
            segment.file.delete()
        }
        recountAckedStoredLocked()
        ackThrough
    }

    fun status(): QueueStatus = synchronized(lock) {
        val oldest = segments.firstOrNull { !it.isEmpty }
        val newest = segments.lastOrNull { !it.isEmpty }
        QueueStatus(
            bytes = totalBytes,
            recordCount = totalRecords,
            pendingRecords = (totalRecords - ackedStoredRecords).coerceAtLeast(0),
            segmentCount = segments.size,
            oldestSequence = oldest?.firstSequence,
            newestSequence = newest?.lastSequence ?: (nextSequence - 1),
            oldestWallClockMillis = oldest?.oldestWallMillis,
            oldestRecordAgeMillis = oldest?.oldestWallMillis?.let {
                maxOf(0L, wallClock() - it)
            },
            ackThrough = ackThrough,
            evictedRanges = evictedRanges.toList(),
            droppedRanges = droppedRanges.toList(),
            pendingGap = pendingGaps.firstOrNull()?.range,
            appendFailures = appendFailures,
            closed = closed
        )
    }

    /** Reads stored records in sequence order. Used by tests and the future sync layer. */
    fun readRecords(fromExclusive: Long = 0L, limit: Int = Int.MAX_VALUE): List<TelemetryRecord> =
        synchronized(lock) {
            val out = ArrayList<TelemetryRecord>()
            for (segment in segments) {
                if (out.size >= limit) break
                if (segment.isEmpty || segment.lastSequence <= fromExclusive) continue
                readSegment(segment.file) { record ->
                    if (record.sequence > fromExclusive) out.add(record)
                    out.size < limit
                }
            }
            out
        }

    override fun close() {
        synchronized(lock) {
            if (closed) return
            try {
                runCatching { activeWriter?.sync() }
                closeActiveWriterLocked()
                persistMetaLocked()
            } finally {
                closed = true
            }
        }
    }

    // --- append internals -------------------------------------------------

    private fun encode(
        sequence: Long,
        kind: RecordKind,
        payload: RecordPayload,
        wall: Long,
        monotonic: Long
    ): ByteArray = RecordCodec.encodeFrame(
        TelemetryRecord(kind, scooterId, sequence, monotonic, wall, payload)
    )

    private fun writeRecordLocked(
        sequence: Long,
        wall: Long,
        frame: ByteArray
    ) {
        ensureActiveSegmentLocked()
        val segment = active ?: throw IOException("no active segment")
        val writer = activeWriter ?: throw IOException("no active writer")
        val offset = segment.bytes
        try {
            writer.write(frame, 0, frame.size)
            if (fsyncOnAppend) writer.sync()
        } catch (error: IOException) {
            runCatching { writer.truncate(offset) }
            closeActiveWriterLocked()
            throw error
        }
        segment.bytes += frame.size
        segment.recordCount++
        segment.firstSequence = minOf(segment.firstSequence, sequence)
        segment.lastSequence = maxOf(segment.lastSequence, sequence)
        if (segment.oldestWallMillis == null) segment.oldestWallMillis = wall
        segment.newestWallMillis = maxOf(segment.newestWallMillis ?: Long.MIN_VALUE, wall)
        totalBytes += frame.size
        totalRecords++
    }

    private fun ensureActiveSegmentLocked() {
        val current = active
        if (current == null || (current.bytes >= maxSegmentBytes && !current.isEmpty)) {
            closeActiveWriterLocked()
            val index = nextSegmentIndex++
            active = Segment(File(directory, segmentName(index)), index)
                .also { segments.add(it) }
        }
        if (activeWriter == null) {
            val segment = active ?: return
            val writer = openWriter(segment.file)
            // Heal a partial write left behind by a failed append.
            if (writer.length() > segment.bytes) writer.truncate(segment.bytes)
            activeWriter = writer
        }
    }

    private fun closeActiveWriterLocked() {
        runCatching { activeWriter?.close() }
        activeWriter = null
    }

    // --- eviction and gaps ------------------------------------------------

    /** Byte-cap eviction: frees at least [neededBytes] by dropping the oldest segments. */
    private fun evictLocked(neededBytes: Long) {
        val victims = ArrayList<Segment>()
        var projected = totalBytes
        for (segment in segments) {
            if (projected + neededBytes <= capBytes) break
            if (segment === active || segment.isEmpty) continue
            victims.add(segment)
            projected -= segment.bytes
        }
        evictVictimsLocked(victims, GapReason.QUEUE_EVICTION)
    }

    /**
     * Retention eviction: drops whole segments whose newest record is older than
     * the retention window. The active segment is spared because it holds the
     * newest writes; at most one segment of expired records outlives the window.
     */
    private fun enforceRetentionLocked() {
        if (retentionMillis <= NO_RETENTION) return
        val cutoff = wallClock() - retentionMillis
        val victims = ArrayList<Segment>()
        for (segment in segments) {
            if (segment === active || segment.isEmpty) continue
            val newest = segment.newestWallMillis ?: continue
            if (newest < cutoff) victims.add(segment)
        }
        evictVictimsLocked(victims, GapReason.RETENTION_EXPIRED)
    }

    /**
     * The single eviction path shared by the byte cap and retention. Every
     * evicted range gets an explicit gap record of [reason] and the metadata is
     * durable before any bytes are deleted, so nothing disappears silently.
     */
    private fun evictVictimsLocked(victims: List<Segment>, reason: GapReason) {
        if (victims.isEmpty()) return
        for (segment in victims) {
            val range = SequenceRange(segment.firstSequence, segment.lastSequence)
            addRange(evictedRanges, range)
            addPendingGap(range, reason)
        }
        // Durable counter + pending gap before the bytes disappear.
        persistMetaLocked()
        for (segment in victims) deleteSegmentLocked(segment)
    }

    private fun deleteSegmentLocked(segment: Segment) {
        if (segment === active) {
            closeActiveWriterLocked()
            active = null
        }
        segments.remove(segment)
        totalBytes -= segment.bytes
        totalRecords -= segment.recordCount
        segment.file.delete()
    }

    private fun addPendingGap(range: SequenceRange, reason: GapReason) {
        val index = pendingGaps.indexOfFirst {
            it.reason == reason && it.range.isAdjacentOrOverlapping(range)
        }
        if (index >= 0) {
            val existing = pendingGaps[index].range
            pendingGaps[index] = PendingGap(
                SequenceRange(minOf(existing.first, range.first), maxOf(existing.last, range.last)),
                reason
            )
        } else {
            pendingGaps.add(PendingGap(range, reason))
        }
    }

    /** Writes as many outstanding gap records as fit. Never throws. */
    private fun flushPendingGapsLocked(): Boolean {
        var wroteAny = false
        while (pendingGaps.isNotEmpty()) {
            val gap = pendingGaps[0]
            val sequence = nextSequence
            val wall = wallClock()
            val monotonic = monotonicClock()
            val payload = RecordPayload.Gap(gap.range.first, gap.range.last, gap.reason)
            val frame = try {
                encode(sequence, RecordKind.GAP, payload, wall, monotonic)
            } catch (_: RecordFormatException) {
                pendingGaps.removeAt(0)
                continue
            }
            if (totalBytes + frame.size > capBytes) {
                if (!evictionAllowed) return wroteAny
                evictLocked(frame.size.toLong())
                if (totalBytes + frame.size > capBytes) return wroteAny
                // evictLocked may have queued more gaps; retry from the front.
                continue
            }
            try {
                writeRecordLocked(sequence, wall, frame)
            } catch (_: IOException) {
                appendFailures++
                return wroteAny
            }
            nextSequence = sequence + 1
            pendingGaps.removeAt(0)
            wroteAny = true
        }
        return wroteAny
    }

    private fun addRange(list: MutableList<SequenceRange>, range: SequenceRange) {
        val last = list.lastOrNull()
        if (last != null && last.isAdjacentOrOverlapping(range)) {
            list[list.size - 1] = SequenceRange(
                minOf(last.first, range.first),
                maxOf(last.last, range.last)
            )
        } else {
            list.add(range)
        }
        while (list.size > MAX_TRACKED_RANGES) list.removeAt(0)
    }

    // --- recovery ---------------------------------------------------------

    private fun recoverLocked() {
        directory.mkdirs()
        val meta = readMetaLocked()
        nextSequence = meta.nextSequence
        ackThrough = meta.ackThrough
        evictedRanges.addAll(meta.evictedRanges)
        droppedRanges.addAll(meta.droppedRanges)
        pendingGaps.addAll(meta.pendingGaps)

        val files = directory.listFiles { file ->
            file.isFile && file.name.startsWith(SEGMENT_PREFIX) && file.name.endsWith(SEGMENT_SUFFIX)
        }?.sortedBy { it.name } ?: emptyList()

        var previousLast = 0L
        for (file in files) {
            val index = parseSegmentIndex(file.name) ?: continue
            val segment = Segment(file, index)
            val validLength = scanSegment(file, segment)
            if (validLength < file.length()) {
                // Truncate a partial/corrupt tail frame.
                RandomAccessFile(file, "rw").use { it.setLength(validLength) }
            }
            if (segment.isEmpty) {
                file.delete()
            } else {
                // A hole between segments (lost/corrupt file) is explicit, not silent.
                val holeStart = maxOf(ackThrough, previousLast) + 1
                if (segment.firstSequence > holeStart) {
                    addPendingGap(
                        SequenceRange(holeStart, segment.firstSequence - 1),
                        GapReason.RECOVERY_TRUNCATED
                    )
                }
                segments.add(segment)
                previousLast = maxOf(previousLast, segment.lastSequence)
            }
            nextSegmentIndex = maxOf(nextSegmentIndex, index + 1)
        }

        totalBytes = segments.sumOf { it.bytes }
        totalRecords = segments.sumOf { it.recordCount }
        val maxStored = segments.maxOfOrNull { it.lastSequence } ?: 0L
        // Never move backwards and never reuse a stored sequence.
        nextSequence = maxOf(nextSequence, maxStored + 1)
        ackThrough = ackThrough.coerceAtMost(nextSequence - 1)
        // Sequences assigned before a crash but lost with a truncated tail are
        // accounted for with an explicit gap record instead of a silent hole.
        val floor = maxOf(ackThrough, previousLast)
        if (nextSequence - 1 > floor) {
            addPendingGap(SequenceRange(floor + 1, nextSequence - 1), GapReason.RECOVERY_TRUNCATED)
        }
        if (pendingGaps.isNotEmpty()) {
            flushPendingGapsLocked()
            persistMetaLocked()
        }
        recountAckedStoredLocked()
        // A device that was off past the retention window evicts on boot through
        // the same path as at runtime, with explicit gap records.
        if (retentionMillis > NO_RETENTION) {
            enforceRetentionLocked()
            if (flushPendingGapsLocked()) persistMetaLocked()
        }
    }

    /**
     * Counts records at or below [ackThrough] that still sit in the oldest
     * (partly acked) segment. Acknowledgement deletes whole segments, so only
     * that one segment can hold already-acked records. Keeps [QueueStatus]
     * cheap: one bounded scan per ack, not per status read.
     */
    private fun recountAckedStoredLocked() {
        ackedStoredRecords = 0
        val oldest = segments.firstOrNull { !it.isEmpty } ?: return
        if (oldest.firstSequence > ackThrough) return
        readSegment(oldest.file) { record ->
            if (record.sequence <= ackThrough) {
                ackedStoredRecords++
                true
            } else {
                false
            }
        }
    }

    /**
     * Scans one segment, filling its stats. Returns the length of the valid
     * prefix; anything after it is a partial or corrupt tail and is truncated.
     */
    private fun scanSegment(file: File, segment: Segment): Long {
        var valid = 0L
        try {
            BufferedInputStream(FileInputStream(file)).use { input ->
                val header = ByteArray(RecordFormat.FRAME_HEADER_BYTES)
                while (true) {
                    if (readFully(input, header, 0, header.size) < header.size) break
                    val buffer = ByteBuffer.wrap(header).order(ByteOrder.BIG_ENDIAN)
                    val length = buffer.int
                    val expectedCrc = buffer.int
                    if (length !in 1..RecordFormat.MAX_BODY_BYTES) break
                    val body = ByteArray(length)
                    if (readFully(input, body, 0, length) < length) break
                    val actualCrc = CRC32().apply { update(body) }.value.toInt()
                    if (actualCrc != expectedCrc) break
                    val record = try {
                        RecordCodec.decodeBody(body)
                    } catch (_: RecordFormatException) {
                        break
                    }
                    if (segment.recordCount > 0 && record.sequence <= segment.lastSequence) {
                        break
                    }
                    segment.firstSequence = minOf(segment.firstSequence, record.sequence)
                    segment.lastSequence = maxOf(segment.lastSequence, record.sequence)
                    segment.recordCount++
                    if (segment.oldestWallMillis == null) {
                        segment.oldestWallMillis = record.wallClockMillis
                    }
                    segment.newestWallMillis = maxOf(
                        segment.newestWallMillis ?: Long.MIN_VALUE,
                        record.wallClockMillis
                    )
                    valid += header.size + length
                }
            }
        } catch (_: IOException) {
            // Keep the valid prefix scanned so far.
        }
        segment.bytes = valid
        return valid
    }

    private fun readSegment(file: File, consume: (TelemetryRecord) -> Boolean) {
        try {
            BufferedInputStream(FileInputStream(file)).use { input ->
                val header = ByteArray(RecordFormat.FRAME_HEADER_BYTES)
                while (true) {
                    if (readFully(input, header, 0, header.size) < header.size) break
                    val buffer = ByteBuffer.wrap(header).order(ByteOrder.BIG_ENDIAN)
                    val length = buffer.int
                    val expectedCrc = buffer.int
                    if (length !in 1..RecordFormat.MAX_BODY_BYTES) break
                    val body = ByteArray(length)
                    if (readFully(input, body, 0, length) < length) break
                    val actualCrc = CRC32().apply { update(body) }.value.toInt()
                    if (actualCrc != expectedCrc) break
                    val record = try {
                        RecordCodec.decodeBody(body)
                    } catch (_: RecordFormatException) {
                        break
                    }
                    if (!consume(record)) break
                }
            }
        } catch (_: IOException) {
            // Reading a damaged tail simply ends the iteration.
        }
    }

    private fun readFully(input: InputStream, buffer: ByteArray, offset: Int, length: Int): Int {
        var read = 0
        while (read < length) {
            val count = input.read(buffer, offset + read, length - read)
            if (count <= 0) break
            read += count
        }
        return read
    }

    // --- metadata ---------------------------------------------------------

    private data class PendingGap(val range: SequenceRange, val reason: GapReason)

    private data class Meta(
        val nextSequence: Long = 1,
        val ackThrough: Long = 0,
        val evictedRanges: List<SequenceRange> = emptyList(),
        val droppedRanges: List<SequenceRange> = emptyList(),
        val pendingGaps: List<PendingGap> = emptyList()
    )

    private fun readMetaLocked(): Meta {
        if (!metaFile.exists()) return Meta()
        return try {
            val properties = Properties()
            FileInputStream(metaFile).use { properties.load(it) }
            Meta(
                nextSequence = properties.getProperty(KEY_NEXT_SEQUENCE)?.toLongOrNull() ?: 1,
                ackThrough = properties.getProperty(KEY_ACK_THROUGH)?.toLongOrNull() ?: 0,
                evictedRanges = parseRanges(properties.getProperty(KEY_EVICTED)),
                droppedRanges = parseRanges(properties.getProperty(KEY_DROPPED)),
                pendingGaps = parsePendingGaps(properties.getProperty(KEY_PENDING_GAPS))
            )
        } catch (_: Exception) {
            Meta()
        }
    }

    private fun persistMetaLocked() {
        try {
            directory.mkdirs()
            val properties = Properties()
            properties.setProperty(KEY_NEXT_SEQUENCE, nextSequence.toString())
            properties.setProperty(KEY_ACK_THROUGH, ackThrough.toString())
            properties.setProperty(KEY_EVICTED, formatRanges(evictedRanges))
            properties.setProperty(KEY_DROPPED, formatRanges(droppedRanges))
            properties.setProperty(KEY_PENDING_GAPS, formatPendingGaps(pendingGaps))
            val temp = File(directory, "$META_FILE.tmp")
            FileOutputStream(temp).use { out ->
                properties.store(out, "ola companion queue metadata")
                out.fd.sync()
            }
            try {
                Files.move(
                    temp.toPath(), metaFile.toPath(),
                    StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE
                )
            } catch (_: Exception) {
                Files.move(temp.toPath(), metaFile.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
        } catch (_: IOException) {
            // Metadata is a recovery aid; failing to persist it must not crash
            // telemetry. The next successful persist repairs it.
        }
    }

    private fun formatRanges(ranges: List<SequenceRange>): String =
        ranges.joinToString(",") { "${it.first}-${it.last}" }

    private fun parseRanges(value: String?): List<SequenceRange> {
        if (value.isNullOrBlank()) return emptyList()
        return value.split(',').mapNotNull { part ->
            val pieces = part.trim().split('-')
            if (pieces.size != 2) return@mapNotNull null
            val first = pieces[0].toLongOrNull() ?: return@mapNotNull null
            val last = pieces[1].toLongOrNull() ?: return@mapNotNull null
            try {
                SequenceRange(first, last)
            } catch (_: IllegalArgumentException) {
                null
            }
        }
    }

    private fun formatPendingGaps(gaps: List<PendingGap>): String =
        gaps.joinToString(",") { "${it.reason.code}:${it.range.first}-${it.range.last}" }

    private fun parsePendingGaps(value: String?): List<PendingGap> {
        if (value.isNullOrBlank()) return emptyList()
        return value.split(',').mapNotNull { part ->
            val pieces = part.trim().split(':')
            if (pieces.size != 2) return@mapNotNull null
            val reason = GapReason.fromCode(pieces[0].toIntOrNull() ?: return@mapNotNull null)
                ?: return@mapNotNull null
            val range = parseRanges(pieces[1]).firstOrNull() ?: return@mapNotNull null
            PendingGap(range, reason)
        }
    }

    // --- segment model ----------------------------------------------------

    private class Segment(val file: File, val index: Int) {
        var firstSequence = Long.MAX_VALUE
        var lastSequence = 0L
        var bytes = 0L
        var recordCount = 0L
        var oldestWallMillis: Long? = null
        var newestWallMillis: Long? = null
        val isEmpty: Boolean get() = recordCount == 0L
    }

    companion object {
        const val DEFAULT_SEGMENT_BYTES = 1L * 1024 * 1024

        /** Retention disabled: records stay until the byte cap or an ack removes them. */
        const val NO_RETENTION = 0L

        private const val META_FILE = "queue.meta"
        private const val SEGMENT_PREFIX = "seg-"
        private const val SEGMENT_SUFFIX = ".log"
        private const val MAX_TRACKED_RANGES = 16
        private const val GAP_RESERVE_BYTES = 128L
        private const val KEY_NEXT_SEQUENCE = "next_sequence"
        private const val KEY_ACK_THROUGH = "ack_through"
        private const val KEY_EVICTED = "evicted_ranges"
        private const val KEY_DROPPED = "dropped_ranges"
        private const val KEY_PENDING_GAPS = "pending_gaps"

        private fun segmentName(index: Int): String =
            SEGMENT_PREFIX + index.toString().padStart(6, '0') + SEGMENT_SUFFIX

        private fun parseSegmentIndex(name: String): Int? {
            if (!name.startsWith(SEGMENT_PREFIX) || !name.endsWith(SEGMENT_SUFFIX)) return null
            return name.substring(SEGMENT_PREFIX.length, name.length - SEGMENT_SUFFIX.length)
                .toIntOrNull()
        }
    }
}

/**
 * File handle abstraction so tests can inject disks that fail mid-write
 * (full disk) without needing a real full filesystem.
 */
interface SegmentWriter : Closeable {
    fun length(): Long
    fun write(bytes: ByteArray, offset: Int, length: Int)
    fun sync()
    fun truncate(length: Long)
}

class FileSegmentWriter(file: File) : SegmentWriter {
    private val randomAccess = RandomAccessFile(file, "rw").apply { seek(length()) }

    override fun length(): Long = randomAccess.length()

    override fun write(bytes: ByteArray, offset: Int, length: Int) =
        randomAccess.write(bytes, offset, length)

    override fun sync() = randomAccess.fd.sync()

    override fun truncate(length: Long) {
        randomAccess.setLength(length)
        randomAccess.seek(length)
    }

    override fun close() = randomAccess.close()
}
