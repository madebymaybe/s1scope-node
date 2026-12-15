package com.olaha.service

import android.content.pm.ServiceInfo

/**
 * Permission and foreground-service-type decisions for location, kept free of
 * `Context` so the whole matrix can be unit tested on the JVM.
 *
 * The platform rules this encodes:
 *  - API 29+: a foreground service keeps receiving GPS only when it runs with
 *    `foregroundServiceType="location"` (and holds a location permission).
 *  - API 29: background location is requested with an in-app dialog.
 *  - API 30+: background location ("Allow all the time") can only be granted
 *    from the system settings screen.
 *  - API 34+: passing a service type without its permission throws, so the
 *    location bit must only be set when a location permission is held.
 */
object LocationPermissions {
    /** Android 10: foreground service types exist; background location is requestable. */
    const val SDK_Q = 29

    /** Android 11: background location is settings-only. */
    const val SDK_R = 30

    /** Fine or coarse location is enough for a GPS fix. */
    fun hasForeground(fine: Boolean, coarse: Boolean): Boolean = fine || coarse

    /**
     * The `foregroundServiceType` bitmask for `startForeground`.
     *
     * `dataSync` is always declared (the telemetry API and companion sync keep
     * running without GPS). `location` is added on API 29+ only when a location
     * permission is actually held.
     */
    fun foregroundServiceType(sdkInt: Int, foregroundLocation: Boolean): Int {
        val dataSync = ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        if (sdkInt < SDK_Q || !foregroundLocation) return dataSync
        return dataSync or ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
    }

    /** How background location can be obtained, if at all, in the current state. */
    enum class BackgroundState {
        /** Already granted. */
        GRANTED,

        /** Android 10: ask with a runtime dialog ("Allow all the time"). */
        REQUESTABLE,

        /** Android 11+: only the system settings screen can grant it. */
        SETTINGS_REQUIRED,

        /** Foreground location is missing first, or the OS has no such concept. */
        NOT_APPLICABLE
    }

    fun backgroundState(
        sdkInt: Int,
        fine: Boolean,
        coarse: Boolean,
        background: Boolean
    ): BackgroundState {
        if (background) return BackgroundState.GRANTED
        if (sdkInt < SDK_Q) return BackgroundState.NOT_APPLICABLE
        if (!hasForeground(fine, coarse)) return BackgroundState.NOT_APPLICABLE
        return if (sdkInt == SDK_Q) {
            BackgroundState.REQUESTABLE
        } else {
            BackgroundState.SETTINGS_REQUIRED
        }
    }
}
