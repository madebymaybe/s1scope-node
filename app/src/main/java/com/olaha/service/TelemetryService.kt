package com.olaha.service

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.SystemClock
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.google.protobuf.Empty
import com.olaha.protocol.ScooterId
import com.olaha.service.companion.CompanionConfig
import com.olaha.service.companion.CompanionConfigStore
import com.olaha.service.companion.CompanionEncoding
import com.olaha.service.companion.CompanionProvisionOutcome
import com.olaha.service.companion.CompanionProvisioner
import com.olaha.service.companion.CompanionSampler
import com.olaha.service.companion.CompanionSyncClient
import com.olaha.service.companion.ConfiguredBatchEncoder
import com.olaha.service.companion.DeliveryPolicy
import com.olaha.service.companion.GrpcRelayTransport
import com.olaha.service.companion.LocalPhoneRelayService
import com.olaha.service.companion.LocalSyncServer
import com.olaha.service.companion.LocalSyncStatus
import com.olaha.service.companion.QueueRecordSource
import com.olaha.service.companion.QueueStatus
import com.olaha.service.companion.RecordQueue
import com.olaha.service.companion.RelayTransport
import com.olaha.service.companion.SnapshotStateStore
import com.olaha.service.companion.SyncStateStore
import com.olaha.service.companion.SyncStatus
import com.olaha.service.ble.BinderUnlockActuator
import com.olaha.service.ble.BleConfigStore
import com.olaha.service.ble.BleSecrets
import com.olaha.service.ble.BleUnlockController
import com.olaha.service.ble.BleUnlockStatus
import com.olaha.service.ble.BleVehicleSnapshot
import io.grpc.ManagedChannel
import io.grpc.okhttp.OkHttpChannelBuilder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.isActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import wifican.WifiCanRpcGrpcKt
import java.util.concurrent.TimeUnit

