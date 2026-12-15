package com.olaha.service.companion

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import java.util.concurrent.atomic.AtomicLong

/**
 * Coordinates the two delivery paths for the (single) phone: the outbound relay
 * upload and the inbound local LAN server.
 *
 * Policy: while a phone is connected to the local server, the relay upload loop
 * pauses for that phone. The relay stream itself stays open, so command
 * handling (relay receipts, forwarded phone acks) keeps working and the stream
 * state stays consistent; only new batch uploads wait. When the last local
 * connection closes, uploads resume on the same stream.
 *
 * Connections are tracked by id instead of a counter, so a duplicated close (or
 * a close without a matching open) can never resume uploads while a phone is
 * still connected.
 *
 * Threading: safe from any thread; [awaitRelayUploadAllowed] is a suspending,
 * cancellable wait intended for the sync coroutine.
 */
class DeliveryPolicy {
    private val nextId = AtomicLong(1)
    private val localConnections = MutableStateFlow<Set<Long>>(emptySet())

    val isLocalPhoneConnected: Boolean get() = localConnections.value.isNotEmpty()

    /** Registers a local connection and returns the id used to close it. */
    fun openLocalConnection(): Long {
        val id = nextId.getAndIncrement()
        localConnections.update { it + id }
        return id
    }

    /** Closes one local connection. Unknown ids are ignored (idempotent). */
    fun closeLocalConnection(id: Long) {
        localConnections.update { it - id }
    }

    /** True while no phone is connected to the local server. */
    fun relayUploadAllowed(): Boolean = localConnections.value.isEmpty()

    /** Suspends until the local server has no connected phone. */
    suspend fun awaitRelayUploadAllowed() {
        localConnections.first { it.isEmpty() }
    }
}
