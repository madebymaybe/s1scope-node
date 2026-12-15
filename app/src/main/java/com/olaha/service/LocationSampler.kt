package com.olaha.service

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Bundle
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.Locale

/**
 * One GPS fix, decoupled from `android.location.Location` so it can be faked
 * in JVM unit tests (no real GPS exists there).
 *
 * Units are SI: degrees, metres, metres per second, degrees clockwise from
 * north. Conversion to the record schema's km/h happens once, in
 * [StateStore.applyLocationFix].
 *
 * [fixElapsedRealtimeNanos] is the fix time on the device's elapsed-realtime
 * clock. It is used to compute the fix age; `0` means "unknown".
 */
data class LocationFix(
    val latitudeDeg: Double,
    val longitudeDeg: Double,
    val accuracyM: Double?,
    val altitudeM: Double?,
    val speedMps: Double?,
    val bearingDeg: Double?,
    val provider: String,
    val fixElapsedRealtimeNanos: Long
)

/**
 * The bit of the platform [LocationSampler] depends on, split out so tests can
 * substitute a fake and never touch `android.location`.
 */
interface LocationSource {
    /** True when a location permission has been granted to the app. */
    fun hasPermission(): Boolean

    /** The GPS provider's name, or null when the device has no GPS provider. */
    fun providerName(): String?

    /** True when the GPS provider is currently enabled by the user. */
    fun isProviderEnabled(): Boolean

    /** The last cached fix, if any. May be stale; its age is reported as-is. */
    fun lastKnownFix(): LocationFix?

    /** Registers [onFix]. Returns false when updates could not be registered. */
    fun start(onFix: (LocationFix) -> Unit): Boolean

    /** Unregisters the listener; safe to call when not started. */
    fun stop()
}

/**
 * Real [LocationSource] backed by Android's [LocationManager] and the `gps`
 * provider.
 *
 * Read-only: it only listens. Values are passed through exactly as the
 * platform reports them - the platform applies its own constant coordinate
 * offset, and this class deliberately does not try to "correct" it.
 */
class AndroidLocationSource(private val context: Context) : LocationSource {
    private val locationManager: LocationManager? =
        context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager
    private var listener: LocationListener? = null

