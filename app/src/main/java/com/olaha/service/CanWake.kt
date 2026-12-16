package com.olaha.service

import android.util.Log
import com.google.protobuf.ByteString
import io.grpc.ManagedChannel
import io.grpc.StatusException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import wifican.Wifican
import wifican.WifiCanRpcGrpcKt
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.TimeUnit

/**
 * Phase 2b: asks the vehicle to wake its CAN bus before an unlock command.
 *
 * The stock unlock command is ignored while the vehicle CAN bus is asleep
 * (observed on device: the unlock request was sent, drew no ACK and the
 * vehicle stayed locked), so `BinderUnlockActuator` calls [wake] first when
 * CAN telemetry is stale at dispatch. The unlock command is then sent
 * whether or not the wake was accepted; a failed wake never blocks it.
 */
interface CanWake {
    /**
     * Sends one wake request. Returns true only when the request was
     * *accepted* by the local wifican service (`RESP_SUCCESS`). Acceptance
     * is not proof that the vehicle woke. Never throws: every failure is
     * logged and reported as false.
     */
    fun wake(): Boolean
}

/**
 * The one CAN frame this app writes: the vehicle wake request, `VCU_Features`
 * (CAN id `0x6D1`) with the `ALL_WAKEUP` signal set to 1.
 *
 * `ALL_WAKEUP` is defined in the bundled CAN database (`can_database.json`)
 * as start bit 6, 4 bits, intel (little-endian bit numbering). Value 1 sets
 * bit 6 only, so the 8 data bytes are `40 00 00 00 00 00 00 00`.
 *
 * Whether the vehicle acts on this frame when the head unit sends it is not
 * verified on this vehicle variant; see docs/BLE_UNLOCK_PROTOCOL.md,
 * "Phase 2b - vehicle wake".
 */
object CanWakeFrame {
    /** `VCU_Features` in the CAN database. */
    const val CAN_ID = 0x6D1

    /** Data bytes in the frame; `VCU_Features` declares `dlc: 8`. */
    const val DLC = 8

    /** `ALL_WAKEUP` start bit (intel numbering) in the CAN database. */
    const val ALL_WAKEUP_START_BIT = 6

    /** `ALL_WAKEUP` bit length in the CAN database. */
    const val ALL_WAKEUP_BIT_LENGTH = 4

    /** `ALL_WAKEUP` value that requests a wake. */
    const val ALL_WAKEUP_VALUE = 1

    /** Total `CANPacket.can_frame` size: 4 id + 1 DLC + 3 padding + 8 data. */
    const val FRAME_BYTES = 16

    /**
     * Encodes the wake frame in the 16-byte `CANPacket.can_frame` layout of
     * the wifican service. This is the same layout `CanDumpStream` delivers
     * and [CanDecoder] reads, and the one Axiom's
     * `CanCommand.buildCanFrameBytes` sends:
     *
     * ```
     * offset 0..3   CAN id, big-endian     00 00 06 D1
     * offset 4      DLC                    08
     * offset 5..7   zero padding           00 00 00
     * offset 8..15  data                   40 00 00 00 00 00 00 00
     * ```
     *
     * Returns a new array on every call. It takes no parameters on purpose:
     * the frame is fixed, so this cannot be used to encode any other frame.
     */
    fun encode(): ByteArray = ByteBuffer.allocate(FRAME_BYTES)
        .order(ByteOrder.BIG_ENDIAN)
        .putInt(CAN_ID)
        .put(DLC.toByte())
        .put(ByteArray(3))
        .put(data())
        .array()

