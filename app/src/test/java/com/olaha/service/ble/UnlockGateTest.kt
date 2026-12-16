package com.olaha.service.ble

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UnlockGateTest {

    private fun validInput(
        nowMs: Long = 10_000L,
        source: UnlockSource = UnlockSource.CONNECTION,
        connectionEnabled: Boolean = true,
        proximityEnabled: Boolean = true,
        secretProvisioned: Boolean = true,
        locked: Boolean? = true,
        speedKmh: Double? = 0.0,
        vehicleState: String? = "Parked",
        canFresh: Boolean = true
    ) = UnlockGateInput(
        source = source,
        connectionEnabled = connectionEnabled,
        proximityEnabled = proximityEnabled,
        secretProvisioned = secretProvisioned,
        locked = locked,
        speedKmh = speedKmh,
        vehicleState = vehicleState,
        canFresh = canFresh,
        nowMs = nowMs
    )

    private fun assertDenied(gate: UnlockGate, input: UnlockGateInput, reason: UnlockDenyReason) {
        val decision = gate.evaluate(input)
        assertFalse("expected denial $reason, got $decision", decision.allowed)
        assertEquals(reason, decision.denyReason)
    }

    private fun assertAllowed(gate: UnlockGate, input: UnlockGateInput) {
        val decision = gate.evaluate(input)
        assertTrue("expected allowed, got $decision", decision.allowed)
        assertNull(decision.denyReason)
    }

    @Test
    fun baselineLockedParkedStationaryRequestIsAllowed() {
        assertAllowed(UnlockGate(), validInput())
        assertAllowed(UnlockGate(), validInput(source = UnlockSource.PROXIMITY))
    }

    @Test
    fun disabledToggleDeniesPerSource() {
        assertDenied(
            UnlockGate(),
            validInput(connectionEnabled = false),
            UnlockDenyReason.DISABLED
        )
        assertDenied(
            UnlockGate(),
            validInput(source = UnlockSource.PROXIMITY, proximityEnabled = false),
            UnlockDenyReason.DISABLED
        )
        // The other source's toggle does not enable this source.
        assertAllowed(
            UnlockGate(),
            validInput(source = UnlockSource.PROXIMITY, connectionEnabled = false)
        )
    }

    @Test
    fun missingSecretDenies() {
        assertDenied(
            UnlockGate(),
            validInput(secretProvisioned = false),
            UnlockDenyReason.NO_SECRET
        )
    }

    @Test
    fun alreadyUnlockedDenies() {
        assertDenied(
            UnlockGate(),
            validInput(locked = false),
            UnlockDenyReason.ALREADY_UNLOCKED
        )
    }

    @Test
    fun unknownLockStateFailsClosed() {
        assertDenied(
            UnlockGate(),
            validInput(locked = null),
            UnlockDenyReason.NOT_LOCKED_KNOWN
        )
    }

    @Test
    fun unknownOrNonZeroSpeedFailsClosed() {
        assertDenied(
            UnlockGate(),
            validInput(speedKmh = null),
            UnlockDenyReason.MOVING_OR_SPEED_UNKNOWN
        )
        assertDenied(
            UnlockGate(),
            validInput(speedKmh = 0.5),
            UnlockDenyReason.MOVING_OR_SPEED_UNKNOWN
        )
        assertDenied(
            UnlockGate(),
            validInput(speedKmh = Double.NaN),
            UnlockDenyReason.MOVING_OR_SPEED_UNKNOWN
        )
    }

    @Test
    fun knownNonParkedStateDeniesButUnknownStatePassesWhenOtherInterlocksHold() {
        assertDenied(
            UnlockGate(),
            validInput(vehicleState = "Normal"),
            UnlockDenyReason.VEHICLE_NOT_PARKED
        )
        assertDenied(
            UnlockGate(),
            validInput(vehicleState = "Unknown"),
            UnlockDenyReason.VEHICLE_NOT_PARKED
        )
        // Documented choice: null vehicle state does not deny when CAN is
        // fresh, lock state is known-locked and speed is known-zero.
        assertAllowed(UnlockGate(), validInput(vehicleState = null))
    }

    // --- Stale CAN: last-known-state rule -----------------------------------
    // Stale CAN no longer hard-denies: the last-known values must pass the
    // same state checks as a fresh snapshot (locked, exactly 0.0 km/h,
    // Parked-or-null vehicle state), with the specific reason per check.

    @Test
    fun staleCanWithLastKnownLockedStationaryParkedIsAllowed() {
        assertAllowed(UnlockGate(), validInput(canFresh = false))
        assertAllowed(
            UnlockGate(),
            validInput(source = UnlockSource.PROXIMITY, canFresh = false)
        )
        // Same tolerance as the fresh path: null vehicle state passes once
        // known-locked and known-zero speed have passed.
        assertAllowed(
            UnlockGate(),
            validInput(canFresh = false, vehicleState = null)
        )
    }

    @Test
    fun staleCanWithUnknownLockStateDeniesNotLockedKnown() {
        assertDenied(
            UnlockGate(),
            validInput(canFresh = false, locked = null),
            UnlockDenyReason.NOT_LOCKED_KNOWN
        )
    }

    @Test
    fun staleCanWithLastKnownUnlockedDeniesAlreadyUnlocked() {
        assertDenied(
            UnlockGate(),
            validInput(canFresh = false, locked = false),
            UnlockDenyReason.ALREADY_UNLOCKED
        )
    }

    @Test
    fun staleCanWithUnknownOrNonZeroSpeedDeniesMovingOrSpeedUnknown() {
        assertDenied(
            UnlockGate(),
            validInput(canFresh = false, speedKmh = null),
            UnlockDenyReason.MOVING_OR_SPEED_UNKNOWN
        )
        assertDenied(
            UnlockGate(),
            validInput(canFresh = false, speedKmh = 0.5),
            UnlockDenyReason.MOVING_OR_SPEED_UNKNOWN
        )
        assertDenied(
            UnlockGate(),
            validInput(canFresh = false, speedKmh = Double.NaN),
            UnlockDenyReason.MOVING_OR_SPEED_UNKNOWN
        )
    }

    @Test
    fun staleCanWithKnownNonParkedStateDeniesVehicleNotParked() {
        assertDenied(
            UnlockGate(),
            validInput(canFresh = false, vehicleState = "Normal"),
            UnlockDenyReason.VEHICLE_NOT_PARKED
        )
        assertDenied(
            UnlockGate(),
            validInput(canFresh = false, vehicleState = "Unknown"),
            UnlockDenyReason.VEHICLE_NOT_PARKED
        )
    }

    @Test
    fun staleCanKeepsToggleSecretLockoutAndRateLimitPrecedence() {
        // Auth/settings checks still precede the state checks on the
        // stale path, exactly as on the fresh path.
        assertDenied(
            UnlockGate(),
            validInput(canFresh = false, connectionEnabled = false),
            UnlockDenyReason.DISABLED
        )
        assertDenied(
            UnlockGate(),
            validInput(canFresh = false, secretProvisioned = false),
            UnlockDenyReason.NO_SECRET
        )

        val lockedOut = UnlockGate()
        repeat(UnlockGate.MAX_CONSECUTIVE_AUTH_FAILURES) {
            lockedOut.recordAuthFailure(10_000L)
        }
        assertDenied(
            lockedOut,
            validInput(nowMs = 10_001L, canFresh = false),
            UnlockDenyReason.LOCKED_OUT
        )

        // An accepted stale request starts the rate-limit window like a
        // fresh one.
        val gate = UnlockGate()
        assertAllowed(gate, validInput(nowMs = 10_000L, canFresh = false))
        assertDenied(
            gate,
            validInput(nowMs = 11_000L, canFresh = false),
            UnlockDenyReason.RATE_LIMITED
        )
    }

    @Test
    fun rateLimitBetweenAcceptedRequests() {
        val gate = UnlockGate()
        assertAllowed(gate, validInput(nowMs = 10_000L))
        assertDenied(gate, validInput(nowMs = 11_000L), UnlockDenyReason.RATE_LIMITED)
        assertDenied(gate, validInput(nowMs = 14_999L), UnlockDenyReason.RATE_LIMITED)
        // Exactly at the minimum interval the next request is allowed again.
        assertAllowed(gate, validInput(nowMs = 15_000L))
    }

    @Test
    fun deniedRequestsDoNotStartTheRateLimitWindow() {
        val gate = UnlockGate()
        assertDenied(
            gate,
            validInput(nowMs = 10_000L, speedKmh = null),
            UnlockDenyReason.MOVING_OR_SPEED_UNKNOWN
        )
        assertAllowed(gate, validInput(nowMs = 11_000L))
    }

    @Test
    fun fiveConsecutiveAuthFailuresLockOutForSixtySeconds() {
        val gate = UnlockGate()
        repeat(UnlockGate.MAX_CONSECUTIVE_AUTH_FAILURES) { gate.recordAuthFailure(10_000L) }
        assertEquals(5, gate.consecutiveAuthFailures())
        assertTrue(gate.isLockedOut(10_001L))
        assertDenied(gate, validInput(nowMs = 10_001L), UnlockDenyReason.LOCKED_OUT)
        assertDenied(gate, validInput(nowMs = 69_999L), UnlockDenyReason.LOCKED_OUT)
        // After the lockout expires the failure run resets.
        assertAllowed(gate, validInput(nowMs = 70_000L))
        assertEquals(0, gate.consecutiveAuthFailures())
    }

    @Test
    fun failuresDuringLockoutDoNotExtendIt() {
        val gate = UnlockGate()
        repeat(5) { gate.recordAuthFailure(10_000L) }
        gate.recordAuthFailure(50_000L)
        assertAllowed(gate, validInput(nowMs = 70_000L))
    }

    @Test
    fun authSuccessResetsFailureRunAndClearsLockout() {
        val gate = UnlockGate()
        repeat(4) { gate.recordAuthFailure(10_000L) }
        gate.recordAuthSuccess()
        assertEquals(0, gate.consecutiveAuthFailures())
        // Four more failures after a success do not reach the lockout.
        repeat(4) { gate.recordAuthFailure(11_000L) }
        assertAllowed(gate, validInput(nowMs = 12_000L))

        val lockedOut = UnlockGate()
        repeat(5) { lockedOut.recordAuthFailure(10_000L) }
        assertTrue(lockedOut.isLockedOut(10_001L))
        lockedOut.recordAuthSuccess()
        assertFalse(lockedOut.isLockedOut(10_001L))
        assertAllowed(lockedOut, validInput(nowMs = 10_001L))
    }
}
