package com.olaha.service.companion

import com.google.protobuf.ByteString
import com.olaha.protocol.DevEnvelope
import com.olaha.protocol.FieldValue
import com.olaha.protocol.RecordKind
import com.olaha.protocol.RecordPayload
import com.olaha.protocol.SampleField
import com.olaha.protocol.SampleFieldId
import com.olaha.protocol.ScooterId
import com.olaha.sync.v1.EncryptedBatch
import com.olaha.sync.v1.PhoneRegistrationResult
import com.olaha.sync.v1.PhoneStored
import com.olaha.sync.v1.RelayChallenge
import com.olaha.sync.v1.RelayStored
import com.olaha.sync.v1.ScooterCommand
import com.olaha.sync.v1.ScooterFrame
import com.olaha.sync.v1.ScooterRelayGrpcKt
import io.grpc.Server
import io.grpc.inprocess.InProcessChannelBuilder
import io.grpc.inprocess.InProcessServerBuilder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList

/**
 * End-to-end test of [CompanionSyncClient] + [GrpcRelayTransport] against an
 * in-process gRPC server implementing the real `ScooterRelay` contract.
 */
class CompanionSyncIntegrationTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val scooterId = ScooterId.fromHex("000102030405060708090a0b0c0d0e0f")
    private val phoneIdHex = "ffeeddccbbaa99887766554433221100"
    private val phoneId: ByteArray = CompanionEncoding.fromHex(phoneIdHex)

    private class FakeRelayService(
        private val phoneId: ByteString,
        private val ackThrough: Long?
    ) : ScooterRelayGrpcKt.ScooterRelayCoroutineImplBase() {
        val batches = CopyOnWriteArrayList<EncryptedBatch>()

        override fun connect(requests: Flow<ScooterFrame>): Flow<ScooterCommand> = channelFlow {
            requests.collect { frame ->
                when (frame.frameCase) {
                    ScooterFrame.FrameCase.HELLO -> send(
                        ScooterCommand.newBuilder()
                            .setChallenge(
                                RelayChallenge.newBuilder()
                                    .setChallenge(ByteString.copyFromUtf8("challenge"))
                                    .build()
                            )
                            .build()
                    )

                    ScooterFrame.FrameCase.AUTHENTICATION -> Unit

                    ScooterFrame.FrameCase.REGISTER_PHONE -> send(
                        ScooterCommand.newBuilder()
                            .setPhoneRegistration(
                                PhoneRegistrationResult.newBuilder()
                                    .setPhoneId(phoneId)
                                    .setRegistered(true)
                                    .build()
                            )
                            .build()
                    )

                    ScooterFrame.FrameCase.BATCH -> {
                        batches.add(frame.batch)
                        send(
                            ScooterCommand.newBuilder()
                                .setRelayStored(
                                    RelayStored.newBuilder()
                                        .setBatchId(frame.batch.batchId)
                                        .build()
                                )
                                .build()
                        )
                        if (ackThrough != null) {
                            send(
                                ScooterCommand.newBuilder()
                                    .setPhoneStored(
                                        PhoneStored.newBuilder()
                                            .setPhoneId(phoneId)
                                            .setThroughSequence(ackThrough)
                                            .build()
                                    )
                                    .build()
                            )
                        }
                    }

                    else -> Unit
                }
            }
        }
    }

    private data class Relay(
        val server: Server,
        val channel: io.grpc.ManagedChannel,
        val relay: FakeRelayService
    )

    private fun startRelay(ackThrough: Long?): Relay {
        val relay = FakeRelayService(ByteString.copyFrom(phoneId), ackThrough)
        val name = InProcessServerBuilder.generateName()
        val server = InProcessServerBuilder.forName(name)
            .addService(relay)
            .build()
            .start()
        val channel = InProcessChannelBuilder.forName(name).build()
        // The transport under test owns a channel in production; in tests the
        // caller-provided in-process channel is shut down by the test.
        return Relay(server, channel, relay)
    }

    private fun queue(): RecordQueue = RecordQueue(
        directory = File(folder.root, "queue-${System.nanoTime()}"),
        scooterId = scooterId,
        capBytes = 1_000_000,
        fsyncOnAppend = false,
        maxSegmentBytes = 4096,
        wallClock = { 1_700_000_000_000L },
        monotonicClock = { 7L }
    )

    private fun config() = CompanionConfig(
        enabled = true,
        syncEnabled = true,
        relayHost = "in-process",
        relayPort = 1,
        phoneIdHex = phoneIdHex,
        syncBatchMaxRecords = 10,
        syncBatchMaxBytes = 64 * 1024,
        syncPollIntervalMs = 250L,
        liveTelemetryEnabled = false
    )

    @Test
    fun uploadsThroughRealGrpcStackAndRetainsRecordsUntilVerifiedAck() = runBlocking {
        val queue = queue()
        repeat(3) { index ->
            queue.append(
                RecordKind.SAMPLE,
                RecordPayload.Sample(
                    listOf(
                        SampleField(
                            SampleFieldId.BATTERY_PERCENT,
                            FieldValue.F64(index.toDouble())
                        )
                    )
                ),
                1L,
                1L
            )
        }
        val relayHandle = startRelay(ackThrough = 3L)
        val transport = GrpcRelayTransport(relayHandle.channel)
        val state = SyncStateStore(
            File(folder.root, "sync-state"),
            scooterId.toHex(),
            phoneIdHex
        )
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val client = CompanionSyncClient(
            records = QueueRecordSource(queue),
            state = state,
            transport = transport,
            scooterId = scooterId,
            config = { config() }
        )
        val job = scope.launch { client.runSession(transport.connect()) }
        try {
            withTimeout(10_000) {
                while (relayHandle.relay.batches.isEmpty() || state.uploadedThrough < 3L) delay(10)
            }
            withTimeout(10_000) {
                while (client.status().retainedUnverifiedAcks == 0L) delay(10)
            }
            assertEquals(1, relayHandle.relay.batches.size)
            val batch = relayHandle.relay.batches.first()
            assertArrayEquals(phoneId, batch.phoneId.toByteArray())
            assertArrayEquals(scooterId.bytes, batch.scooterId.toByteArray())
            assertEquals(1L, batch.firstSequence)
            assertEquals(3L, batch.lastSequence)
            assertEquals(3, DevEnvelope.decode(batch.ciphertext.toByteArray()).size)
            // ADR-0004: the forwarded cursor was not verified, so nothing is deleted.
            assertEquals(0L, queue.status().ackThrough)
            assertEquals(3L, queue.status().recordCount)
        } finally {
            job.cancelAndJoin()
            scope.cancel()
            relayHandle.server.shutdownNow()
            relayHandle.channel.shutdownNow()
            queue.close()
        }
    }

    @Test
    fun verifiedAckDeletesUploadedRecords() = runBlocking {
        val queue = queue()
        queue.append(
            RecordKind.SAMPLE,
            RecordPayload.Sample(
                listOf(SampleField(SampleFieldId.BATTERY_PERCENT, FieldValue.F64(10.0)))
            ),
            1L,
            1L
        )
        val relayHandle = startRelay(ackThrough = 1L)
        val transport = GrpcRelayTransport(relayHandle.channel)
        val state = SyncStateStore(File(folder.root, "sync-state"), scooterId.toHex(), phoneIdHex)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val client = CompanionSyncClient(
            records = QueueRecordSource(queue),
            state = state,
            transport = transport,
            scooterId = scooterId,
            config = { config() },
            ackVerifier = AckVerifier { true }
        )
        val job = scope.launch { client.runSession(transport.connect()) }
        try {
            withTimeout(10_000) { while (state.ackedThrough < 1L) delay(10) }
            assertEquals(1L, queue.status().ackThrough)
            assertEquals(0L, queue.status().recordCount)
        } finally {
            job.cancelAndJoin()
            scope.cancel()
            relayHandle.server.shutdownNow()
            relayHandle.channel.shutdownNow()
            queue.close()
        }
    }
}
