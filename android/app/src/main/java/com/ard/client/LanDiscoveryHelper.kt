package com.ard.client

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.util.Log
import java.net.Inet4Address
import java.util.ArrayDeque
import java.util.concurrent.Executors

/** A Sunshine or Screen Sharing server announced on the local network. */
data class NearbyServer(
    val protocol: String,
    val name: String,
    val address: String,
    val port: Int,
)

/**
 * Android mDNS discovery + multicast lock. ARD hosts (`_ard._tcp`) go into the Rust registry;
 * Sunshine (`_nvstream._tcp`) and macOS Screen Sharing (`_rfb._tcp`) are reported as [NearbyServer].
 */
class LanDiscoveryHelper(
    context: Context,
    private val onArdHostsUpdated: () -> Unit,
    private val onNearby: (NearbyServer) -> Unit,
) {
    private val appCtx = context.applicationContext
    private val nsd = appCtx.getSystemService(Context.NSD_SERVICE) as? NsdManager
    private val wifi = appCtx.getSystemService(Context.WIFI_SERVICE) as? WifiManager
    private val executor = Executors.newSingleThreadExecutor()

    private var multicastLock: WifiManager.MulticastLock? = null
    private val listeners = mutableListOf<NsdManager.DiscoveryListener>()
    private var started = false

    // Before Android 14 only one resolve may be in flight at a time.
    private val resolveQueue = ArrayDeque<Pair<NsdServiceInfo, String>>()
    private var resolving = false

    fun start() {
        if (started) return
        started = true

        runCatching {
            val lock = wifi?.createMulticastLock("ard-lan-discovery")
            lock?.setReferenceCounted(false)
            lock?.acquire()
            multicastLock = lock
        }

        for (type in listOf(TYPE_ARD, TYPE_SUNSHINE, TYPE_VNC)) {
            val listener = object : NsdManager.DiscoveryListener {
                override fun onDiscoveryStarted(regType: String) {
                    Log.i(TAG, "mDNS discovery started for $regType")
                }

                override fun onServiceFound(serviceInfo: NsdServiceInfo) = resolveService(serviceInfo, type)
                override fun onServiceLost(serviceInfo: NsdServiceInfo) {}
                override fun onDiscoveryStopped(serviceType: String) {}
                override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                    Log.w(TAG, "mDNS start failed for $serviceType: $errorCode")
                }

                override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {}
            }
            listeners += listener
            runCatching { nsd?.discoverServices(type, NsdManager.PROTOCOL_DNS_SD, listener) }
                .onFailure { Log.w(TAG, "Failed starting discovery for $type: ${it.message}") }
        }
    }

    private fun resolveService(serviceInfo: NsdServiceInfo, type: String) {
        val mgr = nsd ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            runCatching {
                mgr.registerServiceInfoCallback(
                    serviceInfo,
                    executor,
                    object : NsdManager.ServiceInfoCallback {
                        override fun onServiceInfoCallbackRegistrationFailed(errorCode: Int) {}
                        override fun onServiceUpdated(info: NsdServiceInfo) {
                            handleResolved(info, type)
                            runCatching { mgr.unregisterServiceInfoCallback(this) }
                        }

                        override fun onServiceLost() {}
                        override fun onServiceInfoCallbackUnregistered() {}
                    },
                )
            }
        } else {
            synchronized(resolveQueue) { resolveQueue.add(serviceInfo to type) }
            resolveNext()
        }
    }

    @Suppress("DEPRECATION")
    private fun resolveNext() {
        val (next, type) = synchronized(resolveQueue) {
            if (resolving) return
            val item = resolveQueue.poll() ?: return
            resolving = true
            item
        }
        fun finished() {
            synchronized(resolveQueue) { resolving = false }
            resolveNext()
        }
        runCatching {
            nsd?.resolveService(
                next,
                object : NsdManager.ResolveListener {
                    override fun onResolveFailed(info: NsdServiceInfo, errorCode: Int) = finished()
                    override fun onServiceResolved(info: NsdServiceInfo) {
                        handleResolved(info, type)
                        finished()
                    }
                },
            )
        }.onFailure { finished() }
    }

    private fun handleResolved(info: NsdServiceInfo, type: String) {
        val ip = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            info.hostAddresses.firstOrNull { it is Inet4Address }?.hostAddress
                ?: info.hostAddresses.firstOrNull()?.hostAddress
        } else {
            @Suppress("DEPRECATION")
            info.host?.hostAddress
        } ?: return

        val name = info.serviceName ?: ip
        Log.i(TAG, "Resolved $type '$name' -> $ip:${info.port}")
        when (type) {
            TYPE_SUNSHINE -> onNearby(
                NearbyServer(ConnectionProfile.PROTOCOL_SUNSHINE, name, ip, if (info.port > 0) info.port else 47989),
            )
            TYPE_VNC -> onNearby(
                NearbyServer(ConnectionProfile.PROTOCOL_VNC, name, ip, if (info.port > 0) info.port else 5900),
            )
            else -> {
                val attrs = info.attributes
                ArdCore.nativeRegisterDiscoveredHost(
                    attrs["host_id"]?.let { String(it) } ?: "",
                    name,
                    attrs["os"]?.let { String(it) } ?: "",
                    ip,
                    if (info.port > 0) info.port else 48100,
                    attrs["output"]?.let { String(it) } ?: "",
                )
                onArdHostsUpdated()
            }
        }
    }

    fun stop() {
        if (!started) return
        started = false
        listeners.forEach { runCatching { nsd?.stopServiceDiscovery(it) } }
        listeners.clear()
        synchronized(resolveQueue) {
            resolveQueue.clear()
            resolving = false
        }
        multicastLock?.let { lock -> runCatching { if (lock.isHeld) lock.release() } }
        multicastLock = null
    }

    companion object {
        private const val TAG = "ArdDiscovery"
        private const val TYPE_ARD = "_ard._tcp."
        private const val TYPE_SUNSHINE = "_nvstream._tcp."
        private const val TYPE_VNC = "_rfb._tcp."
    }
}
