package com.olaha.service.companion

/**
 * Relay provisioning pushed by S1Scope Mobile over the paired LAN API
 * (`POST /api/v1/companion/provision`): the phone id, the phone's identity
 * public key and the pinned relay public key with its epoch. All three
 * values are public (not secrets); the endpoint is authenticated with the
 * same LAN API key as the rest of the scooter API, and this object is the
 * validation/monotonicity gate in front of [CompanionConfigStore.save].
 */
data class CompanionProvisionRequest(
    val phoneIdHex: String,
    val phoneIdentityPublicKeyHex: String,
    val relayPublicKeyHex: String,
    val relayKeyEpoch: Int,
    /** Relay endpoint/sync configuration pushed by the phone. */
    val relayHost: String = "",
    val relayPort: Int = 0,
    val relayTls: Boolean = false,
    val syncEnabled: Boolean = false,
    val localSyncEnabled: Boolean = false,
    /**
     * True when the provisioning phone understands [com.olaha.protocol.BatchEnvelope]
     * (v2) batches and encrypted live telemetry AND its Android build can
     * actually load libsodium (sent as `envelope_v2_native`). Phones up to
     * Mobile 0.2.2 sent only `envelope_v2` without a working native crypto
     * bridge on Android, so the node keeps the plaintext development
     * envelope for them.
     */
    val envelopeV2Native: Boolean = false,
)

/** Outcome of [CompanionProvisioner.applyTo]; the config is never mutated on rejection. */
sealed interface CompanionProvisionOutcome {
    /** Accepted: [config] is the updated configuration to persist. */
    data class Applied(val config: CompanionConfig) : CompanionProvisionOutcome

    /** The request epoch is older than the stored one; nothing was changed. */
    data object RollbackRejected : CompanionProvisionOutcome

    /** A field failed validation; [field] names it (values are never echoed). */
    data class Invalid(val field: String) : CompanionProvisionOutcome
}

/**
 * Pure validation for [CompanionProvisionRequest] so the rules run as plain
 * JVM unit tests. Hex fields accept the same optional grouping separators as
 * the settings form and are normalized to lowercase hex.
 */
object CompanionProvisioner {
    private val PHONE_ID_PATTERN = Regex("^[0-9a-f]{32}$")
    private val PUBLIC_KEY_PATTERN = Regex("^[0-9a-f]{64}$")
    private val SEPARATORS = Regex("[\\s:-]")

    fun applyTo(
        current: CompanionConfig,
        request: CompanionProvisionRequest
    ): CompanionProvisionOutcome {
        if (request.relayKeyEpoch < 0) {
            return CompanionProvisionOutcome.Invalid("relay_key_epoch")
        }
        val phoneId = normalize(request.phoneIdHex)
        if (!PHONE_ID_PATTERN.matches(phoneId)) {
            return CompanionProvisionOutcome.Invalid("phone_id_hex")
        }
        val phoneIdentityPublicKey = normalize(request.phoneIdentityPublicKeyHex)
        if (!PUBLIC_KEY_PATTERN.matches(phoneIdentityPublicKey)) {
            return CompanionProvisionOutcome.Invalid("phone_identity_public_key_hex")
        }
        val relayPublicKey = normalize(request.relayPublicKeyHex)
        if (!PUBLIC_KEY_PATTERN.matches(relayPublicKey)) {
            return CompanionProvisionOutcome.Invalid("relay_public_key_hex")
        }
        if (request.relayKeyEpoch < current.relayKeyEpoch) {
            return CompanionProvisionOutcome.RollbackRejected
        }
        val relayHost = request.relayHost.trim()
        if (relayHost.any { it.isWhitespace() }) {
            return CompanionProvisionOutcome.Invalid("relay_host")
        }
        if (request.relayPort !in 0..65535) {
            return CompanionProvisionOutcome.Invalid("relay_port")
        }
        if (request.syncEnabled && relayHost.isEmpty()) {
            return CompanionProvisionOutcome.Invalid("relay_host")
        }
        if (request.syncEnabled && request.relayPort !in 1..65535) {
            return CompanionProvisionOutcome.Invalid("relay_port")
        }
        return CompanionProvisionOutcome.Applied(
            current.copy(
                phoneIdHex = phoneId,
                phoneIdentityPublicKeyHex = phoneIdentityPublicKey,
                relayPublicKeyHex = relayPublicKey,
                relayKeyEpoch = request.relayKeyEpoch,
                relayHost = relayHost,
                relayPort = request.relayPort,
                relayTls = request.relayTls,
                syncEnabled = request.syncEnabled,
                localSyncEnabled = request.localSyncEnabled,
                phoneEnvelopeV2 = request.envelopeV2Native,
            ).sanitized()
        )
    }

    private fun normalize(raw: String): String =
        raw.replace(SEPARATORS, "").lowercase()
}
