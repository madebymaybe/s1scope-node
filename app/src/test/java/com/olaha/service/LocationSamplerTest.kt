package com.olaha.service

import com.olaha.protocol.FieldValue
import com.olaha.protocol.SampleFieldId
import com.olaha.service.companion.SampleSignals
import com.olaha.service.companion.SnapshotStateStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Drives [LocationSampler] with a fake [LocationSource]: there is no real GPS
 * in a JVM unit test, and the android.location classes are only stubs here.
 */
class LocationSamplerTest {

    private class FakeLocationSource(
        var permission: Boolean = true,
        var provider: String? = "gps",
        var enabled: Boolean = true,
        var startResult: Boolean = true,
        var lastFix: LocationFix? = null
    ) : LocationSource {
        var startCalls = 0
        var stopCalls = 0
        var callback: ((LocationFix) -> Unit)? = null
        /** Runs inside [start], so a test can assert call ordering. */
        var onStart: (() -> Unit)? = null

        override fun hasPermission(): Boolean = permission
        override fun providerName(): String? = provider
        override fun isProviderEnabled(): Boolean = enabled
        override fun lastKnownFix(): LocationFix? = lastFix
        override fun start(onFix: (LocationFix) -> Unit): Boolean {
            startCalls++
            onStart?.invoke()
            if (!startResult) return false
            callback = onFix
            return true
        }

        override fun stop() {
            stopCalls++
            callback = null
        }

        fun emit(fix: LocationFix) {
            callback?.invoke(fix)
        }
    }

    private fun fix(
        latitude: Double = 16.991393,
        longitude: Double = 73.308865,
        accuracyM: Double? = 10.0,
        altitudeM: Double? = 612.5,
        speedMps: Double? = 5.0,
        bearingDeg: Double? = 123.25,
        provider: String = "gps",
        fixNanos: Long = 8_000_000_000L
    ) = LocationFix(
        latitudeDeg = latitude,
        longitudeDeg = longitude,
        accuracyM = accuracyM,
        altitudeM = altitudeM,
        speedMps = speedMps,
        bearingDeg = bearingDeg,
        provider = provider,
        fixElapsedRealtimeNanos = fixNanos
    )

    private fun sampler(
        source: LocationSource,
        state: StateStore,
        onFixApplied: () -> Unit = {},
        nowNanos: () -> Long = { 10_000_000_000L }
    ) = LocationSampler(
        source = source,
        state = state,
        onFixApplied = onFixApplied,
        elapsedRealtimeNanos = nowNanos,
        retryIntervalMs = 60_000L
    )

