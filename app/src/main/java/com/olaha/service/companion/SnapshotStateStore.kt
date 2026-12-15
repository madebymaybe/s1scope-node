package com.olaha.service.companion

import com.olaha.service.StateStore
import java.util.concurrent.atomic.AtomicReference

/**
 * Immutable, self-consistent view of the telemetry values the companion
 * pipeline cares about.
 *
 * The Home Assistant API keeps reading `StateStore`'s individual `@Volatile`
 * fields directly; nothing here changes that JSON. A multi-field read of
 * independent volatile fields can mix values from different CAN frames, so the
 * companion pipeline instead consumes whole immutable snapshots that are
 * published atomically.
 */
data class TelemetrySnapshot(
    val capturedMonotonicNanos: Long,
    val connected: Boolean,
    val vehicleDataAvailable: Boolean,
    val telemetryStatus: String,
    val batteryPercent: Double?,
    val batteryHealthPercent: Double?,
    val speedKmh: Double?,
    val odometerKm: Double?,
    val rangeKm: Double?,
    val rangeEcoKm: Double?,
    val rangeSportKm: Double?,
    val packVoltage: Double?,
    val batteryCurrent: Double?,
    val chargingCurrentA: Double?,
    val chargingVoltageV: Double?,
    val charging: Boolean?,
    val chargingPowerW: Double?,
    val chargingRatePercent: Double?,
    val chargerPluggedIn: Boolean?,
    val locked: Boolean?,
    val sideStandUp: Boolean?,
    val vehicleState: String?,
    val motorTemperatureC: Double?,
    val controllerTemperatureC: Double?,
    val packTemperatureC: Double?,
    val packTemperatureMinC: Double?,
    val packTemperatureMaxC: Double?,
    val pduTemperatureC: Double?,
    val cellVoltageDeltaMv: Double?,
    val cellVoltageMinV: Double?,
    val cellVoltageMaxV: Double?,
    // Read-only GPS fix, exactly as the platform reported it.
    val latitude: Double?,
    val longitude: Double?,
    val locationAccuracyM: Double?,
    val locationAltitudeM: Double?,
    val locationSpeedKmh: Double?,
    val locationBearingDeg: Double?,
    val locationFixAgeSeconds: Double?,
    val locationProvider: String?,
    val framesPerSecond: Int
) {
    companion object {
        val EMPTY = TelemetrySnapshot(
            capturedMonotonicNanos = 0L,
            connected = false,
            vehicleDataAvailable = false,
            telemetryStatus = "disconnected",
            batteryPercent = null,
            batteryHealthPercent = null,
            speedKmh = null,
            odometerKm = null,
            rangeKm = null,
            rangeEcoKm = null,
            rangeSportKm = null,
            packVoltage = null,
            batteryCurrent = null,
            chargingCurrentA = null,
            chargingVoltageV = null,
            charging = null,
            chargingPowerW = null,
            chargingRatePercent = null,
            chargerPluggedIn = null,
            locked = null,
            sideStandUp = null,
            vehicleState = null,
            motorTemperatureC = null,
            controllerTemperatureC = null,
            packTemperatureC = null,
            packTemperatureMinC = null,
            packTemperatureMaxC = null,
            pduTemperatureC = null,
            cellVoltageDeltaMv = null,
            cellVoltageMinV = null,
            cellVoltageMaxV = null,
            latitude = null,
            longitude = null,
            locationAccuracyM = null,
            locationAltitudeM = null,
            locationSpeedKmh = null,
            locationBearingDeg = null,
            locationFixAgeSeconds = null,
            locationProvider = null,
            framesPerSecond = 0
        )
    }
}

/**
 * Publishes immutable snapshots atomically.
 *
 * Coherence model: [publish] is a synchronized read-modify-write, so concurrent
 * publishers never lose an update, and readers always observe one complete
 * published version - never a mix of fields from two versions.
 *
 * [captureFrom] copies selected `StateStore` fields. Those fields are written
 * almost exclusively by the single CAN collector coroutine, which also calls
 * `captureFrom`, so the copied values belong to one collector step. The
 * `connected` / `telemetryStatus` / `framesPerSecond` fields can also be
 * written by API threads; each is a single volatile read, so it may reflect a
 * marginally different instant, but no value is ever torn.
 */
class SnapshotStateStore(
    private val monotonic: () -> Long = { System.nanoTime() }
) {
    private val current = AtomicReference(TelemetrySnapshot.EMPTY)

    fun snapshot(): TelemetrySnapshot = current.get()

    @Synchronized
    fun publish(transform: (TelemetrySnapshot) -> TelemetrySnapshot): TelemetrySnapshot {
        val next = transform(current.get())
        current.set(next)
        return next
    }

    /** Captures the companion-relevant subset of [state] into a new snapshot. */
    fun captureFrom(state: StateStore): TelemetrySnapshot = publish {
        TelemetrySnapshot(
            capturedMonotonicNanos = monotonic(),
            connected = state.connected,
            vehicleDataAvailable = state.vehicleDataAvailable,
            telemetryStatus = state.telemetryStatus,
            batteryPercent = state.batteryPercent,
            batteryHealthPercent = state.batteryHealthPercent,
            speedKmh = state.speedKmh,
            odometerKm = state.odometerKm,
            rangeKm = state.rangeKm,
            rangeEcoKm = state.rangeEcoKm,
            rangeSportKm = state.rangeSportKm,
            packVoltage = state.packVoltage,
            batteryCurrent = state.batteryCurrent,
            chargingCurrentA = state.chargingCurrentA,
            chargingVoltageV = state.chargingVoltageV,
            charging = state.charging,
            chargingPowerW = state.chargingPowerW,
            chargingRatePercent = state.chargingRatePercent,
            chargerPluggedIn = state.chargerPluggedIn,
            locked = state.locked,
            sideStandUp = state.sideStandUp,
            vehicleState = state.vehicleState,
            motorTemperatureC = state.motorTemperatureC,
            controllerTemperatureC = state.controllerTemperatureC,
            packTemperatureC = state.packTemperatureC,
            packTemperatureMinC = state.packTemperatureMinC,
            packTemperatureMaxC = state.packTemperatureMaxC,
            pduTemperatureC = state.pduTemperatureC,
            cellVoltageDeltaMv = state.cellVoltageDeltaMv,
            cellVoltageMinV = state.cellVoltageMinV,
            cellVoltageMaxV = state.cellVoltageMaxV,
            latitude = state.latitude,
            longitude = state.longitude,
            locationAccuracyM = state.locationAccuracyM,
            locationAltitudeM = state.locationAltitudeM,
            locationSpeedKmh = state.locationSpeedKmh,
            locationBearingDeg = state.locationBearingDeg,
            locationFixAgeSeconds = state.locationFixAgeSeconds,
            locationProvider = state.locationProvider,
            framesPerSecond = state.framesPerSecond
        )
    }
}
