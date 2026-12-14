package com.olaha.service.companion

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class BackoffTest {

    @Test
    fun fullJitterStaysWithinTheExponentialCeiling() {
        val backoff = Backoff(baseMillis = 1_000, capMillis = 5_000) { 0.5 }
        assertEquals(500L, backoff.delayMillis(0))
        assertEquals(1_000L, backoff.delayMillis(1))
        assertEquals(2_000L, backoff.delayMillis(2))
        assertEquals(2_500L, backoff.delayMillis(3)) // capped at 5s
        assertEquals(2_500L, backoff.delayMillis(20))
    }

    @Test
    fun jitterSpansZeroToTheCeiling() {
        val low = Backoff(baseMillis = 1_000, capMillis = 60_000) { 0.0 }
        val high = Backoff(baseMillis = 1_000, capMillis = 60_000) { 1.0 }
        assertEquals(0L, low.delayMillis(3))
        assertEquals(8_000L, high.delayMillis(3))
    }

    @Test
    fun attemptsNeverProduceMoreThanTheCap() {
        val backoff = Backoff(baseMillis = 1_000, capMillis = 300_000) { 0.999 }
        for (attempt in 0..40) {
            assertTrue(attempt.toString(), backoff.delayMillis(attempt) <= 300_000L)
        }
    }
}
