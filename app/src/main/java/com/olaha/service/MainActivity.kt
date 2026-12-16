package com.olaha.service

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Typeface
import android.location.LocationManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.content.ContextCompat
import com.google.zxing.BarcodeFormat
import com.google.zxing.MultiFormatWriter
import com.google.zxing.common.BitMatrix
import com.olaha.service.companion.CompanionConfig
import com.olaha.service.companion.CompanionConfigStore
import com.olaha.service.companion.CompanionSettingsDraft
import com.olaha.service.companion.CompanionSettingsField
import com.olaha.service.companion.CompanionSettingsValidator
import java.net.Inet4Address
import java.net.NetworkInterface
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.roundToInt

class MainActivity : Activity() {
    private val statusHandler = Handler(Looper.getMainLooper())
    private lateinit var companionConfig: CompanionConfig

    private lateinit var statusText: TextView
    private lateinit var locationHint: TextView
    private lateinit var locationButton: Button
    private lateinit var applyResult: TextView

    private lateinit var pairingText: TextView
    private lateinit var pairingQr: ImageView
    private var pairingTextColor: Int = 0
    private var pairingQrSize: Int = 0
    private var pairingQrPayload: String? = null
    private var pairingHost: String? = null

    private lateinit var samplerEnabledCheck: CheckBox
    private lateinit var sampleIntervalInput: EditText
    private lateinit var sampleIntervalError: TextView
    private lateinit var fullRefreshInput: EditText
    private lateinit var fullRefreshError: TextView
    private lateinit var queueCapInput: EditText
    private lateinit var queueCapError: TextView
    private lateinit var retentionDaysInput: EditText
    private lateinit var retentionDaysError: TextView
    private lateinit var fsyncCheck: CheckBox
    private lateinit var evictionCheck: CheckBox

    private lateinit var syncEnabledCheck: CheckBox
    private lateinit var relayHostInput: EditText
    private lateinit var relayHostError: TextView
    private lateinit var relayPortInput: EditText
    private lateinit var relayPortError: TextView
    private lateinit var relayTlsCheck: CheckBox
    private lateinit var phoneIdInput: EditText
    private lateinit var phoneIdError: TextView
    private lateinit var syncWarning: TextView
    private lateinit var liveTelemetryCheck: CheckBox
    private lateinit var liveIntervalInput: EditText
    private lateinit var liveIntervalError: TextView
    private lateinit var deleteUnverifiedCheck: CheckBox
    private lateinit var localSyncEnabledCheck: CheckBox
    private lateinit var localSyncPortInput: EditText
    private lateinit var localSyncPortError: TextView

    private val statusTick = object : Runnable {
        override fun run() {
            refreshCompanionStatus()
            refreshPairing()
            statusHandler.postDelayed(this, STATUS_REFRESH_MS)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ContextCompat.startForegroundService(this, Intent(this, TelemetryService::class.java))
        companionConfig = CompanionConfigStore(this).load()
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(24, 24, 24, 24)
        }
        root.addView(pairingSection())
        root.addView(divider())
        root.addView(statusSection())
        root.addView(divider())
        root.addView(settingsSection())
        setContentView(ScrollView(this).apply { addView(root) })
        requestLocationPermissionIfNeeded()
    }

    /**
     * Asks for location access, in the order the platform requires: fine/coarse
     * first, then background location as a separate step. A denial is harmless:
     * the location sampler simply never registers and the status line says so.
     */
    private fun requestLocationPermissionIfNeeded() {
        if (!LocationPermissions.hasForeground(
                hasPermission(Manifest.permission.ACCESS_FINE_LOCATION),
                hasPermission(Manifest.permission.ACCESS_COARSE_LOCATION)
            )
        ) {
            requestPermissions(
                arrayOf(
                    Manifest.permission.ACCESS_FINE_LOCATION,
                    Manifest.permission.ACCESS_COARSE_LOCATION
                ),
                REQUEST_LOCATION_PERMISSION
            )
            return
        }
        requestBackgroundLocationStep()
    }