    override fun hasPermission(): Boolean =
        ContextCompat.checkSelfPermission(
            context, Manifest.permission.ACCESS_FINE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED ||
            ContextCompat.checkSelfPermission(
                context, Manifest.permission.ACCESS_COARSE_LOCATION
            ) == PackageManager.PERMISSION_GRANTED

    override fun providerName(): String? =
        LocationManager.GPS_PROVIDER.takeIf {
            locationManager?.allProviders?.contains(it) == true
        }

    override fun isProviderEnabled(): Boolean =
        locationManager?.isProviderEnabled(LocationManager.GPS_PROVIDER) == true

    override fun lastKnownFix(): LocationFix? {
        if (!hasPermission()) return null
        return try {
            locationManager?.getLastKnownLocation(LocationManager.GPS_PROVIDER)?.toFix()
        } catch (_: SecurityException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    override fun start(onFix: (LocationFix) -> Unit): Boolean {
        val manager = locationManager ?: return false
        if (!hasPermission()) return false
        if (providerName() == null) return false
        stop()
        val newListener = object : LocationListener {
            override fun onLocationChanged(location: Location) {
                onFix(location.toFix())
            }

            override fun onProviderEnabled(provider: String) = Unit

            override fun onProviderDisabled(provider: String) = Unit

            @Deprecated("Deprecated in the platform; required by the listener interface.")
            override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) = Unit
        }
        return try {
            manager.requestLocationUpdates(
                LocationManager.GPS_PROVIDER,
                MIN_TIME_MS,
                MIN_DISTANCE_M,
                newListener,
                Looper.getMainLooper()
            )
            listener = newListener
            true
        } catch (error: SecurityException) {
            Log.w(TAG, "gps requestLocationUpdates denied for provider=${LocationManager.GPS_PROVIDER}", error)
            false
        } catch (error: IllegalArgumentException) {
            Log.w(TAG, "gps requestLocationUpdates rejected for provider=${LocationManager.GPS_PROVIDER}", error)
            false
        }
    }

    override fun stop() {
        listener?.let { locationManager?.removeUpdates(it) }
        listener = null
    }

    private fun Location.toFix(): LocationFix = LocationFix(
        latitudeDeg = latitude,
        longitudeDeg = longitude,
        accuracyM = if (hasAccuracy()) accuracy.toDouble() else null,
        altitudeM = if (hasAltitude()) altitude else null,
        speedMps = if (hasSpeed()) speed.toDouble() else null,
        bearingDeg = if (hasBearing()) bearing.toDouble() else null,
        provider = provider ?: LocationManager.GPS_PROVIDER,
        fixElapsedRealtimeNanos = elapsedRealtimeNanos
    )

    companion object {
        /** About one fix per second is plenty for a scooter. */
        const val MIN_TIME_MS = 1_000L
        const val MIN_DISTANCE_M = 0f

        /** Same tag as the service, so `adb logcat -s OlaTelemetry` sees everything. */
        private const val TAG = "OlaTelemetry"
    }
}

/**
 * Keeps GPS updates flowing into [StateStore] while the service lives.
 *
 * Lifecycle: [start] launches one loop in the caller's scope (the service's
 * `SupervisorJob` scope), so a failure here can never cancel CAN collection or
 * the Home Assistant server. The loop retries registration - permission may be
 * granted after the service starts, and the provider may be toggled - and
 * always unregisters in `finally`, so [stop] or scope cancellation releases the
 * listener.
 *
 * Everything the platform reports is copied verbatim (see [LocationFix]);
 * missing optional values (accuracy, altitude, speed, bearing) stay null rather
 * than being invented.
 */
class LocationSampler(
    private val source: LocationSource,
    private val state: StateStore,
    /** Called after a fix is applied, so the service can publish a snapshot. */
    private val onFixApplied: () -> Unit = {},
    /**
     * Called once, synchronously, the first time a location permission is seen
     * and before updates are requested. The service uses it to add the
     * `location` foreground service type - on API 29 the type must already be
     * set when `requestLocationUpdates` runs, or no callbacks arrive while the
     * app is in the background.
     */
    private val onLocationAccessAvailable: () -> Unit = {},
    private val elapsedRealtimeNanos: () -> Long = { SystemClock.elapsedRealtimeNanos() },
    private val retryIntervalMs: Long = RETRY_INTERVAL_MS
) {
    private var job: Job? = null

    @Volatile
    private var registered = false

    /** True once [onLocationAccessAvailable] has been delivered. */
    @Volatile
    private var locationAccessNotified = false

    /** Last state logged by the retry loop, so a 5 s retry does not spam logcat. */
    @Volatile
    private var lastLoggedState: String? = null

    /** @return true when a sampler loop was launched. */
    fun start(scope: CoroutineScope): Boolean {
        if (job?.isActive == true) return false
        job = scope.launch {
            try {
                while (isActive) {
                    if (!registered) tryRegister()
                    delay(retryIntervalMs)
                }
            } finally {
                stopUpdates()
            }
        }
        return true
    }

    fun stop() {
        job?.cancel()
        job = null
        stopUpdates()
    }

    fun isRegistered(): Boolean = registered

    /**
     * Applies one fix. Public so tests can drive it without a coroutine or a
     * real clock. Never throws.
     */
    fun onFix(fix: LocationFix) {
        val now = elapsedRealtimeNanos()
        val ageSeconds =
            if (fix.fixElapsedRealtimeNanos > 0 && now >= fix.fixElapsedRealtimeNanos) {
                (now - fix.fixElapsedRealtimeNanos) / 1_000_000_000.0
            } else {
                null
            }
        // Debug level, never the coordinates: provider and fix age only, so a
        // logcat check can tell a real callback from a silent listener.
        Log.d(
            TAG,
            "gps fix provider=${fix.provider} age=${formatAge(ageSeconds)} " +
                "accuracy=${fix.accuracyM?.let { formatMetres(it) } ?: "unknown"}"
        )
        state.applyLocationFix(fix, ageSeconds)
        onFixApplied()
    }

    private fun tryRegister() {
        if (!source.hasPermission()) {
            state.locationProvider = null
            logState("gps sampler: no location permission; waiting")
            return
        }
        if (!locationAccessNotified) {
            locationAccessNotified = true
            onLocationAccessAvailable()
        }
        val provider = source.providerName()
        if (provider == null) {
            state.locationProvider = null
            logState("gps sampler: no gps provider on this device")
            return
        }
        state.locationProvider = provider
        if (!source.isProviderEnabled()) {
            logState("gps sampler: provider=$provider disabled")
            return
        }
        if (source.start(::onFix)) {
            registered = true
            logState("gps listener registered provider=$provider")
            source.lastKnownFix()?.let(::onFix)
        } else {
            logState("gps listener registration failed provider=$provider")
        }
    }

    /** Logs each distinct state once; the retry loop runs every few seconds. */
    private fun logState(message: String) {
        if (message == lastLoggedState) return
        lastLoggedState = message
        Log.i(TAG, message)
    }

    private fun formatAge(seconds: Double?): String =
        seconds?.let { String.format(Locale.US, "%.1fs", it) } ?: "unknown"

    private fun formatMetres(value: Double): String =
        String.format(Locale.US, "%.1fm", value)

    private fun stopUpdates() {
        if (!registered) return
        registered = false
        source.stop()
    }

    companion object {
        private const val RETRY_INTERVAL_MS = 5_000L
        private const val TAG = "OlaTelemetry"
    }
}
