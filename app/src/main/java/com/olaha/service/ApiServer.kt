package com.olaha.service

import android.util.Log
import com.olaha.service.companion.CompanionProvisionOutcome
import com.olaha.service.companion.CompanionProvisionRequest
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.Semaphore
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import org.json.JSONObject

/**
 * Minimal read-only HTTP API used by Home Assistant.
 *
 * SECURITY NOTE: this server speaks plaintext HTTP (no TLS) and binds to all
 * interfaces by default (0.0.0.0:8765). The API key and pairing code therefore
 * travel in clear text over the wire. It is meant for a trusted, private LAN
 * (or the head unit's own hotspot) only - never expose it to a public network.
 *
 * Method handling: GET/HEAD are allowed on the health, state and ble-secret
 * routes, POST on the pairing, companion-provisioning and BLE-setup routes. A non-POST
 * request to /api/v1/pair now returns 405 without an auth check; older
 * versions fell through to 401/404. Home Assistant only uses POST for
 * pairing, so this is an intentional change. The provisioning route
 * (`POST /api/v1/companion/provision`) is the one authenticated write beyond
 * pairing: S1Scope Mobile pushes its phone id / identity public key and the
 * pinned relay key there so nobody has to type hex on the head unit. All
 * values are public keys (not secrets), but only the outcome — never a
 * value — is logged.
 */
