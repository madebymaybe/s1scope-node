package com.olaha.service

import org.json.JSONObject
import java.util.ArrayDeque
import java.util.concurrent.atomic.AtomicLong

/**
 * Immutable snapshot of the three vehicle values the BLE unlock gate
 * (`UnlockGate`) interlocks on: lock state, speed and vehicle state.
 *
 * [StateStore.gateStateSnapshot] captures one; [StateStore.restoreGateState]
 * restores one into still-null fields; and
 * [StateStore.Companion.gatePersistNeeded] decides whether moving from one
 * snapshot to another is a persistable change (see its KDoc). Keeping the
 * triple as one value lets the caller compare a decoded frame's before/after
 * state without re-deriving the persist rules. CAN freshness and the
 * persisted saved-at timestamp are deliberately not part of this snapshot:
 * freshness is computed live by [StateStore.telemetryFresh], and the
 * timestamp belongs to the persistence layer (`TelemetryService`).
 */
data class GateStateSnapshot(
    val locked: Boolean?,
    val speedKmh: Double?,
    val vehicleState: String?
)

class StateStore {
    private val sleepTrickleIds = setOf(0x6D2, 0x643, 0x6DB, 0x66D, 0x65D)
    private val telemetryTimeoutNanos = 15_000_000_000L
    private val frameRateStaleNanos = 1_500_000_000L
    private val recentFrameWindowNanos = 60_000_000_000L
    private var lastVehicleFrameNanos = 0L
    private var lastCanPacketNanos = 0L
    private val cellVoltages = mutableMapOf<String, Double>()
    @Volatile var connected = false
    @Volatile var vehicleDataAvailable = false
    @Volatile var telemetryStatus = "disconnected"
    @Volatile var canRegistrationStatus = "not_started"
    @Volatile var host: String = "127.0.0.1"
    @Volatile var lastFrame: String? = null
    @Volatile var lastRawFrameId: String? = null
    @Volatile var lastCanPacketAt: String? = null
    @Volatile var lastDecodedFrameAt: String? = null
    @Volatile var lastVehicleFrameAt: String? = null
    @Volatile var batteryPercent: Double? = null
    @Volatile var batteryPercentSource: String? = null
    @Volatile var batteryHealthPercent: Double? = null
    @Volatile var rangeKm: Double? = null
    @Volatile var rangeEcoKm: Double? = null
    @Volatile var rangeSportKm: Double? = null
    @Volatile var motorCurrent: Double? = null
    @Volatile var speedKmh: Double? = null
    @Volatile var odometerKm: Double? = null
    @Volatile var packVoltage: Double? = null
    @Volatile var batteryCurrent: Double? = null
    @Volatile var chargingCurrentA: Double? = null
    @Volatile var chargingVoltageV: Double? = null
    @Volatile var chargingPowerW: Double? = null
    @Volatile var motorTemperatureC: Double? = null
    @Volatile var controllerTemperatureC: Double? = null
    @Volatile var packTemperatureC: Double? = null
    @Volatile var packTemperatureMinC: Double? = null
    @Volatile var packTemperatureMaxC: Double? = null
    @Volatile var pduTemperatureC: Double? = null
    @Volatile var balancingTemperatureC: Double? = null
    @Volatile var chargingRatePercent: Double? = null
    @Volatile var charging: Boolean? = null
    @Volatile var chargerPluggedIn: Boolean? = false
    @Volatile var chargeTimeTo80SlowMin: Double? = null
    @Volatile var chargeTimeToFullSlowMin: Double? = null
    @Volatile var cellVoltageMinV: Double? = null
    @Volatile var cellVoltageMaxV: Double? = null
    @Volatile var cellVoltageDeltaV: Double? = null
    @Volatile var cellVoltageDeltaMv: Double? = null
    @Volatile var cellVoltageDeltaReportedMv: Double? = null
    private var batteryPriority = -1
    @Volatile var locked: Boolean? = null
    @Volatile var sideStandUp: Boolean? = null
    @Volatile var frontBrakePressed: Boolean? = null
    @Volatile var rearBrakePressed: Boolean? = null
    @Volatile var vehicleState: String? = null
    // Read-only GPS fix (see LocationSampler). Values are exactly what the
    // platform reports; the platform's coordinate offset is not "corrected".
    @Volatile var latitude: Double? = null
    @Volatile var longitude: Double? = null
    @Volatile var locationAccuracyM: Double? = null
    @Volatile var locationAltitudeM: Double? = null
    @Volatile var locationSpeedKmh: Double? = null
    @Volatile var locationBearingDeg: Double? = null
    @Volatile var locationFixAgeSeconds: Double? = null
    @Volatile var locationProvider: String? = null
    val faults = mutableListOf<String>()
    @Volatile var updatedAt: String? = null
    val frames = AtomicLong(0)
    val decodedFrames = AtomicLong(0)
    @Volatile var framesPerSecond = 0
    private val socFrameCounts = mutableMapOf(0x352 to 0L, 0x120 to 0L)
    private val socLastValues = mutableMapOf<String, Double>()
    private val recentCanFrames = ArrayDeque<Pair<Int, Long>>()
    private val recentCanFrameCounts = mutableMapOf<Int, Int>()

