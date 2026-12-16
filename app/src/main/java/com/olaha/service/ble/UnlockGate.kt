package com.olaha.service.ble

/** Which of the two independent BLE unlock behaviours produced a request. */
enum class UnlockSource {
    /** Phone connects over GATT, authenticates, then requests unlock. */
    CONNECTION,

    /** Scooter detects an authenticated phone advertisement nearby. */
    PROXIMITY
}

/** Every reason [UnlockGate] can deny a request. Exactly one applies per denial. */
enum class UnlockDenyReason {
    /** The per-source toggle is off. */
    DISABLED,

    /** No usable 32-byte BLE secret is provisioned. */
    NO_SECRET,

    /** The vehicle is already unlocked; there is nothing to do. */
    ALREADY_UNLOCKED,

    /** Lock state is unknown (`locked == null`); fail closed. */
    NOT_LOCKED_KNOWN,

    /** Speed is unknown or non-zero; fail closed (mandatory interlock). */
    MOVING_OR_SPEED_UNKNOWN,

    /** Vehicle state is known and is not "Parked". */
    VEHICLE_NOT_PARKED,

    /** CAN telemetry is stale, so interlock inputs cannot be trusted. */
    STALE_CAN,

    /** An accepted request happened within the minimum interval. */
    RATE_LIMITED,

    /** Too many consecutive authentication failures; temporary lockout. */
    LOCKED_OUT
}

/**
 * Everything [UnlockGate.evaluate] needs for one decision. All values are
 * snapshots taken by the caller at decision time; `nowMs` is injected so the
 * gate is deterministic under test.
 */
data class UnlockGateInput(
    val source: UnlockSource,
    val connectionEnabled: Boolean,
    val proximityEnabled: Boolean,
    val secretProvisioned: Boolean,
    val locked: Boolean?,
    val speedKmh: Double?,
    val vehicleState: String?,
    val canFresh: Boolean,
    val nowMs: Long
)

/** Outcome of [UnlockGate.evaluate]: [denyReason] is null exactly when allowed. */
data class UnlockGateDecision(
    val allowed: Boolean,
    val denyReason: UnlockDenyReason? = null
)

/**
 * Pure interlock + rate limiting for BLE unlock requests.
 *
 * Fail-closed rules, in check order:
 * 1. the toggle for the request's source must be on ([UnlockDenyReason.DISABLED]);
 * 2. a secret must be provisioned ([UnlockDenyReason.NO_SECRET]);
 * 3. five consecutive auth failures lock the gate out for 60 s
 *    ([UnlockDenyReason.LOCKED_OUT]);
 * 4. at least 5 s must pass between accepted requests
 *    ([UnlockDenyReason.RATE_LIMITED]);
 * 5. CAN telemetry must be fresh ([UnlockDenyReason.STALE_CAN]);
 * 6. lock state must be known ([UnlockDenyReason.NOT_LOCKED_KNOWN]) and locked
 *    ([UnlockDenyReason.ALREADY_UNLOCKED]);
 * 7. speed must be known and exactly 0.0 km/h
 *    ([UnlockDenyReason.MOVING_OR_SPEED_UNKNOWN]) — never actuate on unknown
 *    speed;
 * 8. vehicle state, *when known*, must be "Parked"
 *    ([UnlockDenyReason.VEHICLE_NOT_PARKED]). A null vehicle state is allowed
 *    to pass this check only because the stronger interlocks above (fresh
 *    CAN, known-locked, known-zero speed) have already passed; a known
 *    non-"Parked" state (including "Unknown") always denies.
 *
 * [evaluate] is stateful in exactly one way: an allowed decision records the
 * acceptance time used by the rate limiter. Authentication outcomes are fed
 * separately via [recordAuthFailure]/[recordAuthSuccess]; a success resets
 * the consecutive-failure count and clears any (expired or active) lockout.
 * When the lockout expires, the failure count resets so the next failure
 * counts as the first of a new run.
 */
