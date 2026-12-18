package com.olaha.service

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import com.olaha.service.companion.CompanionConfig
import com.olaha.service.companion.CompanionProvisionOutcome
import com.olaha.service.companion.CompanionProvisionRequest
import org.junit.Test
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Exercises ApiServer over a real loopback socket so the HTTP parsing,
 * limits, concurrency, routing and pairing behaviour are covered together.
 */
class ApiServerTest {
    private var server: ApiServer? = null
    private var port: Int = 0
    private val pairingCode = AtomicReference(PAIRING_CODE)
    private val bleSecretHex = AtomicReference("")
    private val provisionRequest = AtomicReference<CompanionProvisionRequest?>(null)
    private val provisionOutcome = AtomicReference<CompanionProvisionOutcome>(
        CompanionProvisionOutcome.Invalid("unset")
    )
    private val bleSetupRequest = AtomicReference<Pair<Boolean, Boolean>?>(null)
    private val bleSetupResult = AtomicReference(true)

    @Before
    fun setUp() {
        startServer()
    }

    @After
    fun tearDown() {
        server?.stop()
        server = null
    }

    // --- routing and auth -------------------------------------------------

    @Test
    fun healthIsUnauthenticated() {
        val response = request("GET /api/v1/health HTTP/1.1")
        assertEquals("200 OK", response.status)
        assertTrue(response.body.contains("\"ok\":true"))
    }

    @Test
    fun healthRejectsDisallowedMethod() {
        assertEquals(
            "405 Method Not Allowed",
            request("POST /api/v1/health HTTP/1.1").status
        )
    }

    @Test
    fun stateRequiresApiKeyAndDoesNotLeakIt() {
        val missing = request("GET /api/v1/state HTTP/1.1")
        assertEquals("401 Unauthorized", missing.status)
        assertFalse("401 body leaked the API key", missing.body.contains(API_KEY))
        val wrong = request(
            "GET /api/v1/state HTTP/1.1",
            headers = mapOf("X-Api-Key" to "wrong")
        )
        assertEquals("401 Unauthorized", wrong.status)
        assertFalse("401 body leaked the API key", wrong.body.contains(API_KEY))
    }

    @Test
    fun stateWithApiKeyReturnsJson() {
        val response = request(
            "GET /api/v1/state HTTP/1.1",
            headers = mapOf("X-Api-Key" to API_KEY)
        )
        assertEquals("200 OK", response.status)
        assertTrue(response.body.contains("\"connected\""))
    }

    @Test
    fun bleSecretWithApiKeyReturnsProvisionedSecret() {
        bleSecretHex.set(BLE_SECRET_HEX)
        val response = request(
            "GET /api/v1/ble-secret HTTP/1.1",
            headers = mapOf("X-Api-Key" to API_KEY)
        )
        assertEquals("200 OK", response.status)
        assertEquals(
            """{"ble_secret_hex":"$BLE_SECRET_HEX"}""",
            response.body
        )
    }

    @Test
    fun bleSecretReturns404WhenNotProvisioned() {
        // The provider resets to "" in startServer, i.e. not provisioned.
        val response = request(
            "GET /api/v1/ble-secret HTTP/1.1",
            headers = mapOf("X-Api-Key" to API_KEY)
        )
        assertEquals("404 Not Found", response.status)
        assertEquals(
            """{"detail":"ble secret not provisioned"}""",
            response.body
        )
    }

    @Test
    fun bleSecretRequiresApiKeyAndDoesNotLeakIt() {
        bleSecretHex.set(BLE_SECRET_HEX)
        val missing = request("GET /api/v1/ble-secret HTTP/1.1")
        assertEquals("401 Unauthorized", missing.status)
        assertEquals("""{"detail":"invalid API key"}""", missing.body)
        assertFalse("401 body leaked the BLE secret", missing.body.contains(BLE_SECRET_HEX))
        val wrong = request(
            "GET /api/v1/ble-secret HTTP/1.1",
            headers = mapOf("X-Api-Key" to "wrong")
        )
        assertEquals("401 Unauthorized", wrong.status)
        assertEquals("""{"detail":"invalid API key"}""", wrong.body)
        assertFalse("401 body leaked the BLE secret", wrong.body.contains(BLE_SECRET_HEX))
    }

