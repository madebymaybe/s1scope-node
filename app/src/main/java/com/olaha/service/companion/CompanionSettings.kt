package com.olaha.service.companion

/**
 * Raw text values from the companion settings form, before validation.
 *
 * The phone id is entered by the user as 32 hex characters, optionally grouped
 * with spaces, colons or dashes; [CompanionSettingsValidator] normalizes it.
 */
data class CompanionSettingsDraft(
    val samplerEnabled: Boolean = true,
    val sampleIntervalMs: String = CompanionConfig.DEFAULT_SAMPLE_INTERVAL_MS.toString(),
    val fullSnapshotEvery: String = CompanionConfig.DEFAULT_FULL_SNAPSHOT_EVERY.toString(),
    val queueCapMb: String = "500",
    val retentionDays: String = CompanionConfig.DEFAULT_RETENTION_DAYS.toString(),
    val fsyncOnAppend: Boolean = true,
    val evictionAllowed: Boolean = true,
    val syncEnabled: Boolean = false,
    val relayHost: String = "",
    val relayPort: String = "",
    val relayTls: Boolean = false,
    val phoneIdHex: String = "",
    val liveTelemetryEnabled: Boolean = true,
    val liveIntervalMs: String = CompanionConfig.DEFAULT_LIVE_INTERVAL_MS.toString(),
    val syncDeleteOnUnverifiedAck: Boolean = false,
    val localSyncEnabled: Boolean = false,
    val localSyncPort: String = CompanionConfig.DEFAULT_LOCAL_SYNC_PORT.toString(),
    val relayPublicKeyHex: String = "",
    val phoneIdentityPublicKeyHex: String = "",
)

/** Form fields that can carry an inline error or warning. */
enum class CompanionSettingsField {
    SAMPLE_INTERVAL,
    FULL_SNAPSHOT_EVERY,
    QUEUE_CAP,
    RETENTION,
    RELAY_HOST,
    RELAY_PORT,
    RELAY_PUBLIC_KEY,
    LOCAL_SYNC_PORT,
    PHONE_ID,
    PHONE_IDENTITY_PUBLIC_KEY,
    LIVE_INTERVAL,
    SYNC
}

/**
 * Outcome of validating a [CompanionSettingsDraft].
 *
 * [config] is non-null exactly when there are no [errors]; warnings never block
 * saving.
 */
data class CompanionSettingsValidation(
    val errors: Map<CompanionSettingsField, String> = emptyMap(),
    val warnings: Map<CompanionSettingsField, String> = emptyMap(),
    val config: CompanionConfig? = null
) {
    val isValid: Boolean get() = errors.isEmpty()
}

/**
 * Turns the raw settings form into a sanitized [CompanionConfig].
 *
 * Kept free of Android dependencies so it runs as a plain JVM unit test.
 * [base] supplies the fields the form does not edit (sync batch sizes, poll
 * interval, ...) so applying the form never resets them to defaults.
 */
object CompanionSettingsValidator {
    private val PHONE_ID_PATTERN = Regex("^[0-9a-f]{32}$")
    private val PUBLIC_KEY_PATTERN = Regex("^[0-9a-f]{64}$")