class UnlockGate {
    private var lastAcceptedMs: Long? = null
    private var consecutiveAuthFailuresCount: Int = 0
    private var lockedOutUntilMsValue: Long? = null

    @Synchronized
    fun evaluate(input: UnlockGateInput): UnlockGateDecision {
        clearExpiredLockoutLocked(input.nowMs)

        val enabled = when (input.source) {
            UnlockSource.CONNECTION -> input.connectionEnabled
            UnlockSource.PROXIMITY -> input.proximityEnabled
        }
        if (!enabled) return denied(UnlockDenyReason.DISABLED)
        if (!input.secretProvisioned) return denied(UnlockDenyReason.NO_SECRET)
        if (lockedOutUntilMsValue != null) return denied(UnlockDenyReason.LOCKED_OUT)

        val lastAccepted = lastAcceptedMs
        if (lastAccepted != null && input.nowMs - lastAccepted < MIN_ACCEPTED_INTERVAL_MS) {
            return denied(UnlockDenyReason.RATE_LIMITED)
        }

        if (!input.canFresh) return denied(UnlockDenyReason.STALE_CAN)
        if (input.locked == null) return denied(UnlockDenyReason.NOT_LOCKED_KNOWN)
        if (!input.locked) return denied(UnlockDenyReason.ALREADY_UNLOCKED)

        val speed = input.speedKmh
        if (speed == null || speed != 0.0) {
            return denied(UnlockDenyReason.MOVING_OR_SPEED_UNKNOWN)
        }

        val vehicleState = input.vehicleState
        if (vehicleState != null && vehicleState != PARKED_STATE) {
            return denied(UnlockDenyReason.VEHICLE_NOT_PARKED)
        }

        lastAcceptedMs = input.nowMs
        return UnlockGateDecision(allowed = true, denyReason = null)
    }

    /**
     * Records one authentication failure. The [MAX_CONSECUTIVE_AUTH_FAILURES]th
     * consecutive failure starts a [LOCKOUT_DURATION_MS] lockout. Failures
     * recorded while a lockout is already active do not extend it.
     */
    @Synchronized
    fun recordAuthFailure(nowMs: Long) {
        clearExpiredLockoutLocked(nowMs)
        if (lockedOutUntilMsValue != null) return
        consecutiveAuthFailuresCount += 1
        if (consecutiveAuthFailuresCount >= MAX_CONSECUTIVE_AUTH_FAILURES) {
            lockedOutUntilMsValue = nowMs + LOCKOUT_DURATION_MS
        }
    }

    /** A successful authentication resets the failure run and any lockout. */
    @Synchronized
    fun recordAuthSuccess() {
        consecutiveAuthFailuresCount = 0
        lockedOutUntilMsValue = null
    }

    @Synchronized
    fun consecutiveAuthFailures(): Int = consecutiveAuthFailuresCount

    @Synchronized
    fun lockedOutUntilMs(): Long? {
        lockedOutUntilMsValue?.let { until ->
            // Expiry is time-based; report the stored value without a clock here.
            return until
        }
        return null
    }

    @Synchronized
    fun isLockedOut(nowMs: Long): Boolean {
        clearExpiredLockoutLocked(nowMs)
        return lockedOutUntilMsValue != null
    }

    private fun clearExpiredLockoutLocked(nowMs: Long) {
        val until = lockedOutUntilMsValue ?: return
        if (nowMs >= until) {
            lockedOutUntilMsValue = null
            consecutiveAuthFailuresCount = 0
        }
    }

    private fun denied(reason: UnlockDenyReason): UnlockGateDecision =
        UnlockGateDecision(allowed = false, denyReason = reason)

    companion object {
        const val MIN_ACCEPTED_INTERVAL_MS = 5_000L
        const val MAX_CONSECUTIVE_AUTH_FAILURES = 5
        const val LOCKOUT_DURATION_MS = 60_000L
        const val PARKED_STATE = "Parked"
    }
}