    @Test
    fun bleSecretRejectsNonReadMethods() {
        bleSecretHex.set(BLE_SECRET_HEX)
        val response = request(
            "POST /api/v1/ble-secret HTTP/1.1",
            headers = mapOf("X-Api-Key" to API_KEY)
        )
        assertEquals("405 Method Not Allowed", response.status)
        assertEquals("""{"detail":"method not allowed"}""", response.body)
        assertFalse("405 body leaked the BLE secret", response.body.contains(BLE_SECRET_HEX))
    }

    @Test
    fun bleSecretIsReadFreshPerRequestAndNormalizedToLowercase() {
        val headers = mapOf("X-Api-Key" to API_KEY)
        assertEquals(
            "404 Not Found",
            request("GET /api/v1/ble-secret HTTP/1.1", headers = headers).status
        )
        bleSecretHex.set(BLE_SECRET_HEX.uppercase())
        val provisioned = request("GET /api/v1/ble-secret HTTP/1.1", headers = headers)
        assertEquals("200 OK", provisioned.status)
        assertTrue(
            provisioned.body.contains("\"ble_secret_hex\":\"$BLE_SECRET_HEX\"")
        )
        bleSecretHex.set("")
        assertEquals(
            "404 Not Found",
            request("GET /api/v1/ble-secret HTTP/1.1", headers = headers).status
        )
    }

    @Test
    fun bleSecretReturns404WhenStoredValueIsMalformed() {
        // Malformed values are not a provisioned secret (see BleConfig) and
        // must not be echoed back to the phone.
        val malformed = "zz".repeat(32)
        bleSecretHex.set(malformed)
        val response = request(
            "GET /api/v1/ble-secret HTTP/1.1",
            headers = mapOf("X-Api-Key" to API_KEY)
        )
        assertEquals("404 Not Found", response.status)
        assertEquals(
            """{"detail":"ble secret not provisioned"}""",
            response.body
        )
        assertFalse("404 body leaked the stored value", response.body.contains(malformed))
    }

    @Test
    fun companionProvisionWithApiKeyAppliesAndReturnsEpoch() {
        provisionOutcome.set(
            CompanionProvisionOutcome.Applied(CompanionConfig(relayKeyEpoch = 3))
        )
        val body = """{"phone_id_hex":"$PROVISION_PHONE_ID","phone_identity_public_key_hex":"$PROVISION_PHONE_KEY","relay_public_key_hex":"$PROVISION_RELAY_KEY","relay_key_epoch":3,"relay_host":"relay.example.com","relay_port":443,"relay_tls":true,"sync_enabled":true,"local_sync_enabled":true}"""
        val response = request(
            "POST /api/v1/companion/provision HTTP/1.1",
            headers = mapOf(
                "X-Api-Key" to API_KEY,
                "Content-Type" to "application/json"
            ),
            body = body
        )

        assertEquals("200 OK", response.status)
        assertTrue(response.body.contains("\"relay_key_epoch\":3"))
        val captured = provisionRequest.get()!!
        assertEquals(PROVISION_PHONE_ID, captured.phoneIdHex)
        assertEquals(PROVISION_PHONE_KEY, captured.phoneIdentityPublicKeyHex)
        assertEquals(PROVISION_RELAY_KEY, captured.relayPublicKeyHex)
        assertEquals(3, captured.relayKeyEpoch)
        assertEquals("relay.example.com", captured.relayHost)
        assertEquals(443, captured.relayPort)
        assertTrue(captured.relayTls)
        assertTrue(captured.syncEnabled)
        assertTrue(captured.localSyncEnabled)
    }

    @Test
    fun bleSetupWithApiKeyAppliesRequestedFlags() {
        val response = request(
            "POST /api/v1/ble/setup HTTP/1.1",
            headers = mapOf(
                "X-Api-Key" to API_KEY,
                "Content-Type" to "application/json"
            ),
            body = """{"connection_unlock_enabled":true,"proximity_unlock_enabled":true}"""
        )

        assertEquals("200 OK", response.status)
        assertEquals(true to true, bleSetupRequest.get())
        assertTrue(response.body.contains("\"ok\":true"))
    }

