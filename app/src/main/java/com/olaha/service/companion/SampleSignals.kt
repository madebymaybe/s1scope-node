package com.olaha.service.companion

import com.olaha.protocol.FieldValue
import com.olaha.protocol.SampleField
import com.olaha.protocol.SampleFieldId

/** Compact enum for `StateStore.telemetryStatus`, which is a free-form string. */
enum class TelemetryStatusCode(val code: Int, val label: String) {
    UNKNOWN(0, "unknown"),
    DISCONNECTED(1, "disconnected"),
    VEHICLE_ASLEEP(2, "vehicle_asleep"),
    ACTIVE(3, "active");

    companion object {
        fun fromLabel(label: String?): TelemetryStatusCode =
            values().firstOrNull { it.label == label } ?: UNKNOWN
    }
}

/** Compact enum for `StateStore.vehicleState` ("Parked", "Eco", ...). */
enum class VehicleMode(val code: Int, val label: String) {
    UNKNOWN(0, "Unknown"),
    PARKED(1, "Parked"),
    NORMAL(2, "Normal"),
    SPORT(3, "Sport"),
    CUSTOM(4, "Custom"),
    REVERSE(5, "Reverse"),
    ECO(6, "Eco"),
    HYPER(7, "Hyper");

    companion object {
        fun fromLabel(label: String?): VehicleMode =
            values().firstOrNull { it.label == label } ?: UNKNOWN
    }
}

/**
 * Maps a [TelemetrySnapshot] into schema fields, sorted by field id.
 *
 * No unit conversion happens here: [com.olaha.service.StateStore] already
 * normalizes every value to SI units as the CAN frames are decoded -
 * amperes (A), volts (V), degrees Celsius (C), km/h, km, percent. This mapping
 * only copies non-null values into their stable [SampleFieldId]s, so the
 * recorded value is exactly what the rest of the app exposes over
 * `/api/v1/state`.
 */
object SampleSignals {

