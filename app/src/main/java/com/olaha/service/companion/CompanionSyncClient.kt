package com.olaha.service.companion

import com.google.protobuf.ByteString
import com.olaha.protocol.ScooterId
import com.olaha.sync.v1.EncryptedBatch
import com.olaha.sync.v1.PhoneStored
import com.olaha.sync.v1.RegisterPhone
import com.olaha.sync.v1.RelayAuthentication
import com.olaha.sync.v1.RelayStored
import com.olaha.sync.v1.ScooterCommand
import com.olaha.sync.v1.ScooterFrame
import com.olaha.sync.v1.ScooterHello
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import java.util.concurrent.atomic.AtomicReference

/** Coarse state of the sync client, exposed through [CompanionSyncClient.status]. */
enum class SyncPhase {
    /** Sync disabled or not configured. */
    DISABLED,
    CONNECTING,
    AUTHENTICATING,
    REGISTERING,
    UPLOADING,
    BACKOFF,
    STOPPED
}

/**
 * Observable sync status. Counters are cumulative for the lifetime of the
 * client object; the watermark fields mirror the durable [SyncStateStore].
 */
data class SyncStatus(
    val running: Boolean = false,
    val connected: Boolean = false,
    val phase: SyncPhase = SyncPhase.DISABLED,
    val lastError: String? = null,
    val consecutiveFailures: Int = 0,
    val nextRetryInMs: Long? = null,
    val batchesUploaded: Long = 0,
    val recordsUploaded: Long = 0,
    val verifiedAcks: Long = 0,
    val retainedUnverifiedAcks: Long = 0,
    val deletedOnUnverifiedAcks: Long = 0,
    val uploadedThrough: Long = 0,
    val ackedThrough: Long = 0,
    /** Wall-clock time of the last relay-confirmed upload (durable across restarts). */
    val lastUploadWallClockMillis: Long? = null,
    /** Wall-clock time of the last accepted phone ack (durable across restarts). */
    val lastAckWallClockMillis: Long? = null,
    val pendingBatchBytes: Int = 0,
    /** True while relay uploads wait for a phone connected to the local server. */
    val pausedForLocalPhone: Boolean = false
)

/**
 * Exponential backoff with full jitter (CONTRACT_SPEC §8):
 * `delay = random(0, min(cap, base * 2^attempt))`.
 */
class Backoff(
    private val baseMillis: Long = DEFAULT_BASE_MILLIS,
    private val capMillis: Long = DEFAULT_CAP_MILLIS,
    private val random: () -> Double = {
        java.util.concurrent.ThreadLocalRandom.current().nextDouble()
    }
) {
    init {
        require(baseMillis > 0) { "base must be positive" }
        require(capMillis >= baseMillis) { "cap must be >= base" }
    }

    fun delayMillis(attempt: Int): Long {
        val exponent = attempt.coerceIn(0, MAX_EXPONENT)
        val ceiling = minOf(capMillis, baseMillis shl exponent)
        return (random().coerceIn(0.0, 1.0) * ceiling).toLong()
    }

    companion object {
        const val DEFAULT_BASE_MILLIS = 1_000L
        const val DEFAULT_CAP_MILLIS = 300_000L
        private const val MAX_EXPONENT = 30
    }
}

/**
 * Companion relay sync client: the scooter-side half of the sync pipeline.
 *
 * Responsibilities:
 * - Dial the configured relay (never listen) and run the scooter-initiated
 *   `ScooterRelay.Connect` stream: `Hello`, authentication placeholder,
 *   `RegisterPhone`, then `EncryptedBatch` uploads.
 * - Pull bounded batches from the [RecordSource], assign a `batch_id` that is
 *   persisted with the batch and reused byte-for-byte on every retry.
 * - Treat `RelayStored` as "stop retransmitting" only. It never deletes queue
 *   records. `PhoneStored` reaches the reclaim watermark only when the ack
 *   verifies; with the authenticator pending it is retained by default.
 *
 * Lifecycle: [start] launches a coroutine inside its own supervised subtree of
 * the caller's scope, so a sync failure can never cancel Home Assistant
 * telemetry or the CAN collector. The client is disabled by default and does
 * nothing unless [CompanionConfig.syncEnabled] is set with a relay endpoint and
 * a phone id.
 *
 * Threading: the upload loop and the command handler run in the session's
 * coroutine; [SyncStateStore] and [RecordQueue] are internally synchronized.
 * [status] is safe from any thread.
 */
