package com.olaha.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.time.Instant

class CanCaptureTest {

    @get:Rule
    val folder = TemporaryFolder()

    private val wallMs: Long = Instant.parse("2026-12-16T10:15:30.123Z").toEpochMilli()

    // --- pure formatter ---------------------------------------------------

    @Test
    fun formatLineHasExpectedShapeAndSortsSignals() {
        val line = CanCapture.formatLine(
            frameId = 0x690,
            payloadHex = "0011223344556677",
            signals = mapOf(
                "b_sig" to 1.5,
                "a_sig" to 3.0,
                "c_sig" to -2.25
            ),
            wallMs = wallMs,
            elapsedMs = 12345L
        )
        assertEquals(
            "2026-12-16T10:15:30.123Z elapsed=12345 id=0x690 " +
                "payload=0011223344556677 signals=a_sig=3,b_sig=1.5,c_sig=-2.25",
            line
        )
    }

    @Test
    fun formatLineHandlesEmptySignalsAndHexId() {
        val line = CanCapture.formatLine(
            frameId = 0x144,
            payloadHex = "ff",
            signals = emptyMap(),
            wallMs = wallMs,
            elapsedMs = 0L
        )
        assertEquals(
            "2026-12-16T10:15:30.123Z elapsed=0 id=0x144 payload=ff signals=",
            line
        )
    }

    @Test
    fun formatValueIsCompact() {
        assertEquals("3", CanCapture.formatValue(3.0))
        assertEquals("0", CanCapture.formatValue(0.0))
        assertEquals("0", CanCapture.formatValue(-0.0))
        assertEquals("1.5", CanCapture.formatValue(1.50))
        assertEquals("-2.25", CanCapture.formatValue(-2.25))
        assertEquals("54.2", CanCapture.formatValue(54.2))
        assertEquals("NaN", CanCapture.formatValue(Double.NaN))
    }

    @Test
    fun payloadHexExtractsRangeLowerCaseAndClamps() {
        val bytes = byteArrayOf(0xaa.toByte(), 0x0b, 0xcc.toByte(), 0xdd.toByte())
        assertEquals("0bcc", CanCapture.payloadHex(bytes, 1, 3))
        assertEquals("aa0bccdd", CanCapture.payloadHex(bytes, -5, 99))
        assertEquals("", CanCapture.payloadHex(bytes, 2, 2))
    }

    @Test
    fun captureIdSetIsExactlyTheDebugSet() {
        assertEquals(
            setOf(
                0x61A, 0x6A1, 0x6A2, 0x6A3, 0x6A7, 0x6A9, 0x6AA,
                0x6BC, 0x6C0, 0x6CC, 0x6D0, 0x6D4,
                0x690, 0x691, 0x144, 0x440, 0x211, 0x645,
                0x660, 0x6B0, 0x6B4, 0x6D3, 0x6D5
            ),
            CanCapture.CAPTURE_IDS
        )
        assertTrue(CanCapture.isCaptured(0x690))
        assertFalse(CanCapture.isCaptured(0x123))
        assertEquals(5L * 1024 * 1024, CanCapture.DEFAULT_CAP_BYTES)
    }

    // --- file behaviour -----------------------------------------------------

    @Test
    fun writesOnlyMatchingFramesWhileEnabledInOrder() {
        val capture = CanCapture(folder.root, nowMs = { 1_700_000_000_000L })

        // Disabled: no file yet, record is a no-op.
        assertNull(recordSample(capture, id = 0x690))
        assertFalse(File(folder.root, "can_capture_1700000000000.log").exists())

        val started = capture.start()
        assertTrue(started.enabled)
        assertFalse(started.capHit)
        assertEquals("can_capture_1700000000000.log", started.fileName)
        val file = File(folder.root, requireNotNull(started.fileName))

        val first = recordSample(capture, id = 0x690, elapsedMs = 100L)
        assertNull(recordSample(capture, id = 0x123, elapsedMs = 200L))
        val second = recordSample(capture, id = 0x144, elapsedMs = 300L)
        assertTrue(first != null && second != null && first != second)

        val stopped = capture.stop()
        assertFalse(stopped.enabled)
        assertFalse(stopped.capHit)
        assertEquals(2L, stopped.linesWritten)
        assertEquals(file.length(), stopped.bytesWritten)

        // Record while disabled (after stop) stays absent.
        assertNull(recordSample(capture, id = 0x690, elapsedMs = 400L))

        val lines = file.readLines()
        assertEquals(4, lines.size)
        assertTrue(lines[0].startsWith("# TEMPORARY DEBUG CAN_CAPTURE_START"))
        assertTrue(lines[0].contains("startEpochMs=1700000000000"))
        assertTrue(lines[0].contains("0x690"))
        assertEquals(first, lines[1])
        assertEquals(second, lines[2])
        assertTrue(lines[1].contains("id=0x690"))
        assertTrue(lines[2].contains("id=0x144"))
        val joined = lines.joinToString("\n")
        assertTrue(joined.indexOf("id=0x690") < joined.indexOf("id=0x144"))
        assertTrue(lines[3].startsWith("# TEMPORARY DEBUG CAN_CAPTURE_STOP"))
        assertTrue(lines[3].contains("reason=manual"))
        assertTrue(lines[3].contains("lines=2"))
        assertTrue(lines[3].contains("capHit=false"))
        assertFalse(lines.joinToString("\n").contains("id=0x123"))
    }

    @Test
    fun capHitAutoStopsCapturing() {
        val capture = CanCapture(
            folder.root,
            maxBytes = 1L,
            nowMs = { 1_700_000_000_500L }
        )
        capture.start()

        // Header alone already exceeds the tiny cap, so the first matching
        // record trips the cap, writes the footer, and is itself dropped.
        assertNull(recordSample(capture, id = 0x690))

        val status = capture.status()
        assertFalse(status.enabled)
        assertTrue(status.capHit)
        assertEquals(0L, status.linesWritten)

        // Further records stay no-ops after the cap stop.
        assertNull(recordSample(capture, id = 0x691))

        val file = File(folder.root, "can_capture_1700000000500.log")
        val lines = file.readLines()
        assertEquals(2, lines.size)
        assertTrue(lines[1].contains("CAN_CAPTURE_STOP"))
        assertTrue(lines[1].contains("reason=cap"))
        assertTrue(lines[1].contains("capHit=true"))
    }

    @Test
    fun startWhileEnabledDoesNotOpenASecondFile() {
        val capture = CanCapture(folder.root, nowMs = { 1_700_000_001_000L })
        val first = capture.start()
        val second = capture.start()
        assertEquals(first.fileName, second.fileName)
        assertEquals(
            listOf("can_capture_1700000001000.log"),
            folder.root.listFiles()?.map { it.name }?.sorted()
        )
        capture.stop()
    }

    private fun recordSample(
        capture: CanCapture,
        id: Int,
        elapsedMs: Long = 42L
    ): String? = capture.record(
        frameId = id,
        payloadHex = "0011223344556677",
        signals = mapOf("Vehicle_state_BCM_ULock" to 3.0, "BcmReq" to 1.0),
        wallMs = wallMs,
        elapsedMs = elapsedMs
    )
}
