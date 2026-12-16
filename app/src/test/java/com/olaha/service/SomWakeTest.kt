package com.olaha.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

/**
 * Phase-2b vehicle wake: the SOM wake sequence and the pure wake step.
 *
 * Verified here: the exact write order and hold of the stock sequence
 * (`keyon` → hold → `standby`), that every failure maps to `wake() == false`
 * without throwing, and the retry policy of [wakeVehicleBeforeUnlock].
 *
 * Not covered (Android binder bound, compile-verified only): the ordering in
 * `BinderUnlockActuator` — wake before tx2/tx5, and only when CAN is stale.
 * The ordering relies on the pure [wakeVehicleBeforeUnlock] tested below.
 */
class SomWakeTest {

    // --- SOM wake sequence -----------------------------------------------------

    private class FakeNode(
        private val failOn: Set<String> = emptySet()
    ) {
        val writes = mutableListOf<String>()
        val write: (String) -> Unit = { value ->
            if (value in failOn) throw java.io.IOException("fake write failure: $value")
            writes.add(value)
        }
    }

    private class FakeSleeper {
        val sleeps = mutableListOf<Long>()
        val sleep: (Long) -> Unit = { ms -> sleeps.add(ms) }
    }

    @Test
    fun wakeWritesKeyOnHoldsThenStandby() {
        val node = FakeNode()
        val sleeper = FakeSleeper()
        assertTrue(SomWake(holdMs = 200L, write = node.write, sleepMs = sleeper.sleep).wake())
        assertEquals(listOf("keyon", "standby"), node.writes)
        assertEquals(listOf(200L), sleeper.sleeps)
    }

    @Test
    fun theDefaultHoldIsTheStock200ms() {
        assertEquals(200L, SomWakeSequence.HOLD_MS)
        assertEquals("/sys/som_status/som-status", SomWakeSequence.STATUS_PATH)
    }

    @Test
    fun aFailedKeyOnWriteStillAttemptsStandbyAndReturnsFalse() {
        val node = FakeNode(failOn = setOf("keyon"))
        val sleeper = FakeSleeper()
        assertFalse(SomWake(write = node.write, sleepMs = sleeper.sleep).wake())
        assertEquals(listOf("standby"), node.writes)
        assertTrue("no hold after a failed key-on", sleeper.sleeps.isEmpty())
    }

    @Test
    fun aFailedStandbyWriteReturnsFalse() {
        val node = FakeNode(failOn = setOf("standby"))
        assertFalse(SomWake(write = node.write, sleepMs = FakeSleeper().sleep).wake())
        assertEquals(listOf("keyon"), node.writes)
    }

    @Test
    fun anInterruptedHoldStillWritesStandbyAndKeepsTheInterruptFlag() {
        val node = FakeNode()
        val wake = SomWake(
            write = node.write,
            sleepMs = { throw InterruptedException("test interrupt") }
        )
        try {
            assertFalse(wake.wake())
            assertEquals(listOf("keyon", "standby"), node.writes)
            assertTrue(Thread.currentThread().isInterrupted)
        } finally {
            Thread.interrupted()
        }
    }

    @Test
    fun wakeAfterStopDoesNothing() {
        val node = FakeNode()
        val wake = SomWake(write = node.write, sleepMs = FakeSleeper().sleep)
        wake.stop()
        assertFalse(wake.wake())
        assertTrue(node.writes.isEmpty())
    }

    // --- pure wake step --------------------------------------------------------

    /** Answers `results` in order (false past the end); throws on the listed call numbers. */
    private class FakeVehicleWake(
        private val results: List<Boolean>,
        private val throwOnCall: Set<Int> = emptySet()
    ) : VehicleWake {
        val calls = AtomicInteger(0)

        override fun wake(): Boolean {
            val call = calls.incrementAndGet()
            if (call in throwOnCall) throw IllegalStateException("fake wake failure")
            return results.getOrElse(call - 1) { false }
        }
    }

    private class FakeRetrySleeper {
        val sleeps = mutableListOf<Long>()
        val sleep: (Long) -> Unit = { ms -> sleeps.add(ms) }
    }