    @Test
    fun bleSetupRequiresApiKeyAndPost() {
        val missing = request(
            "POST /api/v1/ble/setup HTTP/1.1",
            headers = mapOf("Content-Type" to "application/json"),
            body = """{"connection_unlock_enabled":true}"""
        )
        assertEquals("401 Unauthorized", missing.status)
        assertEquals(null, bleSetupRequest.get())

        val wrongMethod = request(
            "GET /api/v1/ble/setup HTTP/1.1",
            headers = mapOf("X-Api-Key" to API_KEY)
        )
        assertEquals("405 Method Not Allowed", wrongMethod.status)
        assertEquals(null, bleSetupRequest.get())

        val malformed = request(
            "POST /api/v1/ble/setup HTTP/1.1",
            headers = mapOf(
                "X-Api-Key" to API_KEY,
                "Content-Type" to "application/json"
            ),
            body = "not json"
        )
        assertEquals("400 Bad Request", malformed.status)
    }

    @Test
    fun bleSetupReportsFailure() {
        bleSetupResult.set(false)
        val response = request(
            "POST /api/v1/ble/setup HTTP/1.1",
            headers = mapOf(
                "X-Api-Key" to API_KEY,
                "Content-Type" to "application/json"
            ),
            body = """{"connection_unlock_enabled":true}"""
        )

        assertEquals("500 Internal Server Error", response.status)
    }

    @Test
    fun companionProvisionRequiresApiKey() {
        val body = """{"phone_id_hex":"$PROVISION_PHONE_ID","phone_identity_public_key_hex":"$PROVISION_PHONE_KEY","relay_public_key_hex":"$PROVISION_RELAY_KEY","relay_key_epoch":1}"""
        val missing = request(
            "POST /api/v1/companion/provision HTTP/1.1",
            headers = mapOf("Content-Type" to "application/json"),
            body = body
        )

        assertEquals("401 Unauthorized", missing.status)
        assertEquals("""{"detail":"invalid API key"}""", missing.body)
        assertEquals(null, provisionRequest.get())
    }

    @Test
    fun companionProvisionRejectsNonPost() {
        val response = request(
            "GET /api/v1/companion/provision HTTP/1.1",
            headers = mapOf("X-Api-Key" to API_KEY)
        )

        assertEquals("405 Method Not Allowed", response.status)
        assertEquals(null, provisionRequest.get())
    }

    @Test
    fun companionProvisionMapsRollbackAndInvalidOutcomes() {
        val headers = mapOf(
            "X-Api-Key" to API_KEY,
            "Content-Type" to "application/json"
        )
        val body = """{"phone_id_hex":"$PROVISION_PHONE_ID","phone_identity_public_key_hex":"$PROVISION_PHONE_KEY","relay_public_key_hex":"$PROVISION_RELAY_KEY","relay_key_epoch":1}"""

        provisionOutcome.set(CompanionProvisionOutcome.RollbackRejected)
        val rollback = request(
            "POST /api/v1/companion/provision HTTP/1.1",
            headers = headers,
            body = body
        )
        assertEquals("409 Conflict", rollback.status)
        assertTrue(rollback.body.contains("rollback"))

        provisionOutcome.set(CompanionProvisionOutcome.Invalid("phone_id_hex"))
        val invalid = request(
            "POST /api/v1/companion/provision HTTP/1.1",
            headers = headers,
            body = body
        )
        assertEquals("400 Bad Request", invalid.status)
        assertTrue(invalid.body.contains("phone_id_hex"))
        assertFalse("400 body leaked a value", invalid.body.contains(PROVISION_PHONE_ID))

        val malformed = request(
            "POST /api/v1/companion/provision HTTP/1.1",
            headers = headers,
            body = "not json"
        )
        assertEquals("400 Bad Request", malformed.status)
    }

    @Test
    fun unknownPathStillRequiresApiKey() {
        assertEquals("401 Unauthorized", request("GET /api/v1/nope HTTP/1.1").status)
        assertEquals(
            "404 Not Found",
            request(
                "GET /api/v1/nope HTTP/1.1",
                headers = mapOf("X-Api-Key" to API_KEY)
            ).status
        )
    }

