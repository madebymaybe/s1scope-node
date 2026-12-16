package com.olaha.service.ble

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

/**
 * Covers the pure Phase-2 logic extracted from the binder actuator:
 * actuator-result -> BLE status-code mapping and the lock-state
 * confirmation poll. The binder transactions themselves are Android-bound
 * and are compile-verified only (never exercised in JVM/emulator tests).
 */
class UnlockActuatorResultTest {

    // --- Result-code mapping ----------------------------------------------

    @Test
    fun confirmedAndDispatchedUnconfirmedMapToAccepted() {
        assertEquals(1, UnlockResultCodes.forActuatorResult(UnlockActuatorResult.CONFIRMED))
        assertEquals(
            1,
            UnlockResultCodes.forActuatorResult(UnlockActuatorResult.DISPATCHED_UNCONFIRMED)
        )
        // Legacy alias kept for compatibility also maps to accepted.
        assertEquals(1, UnlockResultCodes.forActuatorResult(UnlockActuatorResult.ACCEPTED))
        assertEquals(UnlockResultCodes.ACCEPTED, 1)
    }

    @Test
    fun failedMapsToVehicleCommandFailedCode7() {
        assertEquals(7, UnlockResultCodes.forActuatorResult(UnlockActuatorResult.FAILED))
        assertEquals(UnlockResultCodes.VEHICLE_COMMAND_FAILED, 7)
        // Controller companion constant must agree with the mapping table.
        assertEquals(
            UnlockResultCodes.VEHICLE_COMMAND_FAILED,
            BleUnlockController.RESULT_VEHICLE_COMMAND_FAILED
        )
        assertEquals(
            UnlockResultCodes.ACCEPTED,
            BleUnlockController.RESULT_ACCEPTED
        )
    }

    @Test
    fun notImplementedStaysCode5ForCompatibility() {
        assertEquals(
            5,
            UnlockResultCodes.forActuatorResult(UnlockActuatorResult.NOT_IMPLEMENTED)
        )
        assertEquals(
            UnlockResultCodes.ACTUATOR_NOT_IMPLEMENTED,
            BleUnlockController.RESULT_ACTUATOR_NOT_IMPLEMENTED
        )
    }

    // --- Confirmation polling ---------------------------------------------

    /** Fake monotonic clock advanced only by the fake sleeper. */
    private class FakeClock {
        var nowMs = 0L
        val sleeps = mutableListOf<Long>()
        val monotonic: () -> Long = { nowMs }
        val sleep: (Long) -> Unit = { ms ->
            sleeps.add(ms)
            nowMs += ms
        }
    }

    @Test
    fun alreadyUnlockedConfirmsImmediatelyWithoutSleeping() {
        val clock = FakeClock()
        val result = awaitUnlockConfirmation(
            lockedProvider = { false },
            monotonicMs = clock.monotonic,
            sleepMs = clock.sleep
        )
        assertEquals(UnlockActuatorResult.CONFIRMED, result)
        assertTrue("no sleep expected, got ${clock.sleeps}", clock.sleeps.isEmpty())
    }

    @Test
    fun alreadyLockedConfirmsImmediatelyWhenExpectingLocked() {
        val clock = FakeClock()
        val result = awaitUnlockConfirmation(
            lockedProvider = { true },
            monotonicMs = clock.monotonic,
            sleepMs = clock.sleep,
            expectedLocked = true
        )
        assertEquals(UnlockActuatorResult.CONFIRMED, result)
        assertTrue("no sleep expected, got ${clock.sleeps}", clock.sleeps.isEmpty())
    }

    @Test
    fun lockObservedOnThirdSampleConfirms() {
        val clock = FakeClock()
        val calls = AtomicInteger(0)
        // false, false, true -> confirmed on the sample after 2 sleeps.
        val result = awaitUnlockConfirmation(
            lockedProvider = { calls.incrementAndGet() >= 3 },
            monotonicMs = clock.monotonic,
            sleepMs = clock.sleep,
            expectedLocked = true
        )
        assertEquals(UnlockActuatorResult.CONFIRMED, result)
        assertEquals(listOf(250L, 250L), clock.sleeps)
    }

    @Test
    fun unlockObservedOnThirdSampleConfirms() {
        val clock = FakeClock()
        val calls = AtomicInteger(0)
        // true, true, false -> confirmed on the sample after 2 sleeps.
        val result = awaitUnlockConfirmation(
            lockedProvider = { if (calls.incrementAndGet() >= 3) false else true },
            monotonicMs = clock.monotonic,
            sleepMs = clock.sleep
        )
        assertEquals(UnlockActuatorResult.CONFIRMED, result)
        assertEquals(listOf(250L, 250L), clock.sleeps)
    }