class CompanionSyncClient(
    private val records: RecordSource,
    private val state: SyncStateStore,
    private val transport: RelayTransport,
    private val scooterId: ScooterId,
    private val config: () -> CompanionConfig,
    private val ackVerifier: AckVerifier = AckVerifier.Unverifiable,
    private val backoff: Backoff = Backoff(),
    /**
     * Shared with the local LAN server: while a phone is connected there, this
     * client pauses uploads for it (the stream stays open and command handling
     * keeps running) and resumes when it disconnects.
     */
    private val deliveryPolicy: DeliveryPolicy = DeliveryPolicy(),
    private val sleeper: suspend (Long) -> Unit = { delay(it) },
    private val randomBytes: (Int) -> ByteArray = { size ->
        ByteArray(size).also { java.security.SecureRandom().nextBytes(it) }
    }
) {
    private val statusRef = AtomicReference(
        SyncStatus(
            uploadedThrough = state.uploadedThrough,
            ackedThrough = state.ackedThrough,
            lastUploadWallClockMillis = state.lastUploadedAtMillis.takeIf { it > 0 },
            lastAckWallClockMillis = state.lastAckedAtMillis.takeIf { it > 0 }
        )
    )
    private val planner = SyncBatchPlanner(records, state, randomBytes)
    private val ackHandler = SyncAckHandler(state, records, ackVerifier) {
        config().syncDeleteOnUnverifiedAck
    }

    @Volatile
    private var job: Job? = null

    fun status(): SyncStatus = statusRef.get()

    fun isRunning(): Boolean = job?.isActive == true

    /**
     * Launches the sync loop in its own supervisor subtree of [scope].
     * @return true when a coroutine was launched.
     */
    fun start(scope: CoroutineScope): Boolean {
        if (job?.isActive == true) return false
        val cfg = config()
        if (!isConfigured(cfg)) {
            updateStatus { it.copy(running = false, phase = SyncPhase.DISABLED) }
            return false
        }
        // A dedicated SupervisorJob child: this subtree can die without
        // touching its siblings, and is still cancelled with the service scope.
        val supervisor = SupervisorJob(scope.coroutineContext[Job])
        val childScope = CoroutineScope(
            scope.coroutineContext + supervisor + CoroutineName("companion-sync")
        )
        job = childScope.launch { runLoop() }
        return true
    }

    fun stop() {
        job?.cancel()
        job = null
    }

    /** Stops the loop and releases the transport (channel). */
    fun close() {
        stop()
        transport.close()
    }

    internal fun isConfigured(cfg: CompanionConfig): Boolean =
        cfg.syncEnabled &&
            cfg.relayHost.isNotBlank() &&
            cfg.relayPort in 1..65535 &&
            cfg.phoneIdBytes() != null

    // --- reconnect loop ---------------------------------------------------

    private suspend fun runLoop() {
        // Heal the crash window between persisting an acknowledged watermark
        // and deleting the matching queue segments. Idempotent.
        runCatching { records.ackThrough(state.ackedThrough) }
        updateStatus { it.copy(running = true, phase = SyncPhase.CONNECTING) }
        var attempt = 0
        try {
            while (currentCoroutineContext().isActive) {
                try {
                    transport.connect().use { connection ->
                        runSession(connection)
                    }
                    // A stream that ended cleanly still reconnects, but does not
                    // escalate the backoff.
                    attempt = 0
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    updateStatus {
                        it.copy(
                            lastError = describe(error),
                            consecutiveFailures = it.consecutiveFailures + 1
                        )
                    }
                }
                val delayMs = maxOf(backoff.delayMillis(attempt++), MIN_RETRY_DELAY_MS)
                updateStatus {
                    it.copy(
                        connected = false,
                        phase = SyncPhase.BACKOFF,
                        nextRetryInMs = delayMs
                    )
                }
                sleeper(delayMs)
            }
        } finally {
            updateStatus {
                it.copy(
                    running = false,
                    connected = false,
                    phase = SyncPhase.STOPPED,
                    nextRetryInMs = null,
                    pausedForLocalPhone = false
                )
            }
        }
    }

    // --- one stream -------------------------------------------------------

    /**
     * Runs one relay stream to completion (or failure). Public to the module so
     * tests can drive it against a fake transport without the reconnect loop.
     */
    internal suspend fun runSession(connection: RelayConnection) = coroutineScope {
        val cfg = config()
        val phoneId = cfg.phoneIdBytes()
            ?: throw IllegalStateException("phone_id is not a 16-byte hex id")
        val challenge = CompletableDeferred<Unit>()
        val registration = CompletableDeferred<Boolean>()
        val receipt = AtomicReference<BatchReceipt?>(null)

        updateStatus { it.copy(phase = SyncPhase.AUTHENTICATING, connected = false) }

        val sender = launch {
            connection.send(helloFrame())
            withTimeout(AUTH_TIMEOUT_MS) { challenge.await() }
            connection.send(authenticationFrame())
            updateStatus { it.copy(phase = SyncPhase.REGISTERING) }
            connection.send(registerPhoneFrame(phoneId))
            val registered = withTimeout(REGISTRATION_TIMEOUT_MS) { registration.await() }
            if (!registered) throw RelayRejectedException("relay rejected phone registration")
            updateStatus { it.copy(phase = SyncPhase.UPLOADING, connected = true) }
            uploadLoop(connection, phoneId, receipt, cfg)
        }

        try {
            connection.commands().collect { command ->
                when (command.commandCase) {
                    ScooterCommand.CommandCase.CHALLENGE -> challenge.complete(Unit)

                    ScooterCommand.CommandCase.PHONE_REGISTRATION ->
                        registration.complete(command.phoneRegistration.registered)

                    ScooterCommand.CommandCase.RELAY_STORED -> {
                        val current = receipt.get()
                        if (current != null &&
                            current.batchId.contentEquals(command.relayStored.batchId.toByteArray())
                        ) {
                            current.deferred.complete(command.relayStored)
                        }
                    }

                    ScooterCommand.CommandCase.PHONE_STORED ->
                        onPhoneStored(command.phoneStored, phoneId)

                    ScooterCommand.CommandCase.COMMAND_NOT_SET -> Unit

                    else -> Unit // Unknown future variants are ignored, never interpreted.
                }
            }
        } finally {
            sender.cancel()
        }
    }

    private suspend fun uploadLoop(
        connection: RelayConnection,
        phoneId: ByteArray,
        receiptRef: AtomicReference<BatchReceipt?>,
        cfg: CompanionConfig
    ) {
        while (currentCoroutineContext().isActive) {
            // Delivery policy: a phone connected to the local server is served
            // there, so the relay path pauses for it. The stream is not torn
            // down: receipts and forwarded acks keep flowing while we wait.
            if (!deliveryPolicy.relayUploadAllowed()) {
                updateStatus { it.copy(pausedForLocalPhone = true) }
                deliveryPolicy.awaitRelayUploadAllowed()
                updateStatus { it.copy(pausedForLocalPhone = false) }
            }
            val batch = planner.next(cfg.syncBatchMaxRecords, cfg.syncBatchMaxBytes)
            if (batch == null) {
                delay(cfg.syncPollIntervalMs)
                continue
            }
            if (batch.lastSequence <= state.ackedThrough) {
                state.clearPending()
                continue
            }
            val receipt = BatchReceipt(batch.batchId, CompletableDeferred())
            receiptRef.set(receipt)
            updateStatus { it.copy(pendingBatchBytes = batch.ciphertext.size) }
            connection.send(batchFrame(batch, phoneId))
            withTimeout(RECEIPT_TIMEOUT_MS) { receipt.deferred.await() }
            state.markUploaded(batch.lastSequence)
            updateStatus {
                it.copy(
                    batchesUploaded = it.batchesUploaded + 1,
                    recordsUploaded = it.recordsUploaded + batch.recordCount,
                    uploadedThrough = state.uploadedThrough,
                    lastUploadWallClockMillis =
                        state.lastUploadedAtMillis.takeIf { at -> at > 0 },
                    pendingBatchBytes = 0
                )
            }
        }
    }

    private fun onPhoneStored(ack: PhoneStored, phoneId: ByteArray) {
        val outcome = ackHandler.handle(ack, phoneId)
        updateStatus {
            it.copy(
                verifiedAcks = it.verifiedAcks + if (outcome.verified) 1 else 0,
                retainedUnverifiedAcks =
                    it.retainedUnverifiedAcks + if (outcome.retained) 1 else 0,
                deletedOnUnverifiedAcks =
                    it.deletedOnUnverifiedAcks + if (outcome.deleted) 1 else 0,
                ackedThrough = state.ackedThrough,
                lastAckWallClockMillis = state.lastAckedAtMillis.takeIf { at -> at > 0 }
            )
        }
    }

    // --- frames -----------------------------------------------------------

    private fun helloFrame(): ScooterFrame = ScooterFrame.newBuilder()
        .setHello(
            ScooterHello.newBuilder()
                .setProtocolVersion(PROTOCOL_VERSION)
                .setScooterId(ByteString.copyFrom(scooterId.bytes))
                // No identity key exists yet (pending security review). The
                // development relay routes on the id alone.
                .setIdentityPublicKey(ByteString.EMPTY)
                .build()
        )
        .build()

    private fun authenticationFrame(): ScooterFrame = ScooterFrame.newBuilder()
        .setAuthentication(
            RelayAuthentication.newBuilder()
                .setChallengeResponseNonce(ByteString.copyFrom(DEV_CHALLENGE_RESPONSE))
                .build()
        )
        .build()

    private fun registerPhoneFrame(phoneId: ByteArray): ScooterFrame = ScooterFrame.newBuilder()
        .setRegisterPhone(
            RegisterPhone.newBuilder()
                .setPhoneId(ByteString.copyFrom(phoneId))
                // Phone identity keys are part of the pending security review.
                .setPhoneIdentityPublicKey(ByteString.EMPTY)
                .build()
        )
        .build()

    private fun batchFrame(
        batch: SyncStateStore.PendingBatch,
        phoneId: ByteArray
    ): ScooterFrame = ScooterFrame.newBuilder()
        .setBatch(
            EncryptedBatch.newBuilder()
                .setBatchId(ByteString.copyFrom(batch.batchId))
                .setScooterId(ByteString.copyFrom(scooterId.bytes))
                .setPhoneId(ByteString.copyFrom(phoneId))
                .setFirstSequence(batch.firstSequence)
                .setLastSequence(batch.lastSequence)
                .setCiphertext(ByteString.copyFrom(batch.ciphertext))
                .setEnvelopeVersion(batch.envelopeVersion)
                .setKind(batch.kind)
                .build()
        )
        .build()

    // --- helpers ----------------------------------------------------------

    private fun updateStatus(transform: (SyncStatus) -> SyncStatus) {
        statusRef.updateAndGet(transform)
    }

    private fun describe(error: Throwable): String =
        (error.message ?: error.javaClass.simpleName).take(MAX_ERROR_LENGTH)

    private data class BatchReceipt(
        val batchId: ByteArray,
        val deferred: CompletableDeferred<RelayStored>
    )

    private class RelayRejectedException(message: String) : Exception(message)

    companion object {
        const val PROTOCOL_VERSION: Int = 1

        /**
         * DEV placeholder. No authentication construction exists yet
         * (CONTRACT_SPEC §3.5, pending security review); the development relay
         * only requires a non-empty field. This proves nothing.
         */
        private val DEV_CHALLENGE_RESPONSE = "dev-auth-placeholder".toByteArray()

        private const val AUTH_TIMEOUT_MS = 30_000L
        private const val REGISTRATION_TIMEOUT_MS = 30_000L
        private const val RECEIPT_TIMEOUT_MS = 60_000L
        private const val MAX_ERROR_LENGTH = 200

        /** CONTRACT_SPEC §8: never reconnect faster than this, even at jitter 0. */
        private const val MIN_RETRY_DELAY_MS = 1_000L
    }
}
