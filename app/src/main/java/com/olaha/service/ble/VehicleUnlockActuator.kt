package com.olaha.service.ble

import android.util.Log

/** Result of asking the vehicle to unlock. */
enum class UnlockActuatorResult {
    /** The vehicle was actuated (Phase 2 only; never returned today). */
    ACCEPTED,

    /** Actuation is not wired yet; the request was only logged. */
    NOT_IMPLEMENTED,

    /** Actuation was attempted and failed (Phase 2 only). */
    FAILED
}

/**
 * The last step of a BLE unlock request: actually actuating the vehicle.
 *
 * Implementations must only ever be called by the controller after
 * authentication succeeded *and* [UnlockGate] allowed the request. The
 * actuator itself performs no interlock checks.
 */
interface VehicleUnlockActuator {
    fun requestUnlock(source: UnlockSource, nowMs: Long): UnlockActuatorResult
}

/**
 * Phase-1 actuator: logs the would-be unlock and reports
 * [UnlockActuatorResult.NOT_IMPLEMENTED]. The vehicle is **not** unlocked.
 * This proves the auth + gate pipeline end-to-end (GATT/advertising/scanning,
 * HMAC verification, interlocks, rate limits) without touching CAN.
 *
 * Phase 2 must replace this implementation with real CAN actuation, and
 * before writing any frame it must confirm, on the bench/vehicle:
 * 1. the semantics of CAN id `0x690` (`SOM_BLEto_BCM`): the CommandType byte
 *    and Data payload layout for an unlock request, including any counter,
 *    checksum or "auth success" precondition the BCM expects;
 * 2. the `WriteCanFrame` request format from the (Axiom) wifican proto when
 *    that RPC is added to the scooter's `wifican.proto` — frame id, payload
 *    length, byte order and any transport/session requirements. The current
 *    scooter proto is read-only and intentionally omits it;
 * 3. confirmation via the `0x144` lock-state transition
 *    (`Vehicle_state_BCM_ULock`: 3.0 = locked, 1.0 = unlocked) that the
 *    vehicle actually unlocked, and the timeout/behaviour when it does not.
 *
 * Until those three are confirmed, this log-only implementation stays.
 */
class LogOnlyUnlockActuator(private val tag: String = TAG) : VehicleUnlockActuator {
    override fun requestUnlock(source: UnlockSource, nowMs: Long): UnlockActuatorResult {
        Log.i(
            tag,
            "BLE unlock request (log-only phase): source=$source atMs=$nowMs — " +
                "actuation NOT implemented, vehicle NOT unlocked"
        )
        return UnlockActuatorResult.NOT_IMPLEMENTED
    }

    companion object {
        const val TAG = "OlaBleUnlock"
    }
}
