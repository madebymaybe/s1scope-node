package com.olaha.service.companion

import com.olaha.sync.v1.ScooterCommand
import com.olaha.sync.v1.ScooterFrame
import com.olaha.sync.v1.ScooterRelayGrpcKt
import io.grpc.ManagedChannel
import io.grpc.okhttp.OkHttpChannelBuilder
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.consumeAsFlow
import java.io.Closeable

/**
 * Outbound-only transport to the companion relay.
 *
 * The scooter is always the gRPC client: it dials the relay and opens the
 * scooter-initiated bidirectional `ScooterRelay.Connect` stream. Nothing here
 * ever listens for or accepts an inbound connection (ADR-0004: relays must
 * never connect to the scooter's local API).
 */
interface RelayTransport : Closeable {
    suspend fun connect(): RelayConnection

    override fun close() {}
}

/** One open `ScooterRelay.Connect` stream. */
interface RelayConnection : Closeable {
    suspend fun send(frame: ScooterFrame)

    /** Response flow. Collecting it starts the RPC and ends when the stream ends. */
    fun commands(): Flow<ScooterCommand>

    override fun close()
}

/**
 * gRPC implementation over OkHttp. Plaintext is allowed for local development;
 * [tls] switches to the platform trust store for a real deployment.
 */
class GrpcRelayTransport private constructor(
    private val channel: ManagedChannel,
    private val ownsChannel: Boolean
) : RelayTransport {

    constructor(host: String, port: Int, tls: Boolean) : this(
        OkHttpChannelBuilder.forAddress(host, port).apply {
            if (tls) useTransportSecurity() else usePlaintext()
        }.build(),
        true
    )

    /** Test seam: reuse a channel the caller owns (for example in-process). */
    internal constructor(channel: ManagedChannel) : this(channel, false)

    override suspend fun connect(): RelayConnection =
        GrpcRelayConnection(ScooterRelayGrpcKt.ScooterRelayCoroutineStub(channel))

    override fun close() {
        if (ownsChannel) channel.shutdownNow()
    }
}

private class GrpcRelayConnection(
    stub: ScooterRelayGrpcKt.ScooterRelayCoroutineStub
) : RelayConnection {
    // Bounded: a stalled stream backpressures the sender instead of growing
    // without limit.
    private val outgoing = Channel<ScooterFrame>(capacity = OUTGOING_CAPACITY)
    private val incoming: Flow<ScooterCommand> = stub.connect(outgoing.consumeAsFlow())

    override suspend fun send(frame: ScooterFrame) {
        outgoing.send(frame)
    }

    override fun commands(): Flow<ScooterCommand> = incoming

    override fun close() {
        outgoing.close()
    }

    companion object {
        private const val OUTGOING_CAPACITY = 32
    }
}
