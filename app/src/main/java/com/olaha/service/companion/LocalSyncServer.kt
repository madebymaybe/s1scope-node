package com.olaha.service.companion

import com.google.protobuf.ByteString
import com.olaha.protocol.ScooterId
import com.olaha.sync.v1.EncryptedBatch
import com.olaha.sync.v1.PhoneDelivery
import com.olaha.sync.v1.PhoneFrame
import com.olaha.sync.v1.PhoneHello
import com.olaha.sync.v1.PhoneRelayGrpcKt
import com.olaha.sync.v1.PhoneStored
import com.olaha.sync.v1.RelayChallenge
import com.olaha.sync.v1.StoredAck
import io.grpc.Metadata
import io.grpc.Server
import io.grpc.ServerCall
import io.grpc.ServerCallHandler
import io.grpc.ServerInterceptor
import io.grpc.ServerInterceptors
import io.grpc.Status
import io.grpc.netty.shaded.io.grpc.netty.NettyServerBuilder
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicReference

/** Observable status of the local LAN sync server (shown by [MainActivity]). */
data class LocalSyncStatus(
    val listening: Boolean = false,
    val port: Int = 0,
    /** Phone streams currently open on the local server. */
    val connectedPhones: Int = 0,
    val batchesServed: Long = 0,
    val recordsServed: Long = 0,
    val verifiedAcks: Long = 0,
    val retainedUnverifiedAcks: Long = 0,
    val deletedOnUnverifiedAcks: Long = 0,
    val lastServedSequence: Long? = null,
    val lastAckSequence: Long? = null,
    val lastAckWallClockMillis: Long? = null,
    val lastError: String? = null
)

/**
 * Requires the Home Assistant API key in the `x-api-key` gRPC metadata.
 *
 * DEV-LEVEL AUTH (v1): this is the same shared secret the HTTP API uses, so a
 * phone that can reach the LAN API can also sync. It is a stopgap until the
 * companion pairing work gives the phone its own per-device credential (the
 * `LocalPairing` service in sync.proto). It deliberately does not replace the
 * end-to-end ack authenticator: an unverified StoredAck still never deletes
 * records by default.
 *
 * Comparison is constant-time over fixed-length SHA-256 digests, so neither the
 * content nor the length of the expected key leaks through timing (same
 * technique as ApiServer).
 */
class ApiKeyInterceptor(private val apiKey: () -> String) : ServerInterceptor {
    override fun <ReqT, RespT> interceptCall(
        call: ServerCall<ReqT, RespT>,
        headers: Metadata,
        next: ServerCallHandler<ReqT, RespT>
    ): ServerCall.Listener<ReqT> {
        val expected = apiKey()
        val supplied = headers.get(API_KEY_METADATA)
        if (expected.isEmpty() || !constantTimeEquals(supplied, expected)) {
            call.close(
                Status.UNAUTHENTICATED.withDescription(
                    "invalid or missing x-api-key metadata"
                ),
                Metadata()
            )
            return object : ServerCall.Listener<ReqT>() {}
        }
        return next.startCall(call, headers)
    }

    companion object {
        /** Same header name as the HTTP API, carried as gRPC metadata. */
        val API_KEY_METADATA: Metadata.Key<String> =
            Metadata.Key.of("x-api-key", Metadata.ASCII_STRING_MARSHALLER)

        fun constantTimeEquals(supplied: String?, expected: String): Boolean {
            val a = MessageDigest.getInstance("SHA-256")
                .digest((supplied ?: "").toByteArray(Charsets.UTF_8))
            val b = MessageDigest.getInstance("SHA-256")
                .digest(expected.toByteArray(Charsets.UTF_8))
            return MessageDigest.isEqual(a, b)
        }
    }
}