    @Synchronized
    fun markCanPacket(receivedAt: String) {
        lastCanPacketNanos = System.nanoTime()
        lastCanPacketAt = receivedAt
        frames.incrementAndGet()
    }

    @Synchronized
    fun markCanFrame(id: Int, rawId: Int, receivedAt: String): Boolean {
        decodedFrames.incrementAndGet()
        val now = System.nanoTime()
        recentCanFrames.addLast(id to now)
        recentCanFrameCounts[id] = (recentCanFrameCounts[id] ?: 0) + 1
        pruneCanFrameCounts(now)
        lastRawFrameId = "0x${rawId.toString(16)}"
        lastDecodedFrameAt = receivedAt
        if (id in sleepTrickleIds) return false
        lastVehicleFrameNanos = now
        lastVehicleFrameAt = receivedAt
        vehicleDataAvailable = true
        telemetryStatus = "active"
        return true
    }

    private fun pruneCanFrameCounts(now: Long) {
        while (recentCanFrames.isNotEmpty() &&
            now - recentCanFrames.first().second > recentFrameWindowNanos
        ) {
            val expiredId = recentCanFrames.removeFirst().first
            val remaining = (recentCanFrameCounts[expiredId] ?: 1) - 1
            if (remaining <= 0) recentCanFrameCounts.remove(expiredId)
            else recentCanFrameCounts[expiredId] = remaining
        }
    }

    @Synchronized
    fun markDisconnected() {
        connected = false
        lastVehicleFrameNanos = 0L
        cellVoltages.clear()
        telemetryStatus = "disconnected"
    }

    @Synchronized
    fun updateCanRegistrationStatus(value: String) {
        canRegistrationStatus = value
    }

    /**
     * Whether fresh vehicle CAN frames arrived within the telemetry timeout.
     * Used by the BLE unlock interlock: freshness selects whether the gate
     * checks a live snapshot or the last-known values (stale CAN is the
     * normal parked/asleep state; see `UnlockGate`). Delegates to
     * [refreshAvailability] so the 15 s timeout stays defined in exactly
     * one place.
     */
    @Synchronized
    fun telemetryFresh(): Boolean = refreshAvailability()

    @Synchronized
    private fun refreshAvailability(): Boolean {
        val age = if (lastVehicleFrameNanos == 0L) Long.MAX_VALUE
            else System.nanoTime() - lastVehicleFrameNanos
        val available = connected && age <= telemetryTimeoutNanos
        vehicleDataAvailable = available
        telemetryStatus = when {
            !connected -> "disconnected"
            !available -> "vehicle_asleep"
            else -> "active"
        }
        return available
    }

    @Synchronized
    fun updateCellVoltages(signals: Map<String, Double>) {
        for ((name, value) in signals) {
            if (name.startsWith("Cell_Voltage_Cell_") && value > 0) {
                cellVoltages[name] = value
            }
        }
        if (cellVoltages.size == 14) {
            val min = cellVoltages.values.minOrNull() ?: return
            val max = cellVoltages.values.maxOrNull() ?: return
            val spread = max - min
            cellVoltageMinV = min
            cellVoltageMaxV = max
            cellVoltageDeltaV = spread
            cellVoltageDeltaMv = spread * 1000
        }
    }

    @Synchronized
    fun hasCompleteCellVoltages(): Boolean = cellVoltages.size == 14

    @Synchronized
    fun updateLockState(value: Boolean?) {
        locked = value
    }

