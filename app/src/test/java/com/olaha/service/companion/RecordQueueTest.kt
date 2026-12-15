package com.olaha.service.companion

import com.olaha.protocol.FieldValue
import com.olaha.protocol.GapReason
import com.olaha.protocol.RecordKind
import com.olaha.protocol.RecordPayload
import com.olaha.protocol.SampleField
import com.olaha.protocol.SampleFieldId
import com.olaha.protocol.ScooterId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicLong

class RecordQueueTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val scooterId = ScooterId.fromHex("000102030405060708090a0b0c0d0e0f")
    private var directoryCounter = 0

    private fun directory(): File = File(folder.root, "queue-${directoryCounter++}")

    private fun sample(value: Int = 1): RecordPayload = RecordPayload.Sample(
        listOf(SampleField(SampleFieldId.BATTERY_PERCENT, FieldValue.F64(value.toDouble())))
    )

    private fun queue(
        directory: File = directory(),
        capBytes: Long = 1_000_000,
        evictionAllowed: Boolean = true,
        retentionMillis: Long = RecordQueue.NO_RETENTION,
        fsyncOnAppend: Boolean = false,
        maxSegmentBytes: Long = 4096,
        wallClock: () -> Long = { 1_700_000_000_000L },
        openWriter: ((File) -> SegmentWriter)? = null
    ): RecordQueue = RecordQueue(
        directory = directory,
        scooterId = scooterId,
        capBytes = capBytes,
        evictionAllowed = evictionAllowed,
        retentionMillis = retentionMillis,
        fsyncOnAppend = fsyncOnAppend,
        maxSegmentBytes = maxSegmentBytes,
        wallClock = wallClock,
        monotonicClock = { 7L },
        openWriter = openWriter ?: { FileSegmentWriter(it) }
    )

    // --- basic append / status -------------------------------------------

    @Test
    fun appendsWithMonotonicSequences() {
        val queue = queue()
        queue.use {
            for (i in 1..5) {
                val result = it.append(RecordKind.SAMPLE, sample(i), 1000L + i, i.toLong())
                assertEquals(i.toLong(), (result as AppendResult.Stored).sequence)
            }
            val status = it.status()
            assertEquals(5L, status.recordCount)
            assertEquals(1L, status.oldestSequence)
            assertEquals(5L, status.newestSequence)
            assertTrue(status.bytes > 0)
            assertEquals(5, it.readRecords().size)
            assertEquals(listOf(1L, 2L, 3L, 4L, 5L), it.readRecords().map { r -> r.sequence })
        }
    }

    @Test
    fun recordsCarryScooterIdAndTimestamps() {
        val queue = queue(wallClock = { 1_234L })
        queue.use {
            it.append(RecordKind.SAMPLE, sample(), 1_234L, 99L)
            val record = it.readRecords().single()
            assertEquals(scooterId, record.scooterId)
            assertEquals(1_234L, record.wallClockMillis)
            assertEquals(99L, record.monotonicNanos)
        }
    }

    @Test
    fun oldestRecordAgeUsesWallClock() {
        var now = 1_000L
        val queue = queue(wallClock = { now })
        queue.use {
            it.append(RecordKind.SAMPLE, sample(), now, 0L)
            now = 1_500L
            assertEquals(500L, it.status().oldestRecordAgeMillis)
        }
    }

    // --- restart / recovery ----------------------------------------------

    @Test
    fun reopenContinuesSequence() {
        val directory = directory()
        queue(directory = directory).use { queue ->
            repeat(3) { queue.append(RecordKind.SAMPLE, sample(), 1L, 1L) }
        }
        queue(directory = directory).use { queue ->
            val result = queue.append(RecordKind.SAMPLE, sample(), 1L, 1L)
            assertEquals(4L, (result as AppendResult.Stored).sequence)
            assertEquals(4, queue.readRecords().size)
            assertEquals(4L, queue.status().newestSequence)
        }
    }

    @Test
    fun truncatedTailIsDiscardedOnRecovery() {
        val directory = directory()
        queue(directory = directory).use { queue ->
            repeat(3) { queue.append(RecordKind.SAMPLE, sample(), 1L, 1L) }
        }
        val segment = directory.listFiles()!!.single { it.name.endsWith(".log") }
        assertTrue(segment.length() > 5)
        // Simulate power loss mid-write: cut the last frame short.
        java.io.RandomAccessFile(segment, "rw").use { it.setLength(it.length() - 5) }

        queue(directory = directory).use { queue ->
            val recovered = queue.readRecords()
            assertEquals(2, recovered.count { it.payload is RecordPayload.Sample })
            val gap = recovered.single { it.payload is RecordPayload.Gap }.payload
                as RecordPayload.Gap
            assertEquals(3L, gap.firstMissingSequence)
            assertEquals(3L, gap.lastMissingSequence)
            assertEquals(GapReason.RECOVERY_TRUNCATED, gap.reason)
            // The lost sequence is accounted for, so the next record starts after it.
            val next = queue.append(RecordKind.SAMPLE, sample(), 1L, 1L)
            assertEquals(5L, (next as AppendResult.Stored).sequence)
        }
    }

    @Test
    fun corruptTailIsDiscardedOnRecovery() {
        val directory = directory()
        queue(directory = directory).use { queue ->
            repeat(3) { queue.append(RecordKind.SAMPLE, sample(), 1L, 1L) }
        }
        val segment = directory.listFiles()!!.single { it.name.endsWith(".log") }
        java.io.RandomAccessFile(segment, "rw").use { file ->
            file.seek(file.length() - 1)
            val last = file.read()
            file.seek(file.length() - 1)
            file.write(last xor 0xff)
        }
        queue(directory = directory).use { queue ->
            assertEquals(2, queue.readRecords().count { it.payload is RecordPayload.Sample })
            assertEquals(5L, (queue.append(RecordKind.SAMPLE, sample(), 1L, 1L)
                as AppendResult.Stored).sequence)
        }
    }

    /**
     * A segment written before the record schema moved to v2: version byte 1,
     * fields 1 (battery percent), 9 (battery current), 19 (pack temperature)
     * and 25 (connected). Recovery must still decode it and continue after it.
     */
    @Test
    fun legacyV1SegmentRecoversAndDecodes() {
        val directory = directory()
        directory.mkdirs()
        val v1Frame = CompanionEncoding.fromHex(
            "00000050" + "30ea3484" +
                "010100000102030405060708090a0b0c0d0e0f" +
                "0000000000000001" + "00000000075bcd15" + "0000018bcfe56800" +
                "0023" + "0104" +
                "0101" + "404fc00000000000" +
                "0901" + "c028800000000000" +
                "1301" + "403f800000000000" +
                "190301"
        )
        File(directory, "seg-000001.log").writeBytes(v1Frame)

        queue(directory = directory).use { queue ->
            val record = queue.readRecords().single()
            assertEquals(1L, record.sequence)
            val fields = (record.payload as RecordPayload.Sample).fields
            assertEquals(listOf(1, 9, 19, 25), fields.map { it.id })
            assertEquals(
                FieldValue.F64(-12.25),
                fields.first { it.id == SampleFieldId.BATTERY_CURRENT }.value
            )
            assertEquals(
                FieldValue.F64(31.5),
                fields.first { it.id == SampleFieldId.PACK_TEMPERATURE_C }.value
            )
            // The old record keeps its sequence; new appends are v2 and continue.
            val next = queue.append(RecordKind.SAMPLE, sample(), 1L, 1L)
            assertEquals(2L, (next as AppendResult.Stored).sequence)
        }
    }

    @Test
    fun emptyQueueRecoversAtSequenceOne() {
        val directory = directory()
        queue(directory = directory).use { }
        queue(directory = directory).use { queue ->
            assertEquals(1L, (queue.append(RecordKind.SAMPLE, sample(), 1L, 1L)
                as AppendResult.Stored).sequence)
        }
    }

    // --- acknowledgement --------------------------------------------------

    @Test
    fun ackDeletesWholeSegmentsAtOrBelowWatermark() {
        val queue = queue(maxSegmentBytes = 1)
        queue.use {
            repeat(5) { i -> it.append(RecordKind.SAMPLE, sample(i), 1L, 1L) }
            assertEquals(5, it.status().segmentCount)

            assertEquals(3L, it.ackThrough(3))
            val status = it.status()
            assertEquals(3L, status.ackThrough)
            assertEquals(2, status.recordCount)
            assertEquals(4L, status.oldestSequence)
            assertEquals(5L, status.newestSequence)
            assertEquals(listOf(4L, 5L), it.readRecords().map { r -> r.sequence })
        }
    }

    @Test
    fun ackIsClampedToExistingSequences() {
        val queue = queue()
        queue.use {
            repeat(2) { index -> it.append(RecordKind.SAMPLE, sample(index), 1L, 1L) }
            assertEquals(2L, it.ackThrough(99))
            assertEquals(0, it.status().recordCount)
        }
    }

    @Test
    fun ackedSequencesAreNeverReusedAfterRestart() {
        val directory = directory()
        queue(directory = directory).use { queue ->
            repeat(5) { queue.append(RecordKind.SAMPLE, sample(), 1L, 1L) }
            queue.ackThrough(5)
            assertEquals(0, queue.status().recordCount)
        }
        queue(directory = directory).use { queue ->
            assertEquals(6L, (queue.append(RecordKind.SAMPLE, sample(), 1L, 1L)
                as AppendResult.Stored).sequence)
        }
    }

    @Test
    fun partialSegmentIsKeptUntilFullyAcknowledged() {
        val queue = queue(maxSegmentBytes = 1_000_000)
        queue.use {
            repeat(3) { index -> it.append(RecordKind.SAMPLE, sample(index), 1L, 1L) }
            it.ackThrough(2)
            // The single segment also holds record 3, so nothing is deleted.
            assertEquals(3, it.status().recordCount)
            it.ackThrough(3)
            assertEquals(0, it.status().recordCount)
        }
    }

    // --- cap / eviction / backpressure ------------------------------------

    @Test
    fun evictionStaysUnderCapAndWritesExplicitGap() {
        val queue = queue(capBytes = 400, maxSegmentBytes = 150)
        queue.use {
            var evicted = false
            for (i in 1..30) {
                it.append(RecordKind.SAMPLE, sample(i), 1_000L + i, i.toLong())
                if (it.status().evictedRanges.isNotEmpty()) evicted = true
            }
            val status = it.status()
            assertTrue("expected eviction", evicted)
            assertTrue("queue exceeded cap: ${status.bytes}", status.bytes <= 400)
            val records = it.readRecords()
            val gaps = records.filter { r -> r.payload is RecordPayload.Gap }
            assertTrue("expected gap records", gaps.isNotEmpty())
            val gap = gaps.first().payload as RecordPayload.Gap
            assertEquals(GapReason.QUEUE_EVICTION, gap.reason)
            assertTrue(gap.lastMissingSequence >= gap.firstMissingSequence)
            // The oldest surviving record is above the evicted range.
            val oldest = records.first { r -> r.payload !is RecordPayload.Gap }.sequence
            assertTrue(oldest > gap.firstMissingSequence)
        }
    }

    @Test
    fun evictedGapSurvivesRestart() {
        val directory = directory()
        queue(directory = directory, capBytes = 400, maxSegmentBytes = 150).use { queue ->
            repeat(30) { i -> queue.append(RecordKind.SAMPLE, sample(i), 1L, 1L) }
            assertTrue(queue.status().evictedRanges.isNotEmpty())
        }
        queue(directory = directory, capBytes = 400, maxSegmentBytes = 150).use { queue ->
            val gaps = queue.readRecords().filter { it.payload is RecordPayload.Gap }
            assertTrue(gaps.isNotEmpty())
        }
    }

    @Test
    fun backpressureDropsWithGapInsteadOfCrashingWhenEvictionDisabled() {
        val queue = queue(capBytes = 200, evictionAllowed = false, maxSegmentBytes = 100_000)
        queue.use {
            val results = (1..20).map { i ->
                it.append(RecordKind.SAMPLE, sample(i), 1L, 1L)
            }
            assertTrue(results.any { r -> r is AppendResult.Dropped })
            val status = it.status()
            assertTrue(status.droppedRanges.isNotEmpty())
            assertTrue("queue exceeded cap: ${status.bytes}", status.bytes <= 200)
            val gaps = it.readRecords().filter { r -> r.payload is RecordPayload.Gap }
            assertTrue("expected an explicit backpressure gap", gaps.isNotEmpty())
            assertEquals(
                GapReason.BACKPRESSURE_DROP,
                (gaps.first().payload as RecordPayload.Gap).reason
            )
        }
    }

    @Test
    fun readOnlyQueueKeepsAllRecordsUnderCap() {
        val queue = queue(capBytes = 1_000_000)
        queue.use {
            repeat(10) { i -> it.append(RecordKind.SAMPLE, sample(i), 1L, 1L) }
            assertEquals(10, it.status().recordCount)
            assertTrue(it.status().evictedRanges.isEmpty())
            assertTrue(it.status().droppedRanges.isEmpty())
        }
    }

    // --- disk failure -----------------------------------------------------

    @Test
    fun failedWriteIsRolledBackAndQueueRecovers() {
        val budget = AtomicLong(10)
        val openWriter: (File) -> SegmentWriter = { file ->
            val delegate = FileSegmentWriter(file)
            if (budget.get() > 0) FailingWriter(delegate, budget) else delegate
        }
        val directory = directory()
        queue(directory = directory, openWriter = openWriter).use { queue ->
            val failed = queue.append(RecordKind.SAMPLE, sample(), 1L, 1L)
            assertTrue(failed is AppendResult.Failed)
            assertEquals(1L, queue.status().appendFailures)
            assertEquals(0L, queue.status().bytes)

            val stored = queue.append(RecordKind.SAMPLE, sample(), 1L, 1L)
            assertEquals(1L, (stored as AppendResult.Stored).sequence)
            assertEquals(1, queue.readRecords().size)
        }
        queue(directory = directory).use { queue ->
            assertEquals(1, queue.readRecords().size)
            assertEquals(2L, (queue.append(RecordKind.SAMPLE, sample(), 1L, 1L)
                as AppendResult.Stored).sequence)
        }
    }

    @Test
    fun closedQueueRejectsAppends() {
        val queue = queue()
        queue.close()
        val result = queue.append(RecordKind.SAMPLE, sample(), 1L, 1L)
        assertTrue(result is AppendResult.Failed)
        assertTrue(queue.status().closed)
        // close is idempotent
        queue.close()
    }

    @Test
    fun unreadableMetadataFallsBackToRecoveryFromSegments() {
        val directory = directory()
        queue(directory = directory).use { queue ->
            repeat(3) { queue.append(RecordKind.SAMPLE, sample(), 1L, 1L) }
        }
        File(directory, "queue.meta").writeText("this is not a properties file of use")
        queue(directory = directory).use { queue ->
            assertEquals(3, queue.readRecords().size)
            assertEquals(4L, (queue.append(RecordKind.SAMPLE, sample(), 1L, 1L)
                as AppendResult.Stored).sequence)
        }
    }

    @Test
    fun gapRecordsRoundTripThroughTheQueue() {
        val queue = queue()
        queue.use {
            val result = it.append(
                RecordKind.GAP,
                RecordPayload.Gap(1, 5, GapReason.OPERATOR_RESET),
                1L, 1L
            )
            assertEquals(1L, (result as AppendResult.Stored).sequence)
            val record = it.readRecords().single()
            assertEquals(RecordKind.GAP, record.kind)
            assertEquals(RecordPayload.Gap(1, 5, GapReason.OPERATOR_RESET), record.payload)
        }
    }

    // --- retention (time-based eviction) ----------------------------------

    @Test
    fun retentionEvictsExpiredSegmentsWithExplicitGap() {
        var now = 10_000L
        val queue = queue(maxSegmentBytes = 1, retentionMillis = 1_000L, wallClock = { now })
        queue.use {
            repeat(5) { i -> it.append(RecordKind.SAMPLE, sample(i), now, i.toLong()) }
            assertEquals(5L, it.status().recordCount)

            now = 12_000L
            it.append(RecordKind.SAMPLE, sample(9), now, 9L)

            val status = it.status()
            assertTrue("expected retention eviction", status.evictedRanges.isNotEmpty())
            assertEquals(SequenceRange(1, 4), status.evictedRanges.first())
            val gaps = it.readRecords().map { r -> r.payload }
                .filterIsInstance<RecordPayload.Gap>()
            assertTrue(gaps.isNotEmpty())
            assertEquals(GapReason.RETENTION_EXPIRED, gaps.first().reason)
            assertEquals(1L, gaps.first().firstMissingSequence)
            assertEquals(4L, gaps.first().lastMissingSequence)
        }
    }

    @Test
    fun retentionRunsOnRestart() {
        val directory = directory()
        var now = 10_000L
        queue(
            directory = directory, maxSegmentBytes = 1,
            retentionMillis = 1_000L, wallClock = { now }
        ).use { queue ->
            repeat(3) { i -> queue.append(RecordKind.SAMPLE, sample(i), now, i.toLong()) }
        }
        now = 12_000L
        queue(
            directory = directory, maxSegmentBytes = 1,
            retentionMillis = 1_000L, wallClock = { now }
        ).use { queue ->
            val status = queue.status()
            assertTrue(status.evictedRanges.isNotEmpty())
            val gaps = queue.readRecords().filter { it.payload is RecordPayload.Gap }
            assertTrue(gaps.isNotEmpty())
            assertEquals(
                GapReason.RETENTION_EXPIRED,
                (gaps.first().payload as RecordPayload.Gap).reason
            )
        }
    }

    @Test
    fun byteCapStillEvictsWhenRetentionIsConfigured() {
        val now = 1_700_000_000_000L
        val queue = queue(
            capBytes = 400, maxSegmentBytes = 150,
            retentionMillis = 1_000_000L, wallClock = { now }
        )
        queue.use {
            repeat(30) { i -> it.append(RecordKind.SAMPLE, sample(i), now, i.toLong()) }
            val status = it.status()
            assertTrue("expected cap eviction", status.evictedRanges.isNotEmpty())
            assertTrue("queue exceeded cap: ${status.bytes}", status.bytes <= 400)
            val gap = it.readRecords()
                .map { r -> r.payload }
                .filterIsInstance<RecordPayload.Gap>()
                .first()
            assertEquals(GapReason.QUEUE_EVICTION, gap.reason)
        }
    }

    // --- pending upload accounting ---------------------------------------

    @Test
    fun pendingRecordsExcludeAcknowledgedSegments() {
        val queue = queue(maxSegmentBytes = 1)
        queue.use {
            repeat(5) { i -> it.append(RecordKind.SAMPLE, sample(i), 1L, 1L) }
            assertEquals(5L, it.status().pendingRecords)
            it.ackThrough(3)
            assertEquals(2L, it.status().pendingRecords)
        }
    }

    @Test
    fun pendingRecordsExcludeAckedRecordsInAPartialSegment() {
        val queue = queue(maxSegmentBytes = 1_000_000)
        queue.use {
            repeat(3) { i -> it.append(RecordKind.SAMPLE, sample(i), 1L, 1L) }
            it.ackThrough(2)
            // The segment is kept because it also holds record 3, but 1-2 are acked.
            assertEquals(3L, it.status().recordCount)
            assertEquals(1L, it.status().pendingRecords)
        }
    }

    @Test
    fun pendingRecordsSurviveRestart() {
        val directory = directory()
        queue(directory = directory, maxSegmentBytes = 1).use { queue ->
            repeat(3) { i -> queue.append(RecordKind.SAMPLE, sample(i), 1L, 1L) }
            queue.ackThrough(1)
            assertEquals(2L, queue.status().pendingRecords)
        }
        queue(directory = directory, maxSegmentBytes = 1).use { queue ->
            assertEquals(2L, queue.status().recordCount)
            assertEquals(2L, queue.status().pendingRecords)
        }
    }

    /** A writer that runs out of "disk" after a shared byte budget. */
    private class FailingWriter(
        private val delegate: SegmentWriter,
        private val budget: AtomicLong
    ) : SegmentWriter {
        override fun length(): Long = delegate.length()

        override fun write(bytes: ByteArray, offset: Int, length: Int) {
            val remaining = budget.get()
            if (remaining <= 0) {
                delegate.write(bytes, offset, length)
                return
            }
            val allowed = minOf(remaining, length.toLong()).toInt()
            if (allowed > 0) delegate.write(bytes, offset, allowed)
            budget.addAndGet(-allowed.toLong())
            if (allowed < length) throw IOException("No space left on device")
        }

        override fun sync() = delegate.sync()
        override fun truncate(length: Long) = delegate.truncate(length)
        override fun close() = delegate.close()
    }
}
