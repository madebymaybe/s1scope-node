package com.olaha.service

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.util.Log

class NsdAdvertiser(context: Context) {
    private val appContext = context.applicationContext
    private val nsd = appContext.getSystemService(NsdManager::class.java)
    private val wifiManager = appContext.getSystemService(WifiManager::class.java)

    /**
     * Held while registered: Android's Wi-Fi stack filters multicast traffic
     * (mDNS queries included) unless a multicast lock is held, so without it
     * the advert is registered but never answers and phones cannot discover
     * the scooter.
     */
    private var multicastLock: WifiManager.MulticastLock? = null
    private var registered = false
    private val listener = object : NsdManager.RegistrationListener {
        override fun onServiceRegistered(info: NsdServiceInfo) {
            registered = true
            Log.i(TAG, "mDNS service registered as ${info.serviceName}")
        }
        override fun onRegistrationFailed(info: NsdServiceInfo, errorCode: Int) {
            Log.w(TAG, "mDNS registration failed: $errorCode")
        }
        override fun onServiceUnregistered(info: NsdServiceInfo) {
            registered = false
        }
        override fun onUnregistrationFailed(info: NsdServiceInfo, errorCode: Int) {
            Log.w(TAG, "mDNS unregistration failed: $errorCode")
        }
    }

    fun start() {
        if (registered) return
        acquireMulticastLock()
        val info = NsdServiceInfo().apply {
            serviceName = "OlaHA Telemetry Service"
            serviceType = SERVICE_TYPE
            port = 8765
            setAttribute("api", "1")
            setAttribute("pairing", "required")
        }
        nsd.registerService(info, NsdManager.PROTOCOL_DNS_SD, listener)
    }

    fun stop() {
        if (registered) nsd.unregisterService(listener)
        registered = false
        releaseMulticastLock()
    }

    private fun acquireMulticastLock() {
        if (multicastLock != null) return
        val lock = wifiManager
            .createMulticastLock("s1scope-mdns-advertise")
            .apply { setReferenceCounted(false) }
        runCatching { lock.acquire() }
        multicastLock = lock
    }

    private fun releaseMulticastLock() {
        multicastLock?.let { lock -> runCatching { if (lock.isHeld) lock.release() } }
        multicastLock = null
    }

    companion object {
        const val SERVICE_TYPE = "_ola-telemetry._tcp"
        private const val TAG = "OlaNsd"
    }
}