class TelemetryService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val state = StateStore()
    private val snapshots = SnapshotStateStore()
    private lateinit var decoder: CanDecoder
    private var api: ApiServer? = null
    private var nsd: NsdAdvertiser? = null
    private var discoveryResponder: BroadcastDiscoveryResponder? = null
    /** The wifican channel of the CAN loop. */
    @Volatile private var channel: ManagedChannel? = null
    /**
     * Phase 2b vehicle wake before a BLE unlock on a stale (asleep) CAN
     * bus: the stock SOM wake sequence on the `som-status` node; see
     * `SomWake`.
     */
    private val vehicleWake = SomWake()
    private var locationSampler: LocationSampler? = null
    private lateinit var pairingCodes: PairingCodeManager
    private val companionLock = Any()
    /** Serializes companion start/restart so two restart requests cannot interleave. */
    private val companionRestartMutex = Mutex()
    @Volatile private var companionShutdown = false
    @Volatile private var companionQueue: RecordQueue? = null
    @Volatile private var companionSampler: CompanionSampler? = null
    @Volatile private var companionSync: CompanionSyncClient? = null
    @Volatile private var companionTransport: RelayTransport? = null
    @Volatile private var companionLocalSync: LocalSyncServer? = null
    /** Serializes BLE unlock start/restart so two restart requests cannot interleave. */
    private val bleRestartMutex = Mutex()
    @Volatile private var bleShutdown = false
    @Volatile private var bleController: BleUnlockController? = null
    /** TEMPORARY DEBUG read-only CAN capture; owned here, toggled from MainActivity. */
    @Volatile private var canCapture: CanCapture? = null
    /** Last foregroundServiceType passed to startForeground (0 below API 29). */
    @Volatile private var foregroundType = 0

    override fun onCreate() {
        super.onCreate()
        current = this
        // TEMPORARY DEBUG: read-only capture to filesDir; see CanCapture.
        canCapture = CanCapture(filesDir)
        decoder = CanDecoder(this)
        state.restoreDisplaySoc(
            getSharedPreferences(PREFS, MODE_PRIVATE)
                .takeIf { it.contains(KEY_DISPLAY_SOC) }
                ?.getFloat(KEY_DISPLAY_SOC, Float.NaN)
                ?.toDouble()
        )
        // BLE unlock gate last-known state: lets the stale-CAN gate rule
        // pass after a restart while the vehicle CAN is asleep, instead of
        // denying on null fields until the vehicle next wakes. Restored
        // only within the 48 h trust window (see restorePersistedGateState).
        restorePersistedGateState()
        pairingCodes = pairingCodeManager(this)
        if (pairingCodes.currentCode() == null) {
            Log.e(TAG, "pairing code unavailable: pairing state could not be persisted")
        }
        createChannel()
        applyForegroundServiceType()
        val bleConfigStore = BleConfigStore(this)
        api = ApiServer(
            state = state,
            apiKey = apiKey(this),
            // An empty code never matches, so pairing stays closed while the
            // pairing state cannot be persisted.
            pairingCode = { pairingCodes.currentCode() ?: "" },
            consumePairingCode = {
                val rotated = pairingCodes.consume()
                if (rotated != null) Log.i(TAG, "pairing succeeded; pairing code rotated")
                rotated != null
            },
            // Read fresh per request so a rotation applies without a restart;
            // the secret value itself is never logged.
            bleSecretHex = { bleConfigStore.load().bleSecretHex },
            // Phone-driven BLE setup: generate a secret when none exists and
            // apply the requested connection/proximity unlock flags. Values
            // are persisted then BLE unlock restarts; the secret is fetched
            // separately over the authenticated LAN API.
            onBleSetup = { connectionUnlock, proximityUnlock ->
                val current = bleConfigStore.load()
                val secret = if (current.secretProvisioned) {
                    current.bleSecretHex
                } else {
                    BleSecrets.generateHex()
                }
                bleConfigStore.save(
                    current.copy(
                        connectionUnlockEnabled = connectionUnlock,
                        proximityUnlockEnabled = proximityUnlock,
                        bleSecretHex = secret,
                    )
                )
                startService(
                    Intent(this, TelemetryService::class.java)
                        .setAction(ACTION_RESTART_BLE_UNLOCK)
                )
                true
            },
            // Phone-provisioned relay keys (LAN API key already checked by
            // ApiServer): validate against the stored config, persist, then
            // restart only the companion jobs — same path as Save/Apply.
            onCompanionProvision = { provisionRequest ->
                val store = CompanionConfigStore(this)
                when (val outcome = CompanionProvisioner.applyTo(store.load(), provisionRequest)) {
                    is CompanionProvisionOutcome.Applied -> {
                        store.save(outcome.config)
                        startService(
                            Intent(this, TelemetryService::class.java)
                                .setAction(ACTION_RESTART_COMPANION)
                        )
                        outcome
                    }
                    else -> outcome
                }
            },
            // Public routing identity returned with a successful provision so
            // the phone can pin the scooter's X25519 key for end-to-end
            // encryption. Read fresh (identity is stable after first use).
            companionIdentityHex = {
                val companionStore = CompanionConfigStore(this)
                companionStore.scooterId().toHex() to
                    CompanionEncoding.toHex(companionStore.relayIdentity().publicKey)
            },
            onReady = {
                nsd = NsdAdvertiser(this).also { it.start() }
                // Broadcast fallback for networks/head units where mDNS
                // multicast never reaches the scooter (see the class doc).
                discoveryResponder =
                    BroadcastDiscoveryResponder(apiPort = 8765).also { it.start() }
            },
        ).also { it.start() }
        scope.launch { collectCan() }
        startCompanion()
        startBleUnlock()
        // Read-only GPS. It retries in the background, so a permission granted
        // after the service started is picked up without a restart. A fix also
        // republishes the snapshot, so location is sampled even while the
        // scooter is parked and no CAN frames arrive.
        locationSampler = LocationSampler(
            source = AndroidLocationSource(this),
            state = state,
            onFixApplied = { snapshots.captureFrom(state) },
            onLocationAccessAvailable = { applyForegroundServiceType() }
        ).also { it.start(scope) }
    }

    /**
     * Runs the service with the foreground type that matches what it is doing:
     * `dataSync` always, `location` additionally on API 29+ once a location
     * permission is held. On API 29 a foreground service only keeps receiving
     * GPS in the background when its type includes `location`, and on API 34+
     * passing a type without its permission throws.
     *
     * Called at start and again when the sampler first sees a permission, so
     * the type is in place before `requestLocationUpdates`.
     */
    private fun applyForegroundServiceType() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION_ID, notification())
            return
        }
        val type = LocationPermissions.foregroundServiceType(
            Build.VERSION.SDK_INT, hasForegroundLocationPermission()
        )
        if (type == foregroundType) return
        try {
            startForeground(NOTIFICATION_ID, notification(), type)
            foregroundType = type
            Log.i(
                TAG,
                "foreground service type=$type " +
                    "(location=${type and ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION != 0})"
            )
        } catch (error: RuntimeException) {
            // A while-in-use type can be rejected when the service was started
            // from the background (for example at boot on API 34+). Keep the
            // service alive as dataSync; GPS then waits for a UI start.
            Log.w(TAG, "startForeground rejected type=$type; falling back to dataSync", error)
            if (type != ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC) {
                startForeground(
                    NOTIFICATION_ID,
                    notification(),
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
                )
                foregroundType = ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            }
        }
    }

    private fun hasForegroundLocationPermission(): Boolean = LocationPermissions.hasForeground(
        ContextCompat.checkSelfPermission(
            this, Manifest.permission.ACCESS_FINE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED,
        ContextCompat.checkSelfPermission(
            this, Manifest.permission.ACCESS_COARSE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED
    )

    /**
     * Starts the optional companion pipeline. Any failure here is contained:
     * Home Assistant telemetry and the CAN collector keep running.
     *
     * Queue recovery scans files, so it runs on the service's IO scope, never
     * on the main thread that calls onCreate.
     */
    private fun startCompanion() {
        scope.launch {
            companionRestartMutex.withLock { startCompanionNow() }
        }
    }

    private suspend fun startCompanionNow() {
        snapshots.captureFrom(state)
        val store = try {
            CompanionConfigStore(this)
        } catch (error: Exception) {
            Log.w(TAG, "companion configuration unreadable", error)
            return
        }
        val config = try {
            store.load()
        } catch (error: Exception) {
            Log.w(TAG, "companion configuration unreadable", error)
            return
        }
        if (!config.enabled) return
        try {
            val queue = RecordQueue(
                directory = java.io.File(filesDir, "companion/queue"),
                scooterId = store.scooterId(),
                capBytes = config.queueCapBytes,
                evictionAllowed = config.evictionAllowed,
                retentionMillis = config.retentionMillis(),
                fsyncOnAppend = config.fsyncOnAppend
            )
            val sampler = CompanionSampler(
                snapshots = snapshots,
                sink = queue,
                config = { config }
            )
            val shutdown = synchronized(companionLock) {
                if (companionShutdown) {
                    true
                } else {
                    companionQueue = queue
                    companionSampler = sampler
                    false
                }
            }
            if (shutdown) {
                queue.close()
                return
            }
            // Caching is decoupled from connectivity: the sampler only depends
            // on `enabled`, never on sync/relay/phone state. Sync is an optional
            // drain of the same queue and starts (or not) independently.
            sampler.start(scope)
            // One policy shared by both delivery paths for this phone: while
            // the local server has a phone connected, relay uploads pause.
            val deliveryPolicy = DeliveryPolicy()
            startRelaySync(config, store, queue, deliveryPolicy)
            startLocalSync(config, store, queue, deliveryPolicy)
            if (companionShutdown) {
                // onDestroy ran while this restart was in flight: undo it.
                stopCompanionJobs()
                return
            }
            Log.i(TAG, "companion pipeline started (${config.sampleIntervalMs} ms cadence)")
        } catch (error: Exception) {
            Log.w(TAG, "companion pipeline failed to start; telemetry continues", error)
        }
    }

    /**
     * Stops only the companion children (sampler, queue, sync, transport) and
     * leaves the foreground service, the CAN collector and the Home Assistant
     * API untouched.
     */
    private fun stopCompanionJobs() {
        val sampler: CompanionSampler?
        val queue: RecordQueue?
        val sync: CompanionSyncClient?
        val transport: RelayTransport?
        val localSync: LocalSyncServer?
        synchronized(companionLock) {
            sampler = companionSampler
            companionSampler = null
            queue = companionQueue
            companionQueue = null
            sync = companionSync
            companionSync = null
            transport = companionTransport
            companionTransport = null
            localSync = companionLocalSync
            companionLocalSync = null
        }
        sync?.stop()
        transport?.close()
        localSync?.stop()
        sampler?.stop()
        queue?.close()
    }

    /**
     * Starts the outbound relay sync client next to the sampler. It never
     * listens: the scooter only dials the configured relay. Disabled unless
     * `syncEnabled` and the relay endpoint plus phone id are configured.
     */
    private fun startRelaySync(
        config: CompanionConfig,
        store: CompanionConfigStore,
        queue: RecordQueue,
        deliveryPolicy: DeliveryPolicy
    ) {
        if (!config.syncEnabled) return
        val phoneId = config.phoneIdBytes()
        if (config.relayHost.isBlank() || config.relayPort !in 1..65535 || phoneId == null) {
            Log.w(TAG, "companion sync enabled but relay host/port/phone_id is not configured")
            return
        }
        val scooterId = store.scooterId()
        val transport = GrpcRelayTransport(config.relayHost, config.relayPort, config.relayTls)
        val sync = CompanionSyncClient(
            records = QueueRecordSource(queue),
            state = SyncStateStore(
                java.io.File(filesDir, "companion/sync"),
                scooterId.toHex(),
                CompanionEncoding.toHex(phoneId)
            ),
            transport = transport,
            scooterId = scooterId,
            config = { config },
            deliveryPolicy = deliveryPolicy,
            // Live payload v1 is exactly the GET /api/v1/state JSON.
            liveStateJson = { state.json() },
            identity = store.relayIdentity(),
        )
        synchronized(companionLock) {
            if (companionShutdown) {
                transport.close()
                return
            }
            companionSync = sync
            companionTransport = transport
        }
        if (!sync.start(scope)) {
            Log.w(TAG, "companion sync did not start")
        }
    }

    /**
     * Starts the LAN phone-facing sync server next to the sampler. It is a
     * separate listener on its own port; it never touches the Home Assistant
     * HTTP API (it only uses the same API key as the v1 credential). Disabled
     * unless `localSyncEnabled` and a phone id are configured.
     */
    private fun startLocalSync(
        config: CompanionConfig,
        store: CompanionConfigStore,
        queue: RecordQueue,
        deliveryPolicy: DeliveryPolicy
    ) {
        if (!config.localSyncEnabled) return
        val phoneId = config.phoneIdBytes()
        if (phoneId == null) {
            Log.w(TAG, "local sync enabled but phone_id is not configured")
            return
        }
        val scooterId = store.scooterId()
        val service = LocalPhoneRelayService(
            records = QueueRecordSource(queue),
            // Its own upload state: the local and relay paths are separate
            // writers, and they converge through the queue's monotonic ack
            // watermark instead of racing one shared pending batch.
            state = SyncStateStore(
                java.io.File(filesDir, "companion/local-sync"),
                scooterId.toHex(),
                CompanionEncoding.toHex(phoneId)
            ),
            scooterId = scooterId,
            config = { config },
            deliveryPolicy = deliveryPolicy,
            // Same end-to-end encryption policy as the relay path: v2 once
            // the phone advertised it, plaintext dev envelope before that.
            batchEncoder = ConfiguredBatchEncoder(
                scooterIdentityPrivateKey = store.relayIdentity().privateKey,
                config = { config },
            ),
        )
        val server = LocalSyncServer(
            service = service,
            apiKey = { apiKey(this) },
            port = { config.localSyncPort }
        )
        synchronized(companionLock) {
            if (companionShutdown) return
            companionLocalSync = server
        }
        if (server.start()) {
            Log.i(TAG, "local sync server listening on port ${config.localSyncPort}")
        } else {
            Log.w(TAG, "local sync server failed to start on port ${config.localSyncPort}")
        }
    }

    /** Companion sampler status, or null when the pipeline is disabled. */
    fun companionStatus(): CompanionSampler.Status? = companionSampler?.status()

    /** Durable queue status, or null when the pipeline is disabled. */
    fun companionQueueStatus(): QueueStatus? = companionQueue?.status()

    /** Relay sync status, or null when sync is not running. */
    fun companionSyncStatus(): SyncStatus? = companionSync?.status()

    /** Local LAN sync server status, or null when it is not running. */
    fun companionLocalSyncStatus(): LocalSyncStatus? = companionLocalSync?.status()

    /**
     * Starts the experimental BLE unlock controller (Phase-2 binder
     * actuation via the stock vehicle-parser commander service, after
     * authentication and the unchanged safety interlocks).
     * Fully contained like [startCompanion]: any failure is logged and
     * telemetry continues. Independent of the companion pipeline — the
     * controller runs whether or not companion sampling/sync is enabled. It
     * is likewise independent of the location sampler.
     * Bluetooth/GATT setup runs on the service's IO scope, never on the
     * main thread that calls onCreate.
     */
    private fun startBleUnlock() {
        scope.launch {
            bleRestartMutex.withLock { startBleUnlockNow() }
        }
    }

    private fun startBleUnlockNow() {
        if (bleShutdown) return
        try {
            val controller = bleController ?: createBleUnlockController().also { bleController = it }
            controller.start()
        } catch (error: Exception) {
            Log.w(TAG, "BLE unlock failed to start; telemetry continues", error)
        }
    }

    private fun createBleUnlockController(): BleUnlockController {
        // BleVehicleSnapshot carries exactly the UnlockGate inputs:
        // locked/speedKmh/vehicleState plus `canFresh`.
        // `connected` is not mapped separately because
        // telemetryFresh() already requires it (see
        // StateStore.refreshAvailability), and `charging` is not
        // an UnlockGate input in the reference slice, so it is
        // intentionally not consumed here.
        val vehicleSnapshot: () -> BleVehicleSnapshot = {
            BleVehicleSnapshot(
                locked = state.locked,
                speedKmh = state.speedKmh,
                vehicleState = state.vehicleState,
                canFresh = state.telemetryFresh()
            )
        }
        return BleUnlockController(
            context = this,
            vehicleSnapshot = vehicleSnapshot,
            // Same actuator wiring as the controller's default (lock state and
            // CAN freshness from the snapshot), plus the Phase-2b wake
            // source: a stale-CAN (asleep) vehicle is woken before tx2/tx5.
            actuator = BinderUnlockActuator(
                context = this,
                lockedProvider = { vehicleSnapshot().locked },
                canFreshProvider = { vehicleSnapshot().canFresh },
                vehicleWake = vehicleWake
            )
        )
    }

    /** Stops only BLE advertising/scanning/GATT; telemetry is untouched. */
    private fun stopBleUnlock() {
        try {
            bleController?.stop()
        } catch (error: Exception) {
            Log.w(TAG, "BLE unlock failed to stop cleanly; telemetry continues", error)
        }
    }

    /** BLE unlock status snapshot, or null when the controller never started. */
    fun bleStatus(): BleUnlockStatus? = bleController?.status()

    // TEMPORARY DEBUG read-only CAN capture (see CanCapture). Wired to
    // MainActivity through the current* companion accessors below, mirroring
    // bleStatus(). Null only before onCreate has created the capture.
    fun canCaptureStatus(): CanCapture.Status? = canCapture?.status()

    fun canCaptureStart(): CanCapture.Status? = canCapture?.start()

    fun canCaptureStop(): CanCapture.Status? = canCapture?.stop()

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_RESTART_COMPANION) {
            scope.launch {
                companionRestartMutex.withLock {
                    Log.i(TAG, "restarting companion pipeline only")
                    stopCompanionJobs()
                    startCompanionNow()
                }
            }
        }
        if (intent?.action == ACTION_RESTART_BLE_UNLOCK) {
            scope.launch {
                bleRestartMutex.withLock {
                    Log.i(TAG, "restarting BLE unlock only")
                    try {
                        val controller = bleController
                        if (controller != null) {
                            controller.restart()
                        } else {
                            startBleUnlockNow()
                        }
                    } catch (error: Exception) {
                        Log.w(TAG, "BLE unlock restart failed; telemetry continues", error)
                    }
                }
            }
        }
        return START_STICKY
    }

    private fun createChannel() {
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL, "S1Scope Node", NotificationManager.IMPORTANCE_LOW)
        )
    }

    private fun notification(): Notification =
        NotificationCompat.Builder(this, CHANNEL)
            .setContentTitle("S1Scope Node")
            .setContentText("Read-only scooter telemetry API on port 8765")
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setOngoing(true)
            .build()

    private suspend fun collectCan() {
        while (scope.isActive) {
            try {
                channel = OkHttpChannelBuilder.forAddress("127.0.0.1", 50005)
                    .usePlaintext()
                    .keepAliveTime(30, TimeUnit.SECONDS)
                    .build()
                val stub = WifiCanRpcGrpcKt.WifiCanRpcCoroutineStub(channel!!)
                state.updateCanRegistrationStatus("raw_dump")
                state.connected = true
                var count = 0
                var second = System.currentTimeMillis()
                stub.canDumpStream(Empty.getDefaultInstance()).collect { packet ->
                    val receivedAt = java.time.Instant.now().toString()
                    state.markCanPacket(receivedAt)
                    val frameBytes = packet.canFrame.toByteArray()
                    val decoded = decoder.decode(frameBytes)
                    val vehicleFrame = decoded?.let {
                        if (it.id !in CAN_ID_SET) return@let false
                        val isVehicleFrame = state.markCanFrame(it.id, it.rawId, receivedAt)
                        apply(it, receivedAt)
                        isVehicleFrame
                    } ?: false
                    // TEMPORARY DEBUG: read-only CAN capture after decode.
                    // Independent of CAN_ID_SET above: most capture ids are not
                    // vehicle frames, so this must not live inside that let.
                    recordCanCaptureForDebug(frameBytes, decoded)
                    if (vehicleFrame) count++
                    val now = System.currentTimeMillis()
                    if (now - second >= 1000) {
                        state.framesPerSecond = count
                        count = 0
                        second = now
                    }
                }
            } catch (_: Exception) {
                state.markDisconnected()
                delay(2000)
            } finally {
                state.markDisconnected()
                channel?.shutdownNow()
                channel = null
            }
        }
    }

    /**
     * TEMPORARY DEBUG: mirrors one decoded frame into the read-only CAN
     * capture file (and logcat under the "CanCapture" tag) when capturing is
     * enabled for its id. [CanCapture.record] already never throws; the
     * try/catch here is belt-and-braces so this debug hook can never break
     * the CAN loop. Read-only: nothing here writes a CAN frame.
     */
    private fun recordCanCaptureForDebug(frameBytes: ByteArray, decoded: DecodedFrame?) {
        val capture = canCapture ?: return
        val frame = decoded ?: return
        if (!capture.shouldCapture(frame.id)) return
        if (frameBytes.size < 16) return
        try {
            val line = capture.record(
                frameId = frame.id,
                payloadHex = CanCapture.payloadHex(frameBytes, 8, 16),
                signals = frame.signals,
                wallMs = System.currentTimeMillis(),
                elapsedMs = SystemClock.elapsedRealtime()
            )
            if (line != null) Log.i(CanCapture.LOG_TAG, line)
        } catch (error: Exception) {
            Log.w(CanCapture.LOG_TAG, "CAN capture failed; telemetry continues", error)
        }
    }

    /**
     * Restores the persisted BLE unlock gate state (`locked`, `speedKmh`,
     * `vehicleState`) into [state], but only when it was saved within the
     * last 48 hours: after a restart with the vehicle CAN asleep the fields
     * are null and the stale-CAN gate rule (`locked == true` and speed
     * exactly 0.0) could never pass until the vehicle next wakes. Older
     * snapshots (or an invalid/future saved-at) are ignored and the stale
     * path fails closed on the null fields as before. Restoration only
     * fills still-null fields (see [StateStore.restoreGateState]), so live
     * CAN values always win. Logs record only the fact and which fields
     * were known — never the persisted values themselves.
     */
    private fun restorePersistedGateState() {
        val prefs = try {
            getSharedPreferences(PREFS, MODE_PRIVATE)
        } catch (_: Exception) {
            Log.w(TAG, "persisted BLE unlock gate state unreadable; starting without it")
            return
        }
        try {
            if (!prefs.contains(KEY_GATE_SAVED_AT_MS)) return
            val savedAtMs = prefs.getLong(KEY_GATE_SAVED_AT_MS, 0L)
            val ageMs = System.currentTimeMillis() - savedAtMs
            if (savedAtMs <= 0L || ageMs < 0L || ageMs > GATE_STATE_MAX_AGE_MS) {
                Log.i(TAG, "persisted BLE unlock gate state ignored: saved-at not within the last 48 hours")
                return
            }
            val locked = if (prefs.contains(KEY_GATE_LOCKED)) {
                prefs.getBoolean(KEY_GATE_LOCKED, false)
            } else {
                null
            }
            val speedKmh = if (prefs.contains(KEY_GATE_SPEED_KMH)) {
                prefs.getFloat(KEY_GATE_SPEED_KMH, Float.NaN).toDouble().takeIf { it.isFinite() }
            } else {
                null
            }
            val vehicleState = prefs.getString(KEY_GATE_VEHICLE_STATE, null)
            state.restoreGateState(locked, speedKmh, vehicleState)
            Log.i(
                TAG,
                "restored persisted BLE unlock gate state " +
                    "(lockedKnown=${locked != null}, speedKnown=${speedKmh != null}, " +
                    "vehicleStateKnown=${vehicleState != null})"
            )
        } catch (_: Exception) {
            Log.w(TAG, "persisted BLE unlock gate state unreadable; starting without it")
        }
    }

    /**
     * Persists the current gate snapshot when [apply] changed it in a
     * persistable way (see [StateStore.gatePersistNeeded]: `locked`
     * changed, `vehicleState` changed, or `speedKmh` crossed to/from
     * exactly 0.0). One `apply()` writes the whole snapshot plus a fresh
     * saved-at, so the timestamp always describes the triple as a unit;
     * fields currently unknown are removed rather than left stale from an
     * earlier write. Repeated identical frames (0x144 at ~5 Hz, non-zero
     * speed updates while riding) never reach the write.
     */
    private fun persistGateStateIfChanged(previous: GateStateSnapshot) {
        val current = state.gateStateSnapshot()
        if (!StateStore.gatePersistNeeded(previous, current)) return
        try {
            val editor = getSharedPreferences(PREFS, MODE_PRIVATE).edit()
            if (current.locked != null) {
                editor.putBoolean(KEY_GATE_LOCKED, current.locked)
            } else {
                editor.remove(KEY_GATE_LOCKED)
            }
            if (current.speedKmh != null && current.speedKmh.isFinite()) {
                editor.putFloat(KEY_GATE_SPEED_KMH, current.speedKmh.toFloat())
            } else {
                editor.remove(KEY_GATE_SPEED_KMH)
            }
            if (!current.vehicleState.isNullOrBlank()) {
                editor.putString(KEY_GATE_VEHICLE_STATE, current.vehicleState)
            } else {
                editor.remove(KEY_GATE_VEHICLE_STATE)
            }
            editor.putLong(KEY_GATE_SAVED_AT_MS, System.currentTimeMillis())
            editor.apply()
        } catch (_: Exception) {
            Log.w(TAG, "persisted BLE unlock gate state could not be written; telemetry continues")
        }
    }

    private fun apply(frame: DecodedFrame, receivedAt: String) {
        val gateBefore = state.gateStateSnapshot()
        state.lastFrame = "0x${frame.id.toString(16)}"
        val s = frame.signals
        state.recordSocFrame(frame.id, s)
        when (frame.id) {
            850 -> {
                val displaySoc = s["Display_SoC"]
                state.setBatteryPercent(displaySoc, "Display_SoC", 4)
                displaySoc?.takeIf { it in 0.0..100.0 }?.let {
                    getSharedPreferences(PREFS, MODE_PRIVATE).edit()
                        .putFloat(KEY_DISPLAY_SOC, it.toFloat())
                        .apply()
                }
                (s["SOH_Disp"] ?: s["Pack_SoH"])?.let { state.batteryHealthPercent = it }
            }
            288 -> {
                s["Overall_Battery_Current"]?.let { state.batteryCurrent = it }
                updateChargeMeasurements()
            }
            336 -> {
                percent(s["Pack_SoH"])?.let { state.batteryHealthPercent = it }
                s["Delta_Voltage_00"]?.let { state.cellVoltageDeltaReportedMv = it * 1000 }
            }
            320 -> {
                s["Battery_Current_00"]?.let { state.batteryCurrent = it }
                updateChargeMeasurements()
            }
            787 -> {
                s["Vehicle_speed_in_kmph"]?.let { state.speedKmh = it }
                (s["Motor_Temprature"] ?: s["Motor_Temperature"])?.let {
                    state.motorTemperatureC = it
                }
                (s["MCU_Temperatute"] ?: s["MCU_Temperature"])?.let {
                    state.controllerTemperatureC = it
                }
            }
            547 -> {
                (s["Motor_Current"] ?: s["MCU_DC_Current"])?.let { state.motorCurrent = it }
            }
            347 -> {
                s["Rear_Brake_Press"]?.let { state.frontBrakePressed = it == 1.0 }
                s["Front_Brake_Press"]?.let { state.rearBrakePressed = it == 1.0 }
            }
            275 -> {
                state.vehicleState = when ((s["Vehicle_Discharge_Mode"] ?: 0.0).toInt()) {
                    0 -> "Parked"
                    2 -> "Normal"
                    3 -> "Sport"
                    4 -> "Custom"
                    5, 10, 13 -> "Reverse"
                    6 -> "Eco"
                    7 -> "Hyper"
                    else -> "Unknown"
                }
            }
            850 + 1 -> {
                (s["Vehicle_Range"] ?: s["Vehicle_Range_Normal"])?.let { state.rangeKm = it }
                s["Side_Stand_Status"]?.let { state.sideStandUp = it == 0.0 }
            }
            0x144 -> {
                val lockState = s["Vehicle_state_BCM_ULock"]
                if (lockState != null) state.updateLockState(
                    when (lockState) {
                        1.0 -> false
                        3.0 -> true
                        else -> state.locked
                    }
                )
            }
            0x180 -> {
                state.chargingRatePercent = s["Charging_Rate"]?.takeIf { it > 0 }
                if (state.chargerPluggedIn == null) {
                    state.charging = (state.chargingRatePercent ?: 0.0) > 0
                }
                updateChargeMeasurements()
            }
            400 -> {
                s["Time_to_chargeFC_100"]?.let { state.chargeTimeTo80SlowMin = it }
                s["Time_to_Full_chargeSC_00"]?.let { state.chargeTimeToFullSlowMin = it }
            }
            352 -> {
                s["Effective_Battery_Temperature_00"]?.let { state.packTemperatureC = it }
                s["Battery_Temperature_Min_00"]?.let { state.packTemperatureMinC = it }
                s["Battery_Temperature_Max_00"]?.let { state.packTemperatureMaxC = it }
            }
            420 -> {
                listOfNotNull(
                    s["BMS00_Pack_Temperature_01"], s["BMS00_Pack_Temperature_02"],
                    s["BMS00_Pack_Temperature_03"], s["BMS00_Pack_Temperature_04"]
                ).minOrNull()?.let { state.packTemperatureMinC = it }
                listOfNotNull(
                    s["BMS00_Pack_Temperature_01"], s["BMS00_Pack_Temperature_02"],
                    s["BMS00_Pack_Temperature_03"], s["BMS00_Pack_Temperature_04"]
                ).maxOrNull()?.let { state.packTemperatureMaxC = it }
            }
            423 -> {
                s["BMS00_Battery_Temperature_Display"]?.let { state.packTemperatureC = it }
                listOfNotNull(
                    s["BMS00_Pack_Temperature_05"], s["BMS00_Pack_Temperature_06"]
                ).minOrNull()?.let { state.packTemperatureMinC = it }
                listOfNotNull(
                    s["BMS00_Pack_Temperature_05"], s["BMS00_Pack_Temperature_06"]
                ).maxOrNull()?.let { state.packTemperatureMaxC = it }
            }
            424 -> {
                s["BMS00_Battery_Pack_Voltage_Measured"]?.let { state.packVoltage = it }
                listOfNotNull(
                    s["BMS00_PDU_Temperature_01"], s["BMS00_PDU_Temperature_02"]
                ).maxOrNull()?.let { state.pduTemperatureC = it }
                s["BMS00_Cell_Balancing_Temperature"]?.let { state.balancingTemperatureC = it }
                updateChargeMeasurements()
            }
            368 -> {
                if (!state.hasCompleteCellVoltages()) {
                    val min = s["BMS0_Cell_Min_Voltage"]
                    val max = s["BMS0_Cell_Max_Voltage"]
                    if (min != null && max != null && min > 0 && max > 0) {
                        state.cellVoltageMinV = min
                        state.cellVoltageMaxV = max
                        state.cellVoltageDeltaV = max - min
                        state.cellVoltageDeltaMv = (max - min) * 1000
                    }
                }
            }
            531 -> {
                // Advertised charger limits, not measured output.
            }
            1289 -> {
                val outputCurrent = s["DC_output_current"]
                val outputVoltage = s["Output_voltage"]
                if (outputCurrent != null && outputVoltage != null &&
                    outputCurrent > 0 && outputVoltage > 0
                ) {
                    state.chargingCurrentA = outputCurrent
                    state.chargingVoltageV = outputVoltage
                    state.chargingPowerW = outputCurrent * outputVoltage
                }
            }
            1581 -> {
                s["Charger_Plugged_In"]?.let { pluggedIn ->
                    state.chargerPluggedIn = pluggedIn > 0
                    updateChargeMeasurements()
                }
            }
            0x356 -> s["Odometer_Value_in_mtrs"]?.let {
                state.odometerKm = it / 1000.0
            }
            323 -> s["Odometer"]?.let {
                state.odometerKm = it
            }
            1780 -> {
                s["Vehicle_Range_Limp"]?.let { state.rangeEcoKm = it }
                s["Vehicle_Range_Normal"]?.let { state.rangeKm = it }
                s["Vehicle_Range_Sport"]?.let { state.rangeSportKm = it }
            }
        }
        if (frame.id in setOf(421, 422, 425, 426)) {
            state.updateCellVoltages(s)
        }
        state.updatedAt = receivedAt
        // Persist the gate snapshot only on a persistable transition (see
        // persistGateStateIfChanged): this runs per decoded frame, but the
        // SharedPreferences write fires at most on lock/state changes and
        // speed zero-crossings.
        persistGateStateIfChanged(gateBefore)
        // Publish one immutable view for the companion sampler. Cheap in-memory
        // copy; all queue I/O happens on the sampler's own coroutine.
        snapshots.captureFrom(state)
    }

    private fun updateChargeMeasurements() {
        val amps = state.batteryCurrent ?: return
        val chargingAmps = maxOf(0.0, amps)
        state.charging = amps > 0
        state.chargingCurrentA = chargingAmps
        val volts = state.packVoltage
        if (volts != null && amps > 0) {
            state.chargingVoltageV = volts
            state.chargingPowerW = chargingAmps * volts
        } else if (amps <= 0) {
            state.chargingPowerW = 0.0
        }
    }

    private fun percent(value: Double?): Double? = value?.let {
        when {
            it in 0.0..1.0 -> it * 100
            it in 0.0..100.0 -> it
            it <= 10000.0 -> it / 100
            else -> null
        }
    }

    private fun positive(value: Double?): Double? = value?.let { kotlin.math.abs(it) }

    override fun onDestroy() {
        locationSampler?.stop()
        locationSampler = null
        synchronized(companionLock) { companionShutdown = true }
        bleShutdown = true
        stopBleUnlock()
        // Refuse further vehicle-wake requests.
        vehicleWake.stop()
        // TEMPORARY DEBUG: flush/close any in-progress CAN capture.
        canCapture?.stop()
        stopCompanionJobs()
        nsd?.stop()
        discoveryResponder?.stop()
        discoveryResponder = null
        api?.stop()
        channel?.shutdownNow()
        scope.cancel()
        if (current === this) current = null
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        /** Explicit action: restart the companion child jobs, never the service. */
        const val ACTION_RESTART_COMPANION = "com.olaha.service.action.RESTART_COMPANION"

        /** Explicit action: restart BLE unlock only, never the service. */
        const val ACTION_RESTART_BLE_UNLOCK = "com.olaha.service.action.RESTART_BLE_UNLOCK"

        private const val TAG = "OlaTelemetry"
        private const val CHANNEL = "ola_telemetry"
        private const val NOTIFICATION_ID = 8765

        /**
         * The live service, used by [MainActivity] to read status without
         * binding. Always null when the service is not running.
         */
        @Volatile private var current: TelemetryService? = null

        /** One manager per process so the service and activity share its lock. */
        @Volatile private var sharedPairingCodes: PairingCodeManager? = null
        private val pairingCodesLock = Any()

        fun currentCompanionStatus(): CompanionSampler.Status? = current?.companionStatus()

        fun currentQueueStatus(): QueueStatus? = current?.companionQueueStatus()

        fun currentSyncStatus(): SyncStatus? = current?.companionSyncStatus()

        fun currentLocalSyncStatus(): LocalSyncStatus? = current?.companionLocalSyncStatus()

        fun currentBleStatus(): BleUnlockStatus? = current?.bleStatus()

        // TEMPORARY DEBUG CAN capture accessors, mirroring currentBleStatus().
        fun currentCanCaptureStatus(): CanCapture.Status? = current?.canCaptureStatus()

        fun currentCanCaptureStart(): CanCapture.Status? = current?.canCaptureStart()

        fun currentCanCaptureStop(): CanCapture.Status? = current?.canCaptureStop()
        private const val PREFS = "ola_telemetry"
        private const val KEY = "api_key"
        private const val KEY_DISPLAY_SOC = "display_soc_percent"
        // Persisted BLE unlock gate state (see restorePersistedGateState):
        // the last-known locked/speedKmh/vehicleState triple plus when it
        // was saved, restored across restarts only within the trust window.
        private const val KEY_GATE_LOCKED = "ble_unlock_gate_locked"
        private const val KEY_GATE_SPEED_KMH = "ble_unlock_gate_speed_kmh"
        private const val KEY_GATE_VEHICLE_STATE = "ble_unlock_gate_vehicle_state"
        private const val KEY_GATE_SAVED_AT_MS = "ble_unlock_gate_saved_at_ms"
        private const val GATE_STATE_MAX_AGE_MS = 48L * 60L * 60L * 1000L
        private val CAN_IDS = listOf(
            850, 851, 323, 787, 0x11C, 0x120, 0x140, 0x150, 0x15B, 0x160,
            0x170, 0x180, 0x190, 0x1A4, 0x1A5, 0x1A6, 0x1A7, 0x1A8, 0x1A9,
            0x1AA, 0x1B0, 0x1B1, 0x144, 0x356, 0x6F4, 0x113, 0x313, 0x223,
            0x224, 0x217, 0x218, 0x219, 0x122, 0x210, 0x213, 0x333, 0x334,
            0x410, 0x411, 0x430, 0x431, 0x508, 0x66E, 0x670, 0x6DA, 531,
            1289, 1581, 421, 422, 425, 426, 420, 423, 424, 368, 400, 547,
            275, 288, 336, 320, 284, 854, 1780
        )
        private val CAN_ID_SET = CAN_IDS.toSet()

        fun apiKey(context: Context): String {
            val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            return prefs.getString(KEY, null) ?: java.util.UUID.randomUUID().toString().also {
                prefs.edit().putString(KEY, it).apply()
            }
        }

        fun pairingCodeManager(context: Context): PairingCodeManager =
            sharedPairingCodes ?: synchronized(pairingCodesLock) {
                sharedPairingCodes ?: PairingCodeManager(
                    SharedPreferencesPairingCodeStore(
                        context.applicationContext
                            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                    )
                ).also { sharedPairingCodes = it }
            }
    }
}