    @Test
    fun headResponseHasHeadersButNoBody() {
        val response = request("HEAD /api/v1/health HTTP/1.1")
        assertEquals("200 OK", response.status)
        assertTrue("HEAD response must not include a body", response.body.isEmpty())
        assertTrue(
            "HEAD must keep Content-Length",
            (response.headers["content-length"]?.toIntOrNull() ?: 0) > 0
        )
    }

    // --- request line / header parsing ------------------------------------

    @Test
    fun malformedRequestLinesAreRejected() {
        assertEquals("400 Bad Request", sendRaw(ascii("GET /api/v1/health\r\n")).status)
        assertEquals(
            "400 Bad Request",
            sendRaw(ascii("GET  /api/v1/health HTTP/1.1\r\n")).status
        )
        assertEquals(
            "400 Bad Request",
            sendRaw(ascii("GET /api/v1/health HTTP/9\r\n")).status
        )
    }

    @Test
    fun oversizedRequestLineIsRejected() {
        // Exactly limit + 1 bytes and no newline, so all input is consumed
        // before the rejection.
        val payload = ascii("GET /") + ByteArray(8 * 1024 - 4) { 'a'.code.toByte() }
        assertEquals("400 Bad Request", sendRaw(payload).status)
    }

    @Test
    fun overlongHeaderLineIsRejected() {
        // Exactly the limit + 1 bytes and no newline: the server consumes all
        // of them before rejecting, so no unread data resets the connection.
        val payload = ascii("GET /api/v1/health HTTP/1.1\r\n") +
            ByteArray(8 * 1024 + 1) { 'a'.code.toByte() }
        assertEquals("431 Request Header Fields Too Large", sendRaw(payload).status)
    }

    @Test
    fun tooManyHeadersAreRejected() {
        val builder = StringBuilder("GET /api/v1/health HTTP/1.1\r\n")
        repeat(51) { builder.append("X-Header-").append(it).append(": v\r\n") }
        assertEquals(
            "431 Request Header Fields Too Large",
            sendRaw(ascii(builder.toString())).status
        )
    }

    // --- request body limits ---------------------------------------------

    @Test
    fun oversizedBodyIsRejectedBeforeReadingIt() {
        // Announce a body larger than the cap but send none: the server must
        // answer 413 from the header alone.
        val response = sendRaw(
            ascii(
                "POST /api/v1/pair HTTP/1.1\r\n" +
                    "Host: localhost\r\n" +
                    "Content-Length: 8192\r\n\r\n"
            )
        )
        assertEquals("413 Payload Too Large", response.status)
        assertTrue(response.body.contains("request body too large"))
    }

    @Test
    fun oversizedBodyWithPayloadStillGetsAnErrorResponse() {
        // The client really sends the body, so the server must drain it rather
        // than reset the connection before the client can read the 413.
        val response = request("POST /api/v1/pair HTTP/1.1", body = "x".repeat(8192))
        assertEquals("413 Payload Too Large", response.status)
        assertTrue(response.body.contains("request body too large"))
    }

    @Test
    fun bodySizeBoundaryIsEnforced() {
        // 4096 bytes are read (then rejected as invalid JSON by the pair route).
        val accepted = request("POST /api/v1/pair HTTP/1.1", body = " ".repeat(4096))
        assertNotEquals("413 Payload Too Large", accepted.status)
        assertEquals("401 Unauthorized", accepted.status)

        // 4097 is over the cap.
        val rejected = sendRaw(
            ascii("POST /api/v1/pair HTTP/1.1\r\nContent-Length: 4097\r\n\r\n")
        )
        assertEquals("413 Payload Too Large", rejected.status)
    }

    @Test
    fun invalidContentLengthsAreRejected() {
        assertEquals(
            "400 Bad Request",
            sendRaw(
                ascii("POST /api/v1/pair HTTP/1.1\r\nContent-Length: not-a-number\r\n\r\n")
            ).status
        )
        assertEquals(
            "400 Bad Request",
            sendRaw(
                ascii("POST /api/v1/pair HTTP/1.1\r\nContent-Length: +10\r\n\r\n")
            ).status
        )
        assertEquals(
            "400 Bad Request",
            sendRaw(
                ascii("POST /api/v1/pair HTTP/1.1\r\nContent-Length: -1\r\n\r\n")
            ).status
        )
    }

