package com.olaha.service

import io.grpc.ManagedChannel
import io.grpc.Server
import io.grpc.Status
import io.grpc.StatusException
import io.grpc.inprocess.InProcessChannelBuilder
import io.grpc.inprocess.InProcessServerBuilder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertTrue
import org.junit.Test
import wifican.WifiCanRpcGrpcKt
import wifican.Wifican
import java.nio.ByteBuffer
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Phase-2b vehicle wake: the fixed wire frame, the pure wake step and the
 * gRPC wake source against an in-process `WifiCanRpc` service.
 *
 * Verified here: the exact `CANPacket.can_frame` bytes as a server receives
 * them through the real generated stub, and that every failure maps to
 * `wake() == false` without throwing.
 *
 * Not covered (Android binder bound, compile-verified only): the ordering in
 * `BinderUnlockActuator` — wake before tx2/tx5, and only when CAN is stale.
 * The ordering relies on the pure [wakeVehicleBeforeUnlock] tested below.
 */
class CanWakeTest {

    // --- frame ---------------------------------------------------------------

    @Test
    fun encodePinsTheExactWireBytes() {
        assertArrayEquals(bytes(WIRE_BYTES_HEX), CanWakeFrame.encode())
        assertEquals(16, CanWakeFrame.encode().size)
    }

    @Test
    fun encodeMatchesTheCanDumpStreamLayoutCanDecoderReads() {
        val frame = CanWakeFrame.encode()
        // CanDecoder: rawId is the big-endian int of bytes 0..3.
        assertEquals(0x6D1, ByteBuffer.wrap(frame).int)
        // Byte 4 is the DLC; bytes 5..7 are padding.
        assertEquals(8, frame[4].toInt())
        assertArrayEquals(bytes("00 00 00"), frame.copyOfRange(5, 8))
        // CanDecoder: payload is bytes 8..15.
        assertArrayEquals(bytes("40 00 00 00 00 00 00 00"), frame.copyOfRange(8, 16))
    }

    @Test
    fun allWakeupDecodesToOneWithTheDatabaseBitLayout() {
        val payload = CanWakeFrame.encode().copyOfRange(8, 16)
        // ALL_WAKEUP: startbit 6, bitlength 4, intel — read the way
        // CanDecoder reads an intel signal.
        var raw = 0L
        for (i in 0 until CanWakeFrame.ALL_WAKEUP_BIT_LENGTH) {
            val bit = CanWakeFrame.ALL_WAKEUP_START_BIT + i
            raw = raw or (((payload[bit / 8].toInt() ushr (bit % 8)) and 1).toLong() shl i)
        }
        assertEquals(1L, raw)
        // No other bit of VCU_Features (Reserved_Debug*) is set.
        assertEquals(0x40, payload[0].toInt() and 0xff)
        assertTrue(payload.copyOfRange(1, payload.size).all { it == 0.toByte() })
    }

    @Test
    fun encodeReturnsAFreshArrayEveryCall() {
        val first = CanWakeFrame.encode()
        val second = CanWakeFrame.encode()
        assertNotSame(first, second)
        first[8] = 0
        assertArrayEquals(bytes(WIRE_BYTES_HEX), CanWakeFrame.encode())
    }

    // --- pure wake step --------------------------------------------------------

    /** Answers `results` in order (false past the end); throws on the listed call numbers. */
    private class FakeCanWake(
        private val results: List<Boolean>,
        private val throwOnCall: Set<Int> = emptySet()
    ) : CanWake {
        val calls = AtomicInteger(0)

        override fun wake(): Boolean {
            val call = calls.incrementAndGet()
            if (call in throwOnCall) throw IllegalStateException("fake wake failure")
            return results.getOrElse(call - 1) { false }
        }
    }

    private class FakeSleeper {
        val sleeps = mutableListOf<Long>()
        val sleep: (Long) -> Unit = { ms -> sleeps.add(ms) }
    }

    @Test
    fun freshCanSkipsTheWakeEntirely() {
        val wake = FakeCanWake(results = listOf(true))
        val sleeper = FakeSleeper()
        val outcome = wakeVehicleBeforeUnlock(wake, canFresh = true, sleepMs = sleeper.sleep)
        assertEquals(CanWakeOutcome(attempted = false, attempts = 0, accepted = false), outcome)
        assertEquals(0, wake.calls.get())
        assertTrue(sleeper.sleeps.isEmpty())
    }

