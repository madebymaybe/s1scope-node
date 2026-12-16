package com.olaha.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Gate-state persistence support in [StateStore]: restoring the BLE unlock
 * gate's last-known values into a restarted (all-null) store, never
 * overwriting live values, and deciding which transitions are worth
 * persisting (locked changed, vehicleState changed, speed crossed to/from
 * exactly 0.0) so the service never writes preferences per CAN frame.
 */
class StateStoreGateStateTest {

    private fun snapshot(
        locked: Boolean? = null,
        speedKmh: Double? = null,
        vehicleState: String? = null
    ) = GateStateSnapshot(locked, speedKmh, vehicleState)

    // --- Restore ----------------------------------------------------------

    @Test
    fun restoreFillsNullFields() {
        val state = StateStore()

        state.restoreGateState(locked = true, speedKmh = 0.0, vehicleState = "Parked")

        assertEquals(true, state.locked)
        assertEquals(0.0, state.speedKmh!!, 0.0)
        assertEquals("Parked", state.vehicleState)
    }

    @Test
    fun restoreNeverOverwritesLiveValuesPerField() {
        val state = StateStore()
        state.locked = false
        state.speedKmh = 12.5
        state.vehicleState = "Normal"

        state.restoreGateState(locked = true, speedKmh = 0.0, vehicleState = "Parked")

        assertEquals(false, state.locked)
        assertEquals(12.5, state.speedKmh!!, 0.0)
        assertEquals("Normal", state.vehicleState)
    }

    @Test
    fun restoreFillsOnlyTheFieldsThatAreStillNull() {
        val state = StateStore()
        state.locked = false

        state.restoreGateState(locked = true, speedKmh = 0.0, vehicleState = "Parked")

        // The live lock value wins; the other two gaps are filled.
        assertEquals(false, state.locked)
        assertEquals(0.0, state.speedKmh!!, 0.0)
        assertEquals("Parked", state.vehicleState)
    }

    @Test
    fun restoreDoesNotOverwritePreviouslyRestoredValues() {
        val state = StateStore()
        state.restoreGateState(locked = true, speedKmh = 0.0, vehicleState = "Parked")

        state.restoreGateState(locked = false, speedKmh = 5.0, vehicleState = "Normal")

        assertEquals(true, state.locked)
        assertEquals(0.0, state.speedKmh!!, 0.0)
        assertEquals("Parked", state.vehicleState)
    }

    @Test
    fun restoreIgnoresNullAndInvalidValues() {
        val state = StateStore()

        state.restoreGateState(locked = null, speedKmh = null, vehicleState = null)
        // Non-finite speed stays unknown (fail closed) and a blank vehicle
        // state is not a known state.
        state.restoreGateState(locked = null, speedKmh = Double.NaN, vehicleState = "")
        state.restoreGateState(locked = null, speedKmh = Double.POSITIVE_INFINITY, vehicleState = "  ")

        assertNull(state.locked)
        assertNull(state.speedKmh)
        assertNull(state.vehicleState)
    }

    // --- Change detection: pure snapshot comparison -----------------------

    @Test
    fun identicalSnapshotsNeedNoPersist() {
        val before = snapshot(locked = true, speedKmh = 0.0, vehicleState = "Parked")

        assertFalse(StateStore.gatePersistNeeded(before, before.copy()))
        assertFalse(StateStore.gatePersistNeeded(snapshot(), snapshot()))
    }

    @Test
    fun lockedChangesTriggerPersist() {
        val stationary = snapshot(speedKmh = 0.0, vehicleState = "Parked")

        assertTrue(StateStore.gatePersistNeeded(stationary.copy(locked = null), stationary.copy(locked = true)))
        assertTrue(StateStore.gatePersistNeeded(stationary.copy(locked = true), stationary.copy(locked = false)))
        assertTrue(StateStore.gatePersistNeeded(stationary.copy(locked = false), stationary.copy(locked = true)))
        assertTrue(StateStore.gatePersistNeeded(stationary.copy(locked = true), stationary.copy(locked = null)))
        assertFalse(StateStore.gatePersistNeeded(stationary.copy(locked = true), stationary.copy(locked = true)))
    }

    @Test
    fun vehicleStateChangesTriggerPersist() {
        val lockedStationary = snapshot(locked = true, speedKmh = 0.0)

        assertTrue(StateStore.gatePersistNeeded(lockedStationary.copy(vehicleState = null), lockedStationary.copy(vehicleState = "Parked")))
        assertTrue(StateStore.gatePersistNeeded(lockedStationary.copy(vehicleState = "Parked"), lockedStationary.copy(vehicleState = "Normal")))
        assertTrue(StateStore.gatePersistNeeded(lockedStationary.copy(vehicleState = "Normal"), lockedStationary.copy(vehicleState = "Parked")))
        assertFalse(StateStore.gatePersistNeeded(lockedStationary.copy(vehicleState = "Parked"), lockedStationary.copy(vehicleState = "Parked")))
    }