    private fun scope() = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)

    @Test
    fun fixIsMappedToStateSnapshotAndRecordFields() {
        val state = StateStore()
        val snapshots = SnapshotStateStore()
        val source = FakeLocationSource()
        val sampler = sampler(source, state, onFixApplied = { snapshots.captureFrom(state) })
        val scope = scope()
        try {
            assertTrue(sampler.start(scope))
            assertTrue(sampler.isRegistered())
            assertEquals("gps", state.locationProvider)

            source.emit(fix())

            assertEquals(16.991393, state.latitude!!, 0.0)
            assertEquals(73.308865, state.longitude!!, 0.0)
            assertEquals(10.0, state.locationAccuracyM!!, 0.0)
            assertEquals(612.5, state.locationAltitudeM!!, 0.0)
            // m/s -> km/h happens once, in StateStore.
            assertEquals(18.0, state.locationSpeedKmh!!, 1e-9)
            assertEquals(123.25, state.locationBearingDeg!!, 0.0)
            assertEquals(2.0, state.locationFixAgeSeconds!!, 1e-9)
            assertEquals("gps", state.locationProvider)

            val snapshot = snapshots.snapshot()
            assertEquals(16.991393, snapshot.latitude!!, 0.0)
            assertEquals(73.308865, snapshot.longitude!!, 0.0)
            assertEquals(10.0, snapshot.locationAccuracyM!!, 0.0)
            assertEquals(612.5, snapshot.locationAltitudeM!!, 0.0)
            assertEquals(18.0, snapshot.locationSpeedKmh!!, 1e-9)
            assertEquals(123.25, snapshot.locationBearingDeg!!, 0.0)

            val fields = SampleSignals.fields(snapshot)
            assertEquals(FieldValue.F64(16.991393), fields[SampleFieldId.LATITUDE_DEG])
            assertEquals(FieldValue.F64(73.308865), fields[SampleFieldId.LONGITUDE_DEG])
            assertEquals(FieldValue.F64(10.0), fields[SampleFieldId.LOCATION_ACCURACY_M])
            assertEquals(FieldValue.F64(612.5), fields[SampleFieldId.LOCATION_ALTITUDE_M])
            assertEquals(FieldValue.F64(123.25), fields[SampleFieldId.LOCATION_BEARING_DEG])
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun missingOptionalValuesStayNullEverywhere() {
        val state = StateStore()
        val snapshots = SnapshotStateStore()
        val source = FakeLocationSource()
        val sampler = sampler(source, state, onFixApplied = { snapshots.captureFrom(state) })
        val scope = scope()
        try {
            sampler.start(scope)
            source.emit(
                fix(accuracyM = null, altitudeM = null, speedMps = null, bearingDeg = null)
            )

            assertNull(state.locationAccuracyM)
            assertNull(state.locationAltitudeM)
            assertNull(state.locationSpeedKmh)
            assertNull(state.locationBearingDeg)
            // Coordinates are always present in a real fix.
            assertEquals(16.991393, state.latitude!!, 0.0)

            val fields = SampleSignals.fields(snapshots.snapshot())
            assertFalse(fields.containsKey(SampleFieldId.LOCATION_ACCURACY_M))
            assertFalse(fields.containsKey(SampleFieldId.LOCATION_ALTITUDE_M))
            assertFalse(fields.containsKey(SampleFieldId.LOCATION_BEARING_DEG))
            // No GPS speed and no CAN speed: no speed field at all.
            assertFalse(fields.containsKey(SampleFieldId.SPEED_KMH))
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun unknownFixTimeLeavesAgeNull() {
        val state = StateStore()
        val sampler = sampler(FakeLocationSource(), state)
        sampler.onFix(fix(fixNanos = 0L))
        assertNull(state.locationFixAgeSeconds)
    }

    @Test
    fun deniedPermissionNeverRegisters() {
        val state = StateStore()
        val source = FakeLocationSource(permission = false)
        val sampler = sampler(source, state)
        val scope = scope()
        try {
            sampler.start(scope)
            assertFalse(sampler.isRegistered())
            assertEquals(0, source.startCalls)
            assertNull(state.locationProvider)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun disabledProviderIsReportedButNotRegistered() {
        val state = StateStore()
        val source = FakeLocationSource(enabled = false)
        val sampler = sampler(source, state)
        val scope = scope()
        try {
            sampler.start(scope)
            assertFalse(sampler.isRegistered())
            assertEquals(0, source.startCalls)
            assertEquals("gps", state.locationProvider)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun missingProviderIsReportedAsUnavailable() {
        val state = StateStore()
        val source = FakeLocationSource(provider = null)
        val sampler = sampler(source, state)
        val scope = scope()
        try {
            sampler.start(scope)
            assertFalse(sampler.isRegistered())
            assertNull(state.locationProvider)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun lastKnownFixIsAppliedOnRegister() {
        val state = StateStore()
        val source = FakeLocationSource(lastFix = fix(fixNanos = 9_000_000_000L))
        val sampler = sampler(source, state)
        val scope = scope()
        try {
            sampler.start(scope)
            assertEquals(16.991393, state.latitude!!, 0.0)
            assertEquals(1.0, state.locationFixAgeSeconds!!, 1e-9)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun locationAccessIsAnnouncedBeforeUpdatesAreRequested() {
        val events = mutableListOf<String>()
        val source = FakeLocationSource()
        source.onStart = { events += "start" }
        val sampler = LocationSampler(
            source = source,
            state = StateStore(),
            onLocationAccessAvailable = { events += "announce" },
            elapsedRealtimeNanos = { 10_000_000_000L },
            retryIntervalMs = 60_000L
        )
        val scope = scope()
        try {
            sampler.start(scope)
            // The service must have the location foreground type in place
            // before requestLocationUpdates, or API 29 delivers no callbacks.
            assertEquals(listOf("announce", "start"), events)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun deniedPermissionDoesNotAnnounceLocationAccess() {
        var announced = false
        val sampler = LocationSampler(
            source = FakeLocationSource(permission = false),
            state = StateStore(),
            onLocationAccessAvailable = { announced = true },
            elapsedRealtimeNanos = { 10_000_000_000L },
            retryIntervalMs = 60_000L
        )
        val scope = scope()
        try {
            sampler.start(scope)
            assertFalse(announced)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun failedRegistrationLeavesSamplerUnregistered() {
        val source = FakeLocationSource(startResult = false)
        val sampler = sampler(source, StateStore())
        val scope = scope()
        try {
            sampler.start(scope)
            assertFalse(sampler.isRegistered())
            assertEquals(1, source.startCalls)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun stopUnregistersTheListener() {
        val source = FakeLocationSource()
        val sampler = sampler(source, StateStore())
        val scope = scope()
        try {
            sampler.start(scope)
            assertTrue(sampler.isRegistered())
            sampler.stop()
            assertFalse(sampler.isRegistered())
            assertTrue(source.stopCalls >= 1)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun stateJsonExposesLocationKeysAndNulls() {
        val state = StateStore()
        state.applyLocationFix(fix(), 1.5)
        val json = JSONObject(state.json())
        assertEquals(16.991393, json.getDouble("latitude"), 0.0)
        assertEquals(73.308865, json.getDouble("longitude"), 0.0)
        assertEquals(10.0, json.getDouble("location_accuracy_m"), 0.0)
        assertEquals(612.5, json.getDouble("location_altitude_m"), 0.0)
        assertEquals(18.0, json.getDouble("location_speed_kmh"), 1e-9)
        assertEquals(123.25, json.getDouble("location_bearing_deg"), 0.0)
        assertEquals(1.5, json.getDouble("location_fix_age_s"), 0.0)
        assertEquals("gps", json.getString("location_provider"))

        val empty = JSONObject(StateStore().json())
        assertTrue(empty.isNull("latitude"))
        assertTrue(empty.isNull("longitude"))
        assertTrue(empty.isNull("location_accuracy_m"))
        assertTrue(empty.isNull("location_altitude_m"))
        assertTrue(empty.isNull("location_speed_kmh"))
        assertTrue(empty.isNull("location_bearing_deg"))
        assertTrue(empty.isNull("location_fix_age_s"))
        assertTrue(empty.isNull("location_provider"))
    }
}
