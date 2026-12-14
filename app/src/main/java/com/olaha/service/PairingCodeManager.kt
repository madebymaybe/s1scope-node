package com.olaha.service

import android.content.SharedPreferences
import android.util.Log

/**
 * Persistence boundary for the Home Assistant pairing code.
 *
 * A code is single use because a successful pairing replaces it. There is no
 * live "used" flag: [readLegacyUsed] only exists to migrate state written by
 * older builds.
 */
interface PairingCodeStore {
    fun readCode(): String?

    /** True when an older build persisted the stored code as consumed. */
    fun readLegacyUsed(): Boolean

    /**
     * Persists [code] and clears the legacy used flag.
     *
     * @return the commit result; false means the state may not be durable.
     */
    fun write(code: String): Boolean
}

/**
 * SharedPreferences-backed store.
 *
 * One [SharedPreferences.Editor] is a single atomic XML write. It uses
 * commit() rather than apply() so the rotated code is durable before the
 * pairing response hands out the API key.
 */
class SharedPreferencesPairingCodeStore(
    private val prefs: SharedPreferences
) : PairingCodeStore {
    override fun readCode(): String? = prefs.getString(KEY_CODE, null)

    override fun readLegacyUsed(): Boolean = prefs.getBoolean(KEY_USED, false)

    override fun write(code: String): Boolean =
        prefs.edit()
            .putString(KEY_CODE, code)
            .putBoolean(KEY_USED, false)
            .commit()

    companion object {
        // Same keys as earlier builds: persisted pairing state survives upgrade.
        const val KEY_CODE = "pairing_code"

        /** Read only for upgrade migration; the current model never sets it true. */
        const val KEY_USED = "pairing_used"
    }
}

/**
 * Owns the Home Assistant pairing code.
 *
 * Single use is enforced by rotation: [consume] replaces the code that just
 * paired with a fresh random one. There is no separate used flag. A legacy
 * used=true written by an older build makes [currentCode] rotate on first read.
 */
class PairingCodeManager(
    private val store: PairingCodeStore,
    private val generateCode: () -> String = ::randomCode
) {
    private val lock = Any()

    /**
     * The current code, generating and persisting one on first use. A code an
     * older build left marked used is replaced instead of returned.
     *
     * @return null when the new code could not be persisted.
     */
    fun currentCode(): String? = synchronized(lock) {
        val stored = store.readCode()
        if (stored != null && !store.readLegacyUsed()) stored
        else persistNewCode(previous = stored)
    }

    /**
     * Consumes the code that just paired by rotating to a fresh one.
     *
     * @return the new code, or null when it could not be persisted.
     */
    fun consume(): String? = synchronized(lock) {
        persistNewCode(previous = store.readCode())
    }

    private fun persistNewCode(previous: String?): String? {
        var code = generateCode()
        var attempts = 1
        // Avoid immediately re-displaying the code that was just invalidated.
        while (code == previous && attempts < MAX_GENERATION_ATTEMPTS) {
            code = generateCode()
            attempts++
        }
        if (code == previous) {
            Log.w(TAG, "repeat-avoidance exhausted; forcing a different code")
            val previousValue = previous?.toIntOrNull()
            code = when {
                previousValue == null || previousValue !in MIN_CODE until MAX_CODE ->
                    MIN_CODE.toString()
                else -> (previousValue + 1).toString()
            }
        }
        return if (store.write(code)) {
            code
        } else {
            Log.e(TAG, "pairing code could not be persisted")
            null
        }
    }

    companion object {
        private const val TAG = "PairingCode"
        private const val MIN_CODE = 100000
        private const val MAX_CODE = 999999
        private const val MAX_GENERATION_ATTEMPTS = 10

        fun randomCode(): String = (MIN_CODE..MAX_CODE).random().toString()
    }
}
