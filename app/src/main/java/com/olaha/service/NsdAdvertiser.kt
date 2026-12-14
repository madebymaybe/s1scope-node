package com.olaha.service

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.util.Log

class NsdAdvertiser(context: Context) {
    private val nsd = context.getSystemService(NsdManager::class.java)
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
    }

    companion object {
        const val SERVICE_TYPE = "_ola-telemetry._tcp"
        private const val TAG = "OlaNsd"
    }
}