    /**
     * Copies one GPS fix into the published state. Optional values the
     * platform did not report (accuracy, altitude, speed, bearing) stay null.
     * Speed is converted from the platform's m/s to km/h exactly once here.
     */
    @Synchronized
    fun applyLocationFix(fix: LocationFix, fixAgeSeconds: Double?) {
        latitude = fix.latitudeDeg
        longitude = fix.longitudeDeg
        locationAccuracyM = fix.accuracyM
        locationAltitudeM = fix.altitudeM
        locationSpeedKmh = fix.speedMps?.let { it * 3.6 }
        locationBearingDeg = fix.bearingDeg
        locationFixAgeSeconds = fixAgeSeconds
        locationProvider = fix.provider
    }

    @Synchronized
    fun recordSocFrame(id: Int, signals: Map<String, Double>) {
        if (id !in socFrameCounts) return
        socFrameCounts[id] = (socFrameCounts[id] ?: 0L) + 1L
        val signalName = when (id) {
            0x352 -> "Display_SoC"
            else -> "Overall_SOC"
        }
        signals[signalName]?.let { socLastValues[signalName] = it }
    }

    @Synchronized
    fun json(): String {
        refreshAvailability()
        pruneCanFrameCounts(System.nanoTime())
        if (lastCanPacketNanos == 0L ||
            System.nanoTime() - lastCanPacketNanos > frameRateStaleNanos
        ) {
            framesPerSecond = 0
        }
        return JSONObject().apply {
        put("connected", connected)
        put("app_version", BuildConfig.VERSION_NAME)
        put("build_number", BuildConfig.VERSION_CODE)
        put("vehicle_data_available", vehicleDataAvailable)
        put("telemetry_status", telemetryStatus)
        put("can_registration_status", canRegistrationStatus)
        put("host", host)
        putNullable("last_frame", lastFrame)
        putNullable("last_raw_frame_id", lastRawFrameId)
        putNullable("last_can_packet_at", lastCanPacketAt)
        putNullable("last_decoded_frame_at", lastDecodedFrameAt)
        putNullable("last_vehicle_frame_at", lastVehicleFrameAt)
        putNullable("battery_percent", batteryPercent)
        putNullable("battery_percent_source", batteryPercentSource)
        putNullable("battery_health_percent", batteryHealthPercent)
        putNullable("range_km", rangeKm)
        putNullable("range_eco_km", rangeEcoKm)
        putNullable("range_sport_km", rangeSportKm)
        putNullable("motor_current", motorCurrent)
        putNullable("speed_kmh", speedKmh)
        putNullable("odometer_km", odometerKm)
        putNullable("pack_voltage", packVoltage)
        putNullable("battery_current", batteryCurrent)
        putNullable("charging_current_a", chargingCurrentA)
        putNullable("charging_voltage_v", chargingVoltageV)
        putNullable("charging_power_w", chargingPowerW)
        putNullable("motor_temperature_c", motorTemperatureC)
        putNullable("controller_temperature_c", controllerTemperatureC)
        putNullable("pack_temperature_c", packTemperatureC)
        putNullable("pack_temperature_min_c", packTemperatureMinC)
        putNullable("pack_temperature_max_c", packTemperatureMaxC)
        putNullable("pdu_temperature_c", pduTemperatureC)
        putNullable("balancing_temperature_c", balancingTemperatureC)
        putNullable("charging_rate_percent", chargingRatePercent)
        putNullable("charging", charging)
        putNullable("charger_plugged_in", chargerPluggedIn)
        putNullable("charge_time_to_80_slow_min", chargeTimeTo80SlowMin)
        putNullable("charge_time_to_full_slow_min", chargeTimeToFullSlowMin)
        putNullable("cell_voltage_min_v", cellVoltageMinV)
        putNullable("cell_voltage_max_v", cellVoltageMaxV)
        putNullable("cell_voltage_delta_mv", cellVoltageDeltaMv)
        putNullable("cell_voltage_delta_v", cellVoltageDeltaV)
        putNullable("cell_voltage_delta_reported_mv", cellVoltageDeltaReportedMv)
        putNullable("locked", locked)
        putNullable("side_stand_up", sideStandUp)
        putNullable("front_brake_pressed", frontBrakePressed)
        putNullable("rear_brake_pressed", rearBrakePressed)
        putNullable("vehicle_state", vehicleState)
        putNullable("latitude", latitude)
        putNullable("longitude", longitude)
        putNullable("location_accuracy_m", locationAccuracyM)
        putNullable("location_altitude_m", locationAltitudeM)
        putNullable("location_speed_kmh", locationSpeedKmh)
        putNullable("location_bearing_deg", locationBearingDeg)
        putNullable("location_fix_age_s", locationFixAgeSeconds)
        putNullable("location_provider", locationProvider)
        put("faults", faults)
        put("frames_per_second", framesPerSecond)
        put("can_packets_total", frames.get())
        put("decoded_frames_total", decodedFrames.get())
        put("can_frame_counts_60s", JSONObject().apply {
            recentCanFrameCounts.forEach { (id, count) ->
                put("0x${id.toString(16)}", count)
            }
        })
        put("soc_frame_counts", JSONObject().apply {
            socFrameCounts.forEach { (id, count) ->
                val key = if (id == 0x352) "display_soc" else "overall_soc"
                put(key, count)
            }
        })
        put("soc_last_values", JSONObject().apply {
            socLastValues.forEach { (name, value) -> put(name, value) }
        })
        putNullable("updated_at", updatedAt)
    }.toString()
    }