    @Test
    fun freshCanSkipsTheWakeEntirely() {
        val wake = FakeVehicleWake(results = listOf(true))
        val sleeper = FakeRetrySleeper()
        val outcome = wakeVehicleBeforeUnlock(wake, canFresh = true, sleepMs = sleeper.sleep)
        assertEquals(WakeOutcome(attempted = false, attempts = 0, accepted = false), outcome)
        assertEquals(0, wake.calls.get())
        assertTrue(sleeper.sleeps.isEmpty())
    }

    @Test
    fun staleCanWithoutAWakeSourceSendsNothing() {
        val sleeper = FakeRetrySleeper()
        val outcome = wakeVehicleBeforeUnlock(vehicleWake = null, canFresh = false, sleepMs = sleeper.sleep)
        assertEquals(WakeOutcome(attempted = false, attempts = 0, accepted = false), outcome)
        assertTrue(sleeper.sleeps.isEmpty())
    }

    @Test
    fun staleCanStopsAtTheFirstAcceptedWake() {
        val wake = FakeVehicleWake(results = listOf(true))
        val sleeper = FakeRetrySleeper()
        val outcome = wakeVehicleBeforeUnlock(wake, canFresh = false, sleepMs = sleeper.sleep)
        assertEquals(WakeOutcome(attempted = true, attempts = 1, accepted = true), outcome)
        assertEquals(1, wake.calls.get())
        assertTrue("no retry delay expected", sleeper.sleeps.isEmpty())
    }

    @Test
    fun staleCanRetriesOnceAfterTheRetryDelay() {
        val wake = FakeVehicleWake(results = listOf(false, true))
        val sleeper = FakeRetrySleeper()
        val outcome = wakeVehicleBeforeUnlock(wake, canFresh = false, sleepMs = sleeper.sleep)
        assertEquals(WakeOutcome(attempted = true, attempts = 2, accepted = true), outcome)
        assertEquals(2, wake.calls.get())
        assertEquals(listOf(150L), sleeper.sleeps)
    }

    @Test
    fun staleCanGivesUpAfterTwoRejectedWakes() {
        val wake = FakeVehicleWake(results = listOf(false, false, false))
        val sleeper = FakeRetrySleeper()
        val outcome = wakeVehicleBeforeUnlock(wake, canFresh = false, sleepMs = sleeper.sleep)
        assertEquals(WakeOutcome(attempted = true, attempts = 2, accepted = false), outcome)
        assertEquals(2, wake.calls.get())
        assertEquals(listOf(150L), sleeper.sleeps)
    }

    @Test
    fun aThrowingWakeCountsAsARejectedAttempt() {
        // Call 1 throws, call 2 is accepted.
        val wake = FakeVehicleWake(results = listOf(false, true), throwOnCall = setOf(1))
        val sleeper = FakeRetrySleeper()
        val outcome = wakeVehicleBeforeUnlock(wake, canFresh = false, sleepMs = sleeper.sleep)
        assertEquals(WakeOutcome(attempted = true, attempts = 2, accepted = true), outcome)
        assertEquals(listOf(150L), sleeper.sleeps)
    }

    @Test
    fun interruptedRetryDelayStopsTheStepAndKeepsTheInterruptFlag() {
        val wake = FakeVehicleWake(results = listOf(false, true))
        val outcome = wakeVehicleBeforeUnlock(
            vehicleWake = wake,
            canFresh = false,
            sleepMs = { throw InterruptedException("test interrupt") }
        )
        try {
            assertEquals(WakeOutcome(attempted = true, attempts = 1, accepted = false), outcome)
            assertEquals(1, wake.calls.get())
            assertTrue(Thread.currentThread().isInterrupted)
        } finally {
            Thread.interrupted()
        }
    }

    @Test
    fun policyConstantsMatchThePhase2bSpec() {
        assertEquals(2, UnlockWakePolicy.MAX_ATTEMPTS)
        assertEquals(150L, UnlockWakePolicy.RETRY_DELAY_MS)
    }
}
