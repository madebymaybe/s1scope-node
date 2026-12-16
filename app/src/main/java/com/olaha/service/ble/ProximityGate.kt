package com.olaha.service.ble

/**
 * Dwell detection for proximity unlock: the scooter must see an
 * authenticated phone close by, repeatedly, before it even asks
 * [UnlockGate] to consider an unlock.
 *
 * Semantics of [feed]:
 * - a sample counts towards the trigger only when its token verified
 *   (`validToken == true`) *and* its RSSI is at least [thresholdDbm];
 * - it triggers (returns true) exactly once, on the sample that reaches
 *   [REQUIRED_SAMPLES] qualifying samples within a sliding [WINDOW_MS]
 *   window, then enters a [COOLDOWN_MS] cooldown during which all samples
 *   are ignored;
 * - qualifying evidence older than [WINDOW_MS] is pruned, and more than
 *   [WINDOW_MS] without any valid-token sample clears the evidence — so a
 *   phone that leaves and returns starts the dwell count over;
 * - invalid-token samples never count and never reset the count. Choice,
 *   documented deliberately: unauthenticated noise or spoofed advertisements
 *   nearby must not be able to erase evidence of the legitimate phone
 *   approaching, and they carry no information about the legitimate phone's
 *   presence. Expiry is purely time-based and is applied on the next
 *   valid-token sample. (Invalid tokens also do not refresh the
 *   "last valid sample" timestamp.)
 *
 * All times are injected (`nowMs`), so behaviour is deterministic in tests.
 * The threshold is clamped to the same -90..-50 dBm range as
 * [BleConfig.proximityRssiThresholdDbm].
 */
class ProximityGate(thresholdDbm: Int = DEFAULT_THRESHOLD_DBM) {
    var thresholdDbm: Int = thresholdDbm.coerceIn(MIN_THRESHOLD_DBM, MAX_THRESHOLD_DBM)
        private set

    private val qualifyingTimesMs = mutableListOf<Long>()
    private var lastValidTokenMs: Long? = null
    private var cooldownUntilMs: Long? = null

    /**
     * Feeds one scan sample. Returns true only on the single sample that
     * completes the dwell requirement.
     */
    @Synchronized
    fun feed(validToken: Boolean, rssi: Int, nowMs: Long): Boolean {
        val cooldown = cooldownUntilMs
        if (cooldown != null && nowMs < cooldown) return false

        if (!validToken) return false

        val lastValid = lastValidTokenMs
        if (lastValid != null && nowMs - lastValid > WINDOW_MS) {
            qualifyingTimesMs.clear()
        }
        lastValidTokenMs = nowMs

        pruneWindowLocked(nowMs)

        if (rssi < thresholdDbm) return false

        qualifyingTimesMs.add(nowMs)
        if (qualifyingTimesMs.size >= REQUIRED_SAMPLES) {
            qualifyingTimesMs.clear()
            cooldownUntilMs = nowMs + COOLDOWN_MS
            return true
        }
        return false
    }

    /** Qualifying samples still inside the window ending at [nowMs]. */
    @Synchronized
    fun pendingCount(nowMs: Long): Int {
        pruneWindowLocked(nowMs)
        return qualifyingTimesMs.size
    }

    @Synchronized
    fun reset() {
        qualifyingTimesMs.clear()
        lastValidTokenMs = null
        cooldownUntilMs = null
    }

    private fun pruneWindowLocked(nowMs: Long) {
        qualifyingTimesMs.removeAll { nowMs - it > WINDOW_MS }
    }

    companion object {
        const val DEFAULT_THRESHOLD_DBM = -70
        const val MIN_THRESHOLD_DBM = -90
        const val MAX_THRESHOLD_DBM = -50
        const val REQUIRED_SAMPLES = 3
        const val WINDOW_MS = 60_000L
        const val COOLDOWN_MS = 60_000L
    }
}
