package com.olaha.service.ble

import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothGattServer
import android.bluetooth.BluetoothGattServerCallback
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.bluetooth.le.BluetoothLeAdvertiser
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.ParcelUuid
import android.util.Log
import java.nio.ByteBuffer
import java.util.UUID

/** Live vehicle interlock inputs, snapshotted by the service at decision time. */
data class BleVehicleSnapshot(
    val locked: Boolean?,
    val speedKmh: Double?,
    val vehicleState: String?,
    val canFresh: Boolean
)

/**
 * What this head unit's Bluetooth stack can do, probed at controller start.
 * Head units vary widely; advertising/scanning features degrade to recorded
 * errors (see [BleUnlockStatus.lastError]) rather than crashes when a
 * capability is missing.
 */
data class BleCapabilities(
    val adapterPresent: Boolean,
    val adapterEnabled: Boolean,
    val leAdvertiserPresent: Boolean,
    val multipleAdvertisementSupported: Boolean,
    val le2mPhySupported: Boolean,
    val leCodedPhySupported: Boolean,
    val leExtendedAdvertisingSupported: Boolean
) {
    fun summary(): String =
        "adapter=${if (adapterPresent) "present" else "absent"}" +
            ", enabled=${if (adapterEnabled) "yes" else "no"}" +
            ", leAdvertiser=${if (leAdvertiserPresent) "yes" else "no"}" +
            ", multiAdvert=${yesNo(multipleAdvertisementSupported)}" +
            ", le2m=${yesNo(le2mPhySupported)}" +
            ", codedPhy=${yesNo(leCodedPhySupported)}" +
            ", extAdvert=${yesNo(leExtendedAdvertisingSupported)}"

    private fun yesNo(value: Boolean): String = if (value) "yes" else "no"

    companion object {
        val UNAVAILABLE = BleCapabilities(
            adapterPresent = false,
            adapterEnabled = false,
            leAdvertiserPresent = false,
            multipleAdvertisementSupported = false,
            le2mPhySupported = false,
            leCodedPhySupported = false,
            leExtendedAdvertisingSupported = false
        )
    }
}

/** The most recent unlock request the controller evaluated. */
data class BleLastRequest(
    val source: UnlockSource,
    val atMs: Long,
    /** Null when authentication failed before the gate was consulted. */
    val gateDecision: UnlockGateDecision?,
    val authOk: Boolean,
    /** Null when the actuator was never reached. */
    val actuatorResult: UnlockActuatorResult?,
    val resultCode: Int
)

/** Immutable snapshot of everything MainActivity shows about BLE unlock. */
data class BleUnlockStatus(
    val capabilities: BleCapabilities,
    val connectionEnabled: Boolean,
    val proximityEnabled: Boolean,
    /** Boolean only — the secret itself is never copied into status or logs. */
    val secretProvisioned: Boolean,
    val gattServerOpen: Boolean,
    val advertising: Boolean,
    val scanning: Boolean,
    val lastError: String?,
    val lastRequest: BleLastRequest?,
    val consecutiveAuthFailures: Int,
    val lastResultCode: Int
)

/**
 * Android glue for the experimental BLE unlock feature (Phase 2: real
 * binder actuation via [BinderUnlockActuator]).
 *
 * Owns, each behind its own default-off toggle: the connection-unlock GATT
 * server + advertising, and the proximity scanner. Every entry point is
 * contained: failures are recorded in [status] (and logged without secrets,
 * proofs or tokens) and never thrown into `TelemetryService`, so telemetry
 * keeps running whatever Bluetooth does. Actuator bind/lookup/command
 * failures surface here as status `lastError` plus result code 7
 * ([RESULT_VEHICLE_COMMAND_FAILED]); they never crash the controller.
 *
 * Threading: GATT/scan callbacks arrive on binder threads and must not
 * block; they only post work to a dedicated [HandlerThread] (`OlaBleUnlock`),
 * *not* the main looper. That handler thread performs parsing,
 * verification, gate evaluation and actuation, and sends GATT
 * responses/notifications. Blocking in the actuator (bind latch plus up to
 * 8 s lock-state confirmation polling fresh, or 20 s when CAN was stale
 * at dispatch and the vehicle must wake first, in [BinderUnlockActuator]) is
 * acceptable precisely because this is a dedicated thread; the Android
 * main thread is never blocked. The handler thread lives for the
 * controller's lifetime (the service owns one controller per process);
 * [stop] drops pending callbacks but does not quit it, so [restart] can
 * reuse it.
 *
 * Result codes (see [UnlockResultCodes]): actuator
 * [UnlockActuatorResult.CONFIRMED] /
 * [UnlockActuatorResult.DISPATCHED_UNCONFIRMED] map to 1 (accepted);
 * [UnlockActuatorResult.FAILED] to 7 (vehicle command failed);
 * [UnlockActuatorResult.NOT_IMPLEMENTED] stays 5 (binder actuator never
 * returns it — compatibility only).
 *
 * Lifecycle: [start]/[stop]/[restart] are idempotent and `@Synchronized`.
 * [start] reloads [BleConfig] from its own prefs, so a restart issued via
 * `TelemetryService.ACTION_RESTART_BLE_UNLOCK` picks up new settings. The
 * [UnlockGate] instance (rate-limit/lockout state) deliberately survives
 * restarts so a settings restart cannot be used to bypass a lockout.
 * [stop] also closes the actuator (unbinds the vehicle-parser service,
 * guarded); the next request lazily rebinds.
 */