    @Test
    fun contentLengthOverflowIsTreatedAsTooLarge() {
        val response = sendRaw(
            ascii(
                "POST /api/v1/pair HTTP/1.1\r\n" +
                    "Content-Length: 999999999999999999999999999999\r\n\r\n"
            )
        )
        assertEquals("413 Payload Too Large", response.status)
    }

    @Test
    fun truncatedBodyIsRejected() {
        val response = exchange(
            ascii("POST /api/v1/pair HTTP/1.1\r\nContent-Length: 10\r\n\r\nabc"),
            shutdownOutput = true
        )
        assertEquals("400 Bad Request", response.status)
    }

    @Test
    fun transferEncodingIsRejected() {
        val response = sendRaw(
            ascii("POST /api/v1/pair HTTP/1.1\r\nTransfer-Encoding: chunked\r\n\r\n")
        )
        assertEquals("400 Bad Request", response.status)
    }

    @Test
    fun duplicateContentLengthIsRejected() {
        // Same value and conflicting value are both request-smuggling vectors.
        assertEquals(
            "400 Bad Request",
            sendRaw(
                ascii(
                    "POST /api/v1/pair HTTP/1.1\r\n" +
                        "Content-Length: 5\r\nContent-Length: 5\r\n\r\n"
                )
            ).status
        )
        assertEquals(
            "400 Bad Request",
            sendRaw(
                ascii(
                    "POST /api/v1/pair HTTP/1.1\r\n" +
                        "Content-Length: 5\r\nContent-Length: 6\r\n\r\n"
                )
            ).status
        )
    }

    // --- pairing ----------------------------------------------------------

    @Test
    fun pairRejectsWrongCode() {
        val response = pair("000000")
        assertEquals("401 Unauthorized", response.status)
        assertFalse("401 body leaked the API key", response.body.contains(API_KEY))
    }

    @Test
    fun pairAcceptsCorrectCodeOnlyOnce() {
        val first = pair(PAIRING_CODE)
        assertEquals("200 OK", first.status)
        assertTrue(first.body.contains(API_KEY))
        assertEquals("401 Unauthorized", pair(PAIRING_CODE).status)
    }

    @Test
    fun pairingLockoutAlsoBlocksTheCorrectCode() {
        repeat(5) {
            assertEquals("401 Unauthorized", pair("000000").status)
        }
        assertEquals("429 Too Many Requests", pair(PAIRING_CODE).status)
    }

    @Test
    fun pairingReturns500WhenRotationCannotBePersisted() {
        startServer(consumePairingCode = { false })

        val response = pair(PAIRING_CODE)

        assertEquals("500 Internal Server Error", response.status)
        assertFalse("500 body leaked the API key", response.body.contains(API_KEY))
        // The old code was not rotated, so a retry reaches the same failure.
        assertEquals("500 Internal Server Error", pair(PAIRING_CODE).status)
    }

    @Test
    fun oldCodeIsRejectedAfterPairingWithRealManager() {
        val store = FakePairingCodeStore()
        val codes = listOf("111111", "222222", "333333").iterator()
        val manager = PairingCodeManager(store) { codes.next() }
        startServer(
            pairingCodeSource = { manager.currentCode() ?: "" },
            consumePairingCode = { manager.consume() != null }
        )

        val first = manager.currentCode()!!
        assertEquals("200 OK", pair(first).status)

        val rotated = manager.currentCode()!!
        assertNotEquals(first, rotated)
        assertEquals("401 Unauthorized", pair(first).status)
        assertEquals("200 OK", pair(rotated).status)
        assertEquals("401 Unauthorized", pair(rotated).status)
    }

