package com.olaha.service.companion

import com.olaha.protocol.ScooterId
import com.olaha.service.LocationFix
import com.olaha.service.StateStore
import com.olaha.sync.v1.ScooterCommand
import com.olaha.sync.v1.ScooterFrame
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.consumeAsFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class LiveTelemetryPublisherTest {

    private val scooterId = ScooterId.fromHex("000102030405060708090a0b0c0d0e0f")
    private val phoneId: ByteArray = CompanionEncoding.fromHex("ffeeddccbbaa99887766554433221100")

    private class FakeConnection(
        private val failSend: Boolean = false
    ) : RelayConnection {
        val sent = Channel<ScooterFrame>(Channel.UNLIMITED)

        override suspend fun send(frame: ScooterFrame) {
            if (failSend) throw IOException("transport down")
            sent.send(frame)
        }

        override fun commands(): Flow<ScooterCommand> =
            Channel<ScooterCommand>(Channel.UNLIMITED).consumeAsFlow()

        override fun close() = Unit
    }

    private fun publisher(
        state: StateStore,
        latestSequence: Long = 42L
    ) = LiveTelemetryPublisher(
        scooterId = scooterId,
        stateJson = { state.json() },
        latestSequence = { latestSequence },
        wallClock = { 1_700_000_000_999L }
    )

    private fun locatedState(): StateStore = StateStore().apply {
        batteryPercent = 42.0
        applyLocationFix(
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
    }

    @Test
    fun publishOnceSendsAddressedFrameWithStatePayload() = runBlocking {
        val connection = FakeConnection()
        val sent = publisher(locatedState()).publishOnce(connection, phoneId)

        val received = withTimeout(5_000) { connection.sent.receive() }
        assertEquals(ScooterFrame.FrameCase.LIVE_TELEMETRY, sent.frameCase)
        assertArrayEquals(sent.toByteArray(), received.toByteArray())

        val live = sent.liveTelemetry
        assertArrayEquals(scooterId.bytes, live.scooterId.toByteArray())
        assertArrayEquals(phoneId, live.phoneId.toByteArray())
        assertEquals(1_700_000_000_999L, live.sentAtUnixMs)
        assertEquals(42L, live.latestSequence)
        assertEquals(LiveTelemetryPublisher.PAYLOAD_VERSION, live.payloadVersion)
        assertEquals(1, live.payloadVersion)

        // Payload v1 is the /api/v1/state JSON, GPS keys included.
        val payload = JSONObject(live.payload.toStringUtf8())
        assertEquals(16.991393, payload.getDouble("latitude"), 0.0)
        assertEquals(73.308865, payload.getDouble("longitude"), 0.0)
        assertEquals(42.0, payload.getDouble("battery_percent"), 0.0)
        assertEquals("gps", payload.getString("location_provider"))
    }

    @Test
    fun emptyPhoneIdMeansBroadcast() = runBlocking {
        val connection = FakeConnection()
        val publisher = publisher(StateStore(), latestSequence = 0L)

        val broadcast = publisher.publishOnce(connection, null).liveTelemetry
        assertTrue(broadcast.phoneId.isEmpty)
        assertEquals(0L, broadcast.latestSequence)

        val explicitEmpty = publisher.publishOnce(connection, ByteArray(0)).liveTelemetry
        assertTrue(explicitEmpty.phoneId.isEmpty)
    }

    @Test
    fun payloadAlwaysCarriesLocationKeysEvenWithoutAFix() {
        val live = publisher(StateStore()).buildFrame(phoneId).liveTelemetry
        val payload = JSONObject(live.payload.toStringUtf8())
        assertTrue(payload.has("latitude"))
        assertTrue(payload.isNull("latitude"))
        assertTrue(payload.has("longitude"))
        assertTrue(payload.isNull("longitude"))
    }

    @Test
    fun buildFrameUsesUtf8PayloadBytes() {
        val publisher = LiveTelemetryPublisher(
            scooterId = scooterId,
            stateJson = { "{\"vehicle_state\":\"Parked\"}" },
            latestSequence = { 7L },
            wallClock = { 5L }
        )
        val live = publisher.buildFrame(phoneId).liveTelemetry
        assertEquals("{\"vehicle_state\":\"Parked\"}", live.payload.toStringUtf8())
        assertEquals(7L, live.latestSequence)
        assertEquals(5L, live.sentAtUnixMs)
    }

    @Test
    fun encryptedFrameDecryptsOnlyForTheConfiguredPhone() {
        val crypto = com.olaha.protocol.SodiumCrypto()
        val phoneKeys = com.olaha.protocol.RelayAuth.generateKeyPair()
        val scooterKeys = com.olaha.protocol.RelayAuth.generateKeyPair()
        val publisher = LiveTelemetryPublisher(
            scooterId = scooterId,
            stateJson = { "{\"speed_kmh\":21.5}" },
            latestSequence = { 42L },
            wallClock = { 1_700_000_000_000L },
            crypto = crypto,
            scooterIdentityPrivateKey = scooterKeys.privateKey,
            phoneIdentityPublicKey = { phoneKeys.publicKey },
        )

        val live = publisher.buildFrame(phoneId).liveTelemetry
        assertEquals(com.olaha.protocol.LiveTelemetryEnvelope.PAYLOAD_VERSION, live.payloadVersion)
        assertEquals(42L, live.latestSequence)

        val header = com.olaha.protocol.LiveTelemetryEnvelope.Header(
            payloadVersion = live.payloadVersion,
            scooterId = scooterId.bytes,
            phoneId = phoneId,
            sentAtUnixMs = live.sentAtUnixMs,
            latestSequence = live.latestSequence,
        )
        val shared = crypto.x25519(phoneKeys.privateKey, scooterKeys.publicKey)
        val key = com.olaha.protocol.LiveTelemetryEnvelope.key(crypto, shared, scooterId.bytes, phoneId)
        val decrypted = com.olaha.protocol.LiveTelemetryEnvelope.decrypt(
            crypto, header, key, live.payload.toByteArray(),
        )
        assertEquals("{\"speed_kmh\":21.5}", String(decrypted, Charsets.UTF_8))

        // A broadcast frame has no single recipient, so it stays plaintext v1.
        val broadcast = publisher.buildFrame(null).liveTelemetry
        assertEquals(LiveTelemetryPublisher.PAYLOAD_VERSION, broadcast.payloadVersion)
        assertEquals("{\"speed_kmh\":21.5}", broadcast.payload.toStringUtf8())
    }

    @Test
    fun transportFailurePropagatesFromPublishOnceForTheCallerToContain() {
        val publisher = publisher(locatedState())
        assertThrows(IOException::class.java) {
            runBlocking { publisher.publishOnce(FakeConnection(failSend = true), phoneId) }
        }
    }

    @Test
    fun providerFailurePropagatesFromPublishOnceForTheCallerToContain() {
        val publisher = LiveTelemetryPublisher(
            scooterId = scooterId,
            stateJson = { throw IllegalStateException("no state") },
            latestSequence = { 1L }
        )
        assertThrows(IllegalStateException::class.java) {
            publisher.buildFrame(phoneId)
        }
    }
}
