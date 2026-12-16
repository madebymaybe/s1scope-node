package com.olaha.service.ble

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ProximityDeparturePolicyTest {

    private fun shouldLock(
        enabled: Boolean = true,
        lastSampleMs: Long = 1_000L,
        nowMs: Long = 1_000L + ProximityDeparturePolicy.AWAY_TIMEOUT_MS,
        alreadyAttempted: Boolean = false,
        locked: Boolean? = false
    ) = ProximityDeparturePolicy.shouldLock(
        enabled, lastSampleMs, nowMs, alreadyAttempted, locked
    )

    @Test
    fun locksExactlyWhenThePhoneHasBeenAwayLongEnough() {
        assertFalse(shouldLock(nowMs = 1_000L + ProximityDeparturePolicy.AWAY_TIMEOUT_MS - 1))
        assertTrue(shouldLock())
        assertTrue(shouldLock(nowMs = 1_000L + ProximityDeparturePolicy.AWAY_TIMEOUT_MS + 60_000L))
    }

    @Test
    fun neverLocksWithoutAnAuthenticatedSample() {
        assertFalse(shouldLock(lastSampleMs = 0L, nowMs = 999_999L))
    }

    @Test
    fun doesNotLockWhenProximityIsDisabled() {
        assertFalse(shouldLock(enabled = false))
    }

    @Test
    fun attemptsOnlyOncePerAbsence() {
        assertFalse(shouldLock(alreadyAttempted = true))
    }

    @Test
    fun locksOnlyAKnownUnlockedVehicle() {
        assertFalse(shouldLock(locked = true))
        assertFalse(shouldLock(locked = null))
        assertTrue(shouldLock(locked = false))
    }

    @Test
    fun awayClearsSuppressionAfterTheSameTimeout() {
        assertFalse(ProximityDeparturePolicy.isAway(1_000L, 1_000L + ProximityDeparturePolicy.AWAY_TIMEOUT_MS - 1))
        assertTrue(ProximityDeparturePolicy.isAway(1_000L, 1_000L + ProximityDeparturePolicy.AWAY_TIMEOUT_MS))
        assertFalse(ProximityDeparturePolicy.isAway(0L, 999_999L))
    }

    @Test
    fun theTimeoutIsTwentySeconds() {
        org.junit.Assert.assertEquals(20_000L, ProximityDeparturePolicy.AWAY_TIMEOUT_MS)
    }
}