    /**
     * Background location must be asked for separately. On Android 10 the
     * system shows a dialog ("Allow all the time"); on Android 11+ only the
     * settings screen can grant it, so the status section explains that and
     * offers a button instead of firing a request that the system ignores.
     */
    private fun requestBackgroundLocationStep() {
        val state = LocationPermissions.backgroundState(
            Build.VERSION.SDK_INT,
            hasPermission(Manifest.permission.ACCESS_FINE_LOCATION),
            hasPermission(Manifest.permission.ACCESS_COARSE_LOCATION),
            hasPermission(Manifest.permission.ACCESS_BACKGROUND_LOCATION)
        )
        if (state == LocationPermissions.BackgroundState.REQUESTABLE) {
            requestPermissions(
                arrayOf(Manifest.permission.ACCESS_BACKGROUND_LOCATION),
                REQUEST_BACKGROUND_LOCATION
            )
        }
        refreshLocationPermissionUi()
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        when (requestCode) {
            // Foreground was just decided: continue with the background step.
            REQUEST_LOCATION_PERMISSION -> requestBackgroundLocationStep()
            REQUEST_BACKGROUND_LOCATION -> refreshLocationPermissionUi()
        }
        refreshCompanionStatus()
    }

    private fun hasPermission(permission: String): Boolean =
        ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED

    /** Status line plus one action for the current location-permission state. */
    private fun refreshLocationPermissionUi() {
        if (!::locationHint.isInitialized) return
        val state = LocationPermissions.backgroundState(
            Build.VERSION.SDK_INT,
            hasPermission(Manifest.permission.ACCESS_FINE_LOCATION),
            hasPermission(Manifest.permission.ACCESS_COARSE_LOCATION),
            hasPermission(Manifest.permission.ACCESS_BACKGROUND_LOCATION)
        )
        when (state) {
            LocationPermissions.BackgroundState.GRANTED -> {
                locationHint.text = "Location: foreground and background access granted."
                locationButton.visibility = View.GONE
            }
            LocationPermissions.BackgroundState.REQUESTABLE -> {
                locationHint.text =
                    "Location: foreground only. Allow background location so GPS keeps " +
                        "working with the screen off."
                locationButton.text = "Allow background location"
                locationButton.visibility = View.VISIBLE
            }
            LocationPermissions.BackgroundState.SETTINGS_REQUIRED -> {
                locationHint.text =
                    "Location: foreground only. For GPS in the background set Location to " +
                        "\"Allow all the time\" in the app settings."
                locationButton.text = "Open app settings"
                locationButton.visibility = View.VISIBLE
            }
            LocationPermissions.BackgroundState.NOT_APPLICABLE -> {
                locationHint.text =
                    "Location: not granted. GPS stays unavailable until location access is allowed."
                locationButton.text = "Allow location"
                locationButton.visibility = View.VISIBLE
            }
        }
    }

    private fun onLocationButtonClick() {
        val state = LocationPermissions.backgroundState(
            Build.VERSION.SDK_INT,
            hasPermission(Manifest.permission.ACCESS_FINE_LOCATION),
            hasPermission(Manifest.permission.ACCESS_COARSE_LOCATION),
            hasPermission(Manifest.permission.ACCESS_BACKGROUND_LOCATION)
        )
        when (state) {
            LocationPermissions.BackgroundState.REQUESTABLE -> requestPermissions(
                arrayOf(Manifest.permission.ACCESS_BACKGROUND_LOCATION),
                REQUEST_BACKGROUND_LOCATION
            )
            LocationPermissions.BackgroundState.SETTINGS_REQUIRED -> startActivity(
                Intent(
                    Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.fromParts("package", packageName, null)
                )
            )
            LocationPermissions.BackgroundState.NOT_APPLICABLE -> requestPermissions(
                arrayOf(
                    Manifest.permission.ACCESS_FINE_LOCATION,
                    Manifest.permission.ACCESS_COARSE_LOCATION
                ),
                REQUEST_LOCATION_PERMISSION
            )
            LocationPermissions.BackgroundState.GRANTED -> Unit
        }
    }

