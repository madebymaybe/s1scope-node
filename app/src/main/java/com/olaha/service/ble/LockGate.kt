package com.olaha.service.ble

/** Every reason [LockGate] can deny a lock request. Exactly one applies per denial. */
enum class LockDenyReason {
    /** The per-source toggle is off. */
    DISABLED,

    /** No usable 32-byte BLE secret is provisioned. */
    NO_SECRET,

    /** Too many consecutive authentication failures; temporary lockout. */
    LOCKED_OUT,

    /**
     * CAN telemetry is stale: the vehicle may be asleep and its motion
     * state cannot be trusted. An asleep vehicle is already locked, so a
     * lock request in that state is denied rather than woken.
     */
    STALE_CAN,

    /** Lock state is unknown (`locked == null`); fail closed. */
    NOT_LOCKED_KNOWN,

    /** The vehicle is already locked; there is nothing to do. */
    ALREADY_LOCKED,

    /** Speed is unknown or non-zero; fail closed (mandatory interlock). */
    MOVING_OR_SPEED_UNKNOWN,

    /** Vehicle state is known and is not "Parked". */
    VEHICLE_NOT_PARKED
}

/** Everything [LockGate.evaluate] needs for one decision. */
data class LockGateInput(
    val source: UnlockSource,
    val connectionEnabled: Boolean,
    val proximityEnabled: Boolean,
    val secretProvisioned: Boolean,
    val lockedOut: Boolean,
    val locked: Boolean?,
    val speedKmh: Double?,
    val vehicleState: String?,
    val canFresh: Boolean
)

/** Outcome of [LockGate.evaluate]: [denyReason] is null exactly when allowed. */
data class LockGateDecision(
    val allowed: Boolean,
    val denyReason: LockDenyReason? = null
)

/**
 * Pure interlock for BLE lock requests (the counterpart of [UnlockGate]).
 *
 * Fail-closed rules, in check order:
 * 1. the toggle for the request's source must be on ([LockDenyReason.DISABLED]);
 * 2. a secret must be provisioned ([LockDenyReason.NO_SECRET]);
 * 3. a lockout from authentication failures is honoured
 *    ([LockDenyReason.LOCKED_OUT]);
 * 4. CAN telemetry must be fresh ([LockDenyReason.STALE_CAN]): locking while
 *    the motion state is unknown is refused, and an asleep vehicle is already
 *    locked;
 * 5. lock state must be known ([LockDenyReason.NOT_LOCKED_KNOWN]) and
 *    unlocked ([LockDenyReason.ALREADY_LOCKED]);
 * 6. speed must be known and exactly 0.0 km/h
 *    ([LockDenyReason.MOVING_OR_SPEED_UNKNOWN]) \u2014 never lock a moving vehicle;
 * 7. vehicle state, *when known*, must be "Parked"
 *    ([LockDenyReason.VEHICLE_NOT_PARKED]).
 *
 * Stateless and deterministic: rate limiting and auth-failure accounting stay
 * in the controller's [UnlockGate] instance, which owns that state.
 */
object LockGate {
    const val PARKED_STATE = "Parked"

    fun evaluate(input: LockGateInput): LockGateDecision {
        val enabled = when (input.source) {
            UnlockSource.CONNECTION -> input.connectionEnabled
            UnlockSource.PROXIMITY -> input.proximityEnabled
        }
        if (!enabled) return denied(LockDenyReason.DISABLED)
        if (!input.secretProvisioned) return denied(LockDenyReason.NO_SECRET)
        if (input.lockedOut) return denied(LockDenyReason.LOCKED_OUT)
        if (!input.canFresh) return denied(LockDenyReason.STALE_CAN)

        if (input.locked == null) return denied(LockDenyReason.NOT_LOCKED_KNOWN)
        if (input.locked) return denied(LockDenyReason.ALREADY_LOCKED)

        val speed = input.speedKmh
        if (speed == null || speed != 0.0) {
            return denied(LockDenyReason.MOVING_OR_SPEED_UNKNOWN)
        }

        val vehicleState = input.vehicleState
        if (vehicleState != null && vehicleState != PARKED_STATE) {
            return denied(LockDenyReason.VEHICLE_NOT_PARKED)
        }

        return LockGateDecision(allowed = true, denyReason = null)
    }

    private fun denied(reason: LockDenyReason): LockGateDecision =
        LockGateDecision(allowed = false, denyReason = reason)
}