    @Test
    fun staleCanWithoutAWakeSourceSendsNothing() {
        val sleeper = FakeSleeper()
        val outcome = wakeVehicleBeforeUnlock(canWake = null, canFresh = false, sleepMs = sleeper.sleep)
        assertEquals(CanWakeOutcome(attempted = false, attempts = 0, accepted = false), outcome)
        assertTrue(sleeper.sleeps.isEmpty())
    }

    @Test
    fun staleCanStopsAtTheFirstAcceptedWake() {
        val wake = FakeCanWake(results = listOf(true))
        val sleeper = FakeSleeper()
        val outcome = wakeVehicleBeforeUnlock(wake, canFresh = false, sleepMs = sleeper.sleep)
        assertEquals(CanWakeOutcome(attempted = true, attempts = 1, accepted = true), outcome)
        assertEquals(1, wake.calls.get())
        assertTrue("no retry delay expected", sleeper.sleeps.isEmpty())
    }

    @Test
    fun staleCanRetriesOnceAfterTheRetryDelay() {
        val wake = FakeCanWake(results = listOf(false, true))
        val sleeper = FakeSleeper()
        val outcome = wakeVehicleBeforeUnlock(wake, canFresh = false, sleepMs = sleeper.sleep)
        assertEquals(CanWakeOutcome(attempted = true, attempts = 2, accepted = true), outcome)
        assertEquals(2, wake.calls.get())
        assertEquals(listOf(150L), sleeper.sleeps)
    }

    @Test
    fun staleCanGivesUpAfterTwoRejectedWakes() {
        val wake = FakeCanWake(results = listOf(false, false, false))
        val sleeper = FakeSleeper()
        val outcome = wakeVehicleBeforeUnlock(wake, canFresh = false, sleepMs = sleeper.sleep)
        assertEquals(CanWakeOutcome(attempted = true, attempts = 2, accepted = false), outcome)
        assertEquals(2, wake.calls.get())
        assertEquals(listOf(150L), sleeper.sleeps)
    }

    @Test
    fun aThrowingWakeCountsAsARejectedAttempt() {
        // Call 1 throws, call 2 is accepted.
        val wake = FakeCanWake(results = listOf(false, true), throwOnCall = setOf(1))
        val sleeper = FakeSleeper()
        val outcome = wakeVehicleBeforeUnlock(wake, canFresh = false, sleepMs = sleeper.sleep)
        assertEquals(CanWakeOutcome(attempted = true, attempts = 2, accepted = true), outcome)
        assertEquals(listOf(150L), sleeper.sleeps)
    }

    @Test
    fun interruptedRetryDelayStopsTheStepAndKeepsTheInterruptFlag() {
        val wake = FakeCanWake(results = listOf(false, true))
        val outcome = wakeVehicleBeforeUnlock(
            canWake = wake,
            canFresh = false,
            sleepMs = { throw InterruptedException("test interrupt") }
        )
        try {
            assertEquals(CanWakeOutcome(attempted = true, attempts = 1, accepted = false), outcome)
            assertEquals(1, wake.calls.get())
            assertTrue(Thread.currentThread().isInterrupted)
        } finally {
            Thread.interrupted()
        }
    }

    @Test
    fun policyConstantsMatchThePhase2bSpec() {
        assertEquals(2, UnlockWakePolicy.MAX_ATTEMPTS)
        assertEquals(150L, UnlockWakePolicy.RETRY_DELAY_MS)
    }

    // --- gRPC wake source ------------------------------------------------------

    /** Real `WifiCanRpc` service on the in-process transport; records every frame. */
    private class FakeWifiCanService(
        private val reply: suspend (Wifican.CANPacket) -> Wifican.Response
    ) : WifiCanRpcGrpcKt.WifiCanRpcCoroutineImplBase() {
        val frames = CopyOnWriteArrayList<ByteArray>()

        override suspend fun writeCanFrame(request: Wifican.CANPacket): Wifican.Response {
            frames.add(request.canFrame.toByteArray())
            return reply(request)
        }
    }

    private class Harness(
        val channel: ManagedChannel,
        val service: FakeWifiCanService,
        private val server: Server,
        val scope: CoroutineScope
    ) {
        fun canWake(writeDeadlineMs: Long = GrpcCanWake.WRITE_DEADLINE_MS) = GrpcCanWake(
            channelProvider = { channel },
            scope = scope,
            writeDeadlineMs = writeDeadlineMs
        )

        fun close() {
            scope.cancel()
            channel.shutdownNow()
            server.shutdownNow()
        }
    }

