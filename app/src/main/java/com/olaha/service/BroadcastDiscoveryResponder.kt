package com.olaha.service

import android.util.Log
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Answers LAN discovery probes sent by UDP broadcast.
 *
 * mDNS is the primary discovery mechanism, but some head units receive no
 * multicast traffic at all (observed on this one: the mDNS advert is sent and
 * seen by other devices, while no multicast frame ever reaches `wlan0` even
 * with a Wi-Fi multicast lock). Phones then search forever. Broadcast is
 * forwarded by ordinary access points, so this responder is a fallback that
 * carries the same information as the mDNS advert: the scooter is here, and
 * on which API port.
 *
 * Protocol (ASCII datagrams, port [PORT]):
 * - probe from the phone: `S1SCOPE_DISCOVER_V1`
 * - reply from the scooter: `S1SCOPE_SCOOTER_V1 <apiPort>`
 *
 * The reply is sent unicast to the probe's sender from the same socket, so
 * the phone must keep its probe socket open to receive it. Nothing secret is
 * exposed: the API key is still required to talk to the scooter.
 */
class BroadcastDiscoveryResponder(
    private val apiPort: Int,
    private val port: Int = PORT
) {
    private val running = AtomicBoolean(false)
    private var socket: DatagramSocket? = null
    private var thread: Thread? = null

    fun start() {
        if (!running.compareAndSet(false, true)) return
        thread = Thread({
            try {
                // Local: inside apply, `port` would resolve to the socket's
                // own (unbound, -1) port property instead of the parameter.
                val bindPort = port
                val s = DatagramSocket(null).apply {
                    reuseAddress = true
                    broadcast = true
                    bind(InetSocketAddress(bindPort))
                }
                socket = s
                val buffer = ByteArray(256)
                while (running.get()) {
                    val packet = DatagramPacket(buffer, buffer.size)
                    try {
                        s.receive(packet)
                    } catch (error: Exception) {
                        if (!running.get()) break
                        Log.w(TAG, "probe receive failed: ${error.message}")
                        continue
                    }
                    handle(s, packet)
                }
            } catch (error: Exception) {
                if (running.get()) {
                    Log.w(TAG, "discovery responder could not start on port $port: ${error.message}")
                }
            }
        }, "DiscoveryResponder").apply {
            isDaemon = true
            start()
        }
    }

    private fun handle(socket: DatagramSocket, packet: DatagramPacket) {
        val text = String(packet.data, packet.offset, packet.length, Charsets.US_ASCII).trim()
        if (text != PROBE) return
        val reply = "$REPLY_PREFIX $apiPort".toByteArray(Charsets.US_ASCII)
        try {
            socket.send(DatagramPacket(reply, reply.size, packet.address, packet.port))
        } catch (error: Exception) {
            Log.w(TAG, "probe reply failed: ${error.message}")
        }
    }

    fun stop() {
        running.set(false)
        socket?.close()
        socket = null
        thread = null
    }

    companion object {
        const val TAG = "DiscoveryResponder"

        /** UDP port next to the HTTP API (8765). */
        const val PORT = 8766

        const val PROBE = "S1SCOPE_DISCOVER_V1"
        const val REPLY_PREFIX = "S1SCOPE_SCOOTER_V1"
    }
}