    @Test
    fun concurrentCorrectCodePairsExactlyOnce() {
        val store = FakePairingCodeStore()
        val counter = AtomicInteger(200000)
        val manager = PairingCodeManager(store) { counter.incrementAndGet().toString() }
        startServer(
            pairingCodeSource = { manager.currentCode() ?: "" },
            consumePairingCode = { manager.consume() != null }
        )
        val code = manager.currentCode()!!
        val start = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(2)
        try {
            val futures = (1..2).map {
                pool.submit(Callable {
                    start.await()
                    pair(code).status
                })
            }
            start.countDown()
            val statuses = futures.map { it.get(10, TimeUnit.SECONDS) }
            assertEquals(
                "exactly one request may pair: $statuses",
                1,
                statuses.count { it == "200 OK" }
            )
            assertEquals(
                "the loser must be rejected: $statuses",
                1,
                statuses.count { it == "401 Unauthorized" }
            )
        } finally {
            pool.shutdownNow()
        }
    }

    // --- timeouts, resilience and concurrency -----------------------------

    @Test
    fun slowClientIsTimedOut() {
        startServer(readTimeoutMs = 100, requestDeadlineNanos = 5_000_000_000L)
        Socket("127.0.0.1", port).use { socket ->
            socket.soTimeout = 3_000
            socket.getOutputStream().apply {
                write(ascii("GET /api/v1/health HTTP/1.1\r\n"))
                flush()
            }
            assertEquals(
                "408 Request Timeout",
                readResponse(BufferedInputStream(socket.getInputStream())).status
            )
        }
    }

    @Test
    fun absoluteRequestDeadlineIsEnforced() {
        startServer(readTimeoutMs = 1_000, requestDeadlineNanos = 150_000_000L)
        Socket("127.0.0.1", port).use { socket ->
            socket.soTimeout = 3_000
            val out = socket.getOutputStream()
            out.write(ascii("GET "))
            out.flush()
            Thread.sleep(250)
            out.write(ascii("/api/v1/health HTTP/1.1\r\n"))
            out.flush()
            assertEquals(
                "408 Request Timeout",
                readResponse(BufferedInputStream(socket.getInputStream())).status
            )
        }
    }

    @Test
    fun serverStillServesAfterAnError() {
        assertEquals("400 Bad Request", sendRaw(ascii("GET /api/v1/health\r\n")).status)
        assertEquals("200 OK", request("GET /api/v1/health HTTP/1.1").status)
    }

    @Test
    fun saturatedServerRefusesConnectionsThenRecovers() {
        val held = (1..25).map {
            Socket("127.0.0.1", port).apply { soTimeout = 100 }
        }
        try {
            Thread.sleep(400)
            var refused = 0
            for (socket in held) {
                try {
                    if (socket.getInputStream().read() == -1) refused++
                } catch (_: SocketTimeoutException) {
                    // Accepted and waiting for a request: a permit is held.
                }
            }
            assertTrue("expected refused connections, got $refused", refused >= 5)
        } finally {
            held.forEach { it.close() }
        }
        awaitHealthy()
    }

    // --- helpers ----------------------------------------------------------

    private fun startServer(
        readTimeoutMs: Int = 5_000,
        requestDeadlineNanos: Long = 10_000_000_000L,
        onReady: () -> Unit = {},
        pairingCodeSource: () -> String = { pairingCode.get() },
        consumePairingCode: () -> Boolean = {
            pairingCode.set(ROTATED_PAIRING_CODE)
            true
        },
        bleSecretHexSource: () -> String = { bleSecretHex.get() },
        onCompanionProvision: (
            (CompanionProvisionRequest) -> CompanionProvisionOutcome
        ) = { provisionRequest.set(it); provisionOutcome.get() },
        onBleSetup: (Boolean, Boolean) -> Boolean = { connection, proximity ->
            bleSetupRequest.set(connection to proximity)
            bleSetupResult.get()
        }
    ) {
        server?.stop()
        server = null
        pairingCode.set(PAIRING_CODE)
        bleSecretHex.set("")
        provisionRequest.set(null)
        provisionOutcome.set(CompanionProvisionOutcome.Invalid("unset"))
        bleSetupRequest.set(null)
        bleSetupResult.set(true)
        port = ServerSocket(0).use { it.localPort }
        val ready = CountDownLatch(1)
        val started = ApiServer(
            state = StateStore(),
            apiKey = API_KEY,
            pairingCode = pairingCodeSource,
            consumePairingCode = consumePairingCode,
            bleSecretHex = bleSecretHexSource,
            onBleSetup = onBleSetup,
            onCompanionProvision = onCompanionProvision,
            onReady = {
                ready.countDown()
                onReady()
            },
            port = port,
            readTimeoutMs = readTimeoutMs,
            requestDeadlineNanos = requestDeadlineNanos
        )
        started.start()
        assertTrue("server did not start listening", ready.await(5, TimeUnit.SECONDS))
        server = started
    }

