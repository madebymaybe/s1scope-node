package com.olaha.service.companion

import com.google.protobuf.ByteString
import com.olaha.protocol.DevEnvelope
import com.olaha.protocol.FieldValue
import com.olaha.protocol.RecordKind
import com.olaha.protocol.RecordPayload
import com.olaha.protocol.SampleField
import com.olaha.protocol.SampleFieldId
import com.olaha.protocol.ScooterId
import com.olaha.sync.v1.PhoneDelivery
import com.olaha.sync.v1.PhoneFrame
import com.olaha.sync.v1.PhoneHello
import com.olaha.sync.v1.PhoneRelayGrpcKt
import com.olaha.sync.v1.RelayAuthentication
import com.olaha.sync.v1.StoredAck
import io.grpc.ClientInterceptors
import io.grpc.ManagedChannel
import io.grpc.Metadata
import io.grpc.Server
import io.grpc.ServerInterceptors
import io.grpc.Status
import io.grpc.StatusException
import io.grpc.inprocess.InProcessChannelBuilder
import io.grpc.inprocess.InProcessServerBuilder
import io.grpc.stub.MetadataUtils
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.consumeAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * In-process gRPC tests for the local phone-facing server: auth rejection,
 * hello/challenge, delivery of queued records, and the ack policy (retain unless
 * verified, dev flag for unverified deletion).
 */
class LocalSyncServerTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val scooterId = ScooterId.fromHex("000102030405060708090a0b0c0d0e0f")
    private val phoneIdHex = "ffeeddccbbaa99887766554433221100"
    private val phoneId: ByteArray = CompanionEncoding.fromHex(phoneIdHex)
    private val apiKey = "test-api-key"

    private fun queue(): RecordQueue = RecordQueue(
        directory = File(folder.root, "queue-${System.nanoTime()}"),
        scooterId = scooterId,
        capBytes = 1_000_000,
        fsyncOnAppend = false,
        maxSegmentBytes = 4096,
        wallClock = { 1_700_000_000_000L },
        monotonicClock = { 7L }
    )

    private fun config(deleteUnverified: Boolean = false) = CompanionConfig(
        enabled = true,
        phoneIdHex = phoneIdHex,
        syncBatchMaxRecords = 10,
        syncBatchMaxBytes = 64 * 1024,
        syncPollIntervalMs = 10L,
        syncDeleteOnUnverifiedAck = deleteUnverified
    )

    private fun sample(value: Int = 1): RecordPayload = RecordPayload.Sample(
        listOf(SampleField(SampleFieldId.BATTERY_PERCENT, FieldValue.F64(value.toDouble())))
    )

    private class Handle(
        val server: Server,
        val channel: ManagedChannel,
        val service: LocalPhoneRelayService,
        val queue: RecordQueue,
        val state: SyncStateStore,
        val policy: DeliveryPolicy,
        val scope: CoroutineScope
    ) : AutoCloseable {
        override fun close() {
            server.shutdownNow()
            channel.shutdownNow()
            queue.close()
            scope.cancel()
        }
    }

    private fun start(
        verifier: AckVerifier = AckVerifier.Unverifiable,
        deleteUnverified: Boolean = false
    ): Handle {
        val queue = queue()
        val state = SyncStateStore(
            File(folder.root, "local-state-${System.nanoTime()}"),
            scooterId.toHex(),
            phoneIdHex
        )
        val policy = DeliveryPolicy()
        val cfg = config(deleteUnverified)
        val service = LocalPhoneRelayService(
            records = QueueRecordSource(queue),
            state = state,
            scooterId = scooterId,
            config = { cfg },
            deliveryPolicy = policy,
            ackVerifier = verifier,
            pollIntervalMs = 10L,
            authTimeoutMs = 5_000,
            ackTimeoutMs = 5_000,
            retryDelayMs = 10L
        )
        val name = InProcessServerBuilder.generateName()
        val server = InProcessServerBuilder.forName(name)
            .addService(ServerInterceptors.intercept(service, ApiKeyInterceptor { apiKey }))
            .build()
            .start()
        val channel = InProcessChannelBuilder.forName(name).build()
        return Handle(
            server,
            channel,
            service,
            queue,
            state,
            policy,
            CoroutineScope(kotlinx.coroutines.SupervisorJob() + Dispatchers.Default)
        )
    }

    /** Phone-side helper: sends frames on the stream and collects deliveries. */
    private class Phone(
        rawChannel: ManagedChannel,
        scope: CoroutineScope,
        apiKey: String?
    ) : AutoCloseable {
        private val outgoing = Channel<PhoneFrame>(Channel.UNLIMITED)
        private val deliveries = Channel<PhoneDelivery>(Channel.UNLIMITED)
        private val streamError = java.util.concurrent.atomic.AtomicReference<Throwable?>(null)
        private val job: Job

        init {
            val metadata = Metadata()
            if (apiKey != null) {
                metadata.put(ApiKeyInterceptor.API_KEY_METADATA, apiKey)
            }
            val channel = ClientInterceptors.intercept(
                rawChannel,
                MetadataUtils.newAttachHeadersInterceptor(metadata)
            )
            val flow = PhoneRelayGrpcKt.PhoneRelayCoroutineStub(channel)
                .connect(outgoing.consumeAsFlow())
            job = scope.launch {
                try {
                    flow.collect { deliveries.send(it) }
                } catch (cancelled: kotlinx.coroutines.CancellationException) {
                    throw cancelled
                } catch (error: Throwable) {
                    streamError.set(error)
                } finally {
                    deliveries.close()
                }
            }
        }

        fun send(frame: PhoneFrame) {
            check(outgoing.trySend(frame).isSuccess)
        }

        fun hello(id: ByteArray) {
            send(
                PhoneFrame.newBuilder()
                    .setHello(
                        PhoneHello.newBuilder()
                            .setProtocolVersion(LocalPhoneRelayService.PROTOCOL_VERSION)
                            .setPhoneId(ByteString.copyFrom(id))
                            .build()
                    )
                    .build()
            )
        }

        fun authenticate() {
            send(
                PhoneFrame.newBuilder()
                    .setAuthentication(
                        RelayAuthentication.newBuilder()
                            .setChallengeResponseNonce(ByteString.copyFromUtf8("dev"))
                            .build()
                    )
                    .build()
            )
        }

        fun ack(
            through: Long,
            scooterId: ScooterId,
            authenticator: ByteArray = ByteArray(0)
        ) {
            send(
                PhoneFrame.newBuilder()
                    .setStoredAck(
                        StoredAck.newBuilder()
                            .setScooterId(ByteString.copyFrom(scooterId.bytes))
                            .setThroughSequence(through)
                            .setAckAuthenticator(ByteString.copyFrom(authenticator))
                            .build()
                    )
                    .build()
            )
        }

        suspend fun nextDelivery(): PhoneDelivery = withTimeout(5_000) {
            val result = deliveries.receiveCatching()
            result.getOrNull()
                ?: throw (streamError.get()
                    ?: result.exceptionOrNull()
                    ?: IllegalStateException("delivery stream closed"))
        }

        override fun close() {
            outgoing.close()
            job.cancel()
            deliveries.cancel()
        }
    }

    private suspend fun awaitCondition(timeoutMs: Long = 5_000, condition: () -> Boolean) {
        withTimeout(timeoutMs) {
            while (!condition()) delay(5)
        }
    }

    // --- auth -------------------------------------------------------------

    @Test
    fun missingApiKeyIsRejected() = runBlocking {
        start().use { handle ->
            Phone(handle.channel, handle.scope, apiKey = null).use { phone ->
                phone.hello(phoneId)
                val failure = runCatching { phone.nextDelivery() }.exceptionOrNull()
                assertTrue("expected a gRPC failure, got $failure", failure is StatusException)
                assertEquals(
                    Status.Code.UNAUTHENTICATED,
                    (failure as StatusException).status.code
                )
            }
        }
    }

    @Test
    fun wrongApiKeyIsRejected() = runBlocking {
        start().use { handle ->
            Phone(handle.channel, handle.scope, apiKey = "wrong").use { phone ->
                phone.hello(phoneId)
                val failure = runCatching { phone.nextDelivery() }.exceptionOrNull()
                assertTrue("expected a gRPC failure, got $failure", failure is StatusException)
                assertEquals(
                    Status.Code.UNAUTHENTICATED,
                    (failure as StatusException).status.code
                )
            }
        }
    }

    @Test
    fun apiKeyComparisonIsExact() {
        assertTrue(ApiKeyInterceptor.constantTimeEquals("secret", "secret"))
        assertFalse(ApiKeyInterceptor.constantTimeEquals("secret", "secreT"))
        assertFalse(ApiKeyInterceptor.constantTimeEquals(null, "secret"))
        assertFalse(ApiKeyInterceptor.constantTimeEquals("", "secret"))
    }

    // --- hello / delivery -------------------------------------------------

    @Test
    fun helloIsAnsweredWithChallenge() = runBlocking {
        start().use { handle ->
            Phone(handle.channel, handle.scope, apiKey).use { phone ->
                phone.hello(phoneId)
                val challenge = phone.nextDelivery().challenge
                assertArrayEquals(scooterId.bytes, challenge.relayId.toByteArray())
                assertTrue(challenge.challenge.size() > 0)
            }
        }
    }

    @Test
    fun helloForAnotherPhoneIsRejected() = runBlocking {
        start().use { handle ->
            Phone(handle.channel, handle.scope, apiKey).use { phone ->
                phone.hello(CompanionEncoding.fromHex("00112233445566778899aabbccddeeff"))
                val failure = runCatching { phone.nextDelivery() }.exceptionOrNull()
                assertTrue("expected a gRPC failure, got $failure", failure is StatusException)
                assertEquals(
                    Status.Code.PERMISSION_DENIED,
                    (failure as StatusException).status.code
                )
            }
        }
    }

    @Test
    fun queuedRecordsAreDeliveredToTheConfiguredPhone() = runBlocking {
        start().use { handle ->
            repeat(3) { index -> handle.queue.append(RecordKind.SAMPLE, sample(index), 1L, 1L) }
            Phone(handle.channel, handle.scope, apiKey).use { phone ->
                phone.hello(phoneId)
                assertEquals(PhoneDelivery.DeliveryCase.CHALLENGE, phone.nextDelivery().deliveryCase)
                phone.authenticate()
                val batch = phone.nextDelivery().batch
                assertArrayEquals(phoneId, batch.phoneId.toByteArray())
                assertArrayEquals(scooterId.bytes, batch.scooterId.toByteArray())
                assertEquals(1L, batch.firstSequence)
                assertEquals(3L, batch.lastSequence)
                assertEquals(3, DevEnvelope.decode(batch.ciphertext.toByteArray()).size)
                awaitCondition { handle.service.status().recordsServed == 3L }
                assertEquals(1L, handle.service.status().batchesServed)
                assertEquals(3L, handle.service.status().lastServedSequence)
            }
        }
    }

    @Test
    fun localConnectionIsVisibleWhileTheStreamIsOpen() = runBlocking {
        start().use { handle ->
            Phone(handle.channel, handle.scope, apiKey).use { phone ->
                phone.hello(phoneId)
                phone.nextDelivery()
                awaitCondition { handle.policy.isLocalPhoneConnected }
                assertEquals(1, handle.service.status().connectedPhones)
                phone.close()
                awaitCondition { !handle.policy.isLocalPhoneConnected }
                awaitCondition { handle.service.status().connectedPhones == 0 }
            }
        }
    }

    // --- ack policy -------------------------------------------------------

    @Test
    fun unverifiedAckIsRetainedByDefault() = runBlocking {
        start().use { handle ->
            handle.queue.append(RecordKind.SAMPLE, sample(), 1L, 1L)
            Phone(handle.channel, handle.scope, apiKey).use { phone ->
                phone.hello(phoneId)
                phone.nextDelivery()
                phone.authenticate()
                val batch = phone.nextDelivery().batch
                phone.ack(batch.lastSequence, scooterId)
                awaitCondition { handle.service.status().retainedUnverifiedAcks == 1L }

                // ADR-0004: an ack that is not end-to-end authenticated never
                // advances the reclaim watermark or deletes records.
                assertEquals(0L, handle.state.ackedThrough)
                assertEquals(0L, handle.queue.status().ackThrough)
                assertEquals(1L, handle.queue.status().recordCount)
                assertEquals(1L, handle.service.status().lastAckSequence)
                assertNotNull(handle.service.status().lastAckWallClockMillis)
            }
        }
    }

    @Test
    fun verifiedAckDeletesDeliveredRecords() = runBlocking {
        start(verifier = AckVerifier { true }).use { handle ->
            handle.queue.append(RecordKind.SAMPLE, sample(), 1L, 1L)
            Phone(handle.channel, handle.scope, apiKey).use { phone ->
                phone.hello(phoneId)
                phone.nextDelivery()
                phone.authenticate()
                val batch = phone.nextDelivery().batch
                phone.ack(batch.lastSequence, scooterId)
                awaitCondition { handle.queue.status().ackThrough == 1L }

                assertEquals(1L, handle.service.status().verifiedAcks)
                assertEquals(1L, handle.state.ackedThrough)
                assertEquals(0L, handle.queue.status().recordCount)
            }
        }
    }

    @Test
    fun unverifiedAckDeletesOnlyBehindTheDevFlag() = runBlocking {
        start(verifier = AckVerifier { false }, deleteUnverified = true).use { handle ->
            handle.queue.append(RecordKind.SAMPLE, sample(), 1L, 1L)
            Phone(handle.channel, handle.scope, apiKey).use { phone ->
                phone.hello(phoneId)
                phone.nextDelivery()
                phone.authenticate()
                val batch = phone.nextDelivery().batch
                // A lying ack cannot delete past what the phone was served.
                phone.ack(999L, scooterId)
                awaitCondition { handle.service.status().deletedOnUnverifiedAcks == 1L }

                assertEquals(1L, handle.queue.status().ackThrough)
                assertEquals(0L, handle.queue.status().recordCount)
            }
        }
    }

    @Test
    fun ackForAnotherScooterIsIgnored() = runBlocking {
        start().use { handle ->
            handle.queue.append(RecordKind.SAMPLE, sample(), 1L, 1L)
            Phone(handle.channel, handle.scope, apiKey).use { phone ->
                phone.hello(phoneId)
                phone.nextDelivery()
                phone.authenticate()
                phone.nextDelivery()
                phone.ack(
                    1L,
                    ScooterId.fromHex("ffffffffffffffffffffffffffffffff")
                )
                awaitCondition { handle.service.status().lastError != null }
                assertEquals(0L, handle.service.status().retainedUnverifiedAcks)
                assertEquals(1L, handle.queue.status().recordCount)
            }
        }
    }
}