    fun validate(
        draft: CompanionSettingsDraft,
        base: CompanionConfig = CompanionConfig()
    ): CompanionSettingsValidation {
        val errors = LinkedHashMap<CompanionSettingsField, String>()
        val warnings = LinkedHashMap<CompanionSettingsField, String>()

        val interval = draft.sampleIntervalMs.trim().toLongOrNull()
        when {
            interval == null ->
                errors[CompanionSettingsField.SAMPLE_INTERVAL] = "Enter a whole number of milliseconds."
            interval <= 0L ->
                errors[CompanionSettingsField.SAMPLE_INTERVAL] = "Sample interval must be greater than 0."
            interval < CompanionConfig.MIN_SAMPLE_INTERVAL_MS ->
                errors[CompanionSettingsField.SAMPLE_INTERVAL] =
                    "Sample interval must be at least ${CompanionConfig.MIN_SAMPLE_INTERVAL_MS} ms."
            interval > CompanionConfig.MAX_SAMPLE_INTERVAL_MS ->
                errors[CompanionSettingsField.SAMPLE_INTERVAL] =
                    "Sample interval must be at most ${CompanionConfig.MAX_SAMPLE_INTERVAL_MS} ms."
        }

        val fullEvery = draft.fullSnapshotEvery.trim().toIntOrNull()
        when {
            fullEvery == null ->
                errors[CompanionSettingsField.FULL_SNAPSHOT_EVERY] =
                    "Enter a whole number (0 disables full refreshes)."
            fullEvery < 0 ->
                errors[CompanionSettingsField.FULL_SNAPSHOT_EVERY] =
                    "Full-refresh cadence cannot be negative (0 disables it)."
            fullEvery > CompanionConfig.MAX_FULL_SNAPSHOT_EVERY ->
                errors[CompanionSettingsField.FULL_SNAPSHOT_EVERY] =
                    "Full-refresh cadence must be at most ${CompanionConfig.MAX_FULL_SNAPSHOT_EVERY}."
        }

        val capMb = draft.queueCapMb.trim().toDoubleOrNull()
        val queueCapBytes: Long?
        when {
            capMb == null -> {
                errors[CompanionSettingsField.QUEUE_CAP] = "Enter a number of megabytes."
                queueCapBytes = null
            }
            !(capMb > 0.0) -> {
                errors[CompanionSettingsField.QUEUE_CAP] = "Queue cap must be greater than 0."
                queueCapBytes = null
            }
            capMb * BYTES_PER_MB < CompanionConfig.MIN_QUEUE_CAP_BYTES -> {
                errors[CompanionSettingsField.QUEUE_CAP] =
                    "Queue cap must be at least ${CompanionConfig.MIN_QUEUE_CAP_BYTES / 1024} KB."
                queueCapBytes = null
            }
            capMb * BYTES_PER_MB > CompanionConfig.MAX_QUEUE_CAP_BYTES -> {
                errors[CompanionSettingsField.QUEUE_CAP] =
                    "Queue cap must be at most ${CompanionConfig.MAX_QUEUE_CAP_BYTES / BYTES_PER_MB_LONG} MB."
                queueCapBytes = null
            }
            else -> queueCapBytes = (capMb * BYTES_PER_MB).toLong()
        }

        val retentionDays = draft.retentionDays.trim().toIntOrNull()
        when {
            retentionDays == null ->
                errors[CompanionSettingsField.RETENTION] = "Enter a whole number of days."
            retentionDays < CompanionConfig.MIN_RETENTION_DAYS ->
                errors[CompanionSettingsField.RETENTION] =
                    "Retention must be at least ${CompanionConfig.MIN_RETENTION_DAYS} day."
            retentionDays > CompanionConfig.MAX_RETENTION_DAYS ->
                errors[CompanionSettingsField.RETENTION] =
                    "Retention must be at most ${CompanionConfig.MAX_RETENTION_DAYS} days."
        }

        val host = draft.relayHost.trim()
        if (draft.syncEnabled && host.isEmpty()) {
            errors[CompanionSettingsField.RELAY_HOST] =
                "Relay host is required when sync is enabled."
        }

        val portText = draft.relayPort.trim()
        val port = if (portText.isEmpty()) null else portText.toIntOrNull()
        when {
            portText.isNotEmpty() && port == null ->
                errors[CompanionSettingsField.RELAY_PORT] = "Port must be a whole number."
            port != null && port !in 1..65535 ->
                errors[CompanionSettingsField.RELAY_PORT] = "Port must be between 1 and 65535."
            draft.syncEnabled && portText.isEmpty() ->
                errors[CompanionSettingsField.RELAY_PORT] =
                    "Relay port is required when sync is enabled."
        }

        val relayPublicKey = normalizeHex(draft.relayPublicKeyHex)
        when {
            relayPublicKey.isNotEmpty() && !PUBLIC_KEY_PATTERN.matches(relayPublicKey) ->
                errors[CompanionSettingsField.RELAY_PUBLIC_KEY] =
                    "Relay public key must be exactly 64 hex characters (32 bytes)."
        }

        // The phone id is editable, so a bad value blocks saving instead of
        // being saved silently. Either delivery path must never be enabled
        // without a usable recipient id. A blank id is fine while both are off.
        val phoneId = normalizePhoneId(draft.phoneIdHex)
        when {
            phoneId.isEmpty() && (draft.syncEnabled || draft.localSyncEnabled) ->
                errors[CompanionSettingsField.PHONE_ID] =
                    "Phone ID is required when sync is enabled."
            phoneId.isNotEmpty() && phoneId.length != CompanionConfig.PHONE_ID_HEX_LENGTH ->
                errors[CompanionSettingsField.PHONE_ID] =
                    "Phone ID must be exactly 32 hex characters (16 bytes)."
            phoneId.isNotEmpty() && !PHONE_ID_PATTERN.matches(phoneId) ->
                errors[CompanionSettingsField.PHONE_ID] =
                    "Phone ID may only contain hex digits 0-9 and a-f."
        }

        val phoneIdentityPublicKey = normalizeHex(draft.phoneIdentityPublicKeyHex)
        when {
            phoneIdentityPublicKey.isNotEmpty() && !PUBLIC_KEY_PATTERN.matches(phoneIdentityPublicKey) ->
                errors[CompanionSettingsField.PHONE_IDENTITY_PUBLIC_KEY] =
                    "Phone identity public key must be exactly 64 hex characters (32 bytes)."
        }

        val liveInterval = draft.liveIntervalMs.trim().toLongOrNull()
        when {
            liveInterval == null ->
                errors[CompanionSettingsField.LIVE_INTERVAL] =
                    "Enter a whole number of milliseconds."
            liveInterval < CompanionConfig.MIN_LIVE_INTERVAL_MS ->
                errors[CompanionSettingsField.LIVE_INTERVAL] =
                    "Live telemetry interval must be at least ${CompanionConfig.MIN_LIVE_INTERVAL_MS} ms."
            liveInterval > CompanionConfig.MAX_LIVE_INTERVAL_MS ->
                errors[CompanionSettingsField.LIVE_INTERVAL] =
                    "Live telemetry interval must be at most ${CompanionConfig.MAX_LIVE_INTERVAL_MS} ms."
        }

        val localPortText = draft.localSyncPort.trim()
        val localPort = if (localPortText.isEmpty()) null else localPortText.toIntOrNull()
        when {
            localPortText.isNotEmpty() && localPort == null ->
                errors[CompanionSettingsField.LOCAL_SYNC_PORT] = "Port must be a whole number."
            localPort != null && localPort !in 1..65535 ->
                errors[CompanionSettingsField.LOCAL_SYNC_PORT] =
                    "Port must be between 1 and 65535."
            draft.localSyncEnabled && localPortText.isEmpty() ->
                errors[CompanionSettingsField.LOCAL_SYNC_PORT] =
                    "Local sync port is required when local sync is enabled."
        }

        if ((draft.syncEnabled || draft.localSyncEnabled) && !draft.samplerEnabled) {
            warnings[CompanionSettingsField.SYNC] =
                "Sync only starts while the companion pipeline is enabled."
        }

        val config = if (errors.isEmpty()) {
            base.copy(
                enabled = draft.samplerEnabled,
                sampleIntervalMs = interval!!,
                fullSnapshotEvery = fullEvery!!,
                queueCapBytes = queueCapBytes!!,
                retentionDays = retentionDays!!,
                fsyncOnAppend = draft.fsyncOnAppend,
                evictionAllowed = draft.evictionAllowed,
                syncEnabled = draft.syncEnabled,
                relayHost = host,
                relayPort = port ?: 0,
                relayTls = draft.relayTls,
                relayPublicKeyHex = relayPublicKey,
                phoneIdHex = phoneId,
                phoneIdentityPublicKeyHex = phoneIdentityPublicKey,
                liveTelemetryEnabled = draft.liveTelemetryEnabled,
                liveIntervalMs = liveInterval!!,
                syncDeleteOnUnverifiedAck = draft.syncDeleteOnUnverifiedAck,
                localSyncEnabled = draft.localSyncEnabled,
                localSyncPort = localPort ?: CompanionConfig.DEFAULT_LOCAL_SYNC_PORT
            )
        } else {
            null
        }

        return CompanionSettingsValidation(errors, warnings, config)
    }

    /**
     * Accepts the phone id as shown by S1Scope Mobile, which may group the hex
     * digits with spaces, colons or dashes, and normalizes it to lowercase hex.
     */
    private fun normalizePhoneId(raw: String): String = normalizeHex(raw)

    private fun normalizeHex(raw: String): String =
        raw.replace(PHONE_ID_SEPARATORS, "").lowercase()

    private val PHONE_ID_SEPARATORS = Regex("[\\s:-]")

    private const val BYTES_PER_MB = 1024.0 * 1024.0
    private const val BYTES_PER_MB_LONG = 1024L * 1024L
}
