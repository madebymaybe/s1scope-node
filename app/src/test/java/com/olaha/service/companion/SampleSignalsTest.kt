package com.olaha.service.companion

import com.olaha.protocol.FieldValue
import com.olaha.protocol.SampleFieldId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SampleSignalsTest {

    private fun snapshot(
        batteryCurrent: Double? = null,
        chargingCurrentA: Double? = null,
        chargingVoltageV: Double? = null,
        packTemperatureC: Double? = null,
        cellVoltageMinV: Double? = null,
        cellVoltageMaxV: Double? = null,
        speedKmh: Double? = null,
        latitude: Double? = null,
        longitude: Double? = null,
        locationAccuracyM: Double? = null,
        locationAltitudeM: Double? = null,
        locationSpeedKmh: Double? = null,
        locationBearingDeg: Double? = null
    ): TelemetrySnapshot = TelemetrySnapshot.EMPTY.copy(
        batteryCurrent = batteryCurrent,
        chargingCurrentA = chargingCurrentA,
        chargingVoltageV = chargingVoltageV,
        packTemperatureC = packTemperatureC,
        cellVoltageMinV = cellVoltageMinV,
        cellVoltageMaxV = cellVoltageMaxV,
        speedKmh = speedKmh,
        latitude = latitude,
        longitude = longitude,
        locationAccuracyM = locationAccuracyM,
        locationAltitudeM = locationAltitudeM,
        locationSpeedKmh = locationSpeedKmh,
        locationBearingDeg = locationBearingDeg
    )

    @Test
    fun mapsSohSignalsWhenPresent() {
        val fields = SampleSignals.fields(
            snapshot(
                batteryCurrent = -7.5,
                chargingCurrentA = 8.5,
                chargingVoltageV = 54.2,
                packTemperatureC = 29.0,
                cellVoltageMinV = 3.61,
                cellVoltageMaxV = 3.68
            )
        )
        assertEquals(FieldValue.F64(-7.5), fields[SampleFieldId.BATTERY_CURRENT])
        assertEquals(FieldValue.F64(8.5), fields[SampleFieldId.CHARGING_CURRENT_A])
        assertEquals(FieldValue.F64(54.2), fields[SampleFieldId.CHARGING_VOLTAGE_V])
        assertEquals(FieldValue.F64(29.0), fields[SampleFieldId.PACK_TEMPERATURE_C])
        assertEquals(FieldValue.F64(3.61), fields[SampleFieldId.CELL_VOLTAGE_MIN_V])
        assertEquals(FieldValue.F64(3.68), fields[SampleFieldId.CELL_VOLTAGE_MAX_V])
    }

    @Test
    fun omitsSohSignalsWhenNull() {
        val fields = SampleSignals.fields(TelemetrySnapshot.EMPTY)
        assertFalse(fields.containsKey(SampleFieldId.CHARGING_CURRENT_A))
        assertFalse(fields.containsKey(SampleFieldId.CHARGING_VOLTAGE_V))
        assertFalse(fields.containsKey(SampleFieldId.CELL_VOLTAGE_MIN_V))
        assertFalse(fields.containsKey(SampleFieldId.CELL_VOLTAGE_MAX_V))
        // Always-present liveness fields are still emitted.
        assertTrue(fields.containsKey(SampleFieldId.FRAMES_PER_SECOND))
        assertTrue(fields.containsKey(SampleFieldId.CONNECTED))
    }

    @Test
    fun mapsLocationFieldsWhenPresent() {
        val fields = SampleSignals.fields(
            snapshot(
                latitude = 16.991393,
                longitude = 73.308865,
                locationAccuracyM = 10.0,
                locationAltitudeM = 612.5,
                locationBearingDeg = 123.25
            )
        )
        assertEquals(FieldValue.F64(16.991393), fields[SampleFieldId.LATITUDE_DEG])
        assertEquals(FieldValue.F64(73.308865), fields[SampleFieldId.LONGITUDE_DEG])
        assertEquals(FieldValue.F64(10.0), fields[SampleFieldId.LOCATION_ACCURACY_M])
        assertEquals(FieldValue.F64(612.5), fields[SampleFieldId.LOCATION_ALTITUDE_M])
        assertEquals(FieldValue.F64(123.25), fields[SampleFieldId.LOCATION_BEARING_DEG])
    }

    @Test
    fun omitsLocationFieldsWhenNull() {
        val fields = SampleSignals.fields(TelemetrySnapshot.EMPTY)
        assertFalse(fields.containsKey(SampleFieldId.LATITUDE_DEG))
        assertFalse(fields.containsKey(SampleFieldId.LONGITUDE_DEG))
        assertFalse(fields.containsKey(SampleFieldId.LOCATION_ACCURACY_M))
        assertFalse(fields.containsKey(SampleFieldId.LOCATION_ALTITUDE_M))
        assertFalse(fields.containsKey(SampleFieldId.LOCATION_BEARING_DEG))
    }

    @Test
    fun canSpeedWinsAndGpsSpeedIsOnlyAFallback() {
        val can = SampleSignals.fields(snapshot(speedKmh = 42.0, locationSpeedKmh = 18.0))
        assertEquals(FieldValue.F64(42.0), can[SampleFieldId.SPEED_KMH])

        val gpsOnly = SampleSignals.fields(snapshot(locationSpeedKmh = 18.0))
        assertEquals(FieldValue.F64(18.0), gpsOnly[SampleFieldId.SPEED_KMH])

        val neither = SampleSignals.fields(TelemetrySnapshot.EMPTY)
        assertFalse(neither.containsKey(SampleFieldId.SPEED_KMH))
    }

    @Test
    fun deltaFollowsTheSameChangeAndClearRulesForNewFields() {
        val charging = mapOf<Int, FieldValue>(
            SampleFieldId.CHARGING_CURRENT_A to FieldValue.F64(8.5),
            SampleFieldId.CELL_VOLTAGE_MIN_V to FieldValue.F64(3.61)
        )

        // First appearance is sent.
        val first = SampleSignals.delta(charging, emptyMap(), full = false)
        assertEquals(setOf(SampleFieldId.CHARGING_CURRENT_A, SampleFieldId.CELL_VOLTAGE_MIN_V),
            first.map { it.id }.toSet())

        // Unchanged values are omitted.
        assertTrue(SampleSignals.delta(charging, charging, full = false).isEmpty())

        // A changed value is resent.
        val changed = charging + (SampleFieldId.CHARGING_CURRENT_A to FieldValue.F64(9.0))
        val resent = SampleSignals.delta(changed, charging, full = false)
        assertEquals(listOf(SampleFieldId.CHARGING_CURRENT_A), resent.map { it.id })

        // A disappeared value is cleared explicitly.
        val cleared = SampleSignals.delta(emptyMap(), charging, full = false)
        assertEquals(2, cleared.size)
        assertTrue(cleared.all { it.value == FieldValue.Null })

        // A full refresh sends present values and nulls for the rest.
        val full = SampleSignals.delta(
            mapOf(SampleFieldId.CHARGING_CURRENT_A to FieldValue.F64(8.5)),
            charging,
            full = true
        )
        assertEquals(FieldValue.F64(8.5), full.first { it.id == SampleFieldId.CHARGING_CURRENT_A }.value)
        assertEquals(FieldValue.Null, full.first { it.id == SampleFieldId.CELL_VOLTAGE_MIN_V }.value)
        assertNull(full.firstOrNull { it.id == SampleFieldId.CELL_VOLTAGE_MAX_V })
    }
}
