package com.olaha.service.companion

import android.content.Context
import android.content.SharedPreferences
import com.olaha.protocol.RelayAuth
import com.olaha.protocol.ScooterId

/**
 * Settings for the companion pipeline.
 *
 * These live in their own preferences file, separate from the Home Assistant
 * API key / pairing state in `ola_telemetry`, so the two pipelines never share
 * credentials or enablement (ADR-0002).
 *
 * Caching is on by default: the sampler records rides durably whether or not a
 * phone is reachable. Relay sync stays off until it is explicitly configured
 * (endpoint + phone id), so enabling the pipeline opens no network path by
 * itself.
 */
data class CompanionConfig(
    val enabled: Boolean = true,
    val sampleIntervalMs: Long = DEFAULT_SAMPLE_INTERVAL_MS,
    /** Emit a full sample every N samples; 0 disables periodic full refreshes. */
    val fullSnapshotEvery: Int = DEFAULT_FULL_SNAPSHOT_EVERY,
    val queueCapBytes: Long = DEFAULT_QUEUE_CAP_BYTES,
    /**
     * How long stored records are kept before retention eviction. The byte cap
     * is always enforced too; whichever limit is hit first evicts whole
     * segments and writes an explicit gap record.
     */
    val retentionDays: Int = DEFAULT_RETENTION_DAYS,
    val fsyncOnAppend: Boolean = true,
    val evictionAllowed: Boolean = true,

    // --- relay sync (independent of sampling and disabled by default) -----
    /** Sync is off unless this is true *and* the relay endpoint and phone id are set. */
    val syncEnabled: Boolean = false,
    val relayHost: String = "",
    val relayPort: Int = 0,
    /** Plaintext is allowed for local development; TLS uses the platform trust store. */
    val relayTls: Boolean = false,
    /** Pinned relay X25519 public key as 64 hex characters (32 bytes). */
    val relayPublicKeyHex: String = "",
    /** Recipient phone id as 32 hex characters (16 bytes). One phone for now. */
    val phoneIdHex: String = "",
    /** Phone's X25519 identity public key as 64 hex characters (32 bytes). */
    val phoneIdentityPublicKeyHex: String = "",
    val syncBatchMaxRecords: Int = DEFAULT_SYNC_BATCH_MAX_RECORDS,
    val syncBatchMaxBytes: Long = DEFAULT_SYNC_BATCH_MAX_BYTES,
    /** How long the upload loop waits before re-checking the queue when idle. */
    val syncPollIntervalMs: Long = DEFAULT_SYNC_POLL_INTERVAL_MS,
    /**
     * Ephemeral live telemetry over the relay stream (CONTRACT_SPEC §3.6):
     * latest-wins display frames in addition to (never instead of) queued
     * batch sync. On by default, but only active while [syncEnabled] itself
     * is on and the relay stream is authenticated/open; frames are never
     * queued, stored, acknowledged, or allowed to advance any watermark.
     */
    val liveTelemetryEnabled: Boolean = true,
    /** Cadence for live telemetry frames while the relay stream is open. */
    val liveIntervalMs: Long = DEFAULT_LIVE_INTERVAL_MS,
    /**
     * **DEV ONLY, VIOLATES ADR-0004.** When true, a relay-forwarded
     * `PhoneStored` cursor is applied to the reclaim watermark without a
     * verified end-to-end authenticator (the authenticator does not exist yet).
     * The relay is untrusted for deletion authorization, so enabling this lets
     * a malicious relay cause deletion of records the phone never stored.
     * Default false: unverified acks are retained as advisory only.
     */
    val syncDeleteOnUnverifiedAck: Boolean = false,

    // --- local LAN sync server (phone connects directly to the scooter) ---
    /**
     * Runs the phone-facing `PhoneRelay.Connect` server on the scooter's LAN.
     *
     * Default false: like relay sync, enabling the pipeline must not open a
     * network path by itself. The server also needs a configured phone id and
     * authenticates with the shared HA API key (dev-level auth until the
     * companion pairing work), so it is opt-in.
     */
    val localSyncEnabled: Boolean = false,
    val localSyncPort: Int = DEFAULT_LOCAL_SYNC_PORT,

    /**
     * Epoch of [relayPublicKeyHex] as provisioned by S1Scope Mobile over the
     * paired LAN API (see [CompanionProvisioner]). Monotonically increasing:
     * a phone may only move the scooter's pinned key forward to a higher
     * epoch, never roll it back, so a stale phone cannot clobber a key
     * rotation delivered by a newer app release. 0 means never provisioned
     * by a phone (manual entry only).
     */
    val relayKeyEpoch: Int = 0,

    /**
     * True once the paired phone has advertised (via companion provisioning)
     * that it can decrypt [com.olaha.protocol.BatchEnvelope] batches and
     * [com.olaha.protocol.LiveTelemetryEnvelope] frames. Until then the node
     * keeps the plaintext development envelope so an older phone app keeps
     * syncing. Set only by provisioning — never guessed from the phone id.
     */
    val phoneEnvelopeV2: Boolean = false
) {
    /** Clamps values loaded from storage to sane bounds instead of trusting them. */
    fun sanitized(): CompanionConfig = copy(
        sampleIntervalMs = sampleIntervalMs.coerceIn(MIN_SAMPLE_INTERVAL_MS, MAX_SAMPLE_INTERVAL_MS),
        fullSnapshotEvery = fullSnapshotEvery.coerceIn(0, MAX_FULL_SNAPSHOT_EVERY),
        queueCapBytes = queueCapBytes.coerceIn(MIN_QUEUE_CAP_BYTES, MAX_QUEUE_CAP_BYTES),
        retentionDays = retentionDays.coerceIn(MIN_RETENTION_DAYS, MAX_RETENTION_DAYS),
        relayHost = relayHost.trim(),
        relayPort = relayPort.coerceIn(0, 65535),
        relayPublicKeyHex = relayPublicKeyHex.trim().lowercase(),
        relayKeyEpoch = relayKeyEpoch.coerceAtLeast(0),
        phoneIdHex = phoneIdHex.trim().lowercase(),
        phoneIdentityPublicKeyHex = phoneIdentityPublicKeyHex.trim().lowercase(),
        syncBatchMaxRecords = syncBatchMaxRecords.coerceIn(1, MAX_SYNC_BATCH_RECORDS),
        syncBatchMaxBytes = syncBatchMaxBytes.coerceIn(MIN_SYNC_BATCH_BYTES, MAX_SYNC_BATCH_BYTES),
        syncPollIntervalMs = syncPollIntervalMs.coerceIn(
            MIN_SYNC_POLL_INTERVAL_MS,
            MAX_SYNC_POLL_INTERVAL_MS
        ),
        liveIntervalMs = liveIntervalMs.coerceIn(
            MIN_LIVE_INTERVAL_MS,
            MAX_LIVE_INTERVAL_MS
        ),
        localSyncPort = if (localSyncPort in 1..65535) localSyncPort else DEFAULT_LOCAL_SYNC_PORT,
        phoneEnvelopeV2 = phoneEnvelopeV2
    )

    /** The retention window in milliseconds, derived from [retentionDays]. */
    fun retentionMillis(): Long = retentionDays.toLong() * DAY_MILLIS

    /** The configured phone id, or null when it is not exactly 16 bytes of hex. */
    fun phoneIdBytes(): ByteArray? {
        val hex = phoneIdHex.trim().lowercase()
        if (hex.length != PHONE_ID_HEX_LENGTH) return null
        return try {
            CompanionEncoding.fromHex(hex)
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    /** Pinned relay public key, or null when absent or not exactly 32 bytes. */
    fun relayPublicKeyBytes(): ByteArray? = identityKeyBytes(relayPublicKeyHex)

    /** Registered phone identity public key, or null when absent/malformed. */
    fun phoneIdentityPublicKeyBytes(): ByteArray? = identityKeyBytes(phoneIdentityPublicKeyHex)

    private fun identityKeyBytes(raw: String): ByteArray? {
        val hex = raw.trim().lowercase()
        if (hex.length != RELAY_KEY_HEX_LENGTH) return null
        return try {
            CompanionEncoding.fromHex(hex)
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    companion object {
        const val PREFS_NAME = "ola_companion"

        const val DEFAULT_SAMPLE_INTERVAL_MS = 5_000L
        const val MIN_SAMPLE_INTERVAL_MS = 250L
        const val MAX_SAMPLE_INTERVAL_MS = 3_600_000L

        const val DEFAULT_FULL_SNAPSHOT_EVERY = 120
        const val MAX_FULL_SNAPSHOT_EVERY = 100_000

        /** 500 MB, matching docs/ARCHITECTURE.md and the security contract. */
        const val DEFAULT_QUEUE_CAP_BYTES = 500L * 1024 * 1024
        const val MIN_QUEUE_CAP_BYTES = 64L * 1024
        const val MAX_QUEUE_CAP_BYTES = 8L * 1024 * 1024 * 1024

        const val DAY_MILLIS = 24L * 60 * 60 * 1000

        /** Seven days, matching the retention target for the on-scooter queue. */
        const val DEFAULT_RETENTION_DAYS = 7
        const val MIN_RETENTION_DAYS = 1
        const val MAX_RETENTION_DAYS = 365

        const val PHONE_ID_HEX_LENGTH = 32
        const val RELAY_KEY_HEX_LENGTH = 64

        const val DEFAULT_SYNC_BATCH_MAX_RECORDS = 64
        const val MAX_SYNC_BATCH_RECORDS = 512

        const val DEFAULT_SYNC_BATCH_MAX_BYTES = 256L * 1024
        const val MIN_SYNC_BATCH_BYTES = 4L * 1024
        /** Keeps a batch under the relay's default 1 MiB ciphertext limit (B13). */
        const val MAX_SYNC_BATCH_BYTES = 1024L * 1024 - 4096

        const val DEFAULT_SYNC_POLL_INTERVAL_MS = 2_000L
        const val MIN_SYNC_POLL_INTERVAL_MS = 250L
        const val MAX_SYNC_POLL_INTERVAL_MS = 60_000L

        const val DEFAULT_LIVE_INTERVAL_MS = 2_000L
        const val MIN_LIVE_INTERVAL_MS = 500L
        const val MAX_LIVE_INTERVAL_MS = 30_000L

        /** LAN port of the local phone-facing sync server (next to the HA API on 8765). */
        const val DEFAULT_LOCAL_SYNC_PORT = 50052
    }
}

/** Reads/writes [CompanionConfig] and the scooter identity from private storage. */
class CompanionConfigStore(context: Context) {
    private val prefs: SharedPreferences =
        context.getSharedPreferences(CompanionConfig.PREFS_NAME, Context.MODE_PRIVATE)

    fun load(): CompanionConfig = CompanionConfig(
        // Caching is on unless it was explicitly turned off.
        enabled = prefs.getBoolean(KEY_ENABLED, true),
        sampleIntervalMs = prefs.getLong(
            KEY_SAMPLE_INTERVAL_MS,
            CompanionConfig.DEFAULT_SAMPLE_INTERVAL_MS
        ),
        fullSnapshotEvery = prefs.getInt(
            KEY_FULL_EVERY,
            CompanionConfig.DEFAULT_FULL_SNAPSHOT_EVERY
        ),
        queueCapBytes = prefs.getLong(
            KEY_QUEUE_CAP_BYTES,
            CompanionConfig.DEFAULT_QUEUE_CAP_BYTES
        ),
        retentionDays = prefs.getInt(
            KEY_RETENTION_DAYS,
            CompanionConfig.DEFAULT_RETENTION_DAYS
        ),
        fsyncOnAppend = prefs.getBoolean(KEY_FSYNC, true),
        evictionAllowed = prefs.getBoolean(KEY_EVICTION, true),
        syncEnabled = prefs.getBoolean(KEY_SYNC_ENABLED, false),
        relayHost = prefs.getString(KEY_RELAY_HOST, "") ?: "",
        relayPort = prefs.getInt(KEY_RELAY_PORT, 0),
        relayTls = prefs.getBoolean(KEY_RELAY_TLS, false),
        relayPublicKeyHex = prefs.getString(KEY_RELAY_PUBLIC_KEY, "") ?: "",
        relayKeyEpoch = prefs.getInt(KEY_RELAY_PUBLIC_KEY_EPOCH, 0),
        phoneIdHex = prefs.getString(KEY_PHONE_ID, "") ?: "",
        phoneIdentityPublicKeyHex = prefs.getString(KEY_PHONE_IDENTITY_PUBLIC_KEY, "") ?: "",
        syncBatchMaxRecords = prefs.getInt(
            KEY_SYNC_BATCH_RECORDS,
            CompanionConfig.DEFAULT_SYNC_BATCH_MAX_RECORDS
        ),
        syncBatchMaxBytes = prefs.getLong(
            KEY_SYNC_BATCH_BYTES,
            CompanionConfig.DEFAULT_SYNC_BATCH_MAX_BYTES
        ),
        syncPollIntervalMs = prefs.getLong(
            KEY_SYNC_POLL_INTERVAL_MS,
            CompanionConfig.DEFAULT_SYNC_POLL_INTERVAL_MS
        ),
        liveTelemetryEnabled = prefs.getBoolean(KEY_LIVE_TELEMETRY_ENABLED, true),
        liveIntervalMs = prefs.getLong(
            KEY_LIVE_INTERVAL_MS,
            CompanionConfig.DEFAULT_LIVE_INTERVAL_MS
        ),
        syncDeleteOnUnverifiedAck = prefs.getBoolean(KEY_SYNC_DELETE_UNVERIFIED, false),
        localSyncEnabled = prefs.getBoolean(KEY_LOCAL_SYNC_ENABLED, false),
        localSyncPort = prefs.getInt(
            KEY_LOCAL_SYNC_PORT,
            CompanionConfig.DEFAULT_LOCAL_SYNC_PORT
        ),
        phoneEnvelopeV2 = prefs.getBoolean(KEY_PHONE_ENVELOPE_V2, false)
    ).sanitized()

    fun save(config: CompanionConfig) {
        val clean = config.sanitized()
        prefs.edit()
            .putBoolean(KEY_ENABLED, clean.enabled)
            .putLong(KEY_SAMPLE_INTERVAL_MS, clean.sampleIntervalMs)
            .putInt(KEY_FULL_EVERY, clean.fullSnapshotEvery)
            .putLong(KEY_QUEUE_CAP_BYTES, clean.queueCapBytes)
            .putInt(KEY_RETENTION_DAYS, clean.retentionDays)
            .putBoolean(KEY_FSYNC, clean.fsyncOnAppend)
            .putBoolean(KEY_EVICTION, clean.evictionAllowed)
            .putBoolean(KEY_SYNC_ENABLED, clean.syncEnabled)
            .putString(KEY_RELAY_HOST, clean.relayHost)
            .putInt(KEY_RELAY_PORT, clean.relayPort)
            .putBoolean(KEY_RELAY_TLS, clean.relayTls)
            .putString(KEY_RELAY_PUBLIC_KEY, clean.relayPublicKeyHex)
            .putInt(KEY_RELAY_PUBLIC_KEY_EPOCH, clean.relayKeyEpoch)
            .putString(KEY_PHONE_ID, clean.phoneIdHex)
            .putString(KEY_PHONE_IDENTITY_PUBLIC_KEY, clean.phoneIdentityPublicKeyHex)
            .putInt(KEY_SYNC_BATCH_RECORDS, clean.syncBatchMaxRecords)
            .putLong(KEY_SYNC_BATCH_BYTES, clean.syncBatchMaxBytes)
            .putLong(KEY_SYNC_POLL_INTERVAL_MS, clean.syncPollIntervalMs)
            .putBoolean(KEY_LIVE_TELEMETRY_ENABLED, clean.liveTelemetryEnabled)
            .putLong(KEY_LIVE_INTERVAL_MS, clean.liveIntervalMs)
            .putBoolean(KEY_SYNC_DELETE_UNVERIFIED, clean.syncDeleteOnUnverifiedAck)
            .putBoolean(KEY_LOCAL_SYNC_ENABLED, clean.localSyncEnabled)
            .putInt(KEY_LOCAL_SYNC_PORT, clean.localSyncPort)
            .putBoolean(KEY_PHONE_ENVELOPE_V2, clean.phoneEnvelopeV2)
            .apply()
    }

    /**
     * The installation's 16-byte scooter id, generated once and persisted.
     * Kept in the companion preferences, never derived from the HA API key.
     */
    fun scooterId(): ScooterId {
        val stored = prefs.getString(KEY_SCOOTER_ID, null)
        if (stored != null) {
            try {
                return ScooterId.fromHex(stored)
            } catch (_: IllegalArgumentException) {
                // Corrupt value: fall through and regenerate.
            }
        }
        val created = ScooterId.random()
        prefs.edit().putString(KEY_SCOOTER_ID, created.toHex()).apply()
        return created
    }

    /**
     * Persistent scooter identity used for relay stream proofs. Generated once
     * per installation; the private key is never exposed through the UI or logs.
     * A corrupt stored key fails closed rather than silently rebinding the
     * scooter to a new identity (the relay uses bind-once registration).
     */
    fun relayIdentity(): RelayAuth.KeyPair = synchronized(RELAY_IDENTITY_LOCK) {
        val stored = prefs.getString(KEY_RELAY_IDENTITY_PRIVATE_KEY, null)
        if (stored != null) {
            val privateKey = try {
                CompanionEncoding.fromHex(stored)
            } catch (error: IllegalArgumentException) {
                throw IllegalStateException("Stored relay identity is corrupt", error)
            }
            if (privateKey.size != RelayAuth.KEY_BYTES) {
                throw IllegalStateException("Stored relay identity has an invalid size")
            }
            return@synchronized RelayAuth.KeyPair(
                privateKey,
                RelayAuth.publicKeyOf(privateKey),
            )
        }
        val created = RelayAuth.generateKeyPair()
        // commit() makes the identity durable before it can be sent to the relay.
        check(
            prefs.edit()
                .putString(KEY_RELAY_IDENTITY_PRIVATE_KEY, CompanionEncoding.toHex(created.privateKey))
                .commit(),
        ) { "Could not persist relay identity" }
        created
    }

    companion object {
        private const val KEY_ENABLED = "companion_enabled"
        private const val KEY_SAMPLE_INTERVAL_MS = "sample_interval_ms"
        private const val KEY_FULL_EVERY = "full_snapshot_every"
        private const val KEY_QUEUE_CAP_BYTES = "queue_cap_bytes"
        private const val KEY_RETENTION_DAYS = "retention_days"
        private const val KEY_FSYNC = "fsync_on_append"
        private const val KEY_EVICTION = "eviction_allowed"
        private const val KEY_SCOOTER_ID = "scooter_id_hex"
        private const val KEY_RELAY_IDENTITY_PRIVATE_KEY = "relay_identity_private_key_hex"
        private const val KEY_SYNC_ENABLED = "sync_enabled"
        private const val KEY_RELAY_HOST = "relay_host"
        private const val KEY_RELAY_PUBLIC_KEY = "relay_public_key_hex"
        private const val KEY_RELAY_PUBLIC_KEY_EPOCH = "relay_public_key_epoch"
        private const val KEY_RELAY_PORT = "relay_port"
        private const val KEY_RELAY_TLS = "relay_tls"
        private const val KEY_PHONE_ID = "phone_id_hex"
        private const val KEY_PHONE_IDENTITY_PUBLIC_KEY = "phone_identity_public_key_hex"
        private const val KEY_SYNC_BATCH_RECORDS = "sync_batch_max_records"
        private const val KEY_SYNC_BATCH_BYTES = "sync_batch_max_bytes"
        private const val KEY_SYNC_POLL_INTERVAL_MS = "sync_poll_interval_ms"
        private const val KEY_LIVE_TELEMETRY_ENABLED = "live_telemetry_enabled"
        private const val KEY_LIVE_INTERVAL_MS = "live_interval_ms"
        private const val KEY_SYNC_DELETE_UNVERIFIED = "sync_delete_on_unverified_ack"
        private const val KEY_LOCAL_SYNC_ENABLED = "local_sync_enabled"
        private const val KEY_LOCAL_SYNC_PORT = "local_sync_port"
        // Distinct from the pre-0.4.1 "phone_envelope_v2" key: that flag could
        // have been persisted by a phone <= 0.2.2 (which cannot decrypt v2)
        // while 0.4.0 was installed, so a stale true must be ignored until a
        // native-ready phone provisions again.
        private const val KEY_PHONE_ENVELOPE_V2 = "phone_envelope_v2_native"
        private val RELAY_IDENTITY_LOCK = Any()
    }
}