    @Test
    fun stillLockedAtTimeoutIsDispatchedUnconfirmed() {
        val clock = FakeClock()
        val result = awaitUnlockConfirmation(
            lockedProvider = { true },
            monotonicMs = clock.monotonic,
            sleepMs = clock.sleep
        )
        assertEquals(UnlockActuatorResult.DISPATCHED_UNCONFIRMED, result)
        // 8000 ms window at 250 ms polls = exactly 32 sleeps, no overshoot.
        assertEquals(8_000L, clock.nowMs)
        assertEquals(32, clock.sleeps.size)
        assertTrue(clock.sleeps.all { it == 250L })
    }

    @Test
    fun unknownLockStateAtTimeoutIsDispatchedUnconfirmed() {
        val clock = FakeClock()
        val result = awaitUnlockConfirmation(
            lockedProvider = { null },
            monotonicMs = clock.monotonic,
            sleepMs = clock.sleep
        )
        assertEquals(UnlockActuatorResult.DISPATCHED_UNCONFIRMED, result)
        assertEquals(8_000L, clock.nowMs)
    }

    @Test
    fun finalSleepIsTruncatedAtDeadline() {
        val clock = FakeClock()
        val result = awaitUnlockConfirmation(
            lockedProvider = { true },
            timeoutMs = 1_000L,
            pollIntervalMs = 300L,
            monotonicMs = clock.monotonic,
            sleepMs = clock.sleep
        )
        assertEquals(UnlockActuatorResult.DISPATCHED_UNCONFIRMED, result)
        // 300 + 300 + 300 + truncated 100 = exactly the 1000 ms deadline.
        assertEquals(listOf(300L, 300L, 300L, 100L), clock.sleeps)
        assertEquals(1_000L, clock.nowMs)
    }

    @Test
    fun confirmationDeadlineDependsOnCanFreshnessAtDispatch() {
        // Fresh CAN at dispatch: the original 8 s window.
        assertEquals(8_000L, UnlockConfirmationPoll.TIMEOUT_MS)
        assertEquals(
            UnlockConfirmationPoll.TIMEOUT_MS,
            UnlockConfirmationPoll.timeoutMsFor(canFresh = true)
        )
        // Stale CAN at dispatch (parked/asleep): 20 s for wake + execute.
        assertEquals(20_000L, UnlockConfirmationPoll.TIMEOUT_STALE_CAN_MS)
        assertEquals(
            UnlockConfirmationPoll.TIMEOUT_STALE_CAN_MS,
            UnlockConfirmationPoll.timeoutMsFor(canFresh = false)
        )
    }

    @Test
    fun staleDeadlinePollsForFullTwentySecondsWhenStillLocked() {
        val clock = FakeClock()
        val result = awaitUnlockConfirmation(
            lockedProvider = { true },
            timeoutMs = UnlockConfirmationPoll.timeoutMsFor(canFresh = false),
            monotonicMs = clock.monotonic,
            sleepMs = clock.sleep
        )
        assertEquals(UnlockActuatorResult.DISPATCHED_UNCONFIRMED, result)
        // 20000 ms window at 250 ms polls = exactly 80 sleeps, no overshoot.
        assertEquals(20_000L, clock.nowMs)
        assertEquals(80, clock.sleeps.size)
        assertTrue(clock.sleeps.all { it == 250L })
    }

    @Test
    fun unlockObservedAfterFreshDeadlineStillConfirmsWithinStaleDeadline() {
        val clock = FakeClock()
        // Locked until 10 s into the window (past the 8 s fresh deadline,
        // e.g. vehicle wake latency), then unlocked.
        val result = awaitUnlockConfirmation(
            lockedProvider = { clock.nowMs < 10_000L },
            timeoutMs = UnlockConfirmationPoll.timeoutMsFor(canFresh = false),
            monotonicMs = clock.monotonic,
            sleepMs = clock.sleep
        )
        assertEquals(UnlockActuatorResult.CONFIRMED, result)
        assertEquals(10_000L, clock.nowMs)
        assertEquals(40, clock.sleeps.size)
    }

    @Test
    fun interruptionReturnsDispatchedUnconfirmedAndRestoresFlag() {
        val result = awaitUnlockConfirmation(
            lockedProvider = { true },
            monotonicMs = { 0L },
            sleepMs = { throw InterruptedException("test interrupt") }
        )
        assertEquals(UnlockActuatorResult.DISPATCHED_UNCONFIRMED, result)
        // Flag must be restored for the caller; clear it so later tests on
        // this thread are unaffected.
        assertTrue(Thread.currentThread().isInterrupted)
        Thread.interrupted()
    }
}
