package com.olaha.service.ble

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ProximityGateTest {

    private fun strong() = ProximityGate.DEFAULT_THRESHOLD_DBM + 10

    /** Feeds [count] valid-token samples of [rssi], one second apart, from [startMs]. */
    private fun feedAll(
        gate: ProximityGate,
        rssi: Int,
        startMs: Long,
        count: Int
    ): List<Boolean> = (0 until count).map { gate.feed(true, rssi, startMs + it * 1_000L) }

    @Test
    fun triggersOnceAfterThreeQualifyingSamples() {
        val gate = ProximityGate()
        // The first two samples only warm up the RSSI median.
        assertEquals(listOf(false, false, false, false, true), feedAll(gate, strong(), 0L, 5))
        assertEquals(0, gate.pendingCount(4_000L))
    }

    @Test
    fun rssIsAtThresholdCountsButBelowThresholdDoesNot() {
        val below = ProximityGate(thresholdDbm = -70)
        assertTrue(feedAll(below, -71, 0L, 8).none { it })
        assertEquals(0, below.pendingCount(7_000L))

        // Exactly at the threshold counts (>=). The fifth sample triggers.
        val at = ProximityGate(thresholdDbm = -70)
        assertEquals(listOf(false, false, false, false, true), feedAll(at, -70, 0L, 5))
    }

    @Test
    fun invalidTokenSamplesNeverCountAndDoNotReset() {
        val gate = ProximityGate()
        assertFalse(gate.feed(false, strong(), 0L))
        assertFalse(gate.feed(false, strong(), 500L))
        assertFalse(gate.feed(false, strong(), 1_000L))
        assertEquals(0, gate.pendingCount(1_000L))

        // Warm up, then an invalid sample between valid ones.
        assertFalse(gate.feed(true, strong(), 2_000L))
        assertFalse(gate.feed(true, strong(), 3_000L))
        assertFalse(gate.feed(true, strong(), 4_000L)) // median ready: pending 1
        assertEquals(1, gate.pendingCount(4_000L))
        assertFalse(gate.feed(false, strong(), 4_500L))
        assertEquals(1, gate.pendingCount(4_500L))
        assertFalse(gate.feed(true, strong(), 5_000L)) // pending 2
        assertTrue(gate.feed(true, strong(), 6_000L)) // pending 3: trigger
    }

    @Test
    fun validButWeakSamplesDoNotCount() {
        val gate = ProximityGate()
        assertTrue(feedAll(gate, -85, 0L, 8).none { it })
        assertEquals(0, gate.pendingCount(7_000L))
    }

    @Test
    fun oneStrongSpikeAmongWeakSamplesDoesNotQualify() {
        val gate = ProximityGate(thresholdDbm = -70)
        assertFalse(gate.feed(true, -85, 0L))
        assertFalse(gate.feed(true, -85, 1_000L))
        // Buffer is [-85, -85, -50]: median -85, so the spike is rejected.
        assertFalse(gate.feed(true, -50, 2_000L))
        assertFalse(gate.feed(true, -85, 3_000L))
        assertEquals(0, gate.pendingCount(3_000L))
    }

    @Test
    fun oneWeakOutlierAmongStrongSamplesStillQualifies() {
        val gate = ProximityGate(thresholdDbm = -70)
        assertFalse(gate.feed(true, -60, 0L))
        assertFalse(gate.feed(true, -60, 1_000L))
        assertFalse(gate.feed(true, -60, 2_000L)) // pending 1
        // Buffer is [-60, -60, -60, -95]: median -60, the dip is ignored.
        assertFalse(gate.feed(true, -95, 3_000L)) // pending 2
        assertTrue(gate.feed(true, -60, 4_000L)) // pending 3: trigger
    }

    @Test
    fun samplesOlderThanTheWindowExpire() {
        val gate = ProximityGate()
        assertFalse(gate.feed(true, strong(), 0L))
        assertFalse(gate.feed(true, strong(), 1_000L))
        // 61 s after the last sample: evidence and RSSI history are cleared,
        // so this starts over (two samples of warm-up, then fresh dwell).
        assertFalse(gate.feed(true, strong(), 62_000L))
        assertEquals(0, gate.pendingCount(62_000L))
        assertFalse(gate.feed(true, strong(), 63_000L))
        assertFalse(gate.feed(true, strong(), 64_000L)) // pending 1
        assertEquals(1, gate.pendingCount(64_000L))
        assertFalse(gate.feed(true, strong(), 65_000L))
        assertTrue(gate.feed(true, strong(), 66_000L))
    }

    @Test
    fun resetsAfterSixtySecondsWithoutAValidSample() {
        val gate = ProximityGate()
        assertFalse(gate.feed(true, strong(), 0L))
        assertFalse(gate.feed(true, strong(), 1_000L))
        assertFalse(gate.feed(true, strong(), 2_000L)) // pending 1
        // >60 s with no valid-token sample: the earlier evidence is dropped.
        assertFalse(gate.feed(true, strong(), 63_000L))
        assertEquals(0, gate.pendingCount(63_000L))
        assertFalse(gate.feed(true, strong(), 64_000L))
        assertFalse(gate.feed(true, strong(), 65_000L)) // pending 1
        assertFalse(gate.feed(true, strong(), 66_000L))
        assertTrue(gate.feed(true, strong(), 67_000L))
    }

    @Test
    fun cooldownAfterTriggerIgnoresSamplesThenRequiresFreshDwell() {
        val gate = ProximityGate()
        assertTrue(feedAll(gate, strong(), 0L, 5).last()) // trigger at 4 s

        // During the 60 s cooldown nothing counts and nothing re-triggers.
        assertTrue(feedAll(gate, strong(), 5_000L, 3).none { it })
        assertEquals(0, gate.pendingCount(7_000L))

        // Cooldown runs until 64 s; fresh dwell is required afterwards.
        assertFalse(gate.feed(true, strong(), 64_000L))
        assertFalse(gate.feed(true, strong(), 65_000L))
        assertTrue(gate.feed(true, strong(), 66_000L))
    }

    @Test
    fun thresholdIsClampedToSupportedRange() {
        assertEquals(-50, ProximityGate(thresholdDbm = 0).thresholdDbm)
        assertEquals(-90, ProximityGate(thresholdDbm = -200).thresholdDbm)
        assertEquals(-70, ProximityGate().thresholdDbm)
    }
}