class BleUnlockController(
    context: Context,
    private val vehicleSnapshot: () -> BleVehicleSnapshot,
    private val actuator: VehicleUnlockActuator = BinderUnlockActuator(
        context = context,
        lockedProvider = { vehicleSnapshot().locked },
        // Sampled by the actuator at dispatch to select the confirmation
        // window (8 s fresh CAN / 20 s stale CAN for vehicle wake).
        canFreshProvider = { vehicleSnapshot().canFresh }
    ),
    private val clockMs: () -> Long = { System.currentTimeMillis() }
) {
    private val appContext: Context = context.applicationContext
    private val handlerThread = HandlerThread("OlaBleUnlock").apply { start() }
    private val handler = Handler(handlerThread.looper)
    private val gate = UnlockGate()
    private val authenticator = ConnectionAuthenticator()

    @Volatile private var started = false
    @Volatile private var currentConfig: BleConfig = BleConfig()
    @Volatile private var configStore: BleConfigStore? = null
    @Volatile private var secretBytesCache: ByteArray? = null
    @Volatile private var lastCapabilities: BleCapabilities = probeCapabilities()
    @Volatile private var gattServerOpen = false
    @Volatile private var advertising = false
    @Volatile private var scanning = false
    @Volatile private var lastError: String? = null
    @Volatile private var lastRequest: BleLastRequest? = null
    @Volatile private var lastResultCode: Int = RESULT_IDLE
    @Volatile private var lastProximityCounterValue: Long = 0L

    /** Last authenticated proximity sample, for departure lock. */
    @Volatile private var lastProximitySampleMs = 0L

    /** After a lock: no proximity unlock until the phone has been away once. */
    @Volatile private var proximitySuppressed = false

    /** One departure-lock attempt per absence. */
    @Volatile private var departureLockAttempted = false

    /**
     * Dwell acquisition diagnostics: when the current run of valid-token
     * samples started and how many have been seen, so the log can say how
     * long proximity unlock actually took to trigger.
     */
    @Volatile private var dwellRunStartMs = 0L
    @Volatile private var dwellSampleCount = 0
    @Volatile private var lastDwellSampleMs = 0L

    /** Periodic departure check, running only while proximity scanning. */
    private val proximityDepartureCheck = object : Runnable {
        override fun run() {
            checkProximityDeparture()
            if (scanning) handler.postDelayed(this, ProximityDeparturePolicy.CHECK_INTERVAL_MS)
        }
    }

    @Volatile private var gattServer: BluetoothGattServer? = null
    @Volatile private var statusCharacteristic: BluetoothGattCharacteristic? = null
    private var proximityGate = ProximityGate()
    private var advertiseCallback: AdvertiseCallback? = null
    private var scanCallback: ScanCallback? = null
    private val subscribedDevices = mutableSetOf<BluetoothDevice>()

    /** Current status snapshot for MainActivity; safe to call from any thread. */
    fun status(): BleUnlockStatus {
        val config = currentConfig
        return BleUnlockStatus(
            capabilities = lastCapabilities,
            connectionEnabled = config.connectionUnlockEnabled,
            proximityEnabled = config.proximityUnlockEnabled,
            secretProvisioned = secretBytesCache != null,
            gattServerOpen = gattServerOpen,
            advertising = advertising,
            scanning = scanning,
            lastError = lastError,
            lastRequest = lastRequest,
            consecutiveAuthFailures = gate.consecutiveAuthFailures(),
            lastResultCode = lastResultCode
        )
    }

    /**
     * Reloads config and starts whichever toggles are on. A feature whose
     * secret is missing is not started and the reason is recorded; the other
     * feature (if any) still starts. No-op when already started.
     */
    @Synchronized
    fun start() {
        if (started) return
        started = true
        try {
            val store = BleConfigStore(appContext)
            val config = store.load()
            configStore = store
            currentConfig = config
            secretBytesCache = config.secretBytes()
            lastProximityCounterValue = config.lastProximityCounter
            proximityGate = ProximityGate(config.proximityRssiThresholdDbm)
            lastCapabilities = probeCapabilities()

            if (!config.connectionUnlockEnabled && !config.proximityUnlockEnabled) {
                Log.i(TAG, "BLE unlock disabled (both toggles off); nothing started")
                return
            }
            val secretMissing = secretBytesCache == null
            if (secretMissing) {
                recordError(
                    "BLE secret not provisioned; BLE unlock features not started"
                )
                return
            }
            if (config.connectionUnlockEnabled) {
                openGattServer()
                startAdvertisingInternal()
            }
            if (config.proximityUnlockEnabled) {
                startScanningInternal()
                handler.removeCallbacks(proximityDepartureCheck)
                handler.postDelayed(
                    proximityDepartureCheck,
                    ProximityDeparturePolicy.CHECK_INTERVAL_MS
                )
            }
            Log.i(
                TAG,
                "BLE unlock started: connection=${config.connectionUnlockEnabled} " +
                    "proximity=${config.proximityUnlockEnabled} " +
                    "gattOpen=$gattServerOpen advertising=$advertising scanning=$scanning"
            )
        } catch (error: SecurityException) {
            recordError("BLE unlock failed to start (permission): ${error.message}")
        } catch (error: Exception) {
            recordError("BLE unlock failed to start: ${error.message}")
        }
    }

    /** Stops advertising/scanning, closes the GATT server, drops secrets and nonces. */
    @Synchronized
    fun stop() {
        started = false
        try {
            stopAdvertisingInternal()
            stopScanningInternal()
        } catch (error: Exception) {
            recordError("BLE unlock stop (advertise/scan): ${error.message}")
        }
        try {
            gattServer?.close()
        } catch (error: Exception) {
            recordError("BLE GATT server close failed: ${error.message}")
        }
        gattServer = null
        gattServerOpen = false
        advertising = false
        scanning = false
        synchronized(subscribedDevices) { subscribedDevices.clear() }
        authenticator.clearAllChallenges()
        secretBytesCache?.fill(0)
        secretBytesCache = null
        try {
            // Unbind the vehicle-parser service. Guarded: a close failure is
            // recorded, never thrown into the telemetry service.
            actuator.close()
        } catch (error: Exception) {
            recordError("BLE unlock actuator close failed: ${error.message}")
        }
        handler.removeCallbacksAndMessages(null)
    }

    /** [stop] then [start]; used when settings change. Reloads prefs. */
    @Synchronized
    fun restart() {
        stop()
        start()
    }

    fun probeCapabilities(): BleCapabilities {
        val manager = runCatching {
            appContext.getSystemService(BluetoothManager::class.java)
        }.getOrNull() ?: return BleCapabilities.UNAVAILABLE
        val adapter = runCatching { manager.adapter }.getOrNull()
            ?: return BleCapabilities.UNAVAILABLE
        return BleCapabilities(
            adapterPresent = true,
            adapterEnabled = runCatching { adapter.isEnabled }.getOrDefault(false),
            leAdvertiserPresent = runCatching { adapter.bluetoothLeAdvertiser != null }
                .getOrDefault(false),
            multipleAdvertisementSupported =
                runCatching { adapter.isMultipleAdvertisementSupported }.getOrDefault(false),
            // isLe2MPhySupported/isLeCodedPhySupported/isLeExtendedAdvertisingSupported
            // are API 26+; minSdk is 29, so no guard is needed.
            le2mPhySupported = runCatching { adapter.isLe2MPhySupported }.getOrDefault(false),
            leCodedPhySupported = runCatching { adapter.isLeCodedPhySupported }
                .getOrDefault(false),
            leExtendedAdvertisingSupported =
                runCatching { adapter.isLeExtendedAdvertisingSupported }.getOrDefault(false)
        )
    }

    // --- GATT server ------------------------------------------------------

    private fun openGattServer() {
        val manager = appContext.getSystemService(BluetoothManager::class.java)
        val adapter = manager?.adapter
        if (adapter == null) {
            recordError("Bluetooth adapter not present; GATT server not opened")
            return
        }
        if (!adapter.isEnabled) {
            recordError("Bluetooth is off; GATT server not opened")
            return
        }
        val server = try {
            manager.openGattServer(appContext, serverCallback)
        } catch (error: SecurityException) {
            // Missing BLUETOOTH_CONNECT on API 31+, or equivalent.
            recordError("GATT server blocked (permission): ${error.message}")
            null
        } catch (error: Exception) {
            recordError("GATT server open failed: ${error.message}")
            null
        }
        gattServer = server
        gattServerOpen = server != null
        if (server == null) return
        try {
            server.addService(buildGattService())
        } catch (error: Exception) {
            recordError("GATT service add failed: ${error.message}")
        }
    }

    private fun buildGattService(): BluetoothGattService {
        val challengeChar = BluetoothGattCharacteristic(
            CHALLENGE_UUID,
            BluetoothGattCharacteristic.PROPERTY_READ,
            BluetoothGattCharacteristic.PERMISSION_READ
        )
        val commandChar = BluetoothGattCharacteristic(
            COMMAND_UUID,
            BluetoothGattCharacteristic.PROPERTY_WRITE,
            BluetoothGattCharacteristic.PERMISSION_WRITE
        )
        val statusChar = BluetoothGattCharacteristic(
            STATUS_UUID,
            BluetoothGattCharacteristic.PROPERTY_READ or
                BluetoothGattCharacteristic.PROPERTY_NOTIFY,
            BluetoothGattCharacteristic.PERMISSION_READ
        )
        val cccd = BluetoothGattDescriptor(
            CCCD_UUID,
            BluetoothGattDescriptor.PERMISSION_READ or
                BluetoothGattDescriptor.PERMISSION_WRITE
        )
        @Suppress("DEPRECATION")
        cccd.value = BluetoothGattDescriptor.DISABLE_NOTIFICATION_VALUE
        statusChar.addDescriptor(cccd)
        statusCharacteristic = statusChar
        @Suppress("DEPRECATION")
        statusChar.value = byteArrayOf(lastResultCode.toByte())

        return BluetoothGattService(GATT_SERVICE_UUID, BluetoothGattService.SERVICE_TYPE_PRIMARY)
            .also { service ->
                service.addCharacteristic(challengeChar)
                service.addCharacteristic(commandChar)
                service.addCharacteristic(statusChar)
            }
    }

    private val serverCallback = object : BluetoothGattServerCallback() {
        override fun onConnectionStateChange(
            device: BluetoothDevice,
            status: Int,
            newState: Int
        ) {
            handler.post {
                try {
                    when (newState) {
                        BluetoothProfile.STATE_CONNECTED -> {
                            // Fresh nonce per device on connect; a challenge
                            // read replaces it again (latest read wins).
                            authenticator.issueChallenge(device.address)
                        }
                        BluetoothProfile.STATE_DISCONNECTED -> {
                            authenticator.clearChallenge(device.address)
                            synchronized(subscribedDevices) { subscribedDevices.remove(device) }
                        }
                    }
                } catch (error: Exception) {
                    recordError("BLE connection handling failed: ${error.message}")
                }
            }
        }

        override fun onCharacteristicReadRequest(
            device: BluetoothDevice,
            requestId: Int,
            offset: Int,
            characteristic: BluetoothGattCharacteristic
        ) {
            handler.post {
                var responded = false
                try {
                    responded = when (characteristic.uuid) {
                        CHALLENGE_UUID -> {
                            val nonce = authenticator.issueChallenge(device.address)
                            sendResponseChunk(device, requestId, offset, nonce)
                        }
                        STATUS_UUID -> sendResponseChunk(
                            device,
                            requestId,
                            offset,
                            byteArrayOf(lastResultCode.toByte())
                        )
                        else -> {
                            gattServer?.sendResponse(
                                device, requestId, BluetoothGatt.GATT_FAILURE, 0, null
                            ) ?: false
                        }
                    }
                } catch (error: Exception) {
                    recordError("BLE read failed: ${error.message}")
                    if (!responded) {
                        runCatching {
                            gattServer?.sendResponse(
                                device, requestId, BluetoothGatt.GATT_FAILURE, 0, null
                            )
                        }
                    }
                }
            }
        }

        override fun onCharacteristicWriteRequest(
            device: BluetoothDevice,
            requestId: Int,
            characteristic: BluetoothGattCharacteristic,
            preparedWrite: Boolean,
            responseNeeded: Boolean,
            offset: Int,
            value: ByteArray
        ) {
            handler.post {
                handleCommandWrite(device, requestId, characteristic, responseNeeded, value)
            }
        }

        override fun onDescriptorWriteRequest(
            device: BluetoothDevice,
            requestId: Int,
            descriptor: BluetoothGattDescriptor,
            preparedWrite: Boolean,
            responseNeeded: Boolean,
            offset: Int,
            value: ByteArray
        ) {
            handler.post {
                try {
                    if (descriptor.uuid == CCCD_UUID) {
                        synchronized(subscribedDevices) {
                            if (BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                                    .contentEquals(value)
                            ) {
                                subscribedDevices.add(device)
                            } else {
                                subscribedDevices.remove(device)
                            }
                        }
                    }
                    if (responseNeeded) {
                        gattServer?.sendResponse(
                            device, requestId, BluetoothGatt.GATT_SUCCESS, offset, value
                        )
                    }
                } catch (error: Exception) {
                    recordError("BLE descriptor write failed: ${error.message}")
                }
            }
        }
    }

    /**
     * Handles one command-characteristic write on the handler thread:
     * parse, consume nonce + verify proof, record the auth outcome with the
     * gate, evaluate the gate, then (only when allowed) actuate. The write
     * response carries 1 result-code byte and still reports GATT_SUCCESS at
     * the transport level, per protocol; malformed payloads are not counted
     * as auth failures (no proof was presented), but they do consume nothing
     * either — the nonce is only consumed when a well-formed proof arrives.
     */
    private fun handleCommandWrite(
        device: BluetoothDevice,
        requestId: Int,
        characteristic: BluetoothGattCharacteristic,
        responseNeeded: Boolean,
        value: ByteArray
    ) {
        var responded = false
        try {
            if (characteristic.uuid != COMMAND_UUID) {
                if (responseNeeded) {
                    responded = gattServer?.sendResponse(
                        device, requestId, BluetoothGatt.GATT_FAILURE, 0, null
                    ) ?: false
                }
                return
            }
            val nowMs = clockMs()
            val code: Int
            val command = if (value.size == COMMAND_PAYLOAD_SIZE) value[0] else null
            if (command != COMMAND_UNLOCK && command != COMMAND_LOCK) {
                code = RESULT_MALFORMED
                lastResultCode = code
                lastRequest = BleLastRequest(
                    source = UnlockSource.CONNECTION,
                    atMs = nowMs,
                    gateDecision = null,
                    authOk = false,
                    actuatorResult = null,
                    resultCode = code
                )
            } else {
                val proof = value.copyOfRange(1, COMMAND_PAYLOAD_SIZE)
                val lock = command == COMMAND_LOCK
                val authOk = authenticator.verifyAndConsume(
                    device.address, secretBytesCache, proof, lock = lock
                )
                if (!authOk) {
                    gate.recordAuthFailure(nowMs)
                    code = RESULT_AUTH_FAILED
                    lastResultCode = code
                    lastRequest = BleLastRequest(
                        source = UnlockSource.CONNECTION,
                        atMs = nowMs,
                        gateDecision = null,
                        authOk = false,
                        actuatorResult = null,
                        resultCode = code
                    )
                } else {
                    gate.recordAuthSuccess()
                    code = if (lock) {
                        evaluateAndLock(UnlockSource.CONNECTION, nowMs, authOk = true)
                    } else {
                        evaluateAndActuate(UnlockSource.CONNECTION, nowMs, authOk = true)
                    }
                }
            }
            notifyStatus(code, device)
            if (responseNeeded) {
                responded = gattServer?.sendResponse(
                    device,
                    requestId,
                    BluetoothGatt.GATT_SUCCESS,
                    0,
                    byteArrayOf(code.toByte())
                ) ?: false
            }
        } catch (error: Exception) {
            recordError("BLE command handling failed: ${error.message}")
            if (responseNeeded && !responded) {
                runCatching {
                    gattServer?.sendResponse(
                        device,
                        requestId,
                        BluetoothGatt.GATT_SUCCESS,
                        0,
                        byteArrayOf(RESULT_MALFORMED.toByte())
                    )
                }
            }
        }
    }

    /**
     * Runs the gate for an authenticated request and, when allowed, the
     * actuator. Records [lastRequest]/[lastResultCode] and returns the
     * protocol result code. Shared by the connection and proximity paths.
     */
    private fun evaluateAndActuate(source: UnlockSource, nowMs: Long, authOk: Boolean): Int {
        val snapshot = vehicleSnapshot()
        val decision = gate.evaluate(
            UnlockGateInput(
                source = source,
                connectionEnabled = currentConfig.connectionUnlockEnabled,
                proximityEnabled = currentConfig.proximityUnlockEnabled,
                secretProvisioned = secretBytesCache != null,
                locked = snapshot.locked,
                speedKmh = snapshot.speedKmh,
                vehicleState = snapshot.vehicleState,
                canFresh = snapshot.canFresh,
                nowMs = nowMs
            )
        )
        if (!decision.allowed) {
            val code = resultCodeForDeny(decision.denyReason)
            lastResultCode = code
            lastRequest = BleLastRequest(
                source = source,
                atMs = nowMs,
                gateDecision = decision,
                authOk = authOk,
                actuatorResult = null,
                resultCode = code
            )
            Log.i(
                TAG,
                "BLE unlock denied: source=$source reason=${decision.denyReason} code=$code"
            )
            return code
        }
        var actuatorThrew = false
        val actuatorResult = try {
            actuator.requestUnlock(source, nowMs)
        } catch (error: Exception) {
            actuatorThrew = true
            recordError("BLE unlock actuator failed: ${error.message}")
            UnlockActuatorResult.FAILED
        }
        if (actuatorResult == UnlockActuatorResult.FAILED && !actuatorThrew) {
            // Surface bind/lookup/command failures (recorded by the actuator)
            // in controller status instead of swallowing them.
            val reason = actuator.lastError()
            recordError(
                if (reason != null) {
                    "BLE unlock actuator failed: $reason"
                } else {
                    "BLE unlock actuator failed"
                }
            )
        }
        Log.i(
            TAG,
            "BLE unlock actuator result: source=$source result=$actuatorResult"
        )
        val code = resultCodeForActuator(actuatorResult)
        lastResultCode = code
        lastRequest = BleLastRequest(
            source = source,
            atMs = nowMs,
            gateDecision = decision,
            authOk = authOk,
            actuatorResult = actuatorResult,
            resultCode = code
        )
        return code
    }

    /**
     * Runs the lock gate for an authenticated lock request and, when
     * allowed, the actuator's lock command. Records [lastRequest] and
     * returns the protocol result code.
     */
    private fun evaluateAndLock(source: UnlockSource, nowMs: Long, authOk: Boolean): Int {
        val snapshot = vehicleSnapshot()
        val decision = LockGate.evaluate(
            LockGateInput(
                source = source,
                connectionEnabled = currentConfig.connectionUnlockEnabled,
                proximityEnabled = currentConfig.proximityUnlockEnabled,
                secretProvisioned = secretBytesCache != null,
                lockedOut = gate.isLockedOut(nowMs),
                locked = snapshot.locked,
                speedKmh = snapshot.speedKmh,
                vehicleState = snapshot.vehicleState,
                canFresh = snapshot.canFresh
            )
        )
        if (!decision.allowed) {
            val code = RESULT_DENIED_INTERLOCK
            lastResultCode = code
            lastRequest = BleLastRequest(
                source = source,
                atMs = nowMs,
                gateDecision = null,
                authOk = authOk,
                actuatorResult = null,
                resultCode = code
            )
            Log.i(TAG, "BLE lock denied: source=$source reason=${decision.denyReason} code=$code")
            return code
        }
        var actuatorThrew = false
        val actuatorResult = try {
            actuator.requestLock(source, nowMs)
        } catch (error: Exception) {
            actuatorThrew = true
            recordError("BLE lock actuator failed: ${error.message}")
            UnlockActuatorResult.FAILED
        }
        if (actuatorResult == UnlockActuatorResult.FAILED && !actuatorThrew) {
            val reason = actuator.lastError()
            recordError(
                if (reason != null) {
                    "BLE lock actuator failed: $reason"
                } else {
                    "BLE lock actuator failed"
                }
            )
        }
        if (actuatorResult != UnlockActuatorResult.FAILED) {
            // The lock was dispatched: do not let the warm proximity dwell
            // unlock it again until the phone has been away once.
            proximitySuppressed = true
            proximityGate.reset()
            dwellRunStartMs = 0L
            dwellSampleCount = 0
        }
        Log.i(TAG, "BLE lock actuator result: source=$source result=$actuatorResult")
        val code = resultCodeForActuator(actuatorResult)
        lastResultCode = code
        lastRequest = BleLastRequest(
            source = source,
            atMs = nowMs,
            gateDecision = null,
            authOk = authOk,
            actuatorResult = actuatorResult,
            resultCode = code
        )
        return code
    }

    /**
     * Runs on the handler while scanning: after the authenticated phone has
     * been away for [ProximityDeparturePolicy.AWAY_TIMEOUT_MS], clears the
     * post-lock suppression and locks the vehicle once (state permitting).
     */
    private fun checkProximityDeparture() {
        val last = lastProximitySampleMs
        val nowMs = clockMs()
        if (ProximityDeparturePolicy.isAway(last, nowMs)) {
            proximitySuppressed = false
        }
        if (!currentConfig.proximityUnlockEnabled) return
        val locked = vehicleSnapshot().locked
        if (!ProximityDeparturePolicy.shouldLock(
                enabled = true,
                lastSampleMs = last,
                nowMs = nowMs,
                alreadyAttempted = departureLockAttempted,
                locked = locked
            )
        ) {
            return
        }
        departureLockAttempted = true
        Log.i(TAG, "proximity departure: phone away for ${nowMs - last}ms; requesting lock")
        evaluateAndLock(UnlockSource.PROXIMITY, nowMs, authOk = true)
    }

    private fun resultCodeForDeny(reason: UnlockDenyReason?): Int = when (reason) {
        UnlockDenyReason.RATE_LIMITED, UnlockDenyReason.LOCKED_OUT ->
            RESULT_RATE_LIMITED_OR_LOCKED_OUT
        else -> RESULT_DENIED_INTERLOCK
    }

    private fun resultCodeForActuator(result: UnlockActuatorResult): Int =
        UnlockResultCodes.forActuatorResult(result)

    @Suppress("DEPRECATION")
    private fun notifyStatus(code: Int, onlyDevice: BluetoothDevice? = null) {
        val server = gattServer ?: return
        val characteristic = statusCharacteristic ?: return
        val targets: List<BluetoothDevice> = if (onlyDevice != null) {
            listOf(onlyDevice)
        } else {
            synchronized(subscribedDevices) { subscribedDevices.toList() }
        }
        val payload = byteArrayOf(code.toByte())
        for (device in targets) {
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    server.notifyCharacteristicChanged(device, characteristic, false, payload)
                } else {
                    @Suppress("DEPRECATION")
                    characteristic.value = payload
                    server.notifyCharacteristicChanged(device, characteristic, false)
                }
            } catch (error: Exception) {
                recordError("BLE status notify failed: ${error.message}")
            }
        }
    }

    private fun sendResponseChunk(
        device: BluetoothDevice,
        requestId: Int,
        offset: Int,
        payload: ByteArray
    ): Boolean {
        val server = gattServer ?: return false
        if (offset < 0 || offset > payload.size) {
            return server.sendResponse(
                device, requestId, BluetoothGatt.GATT_INVALID_OFFSET, offset, null
            )
        }
        return server.sendResponse(
            device,
            requestId,
            BluetoothGatt.GATT_SUCCESS,
            offset,
            payload.copyOfRange(offset, payload.size)
        )
    }

    // --- Advertising (connection unlock) -----------------------------------

    private fun startAdvertisingInternal() {
        val advertiser: BluetoothLeAdvertiser? = try {
            bluetoothAdapter()?.bluetoothLeAdvertiser
        } catch (error: SecurityException) {
            recordError("BLE advertiser blocked (permission): ${error.message}")
            null
        } catch (error: Exception) {
            recordError("BLE advertiser unavailable: ${error.message}")
            null
        }
        if (advertiser == null) {
            recordError("Bluetooth LE advertiser not available; cannot advertise")
            return
        }
        val callback = advertiseCallback ?: object : AdvertiseCallback() {
            override fun onStartSuccess(settingsInEffect: AdvertiseSettings?) {
                advertising = true
                Log.i(TAG, "BLE advertising started")
            }

            override fun onStartFailure(errorCode: Int) {
                advertising = false
                recordError("BLE advertising failed (error $errorCode)")
            }
        }.also { advertiseCallback = it }

        try {
            // Balanced (not low-power) connectable advertising: the phone has
            // to discover and connect for connection unlock, and a 1 s
            // low-power advert interval made that feel slow. The head unit is
            // powered, so the radio cost is fine.
            val settings = AdvertiseSettings.Builder()
                .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_BALANCED)
                .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_MEDIUM)
                .setConnectable(true)
                .setTimeout(0)
                .build()
            val data = AdvertiseData.Builder()
                .setIncludeDeviceName(false)
                .addServiceUuid(ParcelUuid(GATT_SERVICE_UUID))
                .build()
            advertiser.startAdvertising(settings, data, callback)
        } catch (error: SecurityException) {
            // Missing BLUETOOTH_ADVERTISE on API 31+.
            recordError("BLE advertising blocked (permission): ${error.message}")
        } catch (error: Exception) {
            recordError("BLE advertising failed to start: ${error.message}")
        }
    }

    private fun stopAdvertisingInternal() {
        val callback = advertiseCallback ?: return
        try {
            bluetoothAdapter()?.bluetoothLeAdvertiser?.stopAdvertising(callback)
        } catch (error: Exception) {
            recordError("BLE advertising stop failed: ${error.message}")
        }
        advertising = false
    }

    // --- Proximity scanning -------------------------------------------------

    private fun startScanningInternal() {
        val adapter = bluetoothAdapter()
        if (adapter == null) {
            recordError("Bluetooth adapter not present; proximity scan not started")
            return
        }
        if (!adapter.isEnabled) {
            recordError("Bluetooth is off; proximity scan not started")
            return
        }
        val scanner: BluetoothLeScanner? = try {
            adapter.bluetoothLeScanner
        } catch (error: SecurityException) {
            recordError("BLE scanner blocked (permission): ${error.message}")
            null
        } catch (error: Exception) {
            recordError("BLE scanner unavailable: ${error.message}")
            null
        }
        if (scanner == null) {
            recordError("Bluetooth LE scanner not available; proximity scan not started")
            return
        }
        val callback = scanCallback ?: object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult?) {
                val scanResult = result ?: return
                handler.post { handleScanResult(scanResult) }
            }

            override fun onScanFailed(errorCode: Int) {
                scanning = false
                recordError("BLE scan failed (error $errorCode)")
            }
        }.also { scanCallback = it }

        try {
            // PROXIMITY_SERVICE_UUID is a 16-bit UUID (0xFEA1) in Bluetooth-base
            // canonical form. ParcelUuid equality is by UUID value and the
            // framework expands short UUIDs to that canonical form, so the
            // filter (and the getServiceData lookup in handleScanResult)
            // match the phone's legacy advertisement unchanged.
            val filter = ScanFilter.Builder()
                .setServiceUuid(ParcelUuid(PROXIMITY_SERVICE_UUID))
                .build()
            val settings = ScanSettings.Builder()
                // Continuous scanning: the phone advertises about once per
                // second, and the low-power duty cycle dropped ~90% of them,
                // leaving the dwell gate with a handful of noisy samples.
                // The scooter supplies power, so the radio cost is fine.
                .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
                .build()
            scanner.startScan(listOf(filter), settings, callback)
            scanning = true
            Log.i(TAG, "BLE proximity scanning started")
        } catch (error: SecurityException) {
            // Missing BLUETOOTH_SCAN (API 31+) or ACCESS_FINE_LOCATION (API 29-30).
            scanning = false
            recordError("BLE scan blocked (permission): ${error.message}")
        } catch (error: Exception) {
            scanning = false
            recordError("BLE scan failed to start: ${error.message}")
        }
    }

    private fun stopScanningInternal() {
        val callback = scanCallback ?: return
        try {
            bluetoothAdapter()?.bluetoothLeScanner?.stopScan(callback)
        } catch (error: Exception) {
            recordError("BLE scan stop failed: ${error.message}")
        }
        scanning = false
    }

    /**
     * Handles one proximity advertisement on the handler thread. Service
     * data for [PROXIMITY_SERVICE_UUID] must be exactly 20 bytes:
     * 8-byte big-endian counter || 12-byte token.
     *
     * Counter handling, relative to the last accepted counter:
     * - *Newer* (`counter > last`): a verified token advances and persists
     *   the accepted counter (even when RSSI is too weak to count towards
     *   dwell, so captured weak advertisements cannot be replayed closer
     *   later), resets the gate's auth-failure run and feeds the dwell
     *   gate. A token that fails verification with a newer counter counts
     *   as an auth failure.
     * - *Current duplicate* (`counter == last`): the phone repeats the same
     *   advertisement (same counter) for an extended period, so the scanner
     *   legitimately delivers the current counter many times. A genuine
     *   duplicate — its token matches that counter
     *   ([BleAuth.matchesProximityToken]) — therefore counts towards dwell
     *   with this sample's RSSI and resets the auth-failure run, without
     *   persisting anything (the counter is unchanged). A duplicate counter
     *   whose token does not match counts as an auth failure.
     * - *Older* (`counter < last`): ignored entirely.
     *
     * Replay protection is preserved: only duplicates of the *current*
     * counter can count towards dwell, and only with a valid token for that
     * counter. Once a newer counter is accepted and persisted, the previous
     * counter becomes older and never counts again — older-counter replays
     * never feed the gate.
     */
    private fun handleScanResult(result: ScanResult) {
        try {
            val serviceData = result.scanRecord
                ?.getServiceData(ParcelUuid(PROXIMITY_SERVICE_UUID)) ?: return
            if (serviceData.size != PROXIMITY_SERVICE_DATA_BYTES) return
            val secret = secretBytesCache ?: return
            val counter = ByteBuffer.wrap(serviceData, 0, BleAuth.COUNTER_BYTES).long
            val token = serviceData.copyOfRange(BleAuth.COUNTER_BYTES, PROXIMITY_SERVICE_DATA_BYTES)
            val nowMs = clockMs()

            when {
                counter > lastProximityCounterValue -> {
                    val accepted = BleAuth.verifyProximityToken(
                        secret, counter, token, lastProximityCounterValue
                    )
                    if (accepted == null) {
                        gate.recordAuthFailure(nowMs)
                        return
                    }
                    lastProximityCounterValue = accepted
                    try {
                        configStore?.saveLastProximityCounter(accepted)
                    } catch (error: Exception) {
                        recordError("BLE proximity counter persist failed: ${error.message}")
                    }
                }
                counter == lastProximityCounterValue -> {
                    // Genuine duplicate of the current advertisement: counts
                    // towards dwell below, but nothing is persisted and the
                    // counter does not change.
                    if (!BleAuth.matchesProximityToken(secret, counter, token)) {
                        gate.recordAuthFailure(nowMs)
                        return
                    }
                }
                else -> return // counter < last: anti-replay, ignore entirely
            }
            gate.recordAuthSuccess()
            lastProximitySampleMs = nowMs
            departureLockAttempted = false
            // After a lock, stay locked until the phone has left and come
            // back: the dwell evidence from a phone still standing next to
            // the scooter must not immediately undo the lock.
            if (proximitySuppressed) return

            if (dwellRunStartMs == 0L || nowMs - lastDwellSampleMs > ProximityGate.WINDOW_MS) {
                dwellRunStartMs = nowMs
                dwellSampleCount = 0
            }
            dwellSampleCount++
            lastDwellSampleMs = nowMs

            if (proximityGate.feed(validToken = true, rssi = result.rssi, nowMs = nowMs)) {
                val dwellMs = nowMs - dwellRunStartMs
                Log.i(
                    TAG,
                    "proximity dwell satisfied: $dwellSampleCount valid samples over ${dwellMs}ms " +
                        "(last rssi=${result.rssi})"
                )
                val code = evaluateAndActuate(
                    source = UnlockSource.PROXIMITY, nowMs = nowMs, authOk = true
                )
                Log.i(
                    TAG,
                    "proximity acquisition total: ${nowMs - dwellRunStartMs}ms dwell + " +
                        "${clockMs() - nowMs}ms actuation = code $code"
                )
                dwellRunStartMs = 0L
                dwellSampleCount = 0
                lastDwellSampleMs = 0L
                notifyStatus(code)
            }
        } catch (error: SecurityException) {
            recordError("BLE proximity scan result blocked (permission): ${error.message}")
        } catch (error: Exception) {
            recordError("BLE proximity handling failed: ${error.message}")
        }
    }

    // --- helpers ------------------------------------------------------------

    private fun bluetoothAdapter(): BluetoothAdapter? = try {
        appContext.getSystemService(BluetoothManager::class.java)?.adapter
    } catch (error: Exception) {
        recordError("Bluetooth adapter lookup failed: ${error.message}")
        null
    }

    private fun recordError(message: String) {
        lastError = message
        Log.w(TAG, message)
    }

    companion object {
        private const val TAG = "OlaBleUnlock"

        // GATT UUIDs below are fixed random v4 UUIDs; documented in
        // docs/BLE_UNLOCK_PROTOCOL.md. The proximity UUID is instead a
        // 16-bit UUID (0xFEA1) written in Bluetooth-base canonical form, so
        // the phone's legacy (31-byte) advertisement fits: a 128-bit UUID
        // list element plus 20-byte service data would not.
        val GATT_SERVICE_UUID: UUID =
            UUID.fromString("f3f9d4f9-59a1-43a0-ad0b-b8f68a5a5af6")
        val CHALLENGE_UUID: UUID =
            UUID.fromString("4652ecce-b9be-4b99-9f90-8a48a70e35a1")
        val COMMAND_UUID: UUID =
            UUID.fromString("472f5a69-392c-4d54-a56d-8780a8093d33")
        val STATUS_UUID: UUID =
            UUID.fromString("67a1c98f-bedd-40c8-b2ee-b9b0785b3573")
        val PROXIMITY_SERVICE_UUID: UUID =
            UUID.fromString("0000fea1-0000-1000-8000-00805f9b34fb")
        val CCCD_UUID: UUID =
            UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

        const val COMMAND_UNLOCK: Byte = 0x01

        /** Command byte: lock request (proof in the `lock-v1` domain). */
        const val COMMAND_LOCK: Byte = 0x02
        const val COMMAND_PAYLOAD_SIZE = 1 + BleAuth.PROOF_BYTES
        const val PROXIMITY_SERVICE_DATA_BYTES = BleAuth.COUNTER_BYTES + BleAuth.TOKEN_BYTES

        // Status characteristic / write-response result codes. Actuator
        // outcomes map via UnlockResultCodes (1 accepted, 5 not implemented,
        // 7 vehicle command failed); see docs/BLE_UNLOCK_PROTOCOL.md.
        const val RESULT_IDLE = 0
        const val RESULT_ACCEPTED = 1
        const val RESULT_AUTH_FAILED = 2
        const val RESULT_DENIED_INTERLOCK = 3
        const val RESULT_RATE_LIMITED_OR_LOCKED_OUT = 4
        const val RESULT_ACTUATOR_NOT_IMPLEMENTED = 5
        const val RESULT_MALFORMED = 6
        const val RESULT_VEHICLE_COMMAND_FAILED = 7
    }
}