    fun fields(snapshot: TelemetrySnapshot): Map<Int, FieldValue> {
        val fields = LinkedHashMap<Int, FieldValue>()
        snapshot.batteryPercent?.let { fields[SampleFieldId.BATTERY_PERCENT] = FieldValue.F64(it) }
        snapshot.batteryHealthPercent?.let {
            fields[SampleFieldId.BATTERY_HEALTH_PERCENT] = FieldValue.F64(it)
        }
        // Prefer the CAN speed; fall back to the GPS speed only when the
        // vehicle has not reported one (they are the same unit, km/h).
        (snapshot.speedKmh ?: snapshot.locationSpeedKmh)?.let {
            fields[SampleFieldId.SPEED_KMH] = FieldValue.F64(it)
        }
        snapshot.odometerKm?.let { fields[SampleFieldId.ODOMETER_KM] = FieldValue.F64(it) }
        snapshot.rangeKm?.let { fields[SampleFieldId.RANGE_KM] = FieldValue.F64(it) }
        snapshot.rangeEcoKm?.let { fields[SampleFieldId.RANGE_ECO_KM] = FieldValue.F64(it) }
        snapshot.rangeSportKm?.let { fields[SampleFieldId.RANGE_SPORT_KM] = FieldValue.F64(it) }
        snapshot.packVoltage?.let { fields[SampleFieldId.PACK_VOLTAGE] = FieldValue.F64(it) }
        // Amperes, signed by the BMS: positive charging, negative discharging.
        snapshot.batteryCurrent?.let { fields[SampleFieldId.BATTERY_CURRENT] = FieldValue.F64(it) }
        // Charger output, already clamped to >= 0 A upstream.
        snapshot.chargingCurrentA?.let {
            fields[SampleFieldId.CHARGING_CURRENT_A] = FieldValue.F64(it)
        }
        snapshot.chargingVoltageV?.let {
            fields[SampleFieldId.CHARGING_VOLTAGE_V] = FieldValue.F64(it)
        }
        snapshot.charging?.let { fields[SampleFieldId.CHARGING] = FieldValue.Bool(it) }
        snapshot.chargingPowerW?.let {
            fields[SampleFieldId.CHARGING_POWER_W] = FieldValue.F64(it)
        }
        snapshot.chargingRatePercent?.let {
            fields[SampleFieldId.CHARGING_RATE_PERCENT] = FieldValue.F64(it)
        }
        snapshot.chargerPluggedIn?.let {
            fields[SampleFieldId.CHARGER_PLUGGED_IN] = FieldValue.Bool(it)
        }
        snapshot.locked?.let { fields[SampleFieldId.LOCKED] = FieldValue.Bool(it) }
        snapshot.sideStandUp?.let { fields[SampleFieldId.SIDE_STAND_UP] = FieldValue.Bool(it) }
        snapshot.vehicleState?.let {
            fields[SampleFieldId.VEHICLE_MODE] =
                FieldValue.Enum(VehicleMode.fromLabel(it).code)
        }
        snapshot.motorTemperatureC?.let {
            fields[SampleFieldId.MOTOR_TEMPERATURE_C] = FieldValue.F64(it)
        }
        snapshot.controllerTemperatureC?.let {
            fields[SampleFieldId.CONTROLLER_TEMPERATURE_C] = FieldValue.F64(it)
        }
        // Degrees Celsius, as reported by the BMS.
        snapshot.packTemperatureC?.let {
            fields[SampleFieldId.PACK_TEMPERATURE_C] = FieldValue.F64(it)
        }
        snapshot.packTemperatureMinC?.let {
            fields[SampleFieldId.PACK_TEMPERATURE_MIN_C] = FieldValue.F64(it)
        }
        snapshot.packTemperatureMaxC?.let {
            fields[SampleFieldId.PACK_TEMPERATURE_MAX_C] = FieldValue.F64(it)
        }
        snapshot.pduTemperatureC?.let {
            fields[SampleFieldId.PDU_TEMPERATURE_C] = FieldValue.F64(it)
        }
        snapshot.cellVoltageDeltaMv?.let {
            fields[SampleFieldId.CELL_VOLTAGE_DELTA_MV] = FieldValue.F64(it)
        }
        // Volts, straight from the BMS cell report (min/max across the pack).
        snapshot.cellVoltageMinV?.let {
            fields[SampleFieldId.CELL_VOLTAGE_MIN_V] = FieldValue.F64(it)
        }
        snapshot.cellVoltageMaxV?.let {
            fields[SampleFieldId.CELL_VOLTAGE_MAX_V] = FieldValue.F64(it)
        }
        // GPS fix, exactly as the platform reported it (see LocationSampler).
        // Fix age and provider have no record id: they are state-JSON only.
        snapshot.latitude?.let { fields[SampleFieldId.LATITUDE_DEG] = FieldValue.F64(it) }
        snapshot.longitude?.let { fields[SampleFieldId.LONGITUDE_DEG] = FieldValue.F64(it) }
        snapshot.locationAccuracyM?.let {
            fields[SampleFieldId.LOCATION_ACCURACY_M] = FieldValue.F64(it)
        }
        snapshot.locationAltitudeM?.let {
            fields[SampleFieldId.LOCATION_ALTITUDE_M] = FieldValue.F64(it)
        }
        snapshot.locationBearingDeg?.let {
            fields[SampleFieldId.LOCATION_BEARING_DEG] = FieldValue.F64(it)
        }
        fields[SampleFieldId.FRAMES_PER_SECOND] = FieldValue.I64(snapshot.framesPerSecond.toLong())
        fields[SampleFieldId.CONNECTED] = FieldValue.Bool(snapshot.connected)
        fields[SampleFieldId.TELEMETRY_STATUS] = FieldValue.Enum(
            TelemetryStatusCode.fromLabel(snapshot.telemetryStatus).code
        )
        return fields.toSortedMap()
    }

    /**
     * Computes the sample payload for [current] relative to what was last
     * emitted.
     *
     * - Delta mode sends only changed values plus explicit `Null` for values
     *   that disappeared.
     * - Full mode sends every current field and an explicit `Null` for every
     *   previously known field that is now absent, so a receiver can resync
     *   after missed records.
     *
     * @return the fields to encode; empty when nothing changed in delta mode.
     */
    fun delta(
        current: Map<Int, FieldValue>,
        lastEmitted: Map<Int, FieldValue>,
        full: Boolean
    ): List<SampleField> {
        val out = ArrayList<SampleField>()
        if (full) {
            for ((id, value) in current) out.add(SampleField(id, value))
            for (id in lastEmitted.keys) {
                if (id !in current) out.add(SampleField(id, FieldValue.Null))
            }
        } else {
            for ((id, value) in current) {
                if (lastEmitted[id] != value) out.add(SampleField(id, value))
            }
            for (id in lastEmitted.keys) {
                if (id !in current) out.add(SampleField(id, FieldValue.Null))
            }
        }
        out.sortBy { it.id }
        return out
    }
}