    /** Human-readable GPS state for the status section; never throws. */
    private fun gpsStatusLabel(): String {
        val fine = ContextCompat.checkSelfPermission(
            this, Manifest.permission.ACCESS_FINE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED
        val coarse = ContextCompat.checkSelfPermission(
            this, Manifest.permission.ACCESS_COARSE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED
        if (!fine && !coarse) return "denied (grant location permission)"
        val manager = getSystemService(LocationManager::class.java)
            ?: return "unavailable (no LocationManager)"
        if (!manager.allProviders.contains(LocationManager.GPS_PROVIDER)) {
            return "unavailable (no gps provider)"
        }
        return if (manager.isProviderEnabled(LocationManager.GPS_PROVIDER)) {
            "available (gps)"
        } else {
            "unavailable (gps disabled)"
        }
    }

    override fun onResume() {
        super.onResume()
        companionConfig = CompanionConfigStore(this).load()
        // Re-resolve the LAN address when returning to the screen.
        pairingHost = null
        refreshPairing()
        refreshCompanionStatus()
        statusHandler.postDelayed(statusTick, STATUS_REFRESH_MS)
    }

    override fun onPause() {
        statusHandler.removeCallbacks(statusTick)
        super.onPause()
    }

    // --- Home Assistant pairing -----------------------------------------

    private fun pairingSection(): View {
        val qrSize = (720 * 0.35).roundToInt()
        pairingQrSize = qrSize
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        pairingText = TextView(this).apply {
            textSize = 14f
            setTextIsSelectable(true)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        pairingTextColor = pairingText.currentTextColor
        layout.addView(pairingText)
        layout.addView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(qrSize, LinearLayout.LayoutParams.WRAP_CONTENT)
            pairingQr = ImageView(this@MainActivity).apply {
                contentDescription = "Home Assistant pairing QR code"
                layoutParams = LinearLayout.LayoutParams(qrSize, qrSize)
            }
            addView(pairingQr)
            addView(TextView(this@MainActivity).apply {
                text = "Scan for pairing"
                textSize = 11f
                gravity = Gravity.CENTER
                setPadding(0, 8, 0, 0)
            })
        })
        refreshPairing()
        return layout
    }

    /**
     * Re-reads the pairing code. Called on the status tick so a code consumed
     * by Home Assistant is replaced on screen as soon as the service rotates
     * it. The QR bitmap is only rebuilt when its payload actually changes.
     */
    private fun refreshPairing() {
        if (!::pairingText.isInitialized || !::pairingQr.isInitialized) return
        val manager = TelemetryService.pairingCodeManager(this)
        val pairingCode = manager.currentCode()
        val host = pairingHost ?: localIpv4Address().also { pairingHost = it }
        val apiKey = TelemetryService.apiKey(this)
        if (pairingCode == null) {
            pairingText.setTextColor(ERROR_COLOR)
            pairingText.text = buildString {
                appendLine("OlaHA Telemetry Service")
                appendLine("Version ${BuildConfig.VERSION_NAME} (build ${BuildConfig.VERSION_CODE})")
                appendLine()
                appendLine("PAIRING UNAVAILABLE: the pairing state could not be persisted.")
                appendLine("Check the head unit's storage and restart the telemetry service.")
                appendLine()
                appendLine("API key fallback:")
                append(apiKey)
            }
            return
        }
        pairingText.setTextColor(pairingTextColor)
        pairingText.text = buildString {
            appendLine("OlaHA Telemetry Service")
            appendLine("Version ${BuildConfig.VERSION_NAME} (build ${BuildConfig.VERSION_CODE})")
            appendLine()
            appendLine("Service status: running")
            appendLine("API host: ${host.ifBlank { "discover via mDNS" }}")
            appendLine("API port: 8765")
            appendLine()
            appendLine("Home Assistant pairing code:")
            appendLine(pairingCode)
            appendLine()
            appendLine("Open Home Assistant and add OlaHA Telemetry Service.")
            appendLine("Use mDNS discovery, then enter this code.")
            appendLine()
            appendLine("API key fallback:")
            append(apiKey)
        }
        val qrPayload = if (host.isBlank()) {
            "ola-scooter://pair?v=1&port=8765&code=$pairingCode"
        } else {
            "ola-scooter://pair?v=1&host=$host&port=8765&code=$pairingCode"
        }
        if (qrPayload != pairingQrPayload) {
            pairingQrPayload = qrPayload
            pairingQr.setImageBitmap(qrBitmap(qrPayload, pairingQrSize))
        }
    }

    // --- companion live status ------------------------------------------

    private fun statusSection(): LinearLayout {
        val group = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        group.addView(sectionTitle("Companion live status"))
        statusText = TextView(this).apply {
            textSize = 12f
            typeface = Typeface.MONOSPACE
            setTextIsSelectable(true)
            setBackgroundColor(0xFFF2F2F2.toInt())
            setPadding(16, 16, 16, 16)
            text = "Waiting for the telemetry service..."
        }
        group.addView(statusText)
        locationHint = TextView(this).apply {
            textSize = 12f
            setPadding(16, 8, 16, 0)
        }
        group.addView(locationHint)
        locationButton = Button(this).apply {
            setOnClickListener { onLocationButtonClick() }
        }
        group.addView(locationButton)
        refreshLocationPermissionUi()
        return group
    }

    private fun refreshCompanionStatus() {
        if (!::statusText.isInitialized) return
        val sampler = TelemetryService.currentCompanionStatus()
        val queue = TelemetryService.currentQueueStatus()
        val sync = TelemetryService.currentSyncStatus()
        val localSync = TelemetryService.currentLocalSyncStatus()
        val config = companionConfig
        statusText.text = buildString {
            append("Pipeline: ").append(if (config.enabled) "enabled" else "disabled")
            append("    Sync: ").append(if (config.syncEnabled) "enabled" else "disabled")
            append("    Retention: ").append(config.retentionDays).append(" days")
            appendLine()
            append("Relay: ").append(relayLabel(config))
            appendLine()
            append("GPS: ").append(gpsStatusLabel())
            appendLine()
            appendLine()
            appendLine("Sampler")
            if (sampler == null) {
                appendLine("  not running (pipeline disabled or starting)")
            } else {
                appendLine("  running: ${yesNo(sampler.running)}")
                appendLine("  last sample: ${formatTime(sampler.lastSampleWallClockMillis)}    last sequence: ${sampler.lastSequence ?: "-"}")
                appendLine("  queue depth: ${sampler.queueDepth}    stored: ${sampler.samplesStored}    dropped: ${sampler.samplesDropped}    failed: ${sampler.samplesFailed}")
                appendLine("  consecutive failures: ${sampler.consecutiveFailures}")
                appendLine("  last error: ${sampler.lastError ?: "none"}")
            }
            appendLine()
            appendLine("Queue")
            if (queue == null) {
                appendLine("  not open")
            } else {
                appendLine("  used: ${formatMb(queue.bytes)}    records: ${queue.recordCount}    segments: ${queue.segmentCount}")
                appendLine("  oldest age: ${formatAge(queue.oldestRecordAgeMillis)}    pending upload: ${queue.pendingRecords}    ack through: ${queue.ackThrough}")
                appendLine("  newest sequence: ${queue.newestSequence}    append failures: ${queue.appendFailures}")
                val gaps = queue.evictedRanges.size + queue.droppedRanges.size
                appendLine("  gaps: $gaps (evicted ${queue.evictedRanges.size}, dropped ${queue.droppedRanges.size})")
                appendLine("  pending gap: ${queue.pendingGap?.let { "${it.first}-${it.last}" } ?: "none"}")
            }
            appendLine()
            appendLine("Sync")
            if (sync == null) {
                appendLine("  not running")
            } else {
                appendLine("  phase: ${sync.phase}    connected: ${yesNo(sync.connected)}    running: ${yesNo(sync.running)}")
                appendLine("  uploaded through: ${sync.uploadedThrough}    acked through: ${sync.ackedThrough}")
                appendLine("  last successful sync: ${formatTime(sync.lastUploadWallClockMillis)}    last phone ack: ${formatTime(sync.lastAckWallClockMillis)}")
                appendLine("  batches: ${sync.batchesUploaded}    records: ${sync.recordsUploaded}    verified acks: ${sync.verifiedAcks}")
                appendLine("  retained unverified acks: ${sync.retainedUnverifiedAcks}    deleted on unverified: ${sync.deletedOnUnverifiedAcks}")
                appendLine("  consecutive failures: ${sync.consecutiveFailures}    retry in: ${sync.nextRetryInMs?.let { "${it} ms" } ?: "-"}")
                appendLine("  pending batch: ${sync.pendingBatchBytes} bytes")
                appendLine("  paused for local phone: ${yesNo(sync.pausedForLocalPhone)}")
                appendLine("  live telemetry: ${yesNo(config.liveTelemetryEnabled)}    last live frame: ${formatTime(sync.lastLiveTelemetryWallClockMillis)}")
                appendLine("  live frames sent: ${sync.liveFramesSent}    dropped: ${sync.liveFramesDropped}    last live error: ${sync.lastLiveError ?: "none"}")
                appendLine("  last error: ${sync.lastError ?: "none"}")
            }
            appendLine()
            appendLine("Local sync (LAN)")
            if (localSync == null) {
                appendLine("  not running")
            } else {
                appendLine("  listening: ${yesNo(localSync.listening)}    port: ${localSync.port}")
                appendLine("  connected phones: ${localSync.connectedPhones}")
                appendLine("  batches served: ${localSync.batchesServed}    records served: ${localSync.recordsServed}")
                appendLine("  last served sequence: ${localSync.lastServedSequence ?: "-"}")
                appendLine("  last local ack: seq ${localSync.lastAckSequence ?: "-"} at ${formatTime(localSync.lastAckWallClockMillis)}")
                appendLine("  verified acks: ${localSync.verifiedAcks}    retained unverified: ${localSync.retainedUnverifiedAcks}    deleted on unverified: ${localSync.deletedOnUnverifiedAcks}")
                appendLine("  last error: ${localSync.lastError ?: "none"}")
            }
        }
        refreshLocationPermissionUi()
    }

    // --- companion settings ---------------------------------------------

    private fun settingsSection(): LinearLayout {
        val group = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        group.addView(sectionTitle("Companion pipeline settings"))
        group.addView(bodyText(
            "Separate from the Home Assistant pairing above. These values live in their own " +
                "preferences and never change the HA API key or pairing state."
        ))

        group.addView(subTitle("Sampler"))
        samplerEnabledCheck = addCheck(group, "Enable companion sampler", companionConfig.enabled)
        addInput(
            group,
            "Sample interval (ms)",
            companionConfig.sampleIntervalMs.toString(),
            InputType.TYPE_CLASS_NUMBER
        ).let { sampleIntervalInput = it.first; sampleIntervalError = it.second }
        addInput(
            group,
            "Full refresh every N samples (0 = off)",
            companionConfig.fullSnapshotEvery.toString(),
            InputType.TYPE_CLASS_NUMBER
        ).let { fullRefreshInput = it.first; fullRefreshError = it.second }
        addInput(
            group,
            "Queue cap (MB)",
            queueCapMbText(companionConfig.queueCapBytes),
            InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
        ).let { queueCapInput = it.first; queueCapError = it.second }
        addInput(
            group,
            "Retention (days)",
            companionConfig.retentionDays.toString(),
            InputType.TYPE_CLASS_NUMBER
        ).let { retentionDaysInput = it.first; retentionDaysError = it.second }
        fsyncCheck = addCheck(group, "fsync on append (durable, slower)", companionConfig.fsyncOnAppend)
        evictionCheck = addCheck(
            group,
            "Allow eviction of old records when the queue is full",
            companionConfig.evictionAllowed
        )

        group.addView(subTitle("Relay sync"))
        syncEnabledCheck = addCheck(group, "Enable relay sync", companionConfig.syncEnabled)
        addInput(group, "Relay host", companionConfig.relayHost)
            .let { relayHostInput = it.first; relayHostError = it.second }
        addInput(
            group,
            "Relay port",
            if (companionConfig.relayPort == 0) "" else companionConfig.relayPort.toString(),
            InputType.TYPE_CLASS_NUMBER
        ).let { relayPortInput = it.first; relayPortError = it.second }
        relayTlsCheck = addCheck(group, "Use TLS for the relay connection", companionConfig.relayTls)
        addInput(
            group,
            "Phone ID (32 hex characters, 16 bytes)",
            companionConfig.phoneIdHex,
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        ).let { phoneIdInput = it.first; phoneIdError = it.second }
        group.addView(bodyText("Enter the phone ID shown in S1Scope Mobile -> Relay settings"))

        liveTelemetryCheck = addCheck(
            group,
            "Enable live telemetry over the relay (ephemeral, latest-wins)",
            companionConfig.liveTelemetryEnabled
        )
        addInput(
            group,
            "Live telemetry interval (ms)",
            companionConfig.liveIntervalMs.toString(),
            InputType.TYPE_CLASS_NUMBER
        ).let { liveIntervalInput = it.first; liveIntervalError = it.second }
        group.addView(bodyText(
            "Only active while relay sync above is enabled and its stream is authenticated. " +
                "Live frames are display hints only: they are never queued, acknowledged, or " +
                "used to delete queued records."
        ))

        deleteUnverifiedCheck = addCheck(
            group,
            "DANGEROUS (dev): delete queue records on an unverified relay ack",
            companionConfig.syncDeleteOnUnverifiedAck
        )
        deleteUnverifiedCheck.setTextColor(ERROR_COLOR)
        group.addView(bodyText(
            "Only for development. A malicious relay could then delete records the phone " +
                "never stored (violates ADR-0004). Leave this off unless you know why you need it."
        ))

        group.addView(subTitle("Local sync (phone on the same LAN)"))
        localSyncEnabledCheck = addCheck(
            group,
            "Enable the local sync server (phone connects directly to the scooter)",
            companionConfig.localSyncEnabled
        )
        addInput(
            group,
            "Local sync port",
            companionConfig.localSyncPort.toString(),
            InputType.TYPE_CLASS_NUMBER
        ).let { localSyncPortInput = it.first; localSyncPortError = it.second }
        group.addView(bodyText(
            "The phone must be on the scooter's network. Auth v1 is the Home Assistant API " +
                "key sent as x-api-key metadata (dev-level until companion pairing exists). " +
                "The connection is plaintext; TLS is not implemented yet."
        ))
        syncWarning = addErrorView(group)

        group.addView(Button(this).apply {
            text = "Save / Apply companion settings"
            setOnClickListener { applyCompanionSettings() }
        })
        applyResult = TextView(this).apply {
            textSize = 13f
            setPadding(0, 8, 0, 0)
        }
        group.addView(applyResult)
        return group
    }

    private fun applyCompanionSettings() {
        val validation = CompanionSettingsValidator.validate(currentDraft(), companionConfig)
        bindMessage(sampleIntervalError, validation.errors[CompanionSettingsField.SAMPLE_INTERVAL])
        bindMessage(fullRefreshError, validation.errors[CompanionSettingsField.FULL_SNAPSHOT_EVERY])
        bindMessage(queueCapError, validation.errors[CompanionSettingsField.QUEUE_CAP])
        bindMessage(retentionDaysError, validation.errors[CompanionSettingsField.RETENTION])
        bindMessage(relayHostError, validation.errors[CompanionSettingsField.RELAY_HOST])
        bindMessage(relayPortError, validation.errors[CompanionSettingsField.RELAY_PORT])
        bindMessage(localSyncPortError, validation.errors[CompanionSettingsField.LOCAL_SYNC_PORT])
        bindMessage(liveIntervalError, validation.errors[CompanionSettingsField.LIVE_INTERVAL])
        bindMessage(
            phoneIdError,
            validation.errors[CompanionSettingsField.PHONE_ID],
            validation.warnings[CompanionSettingsField.PHONE_ID]
        )
        bindMessage(
            syncWarning,
            validation.errors[CompanionSettingsField.SYNC],
            validation.warnings[CompanionSettingsField.SYNC]
        )

        val config = validation.config
        if (config == null) {
            applyResult.setTextColor(ERROR_COLOR)
            applyResult.text = "Not saved: fix the highlighted fields."
            return
        }
        CompanionConfigStore(this).save(config)
        companionConfig = config
        // Show the normalized value that was actually persisted.
        phoneIdInput.setText(config.phoneIdHex)
        liveIntervalInput.setText(config.liveIntervalMs.toString())
        // Restarts only the companion child jobs; HA telemetry keeps running.
        startService(
            Intent(this, TelemetryService::class.java)
                .setAction(TelemetryService.ACTION_RESTART_COMPANION)
        )
        applyResult.setTextColor(SUCCESS_COLOR)
        applyResult.text = "Saved. Companion pipeline restarting (Home Assistant is not interrupted)."
        refreshCompanionStatus()
    }

    private fun currentDraft(): CompanionSettingsDraft = CompanionSettingsDraft(
        samplerEnabled = samplerEnabledCheck.isChecked,
        sampleIntervalMs = sampleIntervalInput.text.toString(),
        fullSnapshotEvery = fullRefreshInput.text.toString(),
        queueCapMb = queueCapInput.text.toString(),
        retentionDays = retentionDaysInput.text.toString(),
        fsyncOnAppend = fsyncCheck.isChecked,
        evictionAllowed = evictionCheck.isChecked,
        syncEnabled = syncEnabledCheck.isChecked,
        relayHost = relayHostInput.text.toString(),
        relayPort = relayPortInput.text.toString(),
        relayTls = relayTlsCheck.isChecked,
        phoneIdHex = phoneIdInput.text.toString(),
        liveTelemetryEnabled = liveTelemetryCheck.isChecked,
        liveIntervalMs = liveIntervalInput.text.toString(),
        syncDeleteOnUnverifiedAck = deleteUnverifiedCheck.isChecked,
        localSyncEnabled = localSyncEnabledCheck.isChecked,
        localSyncPort = localSyncPortInput.text.toString()
    )

    // --- small view helpers ---------------------------------------------

    private fun sectionTitle(value: String): TextView =
        TextView(this).apply {
            text = value
            textSize = 18f
            setTypeface(typeface, Typeface.BOLD)
            setPadding(0, 16, 0, 8)
        }

    private fun subTitle(value: String): TextView =
        TextView(this).apply {
            text = value
            textSize = 15f
            setTypeface(typeface, Typeface.BOLD)
            setPadding(0, 16, 0, 4)
        }

    private fun bodyText(value: String): TextView =
        TextView(this).apply {
            text = value
            textSize = 12f
            setPadding(0, 4, 0, 4)
        }

    private fun divider(): View =
        View(this).apply {
            setBackgroundColor(0xFFDDDDDD.toInt())
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                1
            ).apply { topMargin = 12; bottomMargin = 4 }
        }