    private fun awaitHealthy(timeoutMs: Long = 5_000) {
        val deadline = System.currentTimeMillis() + timeoutMs
        var last: Exception? = null
        while (System.currentTimeMillis() < deadline) {
            try {
                if (request("GET /api/v1/health HTTP/1.1").status == "200 OK") return
            } catch (error: Exception) {
                last = error
            }
            Thread.sleep(50)
        }
        fail("server did not recover after saturation: $last")
    }

    private fun pair(code: String): Response = request(
        "POST /api/v1/pair HTTP/1.1",
        headers = mapOf("Content-Type" to "application/json"),
        body = """{"code":"$code"}"""
    )

    private data class Response(
        val status: String,
        val headers: Map<String, String>,
        val body: String
    )

    private fun request(
        requestLine: String,
        headers: Map<String, String> = emptyMap(),
        body: String = ""
    ): Response {
        val bodyBytes = body.toByteArray(Charsets.UTF_8)
        val builder = StringBuilder()
        builder.append(requestLine).append("\r\n")
        headers.forEach { (name, value) ->
            builder.append(name).append(": ").append(value).append("\r\n")
        }
        builder.append("Content-Length: ").append(bodyBytes.size).append("\r\n")
        builder.append("\r\n")
        return exchange(ascii(builder.toString()) + bodyBytes)
    }

    private fun sendRaw(payload: ByteArray): Response = exchange(payload)

    private fun exchange(payload: ByteArray, shutdownOutput: Boolean = false): Response {
        Socket("127.0.0.1", port).use { socket ->
            socket.soTimeout = 5_000
            socket.getOutputStream().apply {
                write(payload)
                flush()
                if (shutdownOutput) socket.shutdownOutput()
            }
            return readResponse(BufferedInputStream(socket.getInputStream()))
        }
    }

    private fun readResponse(input: InputStream): Response {
        val statusLine = readLine(input) ?: error("empty response")
        val parts = statusLine.split(' ', limit = 3)
        val status = if (parts.size >= 3) "${parts[1]} ${parts[2]}" else statusLine
        val headers = mutableMapOf<String, String>()
        while (true) {
            val line = readLine(input) ?: break
            if (line.isEmpty()) break
            val separator = line.indexOf(':')
            if (separator > 0) {
                headers[line.substring(0, separator).trim().lowercase()] =
                    line.substring(separator + 1).trim()
            }
        }
        val length = headers["content-length"]?.toIntOrNull() ?: 0
        val body = ByteArray(length)
        var offset = 0
        while (offset < length) {
            val read = input.read(body, offset, length - offset)
            if (read == -1) break
            offset += read
        }
        return Response(status, headers, String(body, 0, offset, Charsets.UTF_8))
    }

    private fun readLine(input: InputStream): String? {
        val buffer = ByteArrayOutputStream()
        while (true) {
            val value = input.read()
            if (value == -1) {
                if (buffer.size() == 0) return null
                return String(buffer.toByteArray(), Charsets.ISO_8859_1)
            }
            if (value == '\n'.code) {
                return String(buffer.toByteArray(), Charsets.ISO_8859_1).removeSuffix("\r")
            }
            buffer.write(value)
        }
    }

    private fun ascii(value: String): ByteArray = value.toByteArray(Charsets.US_ASCII)

    companion object {
        private const val API_KEY = "test-api-key"
        private const val PAIRING_CODE = "123456"
        private const val ROTATED_PAIRING_CODE = "654321"
        private val BLE_SECRET_HEX = "0123456789abcdef".repeat(4)
        private val PROVISION_PHONE_ID = "ffeeddccbbaa99887766554433221100"
        private val PROVISION_PHONE_KEY = "11".repeat(32)
        private val PROVISION_RELAY_KEY = "22".repeat(32)
    }
}