class ApiServer(
    private val state: StateStore,
    private val apiKey: String,
    /** Live pairing code: consumed codes are rotated without a restart. */
    private val pairingCode: () -> String,
    /**
     * Invalidates the code that just matched and persists its replacement.
     *
     * @return true only when the replacement is durably persisted.
     */
    private val consumePairingCode: () -> Boolean,
    /**
     * Live BLE unlock secret (64 lowercase hex), read fresh per request so a
     * rotation takes effect without a restart. Empty means not provisioned.
     * Its value must never be logged.
     */
    private val bleSecretHex: () -> String = { "" },
    /**
     * Generates a BLE secret if needed and applies the requested unlock
     * enablement flags, persisting and restarting BLE unlock. Returns true
     * when applied. The secret is never returned or logged here; the phone
     * fetches it through the existing ble-secret endpoint.
     */
    private val onBleSetup: (Boolean, Boolean) -> Boolean = { _, _ -> false },
    /**
     * Applies a phone-provisioned companion update (see
     * [CompanionProvisionRequest]) and reports the outcome. The default
     * rejects everything; production wiring persists via
     * `CompanionConfigStore` and restarts the companion jobs.
     */
    private val onCompanionProvision: (
        (CompanionProvisionRequest) -> CompanionProvisionOutcome
    ) = { CompanionProvisionOutcome.Invalid("provisioning_unavailable") },
    private val onReady: () -> Unit,
    /**
     * The scooter's public routing identity: `(scooter_id_hex, identity_public_key_hex)`.
     * Returned in the companion-provision response so the phone can pin the
     * scooter's X25519 key and encrypt/decrypt sync batches end-to-end.
     * Public values only; null leaves the fields out of the response.
     */
    private val companionIdentityHex: () -> Pair<String, String>? = { null },
    private val port: Int = 8765,
    private val readTimeoutMs: Int = READ_TIMEOUT_MS,
    private val requestDeadlineNanos: Long = REQUEST_DEADLINE_NANOS
) {
    // Bounded worker pool: a fixed number of handlers plus a bounded queue.
    // The cached pool this replaces could spawn an unbounded number of threads.
    private val executor = ThreadPoolExecutor(
        WORKER_THREADS,
        WORKER_THREADS,
        0L,
        TimeUnit.MILLISECONDS,
        ArrayBlockingQueue(QUEUE_CAPACITY),
        namedThreadFactory("OlaApiServer-worker-"),
        ThreadPoolExecutor.AbortPolicy()
    )

    // Caps accepted-but-unfinished connections (running handlers + queued work).
    private val connectionPermits = Semaphore(WORKER_THREADS + QUEUE_CAPACITY)
    // Accepted sockets that have not finished yet, so shutdown can close them.
    private val activeClients: MutableSet<Socket> = ConcurrentHashMap.newKeySet()
    private val lifecycleLock = Any()
    @Volatile private var running = false
    private val pairingLock = Any()
    private var failedPairAttempts = 0
    private var pairingBlockedUntil = 0L
    @Volatile private var server: ServerSocket? = null
    @Volatile private var acceptThread: Thread? = null

    fun start() {
        synchronized(lifecycleLock) {
            if (running) return
            running = true
            acceptThread = Thread({ acceptLoop() }, "OlaApiServer-accept").apply {
                isDaemon = true
                start()
            }
        }
    }

    private fun acceptLoop() {
        try {
            // Do not depend on Android's IPv4/IPv6 wildcard preference.
            // The scooter LAN and existing wifican service are commonly
            // reached over IPv4.
            val socket = ServerSocket(
                port,
                50,
                InetAddress.getByName("0.0.0.0")
            )
            // If stop() won the race before this thread bound, release the port
            // immediately instead of leaving it bound with no acceptor.
            val bound = synchronized(lifecycleLock) {
                if (running) {
                    server = socket
                    true
                } else {
                    false
                }
            }
            if (!bound) {
                closeQuietly(socket)
                return
            }
            Log.i(TAG, "HTTP API listening on 0.0.0.0:$port")
            runCatching { onReady() }
                .onFailure { Log.w(TAG, "onReady callback failed", it) }
            while (running) {
                val client = try {
                    socket.accept()
                } catch (error: Exception) {
                    if (!running) break
                    Log.w(TAG, "Accept failed", error)
                    // Small backoff so a persistent accept error cannot spin.
                    try {
                        Thread.sleep(ACCEPT_ERROR_BACKOFF_MS)
                    } catch (_: InterruptedException) {
                        break
                    }
                    continue
                }
                // Absolute deadline from accept time: queue wait counts too.
                val deadline = System.nanoTime() + requestDeadlineNanos
                if (!connectionPermits.tryAcquire()) {
                    // Saturated: refuse instead of queuing without bound.
                    Log.w(TAG, "Connection limit reached, rejecting client")
                    closeQuietly(client)
                    continue
                }
                val task = ClientTask(client, deadline)
                activeClients.add(client)
                try {
                    executor.execute(task)
                } catch (_: RejectedExecutionException) {
                    task.cancel()
                }
            }
        } catch (error: Exception) {
            synchronized(lifecycleLock) {
                running = false
                closeQuietly(server)
                server = null
            }
            Log.e(TAG, "HTTP API loop failed on port $port", error)
        }
    }

    fun stop() {
        val thread: Thread?
        synchronized(lifecycleLock) {
            running = false
            closeQuietly(server)
            server = null
            thread = acceptThread
            acceptThread = null
        }
        thread?.interrupt()
        // Queued tasks never run, so close their sockets and release their
        // permits explicitly; running tasks release in ClientTask.finish().
        for (runnable in executor.shutdownNow()) {
            if (runnable is ClientTask) runnable.cancel()
        }
        // Close anything still registered (running handlers, or a task caught
        // between activeClients.add() and executor.execute()).
        for (client in activeClients) {
            closeQuietly(client)
        }
    }

    private inner class ClientTask(
        private val socket: Socket,
        private val deadlineNanos: Long
    ) : Runnable {
        private val finished = AtomicBoolean(false)

        override fun run() {
            try {
                handle(socket, deadlineNanos)
            } finally {
                finish()
            }
        }

        fun cancel() {
            closeQuietly(socket)
            finish()
        }

        private fun finish() {
            activeClients.remove(socket)
            closeQuietly(socket)
            if (finished.compareAndSet(false, true)) {
                connectionPermits.release()
            }
        }
    }

    private fun handle(socket: Socket, deadlineNanos: Long) {
        socket.use {
            it.soTimeout = readTimeoutMs
            var headRequest = false
            try {
                val input = BufferedInputStream(it.getInputStream())
                val requestLine = readLine(
                    input,
                    MAX_REQUEST_LINE_BYTES,
                    deadlineNanos,
                    "400 Bad Request"
                ) ?: return
                val parts = requestLine.split(' ')
                if (parts.size != 3 || parts.any { part -> part.isEmpty() }) {
                    throw HttpError("400 Bad Request", """{"detail":"malformed request"}""")
                }
                val method = parts[0].uppercase(Locale.ROOT)
                val path = parts[1].substringBefore('?').substringBefore('#')
                if (!HTTP_VERSION.matches(parts[2])) {
                    throw HttpError(
                        "400 Bad Request",
                        """{"detail":"unsupported HTTP version"}"""
                    )
                }
                headRequest = method == "HEAD"
                val headers = readHeaders(input, deadlineNanos)
                val body = readBody(input, headers, deadlineNanos)

                val authorized = constantTimeEquals(headers["x-api-key"], apiKey)
                val responseBody: String
                val status: String
                when (path) {
                    "/api/v1/health" -> {
                        if (method !in READ_METHODS) {
                            status = METHOD_NOT_ALLOWED
                            responseBody = """{"detail":"method not allowed"}"""
                        } else {
                            status = "200 OK"
                            responseBody = """{"ok":true,"connected":${state.connected}}"""
                        }
                    }
                    "/api/v1/pair" -> {
                        if (method != "POST") {
                            status = METHOD_NOT_ALLOWED
                            responseBody = """{"detail":"method not allowed"}"""
                        } else {
                            val supplied = runCatching {
                                JSONObject(body).optString("code")
                            }.getOrNull()
                            val result = synchronized(pairingLock) {
                                // Re-read inside the lock: a concurrent request
                                // may have just consumed (rotated) the code, and
                                // the old value must not pair again.
                                val currentCode = pairingCode()
                                val codeMatches = currentCode.isNotEmpty() &&
                                    constantTimeEquals(supplied, currentCode)
                                val now = System.currentTimeMillis()
                                when {
                                    now < pairingBlockedUntil ->
                                        "429 Too Many Requests" to
                                            """{"detail":"pairing temporarily blocked"}"""
                                    codeMatches -> {
                                        if (consumePairingCode()) {
                                            failedPairAttempts = 0
                                            Log.i(TAG, "pairing succeeded; pairing code consumed")
                                            "200 OK" to JSONObject()
                                                .put("api_key", apiKey)
                                                .toString()
                                        } else {
                                            // Never hand out the API key when the old
                                            // code may still be the persisted one.
                                            Log.e(
                                                TAG,
                                                "pairing code rotation could not be persisted; " +
                                                    "refusing to hand out the API key"
                                            )
                                            "500 Internal Server Error" to
                                                """{"detail":"pairing state could not be persisted"}"""
                                        }
                                    }
                                    else -> {
                                        failedPairAttempts++
                                        if (failedPairAttempts >= 5) {
                                            failedPairAttempts = 0
                                            pairingBlockedUntil = now + PAIRING_LOCKOUT_MS
                                            Log.w(
                                                TAG,
                                                "pairing locked out for ${PAIRING_LOCKOUT_MS / 1000} s " +
                                                    "after repeated failures"
                                            )
                                        } else {
                                            Log.w(
                                                TAG,
                                                "pairing failed: invalid pairing code " +
                                                    "(attempt $failedPairAttempts)"
                                            )
                                        }
                                        "401 Unauthorized" to
                                            """{"detail":"invalid pairing code"}"""
                                    }
                                }
                            }
                            status = result.first
                            responseBody = result.second
                        }
                    }
                    "/api/v1/state" -> when {
                        !authorized -> {
                            status = "401 Unauthorized"
                            responseBody = """{"detail":"invalid API key"}"""
                        }
                        method !in READ_METHODS -> {
                            status = METHOD_NOT_ALLOWED
                            responseBody = """{"detail":"method not allowed"}"""
                        }
                        else -> {
                            status = "200 OK"
                            responseBody = state.json()
                        }
                    }
                    "/api/v1/ble/setup" -> when {
                        !authorized -> {
                            status = "401 Unauthorized"
                            responseBody = """{"detail":"invalid API key"}"""
                        }
                        method != "POST" -> {
                            status = METHOD_NOT_ALLOWED
                            responseBody = """{"detail":"method not allowed"}"""
                        }
                        else -> {
                            val json = try {
                                if (body.isBlank()) JSONObject() else JSONObject(body)
                            } catch (_: Exception) {
                                null
                            }
                            if (json == null) {
                                status = "400 Bad Request"
                                responseBody = """{"detail":"malformed request"}"""
                            } else {
                                val connection = if (json.has("connection_unlock_enabled")) {
                                    json.optBoolean("connection_unlock_enabled", false)
                                } else {
                                    true
                                }
                                val proximity = json.optBoolean("proximity_unlock_enabled", false)
                                val ok = runCatching {
                                    onBleSetup(connection, proximity)
                                }.getOrDefault(false)
                                if (ok) {
                                    Log.i(
                                        TAG,
                                        "BLE setup applied connection=$connection proximity=$proximity"
                                    )
                                    status = "200 OK"
                                    responseBody = JSONObject()
                                        .put("ok", true)
                                        .put("connection_unlock_enabled", connection)
                                        .put("proximity_unlock_enabled", proximity)
                                        .toString()
                                } else {
                                    Log.w(TAG, "BLE setup failed")
                                    status = "500 Internal Server Error"
                                    responseBody = """{"detail":"BLE setup failed"}"""
                                }
                            }
                        }
                    }
                    "/api/v1/ble-secret" -> when {
                        !authorized -> {
                            status = "401 Unauthorized"
                            responseBody = """{"detail":"invalid API key"}"""
                        }
                        method !in READ_METHODS -> {
                            status = METHOD_NOT_ALLOWED
                            responseBody = """{"detail":"method not allowed"}"""
                        }
                        else -> {
                            // Read fresh per request; never log the value.
                            val secret = bleSecretHex()
                                .trim().lowercase(Locale.ROOT)
                            if (PROVISIONED_BLE_SECRET_HEX.matches(secret)) {
                                status = "200 OK"
                                responseBody = JSONObject()
                                    .put("ble_secret_hex", secret)
                                    .toString()
                            } else {
                                status = "404 Not Found"
                                responseBody =
                                    """{"detail":"ble secret not provisioned"}"""
                            }
                        }
                    }
                    "/api/v1/companion/provision" -> when {
                        !authorized -> {
                            status = "401 Unauthorized"
                            responseBody = """{"detail":"invalid API key"}"""
                        }
                        method != "POST" -> {
                            status = METHOD_NOT_ALLOWED
                            responseBody = """{"detail":"method not allowed"}"""
                        }
                        else -> {
                            // Public values only; log the outcome, never a value.
                            val json = try {
                                JSONObject(body)
                            } catch (_: Exception) {
                                null
                            }
                            if (json == null) {
                                status = "400 Bad Request"
                                responseBody = """{"detail":"malformed request"}"""
                            } else {
                                val provisionRequest = CompanionProvisionRequest(
                                    phoneIdHex = json.optString("phone_id_hex"),
                                    phoneIdentityPublicKeyHex =
                                        json.optString("phone_identity_public_key_hex"),
                                    relayPublicKeyHex = json.optString("relay_public_key_hex"),
                                    relayKeyEpoch = if (json.has("relay_key_epoch")) {
                                        json.optInt("relay_key_epoch", -1)
                                    } else {
                                        -1
                                    },
                                    relayHost = json.optString("relay_host"),
                                    relayPort = if (json.has("relay_port")) {
                                        json.optInt("relay_port", -1)
                                    } else {
                                        0
                                    },
                                    relayTls = json.optBoolean("relay_tls", false),
                                    syncEnabled = json.optBoolean("sync_enabled", false),
                                    localSyncEnabled = json.optBoolean("local_sync_enabled", false),
                                    // Only phones whose Android build can load
                                    // libsodium send this (Mobile 0.2.3+).
                                    envelopeV2Native = json.optBoolean("envelope_v2_native", false),
                                )
                                when (
                                    val outcome = runCatching {
                                        onCompanionProvision(provisionRequest)
                                    }.getOrNull()
                                ) {
                                    is CompanionProvisionOutcome.Applied -> {
                                        Log.i(
                                            TAG,
                                            "companion provisioning applied " +
                                                "epoch=${outcome.config.relayKeyEpoch}"
                                        )
                                        status = "200 OK"
                                        val body = JSONObject()
                                            .put("ok", true)
                                            .put("relay_key_epoch", outcome.config.relayKeyEpoch)
                                        companionIdentityHex()?.let { (scooterIdHex, publicKeyHex) ->
                                            body.put("scooter_id_hex", scooterIdHex)
                                            body.put("scooter_identity_public_key_hex", publicKeyHex)
                                        }
                                        responseBody = body.toString()
                                    }
                                    CompanionProvisionOutcome.RollbackRejected -> {
                                        Log.w(TAG, "companion provisioning rejected: epoch rollback")
                                        status = "409 Conflict"
                                        responseBody =
                                            """{"detail":"relay key epoch rollback rejected"}"""
                                    }
                                    is CompanionProvisionOutcome.Invalid -> {
                                        Log.w(
                                            TAG,
                                            "companion provisioning rejected: invalid ${outcome.field}"
                                        )
                                        status = "400 Bad Request"
                                        responseBody = JSONObject()
                                            .put("detail", "invalid ${outcome.field}")
                                            .toString()
                                    }
                                    null -> {
                                        Log.w(TAG, "companion provisioning failed")
                                        status = "500 Internal Server Error"
                                        responseBody = """{"detail":"provisioning failed"}"""
                                    }
                                }
                            }
                        }
                    }
                    else -> {
                        // Preserve the previous auth-before-404 ordering.
                        if (!authorized) {
                            status = "401 Unauthorized"
                            responseBody = """{"detail":"invalid API key"}"""
                        } else {
                            status = "404 Not Found"
                            responseBody = """{"detail":"not found"}"""
                        }
                    }
                }
                respond(it, status, responseBody, includeBody = !headRequest)
            } catch (error: HttpError) {
                respond(
                    it,
                    error.status,
                    error.body,
                    includeBody = !headRequest,
                    drain = true
                )
            } catch (error: SocketTimeoutException) {
                respond(
                    it,
                    "408 Request Timeout",
                    """{"detail":"request timeout"}""",
                    includeBody = !headRequest,
                    drain = true
                )
            } catch (error: Exception) {
                Log.w(TAG, "Request handling failed", error)
            }
        }
    }

    /**
     * Reads a CRLF/LF-terminated line, never buffering past [maxLength].
     * Returns null if the peer closed before sending anything.
     */
    private fun readLine(
        input: InputStream,
        maxLength: Int,
        deadlineNanos: Long,
        tooLongStatus: String
    ): String? {
        val buffer = ByteArrayOutputStream()
        while (true) {
            checkDeadline(deadlineNanos)
            val value = input.read()
            if (value == -1) {
                if (buffer.size() == 0) return null
                throw HttpError("400 Bad Request", """{"detail":"truncated request"}""")
            }
            if (value == '\n'.code) {
                return String(buffer.toByteArray(), Charsets.ISO_8859_1)
                    .removeSuffix("\r")
            }
            if (buffer.size() >= maxLength) {
                throw HttpError(tooLongStatus, """{"detail":"header line too long"}""")
            }
            buffer.write(value)
        }
    }

    private fun readHeaders(input: InputStream, deadlineNanos: Long): Map<String, String> {
        val headers = HashMap<String, String>()
        var count = 0
        while (true) {
            val line = readLine(
                input,
                MAX_HEADER_LINE_BYTES,
                deadlineNanos,
                "431 Request Header Fields Too Large"
            ) ?: throw HttpError("400 Bad Request", """{"detail":"truncated headers"}""")
            if (line.isEmpty()) return headers
            if (++count > MAX_HEADERS) {
                throw HttpError(
                    "431 Request Header Fields Too Large",
                    """{"detail":"too many headers"}"""
                )
            }
            val separator = line.indexOf(':')
            if (separator <= 0) {
                throw HttpError("400 Bad Request", """{"detail":"malformed header"}""")
            }
            val name = line.substring(0, separator).trim().lowercase(Locale.ROOT)
            val value = line.substring(separator + 1).trim()
            // Any duplicate Content-Length is a request-smuggling vector.
            if (name == "content-length" && headers.containsKey(name)) {
                throw HttpError(
                    "400 Bad Request",
                    """{"detail":"duplicate content-length"}"""
                )
            }
            headers[name] = value
        }
    }

    private fun readBody(
        input: InputStream,
        headers: Map<String, String>,
        deadlineNanos: Long
    ): String {
        if (headers.containsKey("transfer-encoding")) {
            throw HttpError(
                "400 Bad Request",
                """{"detail":"transfer-encoding not supported"}"""
            )
        }
        val rawLength = headers["content-length"] ?: return ""
        // Digits only: rejects signs, whitespace and other lenient forms.
        if (rawLength.isEmpty() || rawLength.any { it !in '0'..'9' }) {
            throw HttpError("400 Bad Request", """{"detail":"invalid content-length"}""")
        }
        // Reject before allocating: never size a buffer from an unbounded header.
        val length = rawLength.toLongOrNull()
            ?: throw HttpError("413 Payload Too Large", """{"detail":"request body too large"}""")
        if (length > MAX_BODY_BYTES) {
            throw HttpError("413 Payload Too Large", """{"detail":"request body too large"}""")
        }
        val body = ByteArray(length.toInt())
        var offset = 0
        while (offset < body.size) {
            checkDeadline(deadlineNanos)
            val read = input.read(body, offset, body.size - offset)
            if (read == -1) {
                throw HttpError("400 Bad Request", """{"detail":"truncated body"}""")
            }
            offset += read
        }
        return String(body, Charsets.UTF_8)
    }

    private fun checkDeadline(deadlineNanos: Long) {
        if (System.nanoTime() - deadlineNanos > 0) {
            throw HttpError("408 Request Timeout", """{"detail":"request timeout"}""")
        }
    }

    private fun respond(
        socket: Socket,
        status: String,
        body: String,
        includeBody: Boolean,
        drain: Boolean = false
    ) {
        try {
            val bytes = body.toByteArray(Charsets.UTF_8)
            val head = "HTTP/1.1 $status\r\n" +
                "Content-Type: application/json; charset=utf-8\r\n" +
                "Content-Length: ${bytes.size}\r\n" +
                "Connection: close\r\n\r\n"
            val out = socket.getOutputStream()
            out.write(head.toByteArray(Charsets.US_ASCII))
            if (includeBody) out.write(bytes)
            out.flush()
            if (drain) {
                // Half-close and consume what the client is still sending so
                // it can read the error response instead of getting an RST.
                try {
                    socket.shutdownOutput()
                } catch (_: Exception) {
                    // Already closed.
                }
                drainInput(socket)
            }
        } catch (error: Exception) {
            Log.w(TAG, "HTTP response failed", error)
        }
    }

    private fun drainInput(socket: Socket) {
        try {
            val previousTimeout = socket.soTimeout
            socket.soTimeout = if (readTimeoutMs > 0) {
                minOf(readTimeoutMs, DRAIN_TIMEOUT_MS)
            } else {
                DRAIN_TIMEOUT_MS
            }
            try {
                val input = socket.getInputStream()
                val scratch = ByteArray(1024)
                var total = 0
                while (total < MAX_DRAIN_BYTES) {
                    val read = input.read(scratch)
                    if (read == -1) break
                    total += read
                }
            } finally {
                socket.soTimeout = previousTimeout
            }
        } catch (_: Exception) {
            // Best effort: the connection is about to be closed.
        }
    }

    /**
     * Constant-time equality over fixed-length SHA-256 digests, so neither the
     * content nor the length of the expected secret leaks through timing.
     */
    private fun constantTimeEquals(supplied: String?, expected: String): Boolean {
        val a = MessageDigest.getInstance("SHA-256")
            .digest((supplied ?: "").toByteArray(Charsets.UTF_8))
        val b = MessageDigest.getInstance("SHA-256")
            .digest(expected.toByteArray(Charsets.UTF_8))
        return MessageDigest.isEqual(a, b)
    }

    private fun closeQuietly(closeable: Closeable?) {
        try {
            closeable?.close()
        } catch (_: Exception) {
            // Ignore: the connection is being discarded anyway.
        }
    }

    private fun namedThreadFactory(prefix: String): ThreadFactory {
        val counter = AtomicInteger(1)
        return ThreadFactory { runnable ->
            Thread(runnable, prefix + counter.getAndIncrement()).apply {
                isDaemon = true
            }
        }
    }

    private class HttpError(val status: String, val body: String) : Exception()

    companion object {
        private const val TAG = "OlaApiServer"
        private const val WORKER_THREADS = 4
        private const val QUEUE_CAPACITY = 16
        private const val READ_TIMEOUT_MS = 5_000
        private const val REQUEST_DEADLINE_NANOS = 10_000_000_000L
        private const val ACCEPT_ERROR_BACKOFF_MS = 250L
        private const val PAIRING_LOCKOUT_MS = 60_000L
        private const val DRAIN_TIMEOUT_MS = 250
        private const val MAX_DRAIN_BYTES = 64 * 1024
        private const val MAX_REQUEST_LINE_BYTES = 8 * 1024
        private const val MAX_HEADER_LINE_BYTES = 8 * 1024
        private const val MAX_HEADERS = 50
        private const val MAX_BODY_BYTES = 4 * 1024
        private const val METHOD_NOT_ALLOWED = "405 Method Not Allowed"
        private val READ_METHODS = setOf("GET", "HEAD")
        private val HTTP_VERSION = Regex("HTTP/\\d\\.\\d")
        private val PROVISIONED_BLE_SECRET_HEX = Regex("^[0-9a-f]{64}$")
    }
}
