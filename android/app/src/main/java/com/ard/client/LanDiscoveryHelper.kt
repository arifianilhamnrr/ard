package com.ard.client

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.util.Log
import java.net.Inet4Address
import java.util.concurrent.Executors

/**
 * Combines Android native mDNS (NsdManager `_ard._tcp.`) + WifiManager.MulticastLock
 * so Linux (Avahi) and macOS (dns-sd) hosts are auto-discovered across any Wi-Fi network.
 */
class LanDiscoveryHelper(
    context: Context,
    private val onHostsUpdated: () -> Unit,
) {
    private val appCtx = context.applicationContext
    private val nsd = appCtx.getSystemService(Context.NSD_SERVICE) as? NsdManager
    private val wifi = appCtx.getSystemService(Context.WIFI_SERVICE) as? WifiManager
    private val executor = Executors.newSingleThreadExecutor()

    private var multicastLock: WifiManager.MulticastLock? = null
    private var discoveryListener: NsdManager.DiscoveryListener? = null
    private var started = false

    fun start() {
        if (started) return
        started = true

        runCatching {
            val lock = wifi?.createMulticastLock("ard-lan-discovery")
            lock?.setReferenceCounted(false)
            lock?.acquire()
            multicastLock = lock
        }

        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(regType: String) {
                Log.i(TAG, "mDNS discovery started for $regType")
            }

            override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                resolveService(serviceInfo)
            }

            override fun onServiceLost(serviceInfo: NsdServiceInfo) {}
            override fun onDiscoveryStopped(serviceType: String) {}
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                Log.w(TAG, "mDNS start failed: $errorCode")
            }

            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {}
        }
        discoveryListener = listener

        runCatching {
            nsd?.discoverServices("_ard._tcp.", NsdManager.PROTOCOL_DNS_SD, listener)
        }.onFailure {
            Log.w(TAG, "Failed starting NsdManager discovery: ${it.message}")
        }
    }

    private fun resolveService(serviceInfo: NsdServiceInfo) {
        val mgr = nsd ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            runCatching {
                mgr.registerServiceInfoCallback(
                    serviceInfo,
                    executor,
                    object : NsdManager.ServiceInfoCallback {
                        override fun onServiceInfoCallbackRegistrationFailed(errorCode: Int) {}
                        override fun onServiceUpdated(info: NsdServiceInfo) {
                            handleResolved(info)
                            runCatching { mgr.unregisterServiceInfoCallback(this) }
                        }

                        override fun onServiceLost() {}
                        override fun onServiceInfoCallbackUnregistered() {}
                    },
                )
            }
        } else {
            @Suppress("DEPRECATION")
            runCatching {
                mgr.resolveService(
                    serviceInfo,
                    object : NsdManager.ResolveListener {
                        override fun onResolveFailed(info: NsdServiceInfo, errorCode: Int) {}
                        override fun onServiceResolved(info: NsdServiceInfo) {
                            handleResolved(info)
                        }
                    },
                )
            }
        }
    }

    private fun handleResolved(info: NsdServiceInfo) {
        val ip = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            info.hostAddresses.firstOrNull { it is Inet4Address }?.hostAddress
                ?: info.hostAddresses.firstOrNull()?.hostAddress
        } else {
            @Suppress("DEPRECATION")
            info.host?.hostAddress
        } ?: return

        val attrs = info.attributes
        val hostId = attrs["host_id"]?.let { String(it) } ?: ""
        val osName = attrs["os"]?.let { String(it) } ?: ""
        val outputName = attrs["output"]?.let { String(it) } ?: ""
        val port = if (info.port > 0) info.port else 48100

        Log.i(TAG, "Resolved mDNS host '${info.serviceName}' ($hostId) -> $ip:$port ($osName)")
        ArdCore.nativeRegisterDiscoveredHost(
            hostId,
            info.serviceName ?: "ARD Host",
            osName,
            ip,
            port,
            outputName,
        )
        onHostsUpdated()
    }

    fun stop() {
        if (!started) return
        started = false
        discoveryListener?.let { listener ->
            runCatching { nsd?.stopServiceDiscovery(listener) }
        }
        discoveryListener = null
        multicastLock?.let { lock ->
            runCatching { if (lock.isHeld) lock.release() }
        }
        multicastLock = null
    }

    companion object {
        private const val TAG = "ArdDiscovery"
    }
}