    private fun harness(
        reply: suspend (Wifican.CANPacket) -> Wifican.Response
    ): Harness {
        val service = FakeWifiCanService(reply)
        val name = InProcessServerBuilder.generateName()
        val server = InProcessServerBuilder.forName(name).addService(service).build().start()
        val channel = InProcessChannelBuilder.forName(name).build()
        return Harness(channel, service, server, CoroutineScope(SupervisorJob() + Dispatchers.Default))
    }

    private fun response(status: Wifican.RespStatus, message: String = "") =
        Wifican.Response.newBuilder().setStatus(status).setStatusMsg(message).build()

    @Test
    fun wakeIsAcceptedWhenTheServiceAnswersRespSuccess() {
        val h = harness { response(Wifican.RespStatus.RESP_SUCCESS) }
        try {
            assertTrue(h.canWake().wake())
            assertEquals(1, h.service.frames.size)
            assertArrayEquals(bytes(WIRE_BYTES_HEX), h.service.frames.single())
        } finally {
            h.close()
        }
    }

    @Test
    fun wakeIsRejectedOnRespFailAndNotRetriedByTheSource() {
        val h = harness { response(Wifican.RespStatus.RESP_FAIL, "refused by test") }
        try {
            assertFalse(h.canWake().wake())
            assertEquals(1, h.service.frames.size)
        } finally {
            h.close()
        }
    }

    @Test
    fun wakeIsRejectedWhenTheRpcFails() {
        val h = harness { throw StatusException(Status.UNAVAILABLE.withDescription("test")) }
        try {
            assertFalse(h.canWake().wake())
            assertEquals(1, h.service.frames.size)
        } finally {
            h.close()
        }
    }

    @Test
    fun wakeIsRejectedWhenTheServiceDoesNotImplementTheRpc() {
        val name = InProcessServerBuilder.generateName()
        val server = InProcessServerBuilder.forName(name)
            .addService(object : WifiCanRpcGrpcKt.WifiCanRpcCoroutineImplBase() {})
            .build()
            .start()
        val channel = InProcessChannelBuilder.forName(name).build()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            assertFalse(GrpcCanWake({ channel }, scope).wake())
        } finally {
            scope.cancel()
            channel.shutdownNow()
            server.shutdownNow()
        }
    }

    @Test
    fun wakeIsRejectedWhenNoChannelIsAvailable() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            assertFalse(GrpcCanWake({ null }, scope).wake())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun wakeIsRejectedAfterStop() {
        val h = harness { response(Wifican.RespStatus.RESP_SUCCESS) }
        try {
            val canWake = h.canWake()
            canWake.stop()
            assertFalse(canWake.wake())
            assertTrue(h.service.frames.isEmpty())
        } finally {
            h.close()
        }
    }

    @Test
    fun wakeGivesUpAtTheDeadlineWhenTheServiceNeverAnswers() {
        val h = harness { awaitCancellation() }
        try {
            val startedAt = System.nanoTime()
            assertFalse(h.canWake(writeDeadlineMs = 200L).wake())
            val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt)
            assertTrue("woke too early: ${elapsedMs}ms", elapsedMs >= 150L)
            assertTrue("deadline not applied: ${elapsedMs}ms", elapsedMs < 5_000L)
            assertEquals(1, h.service.frames.size)
        } finally {
            h.close()
        }
    }

    @Test
    fun cancellingTheScopeRejectsAWakeInFlight() {
        val h = harness { awaitCancellation() }
        try {
            val canWake = h.canWake(writeDeadlineMs = 60_000L)
            val outcome = AtomicInteger(-1)
            val caller = Thread { outcome.set(if (canWake.wake()) 1 else 0) }
            caller.start()
            // Wait until the request has reached the service, then cancel.
            val waitUntil = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (h.service.frames.isEmpty() && System.nanoTime() < waitUntil) {
                Thread.sleep(10)
            }
            assertEquals(1, h.service.frames.size)
            h.scope.cancel()
            caller.join(TimeUnit.SECONDS.toMillis(5))
            assertFalse("wake() did not return after scope cancellation", caller.isAlive)
            assertEquals(0, outcome.get())
        } finally {
            h.close()
        }
    }

    private fun bytes(hex: String): ByteArray =
        hex.trim().split(Regex("\\s+")).map { it.toInt(16).toByte() }.toByteArray()

    companion object {
        /** `CANPacket.can_frame` for the wake: id, DLC, padding, data. */
        private const val WIRE_BYTES_HEX = "00 00 06 D1 08 00 00 00 40 00 00 00 00 00 00 00"
    }
}
