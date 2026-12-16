package com.directcast.net

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import java.net.Inet4Address
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Cross-device discovery through DNS-SD/mDNS (Bonjour).
 * No subnet mask, address prefix, or manually entered IP is assumed.
 */
object NsdDiscovery {
    const val SERVICE_TYPE = "_directcast._tcp."
    private const val SERVICE_NAME = "DirectCast"

    fun advertise(context: Context, port: Int): NsdManager.RegistrationListener? {
        val manager = context.getSystemService(Context.NSD_SERVICE) as NsdManager
        val info = NsdServiceInfo().apply {
            serviceName = SERVICE_NAME
            serviceType = SERVICE_TYPE
            setPort(port)
            setAttribute("protocol", "directcast-v1")
        }
        val listener = object : NsdManager.RegistrationListener {
            override fun onRegistration(registrationInfo: NsdServiceInfo) = Unit
            override fun onUnregistration(serviceInfo: NsdServiceInfo) = Unit
            override fun onRegistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) = Unit
            override fun onUnregistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) = Unit
        }
        return try {
            manager.registerService(info, NsdManager.PROTOCOL_DNS_SD, listener)
            listener
        } catch (_: Exception) {
            null
        }
    }

    fun stopAdvertising(context: Context, listener: NsdManager.RegistrationListener?) {
        if (listener == null) return
        try {
            (context.getSystemService(Context.NSD_SERVICE) as NsdManager).unregisterService(listener)
        } catch (_: Exception) { }
    }

    fun discover(context: Context, timeoutMs: Int): String? {
        val manager = context.getSystemService(Context.NSD_SERVICE) as NsdManager
        val result = AtomicReference<String?>(null)
        val resolving = AtomicBoolean(false)
        val done = CountDownLatch(1)
        var discoveryListener: NsdManager.DiscoveryListener? = null
        var multicastLock: WifiManager.MulticastLock? = null
        try {
            val wifi = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            multicastLock = wifi.createMulticastLock("DirectCastMdnsDiscovery").apply {
                setReferenceCounted(false)
                acquire()
            }
            discoveryListener = object : NsdManager.DiscoveryListener {
                override fun onDiscoveryStarted(serviceType: String) = Unit
                override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) { done.countDown() }
                override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) = Unit
                override fun onDiscoveryStopped(serviceType: String) = Unit
                override fun onServiceLost(serviceInfo: NsdServiceInfo) = Unit
                override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                    if (serviceInfo.serviceType.trimEnd('.') != SERVICE_TYPE.trimEnd('.') ||
                        serviceInfo.serviceName == SERVICE_NAME && serviceInfo.port <= 0 ||
                        !resolving.compareAndSet(false, true)) return
                    try {
                        manager.resolveService(serviceInfo, object : NsdManager.ResolveListener {
                            override fun onResolveFailed(info: NsdServiceInfo, errorCode: Int) {
                                resolving.set(false)
                            }
                            override fun onServiceResolved(info: NsdServiceInfo) {
                                val host = info.host
                                val address = host?.hostAddress
                                if (info.port == 5001 && host is Inet4Address &&
                                    address != null && NetworkUtils.isPrivateIpv4(address)) {
                                    result.set(address)
                                    done.countDown()
                                } else {
                                    resolving.set(false)
                                }
                            }
                        })
                    } catch (_: Exception) {
                        resolving.set(false)
                    }
                }
            }
            manager.discoverServices(SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, discoveryListener)
            done.await(timeoutMs.toLong(), TimeUnit.MILLISECONDS)
        } catch (_: Exception) {
            // The caller falls back to UDP discovery and reports a useful timeout.
        } finally {
            try { discoveryListener?.let { manager.stopServiceDiscovery(it) } } catch (_: Exception) { }
            try { if (multicastLock?.isHeld == true) multicastLock?.release() } catch (_: Exception) { }
        }
        return result.get()
    }
}
