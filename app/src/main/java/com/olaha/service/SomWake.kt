package com.olaha.service

import android.util.Log
import java.io.FileOutputStream

/**
 * Phase 2b: asks the vehicle to wake before an unlock command.
 *
 * The stock unlock command is ignored while the vehicle is asleep, so
 * `BinderUnlockActuator` calls [wake] first when CAN telemetry is stale at
 * dispatch. The unlock command is then sent whether or not the wake was
 * accepted; a failed wake never blocks it.
 */
interface VehicleWake {
    /**
     * Sends one wake request. Returns true only when the wake sequence
     * completed (every write accepted). Completion is not proof that the
     * vehicle woke. Never throws: every failure is logged and reported as
     * false.
     */
    fun wake(): Boolean
}

/**
 * The stock SOM wake sequence, on the head unit's `som-status` sysfs node:
 *
 * ```
 * echo "keyon"   > /sys/som_status/som-status
 * sleep 0.2
 * echo "standby" > /sys/som_status/som-status
 * ```
 *
 * This is the head unit's hardware wake line to the vehicle, not a CAN
 * frame: the node is world-writable (`-rwxrwxrwx`), so the app writes it
 * directly. `keyon` asks the vehicle to power the CAN bus; `standby` returns
 * the node to its normal state afterwards. The 200 ms hold mirrors the stock
 * sequence.
 */
object SomWakeSequence {
    /** The writable SOM status node. */
    const val STATUS_PATH = "/sys/som_status/som-status"

    /** Value that asks the vehicle to wake (CAN on). */
    const val KEY_ON = "keyon"

    /** Value written afterwards to return the node to its normal state. */
    const val STANDBY = "standby"

    /** How long `keyon` is held before `standby`, as in the stock sequence. */
    const val HOLD_MS = 200L
}

/**
 * [VehicleWake] over [SomWakeSequence]: write `keyon`, hold, write
 * `standby`.
 *
 * Blocking: [wake] blocks the calling thread for [holdMs]. The BLE unlock
 * handler thread calls it, which is already allowed to block. [stop] refuses
 * further calls (used from `TelemetryService.onDestroy`).
 *
 * [write] and [sleepMs] are injectable so the sequence is testable on the
 * JVM without Android or the sysfs node.
 */
class SomWake(
    private val holdMs: Long = SomWakeSequence.HOLD_MS,
    private val write: (String) -> Unit = { writeStatus(it) },
    private val sleepMs: (Long) -> Unit = { Thread.sleep(it) }
) : VehicleWake {

    @Volatile private var stopped = false

    override fun wake(): Boolean {
        if (stopped) {
            Log.w(TAG, "wake skipped: wake source is stopped")
            return false
        }
        val keyOnAccepted = try {
            write(SomWakeSequence.KEY_ON)
            true
        } catch (error: Exception) {
            Log.w(
                TAG,
                "wake write failed: value=${SomWakeSequence.KEY_ON} " +
                    "type=${error.javaClass.name} message=${error.message}"
            )
            false
        }
        var interrupted = false
        if (keyOnAccepted) {
            try {
                sleepMs(holdMs)
            } catch (_: InterruptedException) {
                interrupted = true
                Thread.currentThread().interrupt()
            }
        }
        // Always attempt standby, even after a failed key-on or an
        // interrupt, so the wake cannot leave the node in key-on.
        val standbyAccepted = try {
            write(SomWakeSequence.STANDBY)
            true
        } catch (error: Exception) {
            Log.w(
                TAG,
                "wake write failed: value=${SomWakeSequence.STANDBY} " +
                    "type=${error.javaClass.name} message=${error.message}"
            )
            false
        }
        Log.i(
            TAG,
            "wake sequence result: keyOn=$keyOnAccepted standby=$standbyAccepted " +
                "interrupted=$interrupted holdMs=$holdMs"
        )
        return keyOnAccepted && standbyAccepted && !interrupted
    }

    /** Refuses further wake requests. Never throws. */
    fun stop() {
        stopped = true
    }

    companion object {
        const val TAG = "SomWake"

        /**
         * One write of `value` + newline (what `echo` does) to the SOM status
         * node. A single write call, as sysfs expects.
         */
        private fun writeStatus(value: String) {
            FileOutputStream(SomWakeSequence.STATUS_PATH).use { out ->
                out.write((value + "\n").toByteArray(Charsets.US_ASCII))
                out.flush()
            }
        }
    }
}

/** Timing of the wake step that precedes an unlock on stale CAN. */
object UnlockWakePolicy {
    /** Wake requests per unlock at most; a second is sent only if the first is not accepted. */
    const val MAX_ATTEMPTS = 2

    /** Delay before a retry. */
    const val RETRY_DELAY_MS = 150L
}

/** What the wake step did. Pure data, so it can be logged and tested. */
data class WakeOutcome(
    /** At least one wake request was sent. */
    val attempted: Boolean,
    /** Number of wake requests sent. */
    val attempts: Int,
    /** At least one request reported a completed wake sequence. */
    val accepted: Boolean
)

/**
 * Pure wake step run before an unlock command: sends up to [maxAttempts]
 * wake requests, stopping at the first one accepted.
 *
 * Nothing is sent when [canFresh] is true (the vehicle is awake) or when no
 * [vehicleWake] is configured. An exception from [VehicleWake.wake] counts
 * as a rejected attempt. If the retry delay is interrupted, the step stops,
 * the interrupt flag is restored and the caller sees no acceptance.
 *
 * [sleepMs] is injectable so the retry is deterministic under JVM test.
 */
fun wakeVehicleBeforeUnlock(
    vehicleWake: VehicleWake?,
    canFresh: Boolean,
    maxAttempts: Int = UnlockWakePolicy.MAX_ATTEMPTS,
    retryDelayMs: Long = UnlockWakePolicy.RETRY_DELAY_MS,
    sleepMs: (Long) -> Unit = { Thread.sleep(it) }
): WakeOutcome {
    if (canFresh || vehicleWake == null) {
        return WakeOutcome(attempted = false, attempts = 0, accepted = false)
    }
    var attempts = 0
    var accepted = false
    while (!accepted && attempts < maxAttempts) {
        if (attempts > 0) {
            try {
                sleepMs(retryDelayMs)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                break
            }
        }
        attempts++
        accepted = try {
            vehicleWake.wake()
        } catch (_: Exception) {
            false
        }
    }
    return WakeOutcome(attempted = attempts > 0, attempts = attempts, accepted = accepted)
}