/**
 * The phone-facing half of the companion pipeline, served on the scooter's LAN.
 *
 * It implements the same `PhoneRelay.Connect` stream the relay exposes, so the
 * phone's relay client only needs a different address:
 *
 * 1. `PhoneHello` -> `RelayChallenge`
 * 2. `RelayAuthentication` (placeholder: no construction exists yet, the same
 *    TODO(security) as the relay path; the API key metadata is the v1 auth)
 * 3. queued `EncryptedBatch` deliveries addressed to the configured phone id
 * 4. `StoredAck` -> the same ack policy as the relay path: the reclaim
 *    watermark moves only for a verified ack; unverified acks are retained
 *    unless the documented dev flag is set.
 *
 * Plaintext for LAN development (TLS is a TODO). The server never touches the
 * Home Assistant HTTP API or its state: it shares only the API key as a
 * credential and the durable [RecordQueue] as the record source.
 */
class LocalPhoneRelayService(
    private val records: RecordSource,
    private val state: SyncStateStore,
    private val scooterId: ScooterId,
    private val config: () -> CompanionConfig,
    private val deliveryPolicy: DeliveryPolicy,
    private val ackVerifier: AckVerifier = AckVerifier.Unverifiable,
    /** Overrides `syncPollIntervalMs`; tests use a short value. */
    private val pollIntervalMs: Long? = null,
    private val authTimeoutMs: Long = AUTH_TIMEOUT_MS,
    private val ackTimeoutMs: Long = ACK_TIMEOUT_MS,
    private val retryDelayMs: Long = RETRY_DELAY_MS,
    private val wallClock: () -> Long = System::currentTimeMillis,
    private val randomBytes: (Int) -> ByteArray = { size ->
        ByteArray(size).also { java.security.SecureRandom().nextBytes(it) }
    },
    /** Seals batches for the phone; default keeps the legacy dev envelope for tests. */
    private val batchEncoder: BatchEncoder = DevBatchEncoder,
) : PhoneRelayGrpcKt.PhoneRelayCoroutineImplBase() {

    private val planner = SyncBatchPlanner(records, state, randomBytes, encoder = batchEncoder)
    private val ackHandler = SyncAckHandler(state, records, ackVerifier, {
        config().syncDeleteOnUnverifiedAck
    }, advanceDeliveryOnUnverifiedAck = true)
    private val statusRef = AtomicReference(LocalSyncStatus())

    /** One delivery loop at a time: a second stream waits instead of racing the
     * shared planner/state (the fleet is single-phone, but reconnects overlap). */
    private val deliveryMutex = Mutex()

    fun status(): LocalSyncStatus = statusRef.get()

    override fun connect(requests: Flow<PhoneFrame>): Flow<PhoneDelivery> = channelFlow {
        val cfg = config()
        val phoneId = cfg.phoneIdBytes()
        if (phoneId == null) {
            recordError("phone_id is not configured")
            throw Status.FAILED_PRECONDITION
                .withDescription("phone_id is not configured")
                .asException()
        }
        val connection = deliveryPolicy.openLocalConnection()
        updateStatus { it.copy(connectedPhones = it.connectedPhones + 1) }
        val acks = Channel<StoredAck>(Channel.UNLIMITED)
        val authenticated = CompletableDeferred<Unit>()
        try {
            launch { collectRequests(requests, acks, authenticated) }
            withTimeout(authTimeoutMs) { authenticated.await() }
            deliveryMutex.withLock { deliverQueuedBatches(acks, phoneId, cfg) }
        } finally {
            deliveryPolicy.closeLocalConnection(connection)
            updateStatus { it.copy(connectedPhones = maxOf(0, it.connectedPhones - 1)) }
        }
    }

    /**
     * Reads the phone's frames. Hello is answered with a challenge, the
     * authentication frame completes the handshake placeholder, and acks are
     * handed to the delivery loop. Closing the request stream closes [acks],
     * which ends the delivery loop.
     */
    private suspend fun kotlinx.coroutines.channels.ProducerScope<PhoneDelivery>.collectRequests(
        requests: Flow<PhoneFrame>,
        acks: Channel<StoredAck>,
        authenticated: CompletableDeferred<Unit>
    ) {
        try {
            requests.collect { frame ->
                when (frame.frameCase) {
                    PhoneFrame.FrameCase.HELLO -> onHello(frame.hello)
                    // Placeholder, mirroring the relay's TODO(security): no
                    // challenge-response construction exists yet. The v1 auth
                    // is the API key metadata checked before this stream.
                    PhoneFrame.FrameCase.AUTHENTICATION -> authenticated.complete(Unit)
                    PhoneFrame.FrameCase.STORED_ACK -> acks.send(frame.storedAck)
                    PhoneFrame.FrameCase.FRAME_NOT_SET -> Unit
                }
            }
        } finally {
            acks.close()
        }
    }

    private suspend fun kotlinx.coroutines.channels.ProducerScope<PhoneDelivery>.onHello(
        hello: PhoneHello
    ) {
        val cfg = config()
        if (hello.protocolVersion != 0 && hello.protocolVersion != PROTOCOL_VERSION) {
            recordError("unsupported protocol version ${hello.protocolVersion}")
            throw Status.FAILED_PRECONDITION
                .withDescription("unsupported protocol version ${hello.protocolVersion}")
                .asException()
        }
        val configured = cfg.phoneIdBytes()
        val claimed = hello.phoneId.toByteArray()
        if (configured != null && claimed.isNotEmpty() && !claimed.contentEquals(configured)) {
            // A freshly paired phone has a new id and may connect before its
            // provisioning push reaches the scooter/restarts this server.
            // Return a retryable status so the phone retries until the new id
            // is applied; invalid API keys still fail as UNAUTHENTICATED.
            recordError("phone id mismatch")
            throw Status.UNAVAILABLE
                .withDescription("this scooter serves a different phone; retry after provisioning")
                .asException()
        }
        send(challengeDelivery())
    }

    /**
     * Sends queued batches to the authenticated phone until the stream ends.
     * A batch stays pending (byte-identical on retry) until the phone acks it,
     * so a dropped connection never loses the in-flight range.
     */
    private suspend fun kotlinx.coroutines.channels.ProducerScope<PhoneDelivery>.deliverQueuedBatches(
        acks: ReceiveChannel<StoredAck>,
        phoneId: ByteArray,
        cfg: CompanionConfig
    ) {
        val poll = pollIntervalMs ?: cfg.syncPollIntervalMs
        while (isActive) {
            val batch = planner.next(cfg.syncBatchMaxRecords, cfg.syncBatchMaxBytes)
            if (batch == null) {
                delay(poll)
                continue
            }
            if (batch.lastSequence <= state.ackedThrough) {
                state.clearPending()
                continue
            }
            send(batchDelivery(batch, phoneId))
            updateStatus {
                it.copy(
                    batchesServed = it.batchesServed + 1,
                    recordsServed = it.recordsServed + batch.recordCount,
                    lastServedSequence = batch.lastSequence
                )
            }
            val wait = withTimeoutOrNull(ackTimeoutMs) { awaitAck(acks, batch.lastSequence, phoneId) }
            when (wait) {
                true -> Unit
                // The phone closed the stream without storing the batch.
                false -> return
                // Slow phone: keep the pending batch and retry it.
                null -> delay(retryDelayMs)
            }
        }
    }

    /**
     * Waits for an ack covering [batchLast], applying every ack that arrives on
     * the way (an older cursor is still a real ack and follows the same policy).
     *
     * @return true when the batch was covered, false when the stream closed.
     */
    private suspend fun awaitAck(
        acks: ReceiveChannel<StoredAck>,
        batchLast: Long,
        phoneId: ByteArray
    ): Boolean {
        while (true) {
            val ack = acks.receiveCatching().getOrNull() ?: return false
            val ackScooter = ack.scooterId.toByteArray()
            if (ackScooter.isNotEmpty() && !ackScooter.contentEquals(scooterId.bytes)) {
                recordError("stored_ack for a different scooter")
                continue
            }
            // The relay path marks uploaded on RelayStored, before the phone
            // ack. Here the phone's own StoredAck is the delivery receipt, so
            // it must be durable before an unverified ack can be bounded by it.
            if (ack.throughSequence >= batchLast) state.markUploaded(batchLast)
            val stored = PhoneStored.newBuilder()
                .setPhoneId(ByteString.copyFrom(phoneId))
                .setThroughSequence(ack.throughSequence)
                .setAckAuthenticator(ack.ackAuthenticator)
                .build()
            val outcome = ackHandler.handle(stored, phoneId)
            updateStatus {
                it.copy(
                    verifiedAcks = it.verifiedAcks + if (outcome.verified) 1 else 0,
                    retainedUnverifiedAcks =
                        it.retainedUnverifiedAcks + if (outcome.retained) 1 else 0,
                    deletedOnUnverifiedAcks =
                        it.deletedOnUnverifiedAcks + if (outcome.deleted) 1 else 0,
                    lastAckSequence = ack.throughSequence,
                    lastAckWallClockMillis = wallClock()
                )
            }
            if (ack.throughSequence >= batchLast) return true
        }
    }

    private fun challengeDelivery(): PhoneDelivery =
        PhoneDelivery.newBuilder()
            .setChallenge(
                RelayChallenge.newBuilder()
                    .setRelayId(ByteString.copyFrom(scooterId.bytes))
                    .setChallenge(ByteString.copyFrom(randomBytes(CHALLENGE_BYTES)))
                    .build()
            )
            .build()

    private fun batchDelivery(
        batch: SyncStateStore.PendingBatch,
        phoneId: ByteArray
    ): PhoneDelivery = PhoneDelivery.newBuilder()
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

    private fun updateStatus(transform: (LocalSyncStatus) -> LocalSyncStatus) {
        statusRef.updateAndGet(transform)
    }

    private fun recordError(message: String) {
        updateStatus { it.copy(lastError = message.take(MAX_ERROR_LENGTH)) }
    }

    companion object {
        const val PROTOCOL_VERSION: Int = 1
        private const val CHALLENGE_BYTES = 32
        private const val AUTH_TIMEOUT_MS = 30_000L
        private const val ACK_TIMEOUT_MS = 60_000L
        private const val RETRY_DELAY_MS = 1_000L
        private const val MAX_ERROR_LENGTH = 200
    }
}

