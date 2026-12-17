package com.olaha.service.companion

import com.google.protobuf.ByteString
import com.olaha.protocol.FieldValue
import com.olaha.protocol.RecordKind
import com.olaha.protocol.RecordPayload
import com.olaha.protocol.SampleField
import com.olaha.protocol.SampleFieldId
import com.olaha.protocol.ScooterId
import com.olaha.sync.v1.PhoneRegistrationResult
import com.olaha.sync.v1.PhoneStored
import com.olaha.sync.v1.RelayChallenge
import com.olaha.sync.v1.ScooterCommand
import com.olaha.sync.v1.ScooterFrame
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.consumeAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * Delivery policy state machine: a phone connected to the local server pauses
 * relay uploads for it, a disconnect resumes them on the same stream, and acks
 * arriving from both paths stay idempotent (the queue watermark is monotonic
 * and an unverified ack never deletes).
 */
class DeliveryPolicyTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val scooterId = ScooterId.fromHex("000102030405060708090a0b0c0d0e0f")
    private val phoneIdHex = "ffeeddccbbaa99887766554433221100"
    private val phoneId: ByteArray = CompanionEncoding.fromHex(phoneIdHex)

    private fun queue(): RecordQueue = RecordQueue(
        directory = File(folder.root, "queue-${System.nanoTime()}"),
        scooterId = scooterId,
        capBytes = 1_000_000,
        fsyncOnAppend = false,
        maxSegmentBytes = 4096,
        wallClock = { 1_700_000_000_000L },
        monotonicClock = { 7L }
    )

    private fun state() = SyncStateStore(
        File(folder.root, "state-${System.nanoTime()}"),
        scooterId.toHex(),
        phoneIdHex
    )

    private fun config() = CompanionConfig(
        enabled = true,
        syncEnabled = true,
        relayHost = "127.0.0.1",
        relayPort = 50051,
        phoneIdHex = phoneIdHex,
        syncBatchMaxRecords = 10,
        syncBatchMaxBytes = 64 * 1024,
        syncPollIntervalMs = 100L,
        // This test asserts that no relay frame is sent while paused.
        liveTelemetryEnabled = false
    )

    private fun sample(value: Int = 1): RecordPayload = RecordPayload.Sample(
        listOf(SampleField(SampleFieldId.BATTERY_PERCENT, FieldValue.F64(value.toDouble())))
    )

    // --- the policy itself ------------------------------------------------

    @Test
    fun relayUploadsAreAllowedByDefault() {
        val policy = DeliveryPolicy()
        assertTrue(policy.relayUploadAllowed())
        assertFalse(policy.isLocalPhoneConnected)
    }

    @Test
    fun localConnectionPausesRelayUntilEveryConnectionCloses() = runBlocking {
        val policy = DeliveryPolicy()
        val first = policy.openLocalConnection()
        val second = policy.openLocalConnection()
        assertFalse(policy.relayUploadAllowed())

        val resumed = CompletableDeferred<Unit>()
        val waiter = launch(Dispatchers.Default) {
            policy.awaitRelayUploadAllowed()
            resumed.complete(Unit)
        }
        delay(50)
        assertFalse(resumed.isCompleted)

        policy.closeLocalConnection(first)
        // A duplicated close must not resume uploads while `second` is open.
        policy.closeLocalConnection(first)
        delay(50)
        assertFalse("duplicate close resumed relay uploads", resumed.isCompleted)

        policy.closeLocalConnection(second)
        withTimeout(5_000) { resumed.await() }
        waiter.join()
        assertTrue(policy.relayUploadAllowed())
    }

    // --- relay loop integration ------------------------------------------

    private class FakeConnection : RelayConnection {
        val sent = Channel<ScooterFrame>(Channel.UNLIMITED)
        private val commands = Channel<ScooterCommand>(Channel.UNLIMITED)

        override suspend fun send(frame: ScooterFrame) {
            sent.send(frame)
        }

        override fun commands(): Flow<ScooterCommand> = commands.consumeAsFlow()

        fun reply(command: ScooterCommand) {
            check(commands.trySend(command).isSuccess)
        }

        fun endStream() {
            commands.close()
        }

        override fun close() {
            commands.close()
        }

        suspend fun nextFrame(): ScooterFrame = withTimeout(5_000) { sent.receive() }
    }

    private suspend fun FakeConnection.handshake() {
        assertEquals(ScooterFrame.FrameCase.HELLO, nextFrame().frameCase)
        reply(
            ScooterCommand.newBuilder()
                .setChallenge(
                    RelayChallenge.newBuilder()
                        .setChallenge(ByteString.copyFromUtf8("c"))
                        .build()
                )
                .build()
        )
        assertEquals(ScooterFrame.FrameCase.AUTHENTICATION, nextFrame().frameCase)
        assertEquals(ScooterFrame.FrameCase.REGISTER_PHONE, nextFrame().frameCase)
        reply(
            ScooterCommand.newBuilder()
                .setPhoneRegistration(
                    PhoneRegistrationResult.newBuilder()
                        .setPhoneId(ByteString.copyFrom(phoneId))
                        .setRegistered(true)
                        .build()
                )
                .build()
        )
    }

    @Test
    fun relayUploadLoopPausesWhileALocalPhoneIsConnectedAndResumesAfter() = runBlocking {
        val queue = queue()
        queue.use {
            repeat(2) { index -> it.append(RecordKind.SAMPLE, sample(index), 1L, 1L) }
            val policy = DeliveryPolicy()
            val local = policy.openLocalConnection()
            val connection = FakeConnection()
            val client = CompanionSyncClient(
                records = QueueRecordSource(it),
                state = state(),
                transport = object : RelayTransport {
                    override suspend fun connect(): RelayConnection =
                        throw UnsupportedOperationException("tests drive runSession directly")
                },
                scooterId = scooterId,
                config = { config() },
                deliveryPolicy = policy,
                randomBytes = { size -> ByteArray(size) { 7 } }
            )
            val job = launch(Dispatchers.Default) { client.runSession(connection) }
            try {
                connection.handshake()
                withTimeout(5_000) {
                    while (!client.status().pausedForLocalPhone) delay(5)
                }
                // No batch may be sent while the phone is served locally.
                assertTrue(
                    "relay sent a batch while the local phone was connected",
                    connection.sent.tryReceive().isFailure
                )

                policy.closeLocalConnection(local)
                val batch = connection.nextFrame().batch
                assertEquals(1L, batch.firstSequence)
                assertEquals(2L, batch.lastSequence)
                withTimeout(5_000) {
                    while (client.status().pausedForLocalPhone) delay(5)
                }
            } finally {
                connection.endStream()
                job.cancel()
                queue.close()
            }
        }
    }

    // --- concurrent local + relay ack handling ----------------------------

    @Test
    fun concurrentLocalAndRelayAcksAreIdempotent() = runBlocking {
        val queue = queue()
        queue.use {
            repeat(3) { index -> it.append(RecordKind.SAMPLE, sample(index), 1L, 1L) }
            val localState = state().apply { markUploaded(3) }
            val relayState = state().apply { markUploaded(3) }
            val verified = AckVerifier { true }
            val local = SyncAckHandler(localState, QueueRecordSource(it), verified, allowUnverifiedDeletion = { false })
            val relay = SyncAckHandler(relayState, QueueRecordSource(it), verified, allowUnverifiedDeletion = { false })
            val ack = PhoneStored.newBuilder()
                .setPhoneId(ByteString.copyFrom(phoneId))
                .setThroughSequence(3)
                .build()

            coroutineScope {
                launch(Dispatchers.Default) { repeat(5) { local.handle(ack, phoneId) } }
                launch(Dispatchers.Default) { repeat(5) { relay.handle(ack, phoneId) } }
            }

            // Both paths converge on the queue's monotonic watermark.
            assertEquals(3L, it.status().ackThrough)
            assertEquals(0L, it.status().recordCount)
            assertEquals(3L, localState.ackedThrough)
            assertEquals(3L, relayState.ackedThrough)
        }
    }

    @Test
    fun concurrentUnverifiedAcksRetainRecords() = runBlocking {
        val queue = queue()
        queue.use {
            repeat(3) { index -> it.append(RecordKind.SAMPLE, sample(index), 1L, 1L) }
            val localState = state().apply { markUploaded(3) }
            val relayState = state().apply { markUploaded(3) }
            val unverifiable = AckVerifier.Unverifiable
            val local = SyncAckHandler(localState, QueueRecordSource(it), unverifiable, allowUnverifiedDeletion = { false })
            val relay = SyncAckHandler(relayState, QueueRecordSource(it), unverifiable, allowUnverifiedDeletion = { false })
            val ack = PhoneStored.newBuilder()
                .setPhoneId(ByteString.copyFrom(phoneId))
                .setThroughSequence(3)
                .build()

            coroutineScope {
                launch(Dispatchers.Default) { repeat(5) { local.handle(ack, phoneId) } }
                launch(Dispatchers.Default) { repeat(5) { relay.handle(ack, phoneId) } }
            }

            assertEquals(0L, it.status().ackThrough)
            assertEquals(3L, it.status().recordCount)
            assertEquals(0L, localState.ackedThrough)
            assertEquals(0L, relayState.ackedThrough)
        }
    }

    @Test
    fun localUnverifiedAckAdvancesDeliveryButReclaimsNothing() = runBlocking {
        val queue = queue()
        queue.use {
            repeat(3) { index -> it.append(RecordKind.SAMPLE, sample(index), 1L, 1L) }
            val localState = state().apply { markUploaded(1) }
            val local = SyncAckHandler(
                localState, QueueRecordSource(it), AckVerifier.Unverifiable, { false },
                advanceDeliveryOnUnverifiedAck = true
            )
            val ack = PhoneStored.newBuilder()
                .setPhoneId(ByteString.copyFrom(phoneId))
                .setThroughSequence(3)
                .build()

            local.handle(ack, phoneId)

            // Delivery stops resending 2..3 but no record is reclaimed:
            // the reclaim watermark and the queue are untouched.
            assertEquals(3L, localState.uploadedThrough)
            assertEquals(0L, localState.ackedThrough)
            assertEquals(0L, it.status().ackThrough)
            assertEquals(3L, it.status().recordCount)
        }
    }
}
