package com.olaha.service.ble

import android.content.Context
import android.content.SharedPreferences
import com.olaha.service.companion.CompanionEncoding

/**
 * Settings for the experimental BLE unlock feature.
 *
 * These live in their own preferences file (`ola_ble_unlock`), separate from
 * `ola_telemetry` (HA API key/pairing) and `ola_companion` (ADR-0002), so the
 * BLE secret and its enablement never share state with the other pipelines.
 * Both unlock behaviours are disabled by default and are independent
 * toggles, mirroring the OEM app's two separate behaviours:
 * connection unlock and proximity unlock.
 *
 * The BLE secret is 32 bytes, stored as 64 lowercase hex characters and
 * provisioned on the scooter in MainActivity. It must never be written to
 * logs in full; log only whether one is provisioned.
 */
data class BleConfig(
    /** Phone connects over GATT, authenticates, and requests unlock. */
    val connectionUnlockEnabled: Boolean = false,
    /** Scooter detects an authenticated phone advertisement nearby. */
    val proximityUnlockEnabled: Boolean = false,
    /** 32-byte shared secret as 64 hex chars; empty when not provisioned. */
    val bleSecretHex: String = "",
    /** Minimum RSSI (dBm) for a proximity sample to count. */
    val proximityRssiThresholdDbm: Int = DEFAULT_PROXIMITY_RSSI_THRESHOLD_DBM,
    /**
     * Last accepted proximity counter, persisted so replayed advertisements
     * stay rejected across restarts. Advanced by the controller scanner.
     */
    val lastProximityCounter: Long = 0L
) {
    /** Provisioned secrets are exactly 32 bytes of hex. Anything else is "no secret". */
    val secretProvisioned: Boolean
        get() = secretBytes() != null

    /** Clamps values loaded from storage to sane bounds instead of trusting them. */
    fun sanitized(): BleConfig = copy(
        bleSecretHex = bleSecretHex.trim().lowercase(),
        proximityRssiThresholdDbm = proximityRssiThresholdDbm.coerceIn(
            MIN_PROXIMITY_RSSI_THRESHOLD_DBM,
            MAX_PROXIMITY_RSSI_THRESHOLD_DBM
        ),
        lastProximityCounter = lastProximityCounter.coerceAtLeast(0L)
    )

    /** The 32 secret bytes, or null when [bleSecretHex] is not exactly 32 bytes of hex. */
    fun secretBytes(): ByteArray? {
        val hex = bleSecretHex.trim().lowercase()
        if (hex.length != SECRET_HEX_LENGTH) return null
        return try {
            CompanionEncoding.fromHex(hex)
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    companion object {
        const val PREFS_NAME = "ola_ble_unlock"

        const val DEFAULT_PROXIMITY_RSSI_THRESHOLD_DBM = -70
        const val MIN_PROXIMITY_RSSI_THRESHOLD_DBM = -90
        const val MAX_PROXIMITY_RSSI_THRESHOLD_DBM = -50

        const val SECRET_BYTES = 32
        const val SECRET_HEX_LENGTH = SECRET_BYTES * 2
    }
}

/** Generates new BLE secrets. The generated value is shown once in the UI for provisioning. */
object BleSecrets {
    fun generateHex(): String = CompanionEncoding.toHex(BleAuth.generateSecret())
}

/** Reads/writes [BleConfig] from its own private preferences file. */
class BleConfigStore(context: Context) {
    private val prefs: SharedPreferences =
        context.getSharedPreferences(BleConfig.PREFS_NAME, Context.MODE_PRIVATE)

    fun load(): BleConfig = BleConfig(
        connectionUnlockEnabled = prefs.getBoolean(KEY_CONNECTION_UNLOCK_ENABLED, false),
        proximityUnlockEnabled = prefs.getBoolean(KEY_PROXIMITY_UNLOCK_ENABLED, false),
        bleSecretHex = prefs.getString(KEY_BLE_SECRET_HEX, "") ?: "",
        proximityRssiThresholdDbm = prefs.getInt(
            KEY_PROXIMITY_RSSI_THRESHOLD_DBM,
            BleConfig.DEFAULT_PROXIMITY_RSSI_THRESHOLD_DBM
        ),
        lastProximityCounter = prefs.getLong(KEY_LAST_PROXIMITY_COUNTER, 0L)
    ).sanitized()

    fun save(config: BleConfig) {
        val clean = config.sanitized()
        prefs.edit()
            .putBoolean(KEY_CONNECTION_UNLOCK_ENABLED, clean.connectionUnlockEnabled)
            .putBoolean(KEY_PROXIMITY_UNLOCK_ENABLED, clean.proximityUnlockEnabled)
            .putString(KEY_BLE_SECRET_HEX, clean.bleSecretHex)
            .putInt(KEY_PROXIMITY_RSSI_THRESHOLD_DBM, clean.proximityRssiThresholdDbm)
            .putLong(KEY_LAST_PROXIMITY_COUNTER, clean.lastProximityCounter)
            .apply()
    }

    fun lastProximityCounter(): Long =
        prefs.getLong(KEY_LAST_PROXIMITY_COUNTER, 0L).coerceAtLeast(0L)

    fun saveLastProximityCounter(counter: Long) {
        prefs.edit()
            .putLong(KEY_LAST_PROXIMITY_COUNTER, counter.coerceAtLeast(0L))
            .apply()
    }

    companion object {
        private const val KEY_CONNECTION_UNLOCK_ENABLED = "connection_unlock_enabled"
        private const val KEY_PROXIMITY_UNLOCK_ENABLED = "proximity_unlock_enabled"
        private const val KEY_BLE_SECRET_HEX = "ble_secret_hex"
        private const val KEY_PROXIMITY_RSSI_THRESHOLD_DBM = "proximity_rssi_threshold_dbm"
        private const val KEY_LAST_PROXIMITY_COUNTER = "last_proximity_counter"
    }
}