    private fun addCheck(parent: LinearLayout, label: String, checked: Boolean): CheckBox =
        CheckBox(this).apply {
            text = label
            isChecked = checked
            textSize = 13f
        }.also { parent.addView(it) }

    private fun addInput(
        parent: LinearLayout,
        label: String,
        value: String,
        inputType: Int = InputType.TYPE_CLASS_TEXT
    ): Pair<EditText, TextView> {
        parent.addView(TextView(this).apply {
            text = label
            textSize = 13f
            setPadding(0, 12, 0, 4)
        })
        val input = EditText(this).apply {
            setText(value)
            this.inputType = inputType
            textSize = 14f
            setSingleLine()
        }
        parent.addView(input)
        return input to addErrorView(parent)
    }

    private fun addErrorView(parent: LinearLayout): TextView =
        TextView(this).apply {
            textSize = 12f
            visibility = View.GONE
        }.also { parent.addView(it) }

    private fun bindMessage(view: TextView, error: String?, warning: String? = null) {
        when {
            error != null -> {
                view.text = error
                view.setTextColor(ERROR_COLOR)
                view.visibility = View.VISIBLE
            }
            warning != null -> {
                view.text = warning
                view.setTextColor(WARNING_COLOR)
                view.visibility = View.VISIBLE
            }
            else -> {
                view.text = ""
                view.visibility = View.GONE
            }
        }
    }