/**
 * Lifecycle wrapper for the LAN gRPC server, run as a supervised child of the
 * telemetry service. Disabled unless `localSyncEnabled` and a phone id are
 * configured; a failure to bind is reported in [status] and never disrupts Home
 * Assistant telemetry or the companion sampler.
 *
 * Plaintext on purpose (LAN development); TLS is a TODO, tracked with the
 * pairing work. The server binds the LAN interface, so the API key is the only
 * thing standing between the network and the queue: treat it as a secret.
 */
class LocalSyncServer(
    private val service: LocalPhoneRelayService,
    private val apiKey: () -> String,
    private val port: () -> Int
) {
    private val lock = Any()

    @Volatile
    private var server: Server? = null

    @Volatile
    private var lastError: String? = null

    /** @return true when this call started the server. */
    fun start(): Boolean = synchronized(lock) {
        if (server?.isShutdown == false) return false
        return try {
            server = NettyServerBuilder.forPort(port())
                .addService(
                    ServerInterceptors.intercept(service, ApiKeyInterceptor(apiKey))
                )
                .build()
                .start()
            lastError = null
            true
        } catch (error: Exception) {
            lastError = (error.message ?: error.javaClass.simpleName).take(MAX_ERROR_LENGTH)
            server = null
            false
        }
    }

    fun stop() {
        synchronized(lock) {
            runCatching { server?.shutdownNow() }
            server = null
        }
    }

    fun isListening(): Boolean = server?.isShutdown == false

    fun status(): LocalSyncStatus {
        val serviceStatus = service.status()
        return serviceStatus.copy(
            listening = isListening(),
            port = port(),
            lastError = serviceStatus.lastError ?: lastError
        )
    }

    companion object {
        private const val MAX_ERROR_LENGTH = 200
    }
}
