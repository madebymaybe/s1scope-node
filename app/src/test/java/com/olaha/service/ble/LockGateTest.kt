package com.olaha.service.ble

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LockGateTest {

    private fun input(
        source: UnlockSource = UnlockSource.CONNECTION,
        connectionEnabled: Boolean = true,
        proximityEnabled: Boolean = true,
        secretProvisioned: Boolean = true,
        lockedOut: Boolean = false,
        locked: Boolean? = false,
        speedKmh: Double? = 0.0,
        vehicleState: String? = LockGate.PARKED_STATE,
        canFresh: Boolean = true
    ) = LockGateInput(
        source = source,
        connectionEnabled = connectionEnabled,
        proximityEnabled = proximityEnabled,
        secretProvisioned = secretProvisioned,
        lockedOut = lockedOut,
        locked = locked,
        speedKmh = speedKmh,
        vehicleState = vehicleState,
        canFresh = canFresh
    )

    private fun reasonFor(input: LockGateInput): LockDenyReason? {
        val decision = LockGate.evaluate(input)
        assertFalse(decision.allowed)
        return decision.denyReason
    }

    @Test
    fun allowsAParkedStationaryUnlockedVehicle() {
        assertTrue(LockGate.evaluate(input()).allowed)
    }

    @Test
    fun allowsWhenVehicleStateIsUnknown() {
        // The stronger checks (known unlocked, known zero speed) already passed.
        assertTrue(LockGate.evaluate(input(vehicleState = null)).allowed)
    }

    @Test
    fun deniesWhenTheSourceToggleIsOff() {
        assertEquals(LockDenyReason.DISABLED, reasonFor(input(connectionEnabled = false)))
        assertEquals(
            LockDenyReason.DISABLED,
            reasonFor(input(source = UnlockSource.PROXIMITY, proximityEnabled = false))
        )
    }

    @Test
    fun deniesWhenNoSecretIsProvisioned() {
        assertEquals(LockDenyReason.NO_SECRET, reasonFor(input(secretProvisioned = false)))
    }

    @Test
    fun deniesDuringALockout() {
        assertEquals(LockDenyReason.LOCKED_OUT, reasonFor(input(lockedOut = true)))
    }

    @Test
    fun deniesWhenCanIsStale() {
        assertEquals(LockDenyReason.STALE_CAN, reasonFor(input(canFresh = false)))
    }

    @Test
    fun deniesWhenLockStateIsUnknown() {
        assertEquals(LockDenyReason.NOT_LOCKED_KNOWN, reasonFor(input(locked = null)))
    }

    @Test
    fun deniesWhenAlreadyLocked() {
        assertEquals(LockDenyReason.ALREADY_LOCKED, reasonFor(input(locked = true)))
    }

    @Test
    fun deniesWhenMoving() {
        assertEquals(
            LockDenyReason.MOVING_OR_SPEED_UNKNOWN,
            reasonFor(input(speedKmh = 0.5))
        )
    }

    @Test
    fun deniesWhenSpeedIsUnknown() {
        assertEquals(
            LockDenyReason.MOVING_OR_SPEED_UNKNOWN,
            reasonFor(input(speedKmh = null))
        )
    }

    @Test
    fun deniesWhenNotParked() {
        assertEquals(
            LockDenyReason.VEHICLE_NOT_PARKED,
            reasonFor(input(vehicleState = "Unknown"))
        )
        assertEquals(
            LockDenyReason.VEHICLE_NOT_PARKED,
            reasonFor(input(vehicleState = "Running"))
        )
    }
}
