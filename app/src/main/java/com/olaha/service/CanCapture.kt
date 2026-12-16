package com.olaha.service

import android.util.Log
import java.io.BufferedWriter
import java.io.File
import java.io.FileWriter
import java.io.IOException
import java.time.Instant
import java.util.Locale

/**
 * TEMPORARY DEBUG — read-only CAN capture for diagnosing the stock
 * lock/unlock CAN sequence (Phase-2 BLE actuation research).
 *
 * This will be removed or repurposed after the capture session. It only
 * appends frames that [TelemetryService] has already received and decoded;
 * it never writes CAN frames and must never affect telemetry, BLE, config,
 * or label behaviour. Every public entry point is synchronized and swallows
 * (and logs) failures so a broken capture can never throw into the CAN loop.
 *
 * One new `can_capture_<startEpochMillis>.log` file is created per [start]
 * in [directory] (the app's filesDir in production). Capturing auto-stops
 * once [maxBytes] have been written (the footer line itself may take the
 * file marginally over the cap), so a forgotten toggle cannot fill storage.
 */
class CanCapture(
    private val directory: File,
    private val maxBytes: Long = DEFAULT_CAP_BYTES,
    private val nowMs: () -> Long = { System.currentTimeMillis() }
) {
    /** Snapshot for the UI; retained after stop so the last file stays visible. */
    data class Status(
        val enabled: Boolean,
        val fileName: String?,
        val filePath: String?,
        /** Captured data lines only; header/footer lines are not counted here. */
        val linesWritten: Long,
        /** All bytes written to the file, including header/footer and newlines. */
        val bytesWritten: Long,
        val capHit: Boolean,
        val maxBytes: Long,
        val startEpochMs: Long?
    )

    private val lock = Any()

    @Volatile private var enabledFlag = false
    private var writer: BufferedWriter? = null
    private var currentFile: File? = null
    private var startEpochMs: Long? = null
    private var linesWritten = 0L
    private var bytesWritten = 0L
    private var capHit = false

    fun isEnabled(): Boolean = enabledFlag

    /** VOLATILE fast-path check for the CAN loop; [record] re-checks under [lock]. */
    fun shouldCapture(frameId: Int): Boolean = enabledFlag && frameId in CAPTURE_IDS

    fun status(): Status = synchronized(lock) { statusLocked() }

    /**
     * Opens (appending to, if a start in the same millisecond already created
     * it) a new per-start capture file and writes the header line. A no-op
     * returning the current status when already capturing. Never throws.
     */
    fun start(): Status = synchronized(lock) {
        if (enabledFlag && writer != null) return@synchronized statusLocked()
        try {
            if (!directory.exists()) directory.mkdirs()
            val startMs = nowMs()
            val file = File(directory, fileNameFor(startMs))
            writer = BufferedWriter(FileWriter(file, true))
            currentFile = file
            startEpochMs = startMs
            linesWritten = 0L
            bytesWritten = 0L
            capHit = false
            enabledFlag = true
            writeLineLocked(headerLine(startMs), countAsDataLine = false)
            Log.i(
                LOG_TAG,
                "CAN capture started file=${file.name} capBytes=$maxBytes ids=$CAPTURE_IDS_TEXT"
            )
        } catch (error: Exception) {
            Log.w(LOG_TAG, "CAN capture failed to start; capture disabled", error)
            closeWriterLocked()
            enabledFlag = false
        }
        statusLocked()
    }

    /** Flushes/closes the capture after writing the footer line. Never throws. */
    fun stop(): Status = synchronized(lock) {
        if (writer != null) {
            stopLocked(reason = REASON_MANUAL)
        } else {
            enabledFlag = false
        }
        statusLocked()
    }

    /**
     * Appends one line for [frameId] when capturing and the id is in
     * [CAPTURE_IDS]; otherwise a no-op. Returns the written line (so the
     * caller can mirror it to logcat), or null when nothing was written.
     * Never throws into the CAN loop: failures are logged and capturing is
     * disabled instead.
     */
    fun record(
        frameId: Int,
        payloadHex: String,
        signals: Map<String, Double>,
        wallMs: Long,
        elapsedMs: Long
    ): String? {
        if (!enabledFlag || frameId !in CAPTURE_IDS) return null
        return synchronized(lock) {
            if (!enabledFlag || writer == null || frameId !in CAPTURE_IDS) {
                return@synchronized null
            }
            try {
                if (bytesWritten >= maxBytes) {
                    capHit = true
                    stopLocked(reason = REASON_CAP)
                    return@synchronized null
                }
                val line = formatLine(frameId, payloadHex, signals, wallMs, elapsedMs)
                writeLineLocked(line, countAsDataLine = true)
                if (bytesWritten >= maxBytes) {
                    // The line that reaches the cap is kept; capturing now stops.
                    capHit = true
                    stopLocked(reason = REASON_CAP)
                }
                line
            } catch (error: Exception) {
                Log.w(LOG_TAG, "CAN capture write failed; capture disabled", error)
                try {
                    stopLocked(reason = REASON_ERROR)
                } catch (stopError: Exception) {
                    Log.w(LOG_TAG, "CAN capture failed to stop cleanly", stopError)
                    closeWriterLocked()
                    enabledFlag = false
                }
                null
            }
        }
    }

    private fun statusLocked(): Status = Status(
        enabled = enabledFlag && writer != null,
        fileName = currentFile?.name,
        filePath = currentFile?.absolutePath,
        linesWritten = linesWritten,
        bytesWritten = bytesWritten,
        capHit = capHit,
        maxBytes = maxBytes,
        startEpochMs = startEpochMs
    )

    /** Caller holds [lock]. Writes the footer, then flushes/closes the writer. */
    private fun stopLocked(reason: String) {
        val openWriter = writer
        if (openWriter == null) {
            enabledFlag = false
            return
        }
        try {
            writeLineLocked(footerLineLocked(reason), countAsDataLine = false)
        } catch (error: Exception) {
            Log.w(LOG_TAG, "CAN capture failed to write footer (reason=$reason)", error)
        } finally {
            closeWriterLocked()
            enabledFlag = false
        }
        Log.i(
            LOG_TAG,
            "CAN capture stopped file=${currentFile?.name} reason=$reason " +
                "lines=$linesWritten bytes=$bytesWritten capHit=$capHit"
        )
    }

    /** Caller holds [lock]. Flushes per line so a live file pull sees new frames. */
    private fun writeLineLocked(line: String, countAsDataLine: Boolean) {
        val openWriter = writer ?: throw IOException("CAN capture writer is closed")
        openWriter.write(line)
        openWriter.write("\n")
        openWriter.flush()
        bytesWritten += line.toByteArray(Charsets.UTF_8).size + 1
        if (countAsDataLine) linesWritten++
    }

    /** Caller holds [lock]. */
    private fun closeWriterLocked() {
        val openWriter = writer ?: return
        writer = null
        try {
            openWriter.flush()
        } catch (_: Exception) {
            // Already failing/logging above; closing must not throw either.
        }
        try {
            openWriter.close()
        } catch (_: Exception) {
            // See above.
        }
    }

    private fun headerLine(startMs: Long): String =
        "# TEMPORARY DEBUG CAN_CAPTURE_START wall=${iso8601(startMs)} " +
            "startEpochMs=$startMs ids=$CAPTURE_IDS_TEXT capBytes=$maxBytes"

    /** Caller holds [lock]; counts in the footer exclude the footer line itself. */
    private fun footerLineLocked(reason: String): String =
        "# TEMPORARY DEBUG CAN_CAPTURE_STOP wall=${iso8601(nowMs())} reason=$reason " +
            "lines=$linesWritten bytes=$bytesWritten capHit=$capHit"

    companion object {
        const val LOG_TAG = "CanCapture"

        /** TEMPORARY DEBUG safety cap: 5 MB per capture file. */
        const val DEFAULT_CAP_BYTES: Long = 5L * 1024 * 1024

        private const val REASON_MANUAL = "manual"
        private const val REASON_CAP = "cap"
        private const val REASON_ERROR = "error"

        /**
         * TEMPORARY DEBUG capture set for the stock lock/unlock sequence:
         * the command cluster (0x61A ACK_CommandFromAPP, 0x6A1
         * CommandFromAPP, 0x6A2 CommandFromBLE, 0x6A3 BLE_Status_Message,
         * 0x6A7 Ack_From_HMI_for_BLE, 0x6A9 Passcode_Cmd_From_BLE,
         * 0x6AA ACK_Passcode_Cmd, 0x6BC CommandFromHMI,
         * 0x6C0 ACK_CommandFromHMI, 0x6CC Vehicle_HMI_State,
         * 0x6D0 CommandFromVehicle, 0x6D4 ACK_CommandFromVehicle),
         * the SOM<->BCM BLE bridge (0x690/0x691), lock state and steering
         * lock (0x144/0x440), config frames (0x211/0x645/0x660), safety
         * alerts (0x6B0/0x6B4) and the WiFi CApp channel (0x6D3/0x6D5).
         */
        val CAPTURE_IDS: Set<Int> = setOf(
            0x61A,
            0x6A1,
            0x6A2,
            0x6A3,
            0x6A7,
            0x6A9,
            0x6AA,
            0x6BC,
            0x6C0,
            0x6CC,
            0x6D0,
            0x6D4,
            0x690,
            0x691,
            0x144,
            0x440,
            0x211,
            0x645,
            0x660,
            0x6B0,
            0x6B4,
            0x6D3,
            0x6D5
        )

        private val CAPTURE_IDS_TEXT: String =
            CAPTURE_IDS.sorted().joinToString(",") {
                "0x" + it.toString(16).uppercase(Locale.US)
            }

        fun isCaptured(frameId: Int): Boolean = frameId in CAPTURE_IDS

        fun fileNameFor(startEpochMs: Long): String = "can_capture_$startEpochMs.log"

        fun iso8601(wallMs: Long): String = Instant.ofEpochMilli(wallMs).toString()

        /**
         * Pure formatter for one captured frame:
         * `<wallIso8601> elapsed=<elapsedMs> id=0x<HEX> payload=<hex> signals=<k=v,k=v...>`
         * with signals sorted by key.
         */
        fun formatLine(
            frameId: Int,
            payloadHex: String,
            signals: Map<String, Double>,
            wallMs: Long,
            elapsedMs: Long
        ): String =
            "${iso8601(wallMs)} elapsed=$elapsedMs " +
                "id=0x${frameId.toString(16).uppercase(Locale.US)} " +
                "payload=$payloadHex signals=${formatSignals(signals)}"

        fun formatSignals(signals: Map<String, Double>): String =
            signals.entries.sortedBy { it.key }.joinToString(",") {
                "${it.key}=${formatValue(it.value)}"
            }

        /** Compact value: integers without a decimal point, else trimmed decimals. */
        fun formatValue(value: Double): String {
            if (value.isNaN() || value.isInfinite()) return value.toString()
            if (value == 0.0) return "0"
            if (value == kotlin.math.floor(value) &&
                value >= -9.0e15 && value <= 9.0e15
            ) {
                return value.toLong().toString()
            }
            val formatted = String.format(Locale.US, "%.6f", value)
            val trimmed = formatted.trimEnd('0').trimEnd('.')
            return when {
                trimmed == "-0" || trimmed.isEmpty() -> "0"
                trimmed == "0" -> value.toString()
                else -> trimmed
            }
        }

        /** Lower-case hex for `bytes[fromIndex..<untilIndex]`, indices clamped. */
        fun payloadHex(bytes: ByteArray, fromIndex: Int, untilIndex: Int): String {
            val from = fromIndex.coerceIn(0, bytes.size)
            val until = untilIndex.coerceIn(from, bytes.size)
            val out = StringBuilder((until - from) * 2)
            for (i in from until until) {
                val value = bytes[i].toInt() and 0xff
                out.append(HEX[value ushr 4]).append(HEX[value and 0x0f])
            }
            return out.toString()
        }

        private const val HEX = "0123456789abcdef"
    }
}
