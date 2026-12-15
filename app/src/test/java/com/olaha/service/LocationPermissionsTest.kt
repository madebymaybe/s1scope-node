package com.olaha.service

import android.content.pm.ServiceInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The permission matrix behind the manifest/service-type changes. Pure JVM:
 * no Context, no device. API 29 is the head unit this runs on; 30 and 35 cover
 * the settings-only background location rule.
 */
class LocationPermissionsTest {
    private val dataSync = ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
    private val location = ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION

    @Test
    fun foregroundTypeAddsLocationOnApi29AndAboveWhenGranted() {
        assertEquals(dataSync or location, LocationPermissions.foregroundServiceType(29, true))
        assertEquals(dataSync or location, LocationPermissions.foregroundServiceType(30, true))
        assertEquals(dataSync or location, LocationPermissions.foregroundServiceType(35, true))
    }

    @Test
    fun foregroundTypeStaysDataSyncWithoutLocationPermission() {
        assertEquals(dataSync, LocationPermissions.foregroundServiceType(29, false))
        assertEquals(dataSync, LocationPermissions.foregroundServiceType(35, false))
    }

    @Test
    fun foregroundTypeHasNoLocationBitBelowApi29() {
        assertEquals(dataSync, LocationPermissions.foregroundServiceType(28, true))
    }

    @Test
    fun androidTenCanRequestBackgroundLocationInApp() {
        assertEquals(
            LocationPermissions.BackgroundState.REQUESTABLE,
            LocationPermissions.backgroundState(29, fine = true, coarse = false, background = false)
        )
    }

    @Test
    fun androidElevenAndAboveNeedTheSettingsScreen() {
        assertEquals(
            LocationPermissions.BackgroundState.SETTINGS_REQUIRED,
            LocationPermissions.backgroundState(30, fine = true, coarse = false, background = false)
        )
        assertEquals(
            LocationPermissions.BackgroundState.SETTINGS_REQUIRED,
            LocationPermissions.backgroundState(35, fine = true, coarse = true, background = false)
        )
    }

    @Test
    fun grantedBackgroundLocationWinsOnEveryApi() {
        assertEquals(
            LocationPermissions.BackgroundState.GRANTED,
            LocationPermissions.backgroundState(29, fine = true, coarse = false, background = true)
        )
        assertEquals(
            LocationPermissions.BackgroundState.GRANTED,
            LocationPermissions.backgroundState(35, fine = true, coarse = false, background = true)
        )
    }

    @Test
    fun missingForegroundPermissionIsNotApplicable() {
        assertEquals(
            LocationPermissions.BackgroundState.NOT_APPLICABLE,
            LocationPermissions.backgroundState(29, fine = false, coarse = false, background = false)
        )
        assertEquals(
            LocationPermissions.BackgroundState.NOT_APPLICABLE,
            LocationPermissions.backgroundState(35, fine = false, coarse = false, background = false)
        )
    }

    @Test
    fun foregroundAcceptsEitherFineOrCoarse() {
        assertTrue(LocationPermissions.hasForeground(fine = true, coarse = false))
        assertTrue(LocationPermissions.hasForeground(fine = false, coarse = true))
        assertFalse(LocationPermissions.hasForeground(fine = false, coarse = false))
    }
}
