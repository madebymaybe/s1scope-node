package com.olaha.service.ble

/**
 * Raw values from the BLE unlock settings form, before validation.
 *
 * The BLE secret is deliberately carried as-is: it is generated/cleared by
 * dedicated buttons in MainActivity rather than typed into a text field.
 */
data class BleSettingsDraft(
    val connectionUnlockEnabled: Boolean = false,
    val proximityUnlockEnabled: Boolean = false,
    val proximityRssiThresholdDbm: String =
        BleConfig.DEFAULT_PROXIMITY_RSSI_THRESHOLD_DBM.toString(),
    val bleSecretHex: String = ""
)

/** Form fields that can carry an inline error or warning. */
enum class BleSettingsField {
    CONNECTION_UNLOCK,
    PROXIMITY_UNLOCK,
    SECRET,
    PROXIMITY_RSSI_THRESHOLD
}

/**
 * Outcome of validating a [BleSettingsDraft].
 *
 * [config] is non-null exactly when there are no [errors]; warnings never
 * block saving.
 */
data class BleSettingsValidation(
    val errors: Map<BleSettingsField, String> = emptyMap(),
    val warnings: Map<BleSettingsField, String> = emptyMap(),
    val config: BleConfig? = null
) {
    val isValid: Boolean get() = errors.isEmpty()
}

/**
 * Turns the raw BLE settings form into a sanitized [BleConfig].
 *
 * Kept free of Android dependencies so it runs as a plain JVM unit test.
 * [base] supplies the fields the form does not edit (the persisted proximity
 * counter) so applying the form never resets them. Enabling either unlock
 * toggle without a provisioned secret is an error and nothing is saved:
 * an enabled-but-unauthenticated unlock path must never start.
 */
object BleSettingsValidator {
    private val SECRET_PATTERN = Regex("^[0-9a-f]{64}$")

    fun validate(
        draft: BleSettingsDraft,
        base: BleConfig = BleConfig()
    ): BleSettingsValidation {
        val errors = LinkedHashMap<BleSettingsField, String>()
        val warnings = LinkedHashMap<BleSettingsField, String>()

        val rssi = draft.proximityRssiThresholdDbm.trim().toIntOrNull()
        when {
            rssi == null ->
                errors[BleSettingsField.PROXIMITY_RSSI_THRESHOLD] =
                    "Enter a whole number of dBm."
            rssi !in BleConfig.MIN_PROXIMITY_RSSI_THRESHOLD_DBM..
                BleConfig.MAX_PROXIMITY_RSSI_THRESHOLD_DBM ->
                errors[BleSettingsField.PROXIMITY_RSSI_THRESHOLD] =
                    "RSSI threshold must be between " +
                        "${BleConfig.MIN_PROXIMITY_RSSI_THRESHOLD_DBM} and " +
                        "${BleConfig.MAX_PROXIMITY_RSSI_THRESHOLD_DBM} dBm."
        }

        val secretHex = draft.bleSecretHex.trim().lowercase()
        val secretValid = SECRET_PATTERN.matches(secretHex)
        when {
            (draft.connectionUnlockEnabled || draft.proximityUnlockEnabled) && !secretValid ->
                errors[BleSettingsField.SECRET] =
                    "Provision a BLE secret before enabling BLE unlock."
            secretHex.isNotEmpty() && !secretValid ->
                warnings[BleSettingsField.SECRET] =
                    "Provisioned BLE secret is malformed (needs 64 hex characters); " +
                        "BLE unlock will stay off until a valid secret is generated."
        }

        val config = if (errors.isEmpty()) {
            base.copy(
                connectionUnlockEnabled = draft.connectionUnlockEnabled,
                proximityUnlockEnabled = draft.proximityUnlockEnabled,
                bleSecretHex = secretHex,
                proximityRssiThresholdDbm = rssi!!
            ).sanitized()
        } else {
            null
        }

        return BleSettingsValidation(errors, warnings, config)
    }
}