    private fun JSONObject.putNullable(name: String, value: Any?) {
        put(name, value ?: JSONObject.NULL)
    }

    @Synchronized
    fun setBatteryPercent(value: Double?, source: String, priority: Int) {
        if (value == null || value !in 0.0..100.0 || priority < batteryPriority) return
        batteryPercent = value
        batteryPercentSource = source
        batteryPriority = priority
    }

    @Synchronized
    fun restoreDisplaySoc(value: Double?) {
        if (value == null || value !in 0.0..100.0) return
        batteryPercent = value
        batteryPercentSource = "Display_SoC"
        batteryPriority = 4
    }

    /**
     * Restores the BLE unlock gate's last-known values (persisted before a
     * process restart; see `TelemetryService`) into whichever fields are
     * still null, mirroring [restoreDisplaySoc]'s "ignore invalid input"
     * stance: null inputs, a non-finite speed (NaN/unknown speed must stay
     * unknown so the gate keeps failing closed) and a blank vehicle state
     * are all ignored. A field that already holds a live CAN-derived value
     * is never overwritten — restored state only fills the gaps a restart
     * left while the vehicle CAN was asleep, and the next live frame
     * replaces it as usual.
     */
    @Synchronized
    fun restoreGateState(locked: Boolean?, speedKmh: Double?, vehicleState: String?) {
        if (this.locked == null && locked != null) this.locked = locked
        if (this.speedKmh == null && speedKmh != null && speedKmh.isFinite()) {
            this.speedKmh = speedKmh
        }
        if (this.vehicleState == null && !vehicleState.isNullOrBlank()) {
            this.vehicleState = vehicleState
        }
    }

    /** Current gate inputs as one consistent snapshot. */
    @Synchronized
    fun gateStateSnapshot(): GateStateSnapshot = GateStateSnapshot(locked, speedKmh, vehicleState)

    /**
     * Whether the current gate inputs differ from [previous] by a
     * persistable change (see [gatePersistNeeded]). Lets the caller persist
     * only on meaningful transitions instead of writing on every frame —
     * the 0x144 lock frame arrives at ~5 Hz and speed frames are frequent
     * while riding.
     */
    @Synchronized
    fun hasGateStateChangeSince(previous: GateStateSnapshot): Boolean =
        gatePersistNeeded(previous, gateStateSnapshot())

    companion object {
        /**
         * Whether moving from [previous] to [current] should be persisted
         * to survive a process restart. True exactly when:
         * - `locked` changed (including to/from null), or
         * - `vehicleState` changed (including to/from null), or
         * - `speedKmh` crossed to or from exactly 0.0.
         *
         * Speed is compared by zero-ness only (`speed == 0.0`; null and
         * NaN both count as not-zero, and -0.0 counts as zero), so
         * non-zero-to-non-zero movement while riding and repeated
         * identical lock/state frames never trigger a write. The caller
         * persists the whole current snapshot (not just the changed
         * field) with one saved-at timestamp.
         */
        fun gatePersistNeeded(previous: GateStateSnapshot, current: GateStateSnapshot): Boolean =
            previous.locked != current.locked ||
                previous.vehicleState != current.vehicleState ||
                (previous.speedKmh == 0.0) != (current.speedKmh == 0.0)
    }

    @Synchronized
    fun resetBatterySelection() {
        batteryPercent = null
        batteryPercentSource = null
        batteryPriority = -1
    }
}