    // --- formatting ------------------------------------------------------

    private fun yesNo(value: Boolean): String = if (value) "yes" else "no"

    private fun relayLabel(config: CompanionConfig): String {
        val host = config.relayHost.ifBlank { "(not set)" }
        val port = if (config.relayPort == 0) "-" else config.relayPort.toString()
        return "$host:$port (${if (config.relayTls) "TLS" else "plaintext"})"
    }

    private fun queueCapMbText(bytes: Long): String {
        val mb = bytes / (1024.0 * 1024.0)
        return String.format(Locale.US, "%.2f", mb).trimEnd('0').trimEnd('.')
    }

    private fun formatMb(bytes: Long): String =
        String.format(Locale.US, "%.1f MB", bytes / (1024.0 * 1024.0))

    private fun formatTime(millis: Long?): String =
        millis?.let {
            Instant.ofEpochMilli(it).atZone(ZoneId.systemDefault()).format(TIME_FORMAT)
        } ?: "-"

    private fun formatAge(millis: Long?): String {
        if (millis == null) return "-"
        val seconds = millis / 1000
        return when {
            seconds < 60 -> "${seconds}s"
            seconds < 3600 -> "${seconds / 60}m ${seconds % 60}s"
            else -> "${seconds / 3600}h ${(seconds % 3600) / 60}m"
        }
    }