    @Test
    fun speedCrossingExactlyZeroInEitherDirectionTriggersPersist() {
        val parked = snapshot(locked = true, vehicleState = "Parked")

        // To exactly 0.0.
        assertTrue(StateStore.gatePersistNeeded(parked.copy(speedKmh = null), parked.copy(speedKmh = 0.0)))
        assertTrue(StateStore.gatePersistNeeded(parked.copy(speedKmh = 5.0), parked.copy(speedKmh = 0.0)))
        // From exactly 0.0.
        assertTrue(StateStore.gatePersistNeeded(parked.copy(speedKmh = 0.0), parked.copy(speedKmh = null)))
        assertTrue(StateStore.gatePersistNeeded(parked.copy(speedKmh = 0.0), parked.copy(speedKmh = 5.0)))
        // NaN counts as not-zero (unknown), so crossing to/from it via 0.0
        // is a zero-crossing too.
        assertTrue(StateStore.gatePersistNeeded(parked.copy(speedKmh = 0.0), parked.copy(speedKmh = Double.NaN)))
        assertTrue(StateStore.gatePersistNeeded(parked.copy(speedKmh = Double.NaN), parked.copy(speedKmh = 0.0)))
    }

    @Test
    fun speedChangesThatDoNotCrossZeroDoNotTriggerPersist() {
        val parked = snapshot(locked = true, vehicleState = "Parked")

        // Repeated stationary frames (incl. the persisted-speed restore case).
        assertFalse(StateStore.gatePersistNeeded(parked.copy(speedKmh = 0.0), parked.copy(speedKmh = 0.0)))
        assertFalse(StateStore.gatePersistNeeded(parked.copy(speedKmh = 0.0), parked.copy(speedKmh = -0.0)))
        // Frequent non-zero updates while riding: zero-ness unchanged.
        assertFalse(StateStore.gatePersistNeeded(parked.copy(speedKmh = 5.0), parked.copy(speedKmh = 10.0)))
        assertFalse(StateStore.gatePersistNeeded(parked.copy(speedKmh = 10.0), parked.copy(speedKmh = 50.0)))
        // Null (unknown) -> non-zero is not a crossing to/from exactly 0.0;
        // the persist that captures this speed arrives via the lock/state
        // transition of the same wake-up.
        assertFalse(StateStore.gatePersistNeeded(parked.copy(speedKmh = null), parked.copy(speedKmh = 5.0)))
        assertFalse(StateStore.gatePersistNeeded(parked.copy(speedKmh = null), parked.copy(speedKmh = null)))
    }

    // --- Change detection against the live store (the apply() path) -----

    @Test
    fun storeReportsOnlyPersistableTransitionsSinceSnapshot() {
        val state = StateStore()
        state.locked = true
        state.speedKmh = 0.0
        state.vehicleState = "Parked"
        var before = state.gateStateSnapshot()

        // Repeated identical lock frames (0x144 at ~5 Hz): no change.
        assertFalse(state.hasGateStateChangeSince(before))

        // Speed leaving zero while riding triggers once...
        state.speedKmh = 5.0
        assertTrue(state.hasGateStateChangeSince(before))
        before = state.gateStateSnapshot()

        // ...but further non-zero speed frames do not.
        state.speedKmh = 6.0
        assertFalse(state.hasGateStateChangeSince(before))
        state.speedKmh = 42.0
        assertFalse(state.hasGateStateChangeSince(before))

        // Returning to exactly 0.0 triggers again.
        state.speedKmh = 0.0
        assertTrue(state.hasGateStateChangeSince(before))
        before = state.gateStateSnapshot()

        // Lock and vehicle-state transitions trigger.
        state.locked = false
        assertTrue(state.hasGateStateChangeSince(before))
        state.locked = true
        state.vehicleState = "Eco"
        assertTrue(state.hasGateStateChangeSince(before))
    }

    @Test
    fun restoredStateParticipatesInChangeDetectionWithoutImmediateRePersist() {
        val state = StateStore()
        state.restoreGateState(locked = true, speedKmh = 0.0, vehicleState = "Parked")
        val before = state.gateStateSnapshot()

        // First live frames after a wake-up confirm the restored values:
        // nothing changed, so the original saved-at keeps aging (the
        // restored snapshot must not re-arm its own 48 h trust window).
        state.locked = true
        state.speedKmh = 0.0
        state.vehicleState = "Parked"
        assertFalse(state.hasGateStateChangeSince(before))

        // A live transition away from the restored values persists afresh.
        state.speedKmh = 3.0
        assertTrue(state.hasGateStateChangeSince(before))
    }

    @Test
    fun gateStateSnapshotCapturesCurrentFields() {
        val state = StateStore()
        state.locked = true
        state.speedKmh = 0.0
        state.vehicleState = "Parked"

        val snap = state.gateStateSnapshot()

        assertEquals(true, snap.locked)
        assertEquals(0.0, snap.speedKmh!!, 0.0)
        assertEquals("Parked", snap.vehicleState)
    }
}
