package com.olaha.service.ble

/**
 * Rules for the proximity *lock* half of BLE unlock: once the authenticated
 * phone has been away for [AWAY_TIMEOUT_MS], the scooter locks itself (the
 * [LockGate] still decides whether the vehicle state allows it).
 *
 * "Away" is measured from the last advertisement whose token verified. A
 * weak advertisement still counts as presence: only a verified token updates
 * the timestamp, so losing the phone at the edge of range does not start the
 * timer, but the phone going silent does.
 */
object ProximityDeparturePolicy {
    /** How long the phone must be gone before a lock is attempted. */
    const val AWAY_TIMEOUT_MS = 20_000L

    /** How often the departure check runs on the BLE handler thread. */
    const val CHECK_INTERVAL_MS = 5_000L

    /**
     * Whether a departure lock should be attempted now:
     * - proximity unlock must be enabled,
     * - at least one authenticated sample must have been seen
     *   ([lastSampleMs] > 0),
     * - the phone must be away for at least [AWAY_TIMEOUT_MS],
     * - no attempt must have been made for this absence, and
     * - the vehicle must be known unlocked ([locked] == false); an unknown
     *   or already-locked state needs no lock.
     */
    fun shouldLock(
        enabled: Boolean,
        lastSampleMs: Long,
        nowMs: Long,
        alreadyAttempted: Boolean,
        locked: Boolean?
    ): Boolean =
        enabled &&
            lastSampleMs > 0L &&
            nowMs - lastSampleMs >= AWAY_TIMEOUT_MS &&
            !alreadyAttempted &&
            locked == false

    /** Whether the phone has been away long enough to clear a post-lock suppression. */
    fun isAway(lastSampleMs: Long, nowMs: Long): Boolean =
        lastSampleMs > 0L && nowMs - lastSampleMs >= AWAY_TIMEOUT_MS
}