    private fun localIpv4Address(): String =
        runCatching {
            NetworkInterface.getNetworkInterfaces().toList()
                .flatMap { it.inetAddresses.toList() }
                .filterIsInstance<Inet4Address>()
                .firstOrNull { !it.isLoopbackAddress && it.isSiteLocalAddress }
                ?.hostAddress
        }.getOrNull() ?: ""

    private fun qrBitmap(value: String, size: Int): Bitmap {
        val matrix: BitMatrix = MultiFormatWriter().encode(
            value, BarcodeFormat.QR_CODE, size, size
        )
        return Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888).also { bitmap ->
            for (x in 0 until size) {
                for (y in 0 until size) {
                    bitmap.setPixel(x, y, if (matrix[x, y]) 0xff000000.toInt() else 0xffffffff.toInt())
                }
            }
        }
    }

    companion object {
        private const val REQUEST_LOCATION_PERMISSION = 1001
        private const val REQUEST_BACKGROUND_LOCATION = 1002
        private const val STATUS_REFRESH_MS = 1_000L
        private val TIME_FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm:ss", Locale.US)
        private val ERROR_COLOR = 0xFFB00020.toInt()
        private val WARNING_COLOR = 0xFFB26A00.toInt()
        private val SUCCESS_COLOR = 0xFF2E7D32.toInt()
    }
}
