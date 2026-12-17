package com.olaha.service.companion

import com.google.protobuf.ByteString
import com.olaha.protocol.DevEnvelope
import com.olaha.protocol.FieldValue
import com.olaha.protocol.GapReason
import com.olaha.protocol.RecordKind
import com.olaha.protocol.RecordPayload
import com.olaha.protocol.RelayAuth
import com.olaha.protocol.SampleField
import com.olaha.protocol.SampleFieldId
import com.olaha.protocol.ScooterId
import com.olaha.service.LocationFix
import com.olaha.service.StateStore
import com.olaha.sync.v1.BatchKind
import com.olaha.sync.v1.EncryptedBatch
import com.olaha.sync.v1.LiveTelemetryFrame
import com.olaha.sync.v1.PhoneStored
import com.olaha.sync.v1.RelayChallenge
import com.olaha.sync.v1.RelayStored
import com.olaha.sync.v1.ScooterCommand
import com.olaha.sync.v1.ScooterFrame
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.consumeAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class CompanionSyncClientTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val scooterId = ScooterId.fromHex("000102030405060708090a0b0c0d0e0f")
    private val phoneIdHex = "ffeeddccbbaa99887766554433221100"
    private val phoneId: ByteArray = CompanionEncoding.fromHex(phoneIdHex)
    private val batchIdCounter = java.util.concurrent.atomic.AtomicLong(1)

    // --- fixtures ---------------------------------------------------------

    private fun queue(): RecordQueue = RecordQueue(
        directory = File(folder.root, "queue-${System.nanoTime()}"),
        scooterId = scooterId,
        capBytes = 1_000_000,
        fsyncOnAppend = false,
        maxSegmentBytes = 4096,
        wallClock = { 1_700_000_000_000L },
        monotonicClock = { 7L }
    )

    private fun state(directory: File = File(folder.root, "state-${System.nanoTime()}")) =
        SyncStateStore(directory, scooterId.toHex(), phoneIdHex)

    private fun sample(value: Int = 1): RecordPayload = RecordPayload.Sample(
        listOf(SampleField(SampleFieldId.BATTERY_PERCENT, FieldValue.F64(value.toDouble())))
    )

    private fun config(
        syncEnabled: Boolean = true,
        deleteOnUnverifiedAck: Boolean = false,
        maxRecords: Int = 64,
        maxBytes: Long = 256 * 1024,
        // Batch tests assert exact frame sequences; live tests opt in.
        liveEnabled: Boolean = false,
        liveIntervalMs: Long = 500L
    ) = CompanionConfig(
        enabled = true,
        syncEnabled = syncEnabled,
        relayHost = "127.0.0.1",
        relayPort = 50051,
        phoneIdHex = phoneIdHex,
        syncBatchMaxRecords = maxRecords,
        syncBatchMaxBytes = maxBytes,
        syncPollIntervalMs = 250L,
        liveTelemetryEnabled = liveEnabled,
        liveIntervalMs = liveIntervalMs,
        syncDeleteOnUnverifiedAck = deleteOnUnverifiedAck
    )

    private fun client(
        queue: RecordQueue,
        state: SyncStateStore,
        config: CompanionConfig,
        ackVerifier: AckVerifier = AckVerifier.Unverifiable,
        random: () -> ByteArray = {
            val value = batchIdCounter.getAndIncrement()
            ByteArray(16) { index -> ((value * 31) + index).toByte() }
        },
        liveStateJson: () -> String = { "{}" },
        wallClock: () -> Long = System::currentTimeMillis,
        identity: RelayAuth.KeyPair? = null,
    ) = CompanionSyncClient(
        records = QueueRecordSource(queue),
        state = state,
        transport = object : RelayTransport {
            override suspend fun connect(): RelayConnection =
                throw UnsupportedOperationException("tests drive runSession directly")
        },
        scooterId = scooterId,
        config = { config },
        ackVerifier = ackVerifier,
        randomBytes = { size -> random().copyOf(size) },
        liveStateJson = liveStateJson,
        wallClock = wallClock,
        identity = identity,
    )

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

        /** Next batch frame, skipping any interleaved live frames. */
        suspend fun nextBatchFrame(): EncryptedBatch {
            while (true) {
                val frame = nextFrame()
                if (frame.frameCase == ScooterFrame.FrameCase.BATCH) return frame.batch
            }
        }

        /** Next live frame, skipping any interleaved batch frames. */
        suspend fun nextLiveFrame(): LiveTelemetryFrame {
            while (true) {
                val frame = nextFrame()
                if (frame.frameCase == ScooterFrame.FrameCase.LIVE_TELEMETRY) {
                    return frame.liveTelemetry
                }
            }
        }
    }

    private suspend fun FakeConnection.handshake() {
        assertEquals(ScooterFrame.FrameCase.HELLO, nextFrame().frameCase)
        reply(
            ScooterCommand.newBuilder()
                .setChallenge(
                    RelayChallenge.newBuilder().setChallenge(ByteString.copyFromUtf8("c")).build()
                )
                .build()
        )
        assertEquals(ScooterFrame.FrameCase.AUTHENTICATION, nextFrame().frameCase)
        assertEquals(ScooterFrame.FrameCase.REGISTER_PHONE, nextFrame().frameCase)
        reply(
            ScooterCommand.newBuilder()
                .setPhoneRegistration(
                    com.olaha.sync.v1.PhoneRegistrationResult.newBuilder()
                        .setPhoneId(ByteString.copyFrom(phoneId))
                        .setRegistered(true)
                        .build()
                )
                .build()
        )
    }

    private fun relayStored(batchId: ByteString): ScooterCommand =
        ScooterCommand.newBuilder()
            .setRelayStored(RelayStored.newBuilder().setBatchId(batchId).build())
            .build()

    private fun phoneStored(through: Long): ScooterCommand = ScooterCommand.newBuilder()
        .setPhoneStored(
            PhoneStored.newBuilder()
                .setPhoneId(ByteString.copyFrom(phoneId))
                .setThroughSequence(through)
                .build()
        )
        .build()

    private suspend fun awaitCondition(timeoutMs: Long = 5_000, condition: () -> Boolean) {
        withTimeout(timeoutMs) {
            while (!condition()) delay(5)
        }
    }

    // --- tests ------------------------------------------------------------

    @Test
    fun startIsDisabledByDefault() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val client = client(queue().also { it.close() }, state(), CompanionConfig())
            assertFalse(client.start(scope))
            assertEquals(SyncPhase.DISABLED, client.status().phase)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun provisionedHandshakeSendsIdentityProofAndPhoneKey() = runBlocking {
        val relayKeys = RelayAuth.generateKeyPair()
        val scooterKeys = RelayAuth.generateKeyPair()
        val phoneKeys = RelayAuth.generateKeyPair()
        val cfg = config().copy(
            relayPublicKeyHex = CompanionEncoding.toHex(relayKeys.publicKey),
            phoneIdentityPublicKeyHex = CompanionEncoding.toHex(phoneKeys.publicKey),
        )
        queue().use { queue ->
            val connection = FakeConnection()
            val client = client(queue, state(), cfg, identity = scooterKeys)
            val job = launch { client.runSession(connection) }
            try {
                val hello = connection.nextFrame().hello
                assertArrayEquals(scooterKeys.publicKey, hello.identityPublicKey.toByteArray())
                connection.reply(
                    ScooterCommand.newBuilder().setChallenge(
                        RelayChallenge.newBuilder()
                            .setRelayId(ByteString.copyFromUtf8("relay-test"))
                            .setChallenge(ByteString.copyFrom(ByteArray(32) { 4 }))
                            .build(),
                    ).build(),
                )
                val authentication = connection.nextFrame().authentication
                assertEquals(12, authentication.challengeResponseNonce.size())
                assertEquals(16, authentication.confirmationTag.size())
                val registration = connection.nextFrame().registerPhone
                assertArrayEquals(phoneKeys.publicKey, registration.phoneIdentityPublicKey.toByteArray())
            } finally {
                connection.endStream()
                job.cancelAndJoin()
            }
        }
    }

    @Test
    fun relayStoredMarksUploadedButNeverDeletes() = runBlocking {
        val queue = queue()
        queue.use {
            repeat(3) { index -> it.append(RecordKind.SAMPLE, sample(index), 1L, 1L) }
            val state = state()
            val connection = FakeConnection()
            val client = client(it, state, config())
            val job = launch(Dispatchers.Default) { client.runSession(connection) }
            try {
                connection.handshake()
                val batch = connection.nextBatchFrame()
                assertEquals(1L, batch.firstSequence)
                assertEquals(3L, batch.lastSequence)
                assertEquals(BatchKind.BATCH_KIND_TELEMETRY, batch.kind)
                assertEquals(DevEnvelope.VERSION, batch.envelopeVersion)
                assertEquals(3, DevEnvelope.decode(batch.ciphertext.toByteArray()).size)

                connection.reply(relayStored(batch.batchId))
                awaitCondition { state.uploadedThrough == 3L }
                awaitCondition { client.status().lastUploadWallClockMillis != null }
                assertEquals(3L, client.status().uploadedThrough)

                // Relay receipt stops retransmission only.
                assertEquals(0L, it.status().ackThrough)
                assertEquals(3L, it.status().recordCount)
                assertEquals(0L, state.ackedThrough)
                assertEquals(1L, client.status().batchesUploaded)
            } finally {
                connection.endStream()
                job.cancelAndJoin()
            }
        }
    }

    @Test
    fun unverifiedPhoneStoredIsRetainedByDefault() = runBlocking {
        val queue = queue()
        queue.use {
            it.append(RecordKind.SAMPLE, sample(), 1L, 1L)
            val state = state()
            val connection = FakeConnection()
            val client = client(it, state, config())
            val job = launch(Dispatchers.Default) { client.runSession(connection) }
            try {
                connection.handshake()
                val batch = connection.nextBatchFrame()
                connection.reply(relayStored(batch.batchId))
                connection.reply(phoneStored(1))
                awaitCondition { client.status().retainedUnverifiedAcks == 1L }

                assertEquals(0L, state.ackedThrough)
                assertEquals(0L, it.status().ackThrough)
                assertEquals(1L, it.status().recordCount)
            } finally {
                connection.endStream()
                job.cancelAndJoin()
            }
        }
    }

    @Test
    fun verifiedPhoneStoredAdvancesTheWatermark() = runBlocking {
        val queue = queue()
        queue.use {
            it.append(RecordKind.SAMPLE, sample(), 1L, 1L)
            val state = state()
            val connection = FakeConnection()
            val client = client(it, state, config(), ackVerifier = AckVerifier { true })
            val job = launch(Dispatchers.Default) { client.runSession(connection) }
            try {
                connection.handshake()
                val batch = connection.nextBatchFrame()
                connection.reply(relayStored(batch.batchId))
                connection.reply(phoneStored(1))
                awaitCondition { client.status().verifiedAcks == 1L }

                assertEquals(1L, it.status().ackThrough)
                assertEquals(0L, it.status().recordCount)
                assertEquals(1L, state.ackedThrough)
            } finally {
                connection.endStream()
                job.cancelAndJoin()
            }
        }
    }

    @Test
    fun unverifiedAckDeletesOnlyBehindTheDevFlagAndIsBounded() = runBlocking {
        val queue = queue()
        queue.use {
            it.append(RecordKind.SAMPLE, sample(), 1L, 1L)
            val state = state()
            val connection = FakeConnection()
            val client = client(
                it, state, config(deleteOnUnverifiedAck = true), ackVerifier = AckVerifier { false }
            )
            val job = launch(Dispatchers.Default) { client.runSession(connection) }
            try {
                connection.handshake()
                val batch = connection.nextBatchFrame()
                connection.reply(relayStored(batch.batchId))
                // The local upload receipt must be durable before an ack can be
                // bounded by it.
                awaitCondition { state.uploadedThrough == 1L }
                // A lying relay cannot delete past what was uploaded.
                connection.reply(phoneStored(999))
                awaitCondition { client.status().deletedOnUnverifiedAcks == 1L }

                assertEquals(1L, it.status().ackThrough)
                assertEquals(1L, state.ackedThrough)
            } finally {
                connection.endStream()
                job.cancelAndJoin()
            }
        }
    }

    @Test
    fun batchIdAndCiphertextAreStableAcrossRestart() = runBlocking {
        val queue = queue()
        queue.use {
            repeat(2) { index -> it.append(RecordKind.SAMPLE, sample(index), 1L, 1L) }
            val stateDirectory = File(folder.root, "stable-state")

            // First session: the batch is sent but the stream dies before RelayStored.
            val first = FakeConnection()
            val firstClient = client(it, SyncStateStore(stateDirectory, scooterId.toHex(), phoneIdHex), config())
            val firstJob = launch(Dispatchers.Default) { firstClient.runSession(first) }
            val firstBatch = try {
                first.handshake()
                first.nextFrame().batch
            } finally {
                first.endStream()
                firstJob.cancelAndJoin()
            }

            // Second session after a "restart": same persisted batch, byte for byte.
            val second = FakeConnection()
            val secondState = SyncStateStore(stateDirectory, scooterId.toHex(), phoneIdHex)
            val secondClient = client(it, secondState, config())
            val secondJob = launch(Dispatchers.Default) { secondClient.runSession(second) }
            try {
                second.handshake()
                val retried = second.nextFrame().batch
                assertArrayEquals(firstBatch.batchId.toByteArray(), retried.batchId.toByteArray())
                assertArrayEquals(firstBatch.ciphertext.toByteArray(), retried.ciphertext.toByteArray())
                assertEquals(firstBatch.firstSequence, retried.firstSequence)
                assertEquals(firstBatch.lastSequence, retried.lastSequence)

                second.reply(relayStored(retried.batchId))
                awaitCondition { secondState.uploadedThrough == 2L }
            } finally {
                second.endStream()
                secondJob.cancelAndJoin()
            }
        }
    }

    @Test
    fun batchesSplitAtKindChangeAndRespectTheRecordLimit() = runBlocking {
        val queue = queue()
        queue.use {
            repeat(3) { index -> it.append(RecordKind.SAMPLE, sample(index), 1L, 1L) }
            it.append(
                RecordKind.GAP,
                RecordPayload.Gap(1, 1, GapReason.QUEUE_EVICTION),
                1L,
                1L
            )
            repeat(2) { index -> it.append(RecordKind.SAMPLE, sample(index), 1L, 1L) }

            val connection = FakeConnection()
            val client = client(it, state(), config(maxRecords = 3))
            val job = launch(Dispatchers.Default) { client.runSession(connection) }
            try {
                connection.handshake()

                val first = connection.nextBatchFrame()
                assertEquals(1L, first.firstSequence)
                assertEquals(3L, first.lastSequence)
                assertEquals(BatchKind.BATCH_KIND_TELEMETRY, first.kind)
                connection.reply(relayStored(first.batchId))

                val second = connection.nextBatchFrame()
                assertEquals(4L, second.firstSequence)
                assertEquals(4L, second.lastSequence)
                assertEquals(BatchKind.BATCH_KIND_GAP, second.kind)
                connection.reply(relayStored(second.batchId))

                val third = connection.nextBatchFrame()
                assertEquals(5L, third.firstSequence)
                assertEquals(6L, third.lastSequence)
                assertEquals(BatchKind.BATCH_KIND_TELEMETRY, third.kind)
                connection.reply(relayStored(third.batchId))

                awaitCondition { client.status().uploadedThrough == 6L }
            } finally {
                connection.endStream()
                job.cancelAndJoin()
            }
        }
    }

    @Test
    fun loopReconnectsWithEscalatingBackoff() = runBlocking {
        val queue = queue()
        queue.use {
            val attempts = java.util.concurrent.atomic.AtomicInteger()
            val sleeps = java.util.Collections.synchronizedList(mutableListOf<Long>())
            val transport = object : RelayTransport {
                override suspend fun connect(): RelayConnection {
                    attempts.incrementAndGet()
                    throw java.io.IOException("relay down")
                }
            }
            val client = CompanionSyncClient(
                records = QueueRecordSource(it),
                state = state(),
                transport = transport,
                scooterId = scooterId,
                config = { config() },
                backoff = Backoff(baseMillis = 2_000, capMillis = 8_000) { 1.0 },
                sleeper = { delayMs ->
                    sleeps.add(delayMs)
                    if (sleeps.size >= 3) throw kotlinx.coroutines.CancellationException("test done")
                }
            )
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                assertTrue(client.start(scope))
                withTimeout(5_000) { while (sleeps.size < 3) delay(5) }
                assertEquals(listOf(2_000L, 4_000L, 8_000L), sleeps.toList())
                assertEquals(3, attempts.get())
            } finally {
                client.stop()
                scope.cancel()
            }
        }
    }

    // --- live telemetry ---------------------------------------------------

    @Test
    fun liveFrameSendsStateJsonOnAuthenticatedStreamWithoutTouchingWatermarks() = runBlocking {
        val queue = queue()
        queue.use {
            repeat(3) { index -> it.append(RecordKind.SAMPLE, sample(index), 1L, 1L) }
            val vehicleState = StateStore()
            vehicleState.batteryPercent = 42.0
            vehicleState.applyLocationFix(
                LocationFix(
                    latitudeDeg = 16.991393,
                    longitudeDeg = 73.308865,
                    accuracyM = 10.0,
                    altitudeM = 612.5,
                    speedMps = 5.0,
                    bearingDeg = 123.25,
                    provider = "gps",
                    fixElapsedRealtimeNanos = 0L
                ),
                1.5
            )
            val state = state()
            val connection = FakeConnection()
            val client = client(
                it, state,
                config(liveEnabled = true, liveIntervalMs = 500L),
                liveStateJson = { vehicleState.json() },
                wallClock = { 1_700_000_000_123L }
            )
            val job = launch(Dispatchers.Default) { client.runSession(connection) }
            try {
                connection.handshake()
                // The queued batch still uploads on the same stream.
                val batch = connection.nextBatchFrame()
                connection.reply(relayStored(batch.batchId))
                awaitCondition { state.uploadedThrough == 3L }

                val live = connection.nextLiveFrame()
                assertArrayEquals(scooterId.bytes, live.scooterId.toByteArray())
                assertArrayEquals(phoneId, live.phoneId.toByteArray())
                assertEquals(1_700_000_000_123L, live.sentAtUnixMs)
                assertEquals(3L, live.latestSequence)
                assertEquals(1, live.payloadVersion)

                val payload = JSONObject(live.payload.toStringUtf8())
                assertEquals(16.991393, payload.getDouble("latitude"), 0.0)
                assertEquals(73.308865, payload.getDouble("longitude"), 0.0)
                assertEquals(42.0, payload.getDouble("battery_percent"), 0.0)
                assertEquals("gps", payload.getString("location_provider"))

                awaitCondition { client.status().liveFramesSent >= 1L }
                assertEquals(
                    1_700_000_000_123L,
                    client.status().lastLiveTelemetryWallClockMillis
                )
                // Ephemeral only: no ack cursor, watermark, or deletion moved.
                assertEquals(0L, state.ackedThrough)
                assertEquals(0L, it.status().ackThrough)
                assertEquals(3L, it.status().recordCount)
            } finally {
                connection.endStream()
                job.cancelAndJoin()
            }
        }
    }

    @Test
    fun noLiveFramesAreSentWhileSyncIsDisabled() = runBlocking {
        val queue = queue()
        queue.use {
            it.append(RecordKind.SAMPLE, sample(), 1L, 1L)
            val connection = FakeConnection()
            val client = client(
                it, state(),
                config(syncEnabled = false, liveEnabled = true, liveIntervalMs = 500L)
            )
            val job = launch(Dispatchers.Default) { client.runSession(connection) }
            try {
                connection.handshake()
                // The batch upload seam still runs in a directly-driven
                // session, but no live frame may appear while sync is off.
                val batch = connection.nextBatchFrame()
                connection.reply(relayStored(batch.batchId))
                delay(700)
                assertEquals(0L, client.status().liveFramesSent)
                assertEquals(0L, client.status().liveFramesDropped)
                assertTrue(connection.sent.tryReceive().isFailure)
            } finally {
                connection.endStream()
                job.cancelAndJoin()
            }
        }
    }

    @Test
    fun liveTicksBeforeAuthenticationAreDroppedNotQueued() = runBlocking {
        val queue = queue()
        queue.use {
            val connection = FakeConnection()
            val client = client(
                it, state(),
                config(liveEnabled = true, liveIntervalMs = 500L)
            )
            val job = launch(Dispatchers.Default) { client.runSession(connection) }
            try {
                // Only Hello goes out: no challenge, so never authenticated.
                assertEquals(ScooterFrame.FrameCase.HELLO, connection.nextFrame().frameCase)
                awaitCondition { client.status().liveFramesDropped >= 1L }
                assertEquals(0L, client.status().liveFramesSent)
                assertTrue(connection.sent.tryReceive().isFailure)
            } finally {
                connection.endStream()
                job.cancelAndJoin()
            }
        }
    }

    @Test
    fun livePublisherErrorsAreContainedAndLaterTicksRecover() = runBlocking {
        val queue = queue()
        queue.use {
            repeat(2) { index -> it.append(RecordKind.SAMPLE, sample(index), 1L, 1L) }
            val calls = java.util.concurrent.atomic.AtomicInteger()
            val flakyJson: () -> String = {
                if (calls.getAndIncrement() < 2) throw IllegalStateException("state boom")
                """{"battery_percent":42.0}"""
            }
            val state = state()
            val connection = FakeConnection()
            val client = client(
                it, state,
                config(liveEnabled = true, liveIntervalMs = 500L),
                liveStateJson = flakyJson
            )
            val job = launch(Dispatchers.Default) { client.runSession(connection) }
            try {
                connection.handshake()
                // Queued sync is unaffected by the failing live provider.
                val batch = connection.nextBatchFrame()
                connection.reply(relayStored(batch.batchId))
                awaitCondition { state.uploadedThrough == 2L }

                awaitCondition {
                    client.status().liveFramesDropped >= 2L && client.status().liveFramesSent >= 1L
                }
                assertTrue(job.isActive)
                assertEquals(2L, it.status().recordCount)
                assertEquals(0L, state.ackedThrough)
            } finally {
                connection.endStream()
                job.cancelAndJoin()
            }
        }
    }

    @Test
    fun queueSourceBoundsByBytesButAlwaysKeepsOneRecord() {
        val queue = queue()
        queue.use {
            repeat(3) { index -> it.append(RecordKind.SAMPLE, sample(index), 1L, 1L) }
            val source = QueueRecordSource(it)
            val one = source.readBatch(0, 10, maxBytes = 1)
            assertEquals(1, one.size)
            assertTrue(source.readBatch(0, 10, 256 * 1024).size == 3)
        }
    }
}
