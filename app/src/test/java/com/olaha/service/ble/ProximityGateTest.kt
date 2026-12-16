package com.olaha.service.ble

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ProximityGateTest {

    private fun strong() = ProximityGate.DEFAULT_THRESHOLD_DBM + 10

    @Test
    fun triggersOnceAfterThreeQualifyingSamples() {
        val gate = ProximityGate()
        assertFalse(gate.feed(true, strong(), 0L))
        assertFalse(gate.feed(true, strong(), 1_000L))
        assertTrue(gate.feed(true, strong(), 2_000L))
    }

    @Test
    fun rssIsAtThresholdCountsButBelowThresholdDoesNot() {
        val gate = ProximityGate(thresholdDbm = -70)
        // Below threshold: never counts, however often repeated.
        assertFalse(gate.feed(true, -71, 0L))
        assertFalse(gate.feed(true, -71, 1_000L))
        assertFalse(gate.feed(true, -71, 2_000L))
        assertEquals(0, gate.pendingCount(2_000L))
        // Exactly at the threshold counts (>=).
        assertFalse(gate.feed(true, -70, 3_000L))
        assertFalse(gate.feed(true, -70, 4_000L))
        assertTrue(gate.feed(true, -70, 5_000L))
    }

    @Test
    fun invalidTokenSamplesNeverCountAndDoNotReset() {
        val gate = ProximityGate()
        assertFalse(gate.feed(false, strong(), 0L))
        assertFalse(gate.feed(false, strong(), 500L))
        assertFalse(gate.feed(false, strong(), 1_000L))
        assertEquals(0, gate.pendingCount(1_000L))

        assertFalse(gate.feed(true, strong(), 2_000L))
        // An invalid sample in between neither counts nor resets the count.
        assertFalse(gate.feed(false, strong(), 3_000L))
        assertEquals(1, gate.pendingCount(3_000L))
        assertFalse(gate.feed(true, strong(), 4_000L))
        assertTrue(gate.feed(true, strong(), 5_000L))
    }

    @Test
    fun validButWeakSamplesDoNotCount() {
        val gate = ProximityGate()
        assertFalse(gate.feed(true, -85, 0L))
        assertFalse(gate.feed(true, -85, 1_000L))
        assertFalse(gate.feed(true, -85, 2_000L))
        assertEquals(0, gate.pendingCount(2_000L))
    }

    @Test
    fun samplesOlderThanTheWindowExpire() {
        val gate = ProximityGate()
        assertFalse(gate.feed(true, strong(), 0L))
        assertFalse(gate.feed(true, strong(), 1_000L))
        // 61 s after the first sample: it has expired out of the window, so
        // this is only the second in-window sample, not the third.
        assertFalse(gate.feed(true, strong(), 61_000L))
        assertFalse(gate.feed(true, strong(), 62_000L))
        assertTrue(gate.feed(true, strong(), 63_000L))
    }

    @Test
    fun resetsAfterSixtySecondsWithoutAValidSample() {
        val gate = ProximityGate()
        assertFalse(gate.feed(true, strong(), 0L))
        assertFalse(gate.feed(true, strong(), 1_000L))
        // >60 s with no valid-token sample: the earlier evidence is dropped.
        assertFalse(gate.feed(true, strong(), 62_000L))
        assertEquals(1, gate.pendingCount(62_000L))
        assertFalse(gate.feed(true, strong(), 63_000L))
        assertTrue(gate.feed(true, strong(), 64_000L))
    }

    @Test
    fun cooldownAfterTriggerIgnoresSamplesThenRequiresFreshDwell() {
        val gate = ProximityGate()
        assertFalse(gate.feed(true, strong(), 0L))
        assertFalse(gate.feed(true, strong(), 1_000L))
        assertTrue(gate.feed(true, strong(), 2_000L))

        // Triggered exactly once: samples during the 60 s cooldown do not
        // re-trigger and do not count towards the next dwell.
        assertFalse(gate.feed(true, strong(), 3_000L))
        assertFalse(gate.feed(true, strong(), 4_000L))
        assertFalse(gate.feed(true, strong(), 5_000L))
        assertEquals(0, gate.pendingCount(5_000L))

        // Cooldown runs until 62_000; fresh dwell is required afterwards.
        assertFalse(gate.feed(true, strong(), 62_000L))
        assertFalse(gate.feed(true, strong(), 63_000L))
        assertTrue(gate.feed(true, strong(), 64_000L))
    }

    @Test
    fun thresholdIsClampedToSupportedRange() {
        assertEquals(-50, ProximityGate(thresholdDbm = 0).thresholdDbm)
        assertEquals(-90, ProximityGate(thresholdDbm = -200).thresholdDbm)
        assertEquals(-70, ProximityGate().thresholdDbm)
    }
}