    /**
     * The 8 data bytes. Bits are placed the same way [CanDecoder] reads
     * intel signals: signal bit `i` is bit `(start + i) % 8` of byte
     * `(start + i) / 8`.
     */
    private fun data(): ByteArray {
        val data = ByteArray(DLC)
        var value = ALL_WAKEUP_VALUE
        var bit = ALL_WAKEUP_START_BIT
        repeat(ALL_WAKEUP_BIT_LENGTH) {
            if (value and 1 != 0) {
                data[bit / 8] = (data[bit / 8].toInt() or (1 shl (bit % 8))).toByte()
            }
            value = value ushr 1
            bit++
        }
        return data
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
data class CanWakeOutcome(
    /** At least one wake request was sent. */
    val attempted: Boolean,
    /** Number of wake requests sent. */
    val attempts: Int,
    /** At least one request was accepted by the wifican service. */
    val accepted: Boolean
)

/**
 * Pure wake step run before an unlock command: sends up to
 * [maxAttempts] wake requests, stopping at the first one accepted.
 *
 * Nothing is sent when [canFresh] is true (the vehicle is awake) or when no
 * [canWake] is configured. An exception from [CanWake.wake] counts as a
 * rejected attempt. If the retry delay is interrupted, the step stops, the
 * interrupt flag is restored and the caller sees no acceptance.
 *
 * [sleepMs] is injectable so the retry is deterministic under JVM test.
 */
fun wakeVehicleBeforeUnlock(
    canWake: CanWake?,
    canFresh: Boolean,
    maxAttempts: Int = UnlockWakePolicy.MAX_ATTEMPTS,
    retryDelayMs: Long = UnlockWakePolicy.RETRY_DELAY_MS,
    sleepMs: (Long) -> Unit = { Thread.sleep(it) }
): CanWakeOutcome {
    if (canFresh || canWake == null) {
        return CanWakeOutcome(attempted = false, attempts = 0, accepted = false)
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
            canWake.wake()
        } catch (_: Exception) {
            false
        }
    }
    return CanWakeOutcome(attempted = attempts > 0, attempts = attempts, accepted = accepted)
}

/**
 * [CanWake] over the scooter's local wifican gRPC service: one
 * `WriteCanFrame` call carrying [CanWakeFrame.encode].
 *
 * [channelProvider] supplies the channel the telemetry CAN loop already uses
 * for `CanDumpStream`, so no second connection is opened; null (the loop is
 * between reconnects) means the wake is skipped. Each call is owned by
 * [scope], so cancelling the scope (service teardown) cancels a call in
 * flight, and is bounded by [writeDeadlineMs]. [stop] refuses further calls.
 *
 * Blocking: [wake] blocks the calling thread until the call completes, is
 * cancelled, or the deadline passes. `BinderUnlockActuator` calls it from
 * the BLE unlock handler thread, which is already allowed to block.
 */
class GrpcCanWake(
    private val channelProvider: () -> ManagedChannel?,
    private val scope: CoroutineScope,
    private val writeDeadlineMs: Long = WRITE_DEADLINE_MS
) : CanWake {

    @Volatile private var stopped = false

    /** The call currently in flight, if any, so [stop] can cancel it. */
    @Volatile private var inFlight: Deferred<Wifican.Response>? = null

    override fun wake(): Boolean {
        if (stopped) {
            Log.w(TAG, "wake frame not sent: wake source is stopped")
            return false
        }
        val channel = try {
            channelProvider()
        } catch (error: Exception) {
            Log.w(TAG, "wake frame not sent: channel lookup failed type=${error.javaClass.name}")
            null
        }
        if (channel == null) {
            Log.w(TAG, "wake frame not sent: no wifican channel")
            return false
        }
        val call = scope.async {
            WifiCanRpcGrpcKt.WifiCanRpcCoroutineStub(channel)
                .withDeadlineAfter(writeDeadlineMs, TimeUnit.MILLISECONDS)
                .writeCanFrame(
                    Wifican.CANPacket.newBuilder()
                        .setCanFrame(ByteString.copyFrom(CanWakeFrame.encode()))
                        .build()
                )
        }
        inFlight = call
        val response = try {
            runBlocking { call.await() }
        } catch (error: CancellationException) {
            Log.i(TAG, "wake frame cancelled before completing")
            return false
        } catch (error: StatusException) {
            Log.w(
                TAG,
                "wake frame failed: status=${error.status.code}" +
                    " description=${error.status.description}"
            )
            return false
        } catch (error: Exception) {
            Log.w(
                TAG,
                "wake frame failed type=${error.javaClass.name} message=${error.message}"
            )
            return false
        } finally {
            if (inFlight === call) inFlight = null
        }
        val accepted = response.status == Wifican.RespStatus.RESP_SUCCESS
        val statusMsg = response.statusMsg
        Log.i(
            TAG,
            "wake frame result: canId=0x${CanWakeFrame.CAN_ID.toString(16)} " +
                "status=${response.status} accepted=$accepted" +
                if (statusMsg.isEmpty()) "" else " statusMsg=${statusMsg.take(STATUS_MSG_LOG_MAX_CHARS)}"
        )
        return accepted
    }

    /** Refuses further wake requests and cancels one in flight. Never throws. */
    fun stop() {
        stopped = true
        inFlight?.cancel(CancellationException("CanWake stopped"))
    }

    companion object {
        const val TAG = "CanWake"

        /** Limit on one `WriteCanFrame` call, so a hung service cannot stall the unlock. */
        const val WRITE_DEADLINE_MS = 3_000L

        private const val STATUS_MSG_LOG_MAX_CHARS = 200
    }
}
