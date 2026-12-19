package dev.airbridge.app.service

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.util.Log
import dev.airbridge.app.DiscoveredDevice
import dev.airbridge.app.util.truncateUtf8
import dev.airbridge.core.Hex
import java.net.Inet4Address
import java.util.UUID

/**
 * Advertises and browses `_airbridge._tcp.` with [NsdManager] (PROTOCOL §2).
 * TXT records are validated before they reach the UI because they are untrusted hints.
 */
class MdnsDiscovery(
    context: Context,
    private val selfDeviceId: String,
    private val onServiceFound: (DiscoveredDevice) -> Unit,
    private val onServiceLost: (String) -> Unit
) {
    private val nsdManager =
        context.applicationContext.getSystemService(Context.NSD_SERVICE) as NsdManager

    private var registrationListener: NsdManager.RegistrationListener? = null
    private var discoveryListener: NsdManager.DiscoveryListener? = null

    private val lock = Any()
    private val resolveQueue = ArrayDeque<NsdServiceInfo>()
    private val deviceIdByInstance = HashMap<String, String>()
    private var resolving = false

    fun register(serviceName: String, port: Int, txt: Map<String, String>) {
        val info = NsdServiceInfo().apply {
            this.serviceName = truncateUtf8(serviceName, 63)
            serviceType = SERVICE_TYPE
            this.port = port
            txt.forEach { (key, value) -> setAttribute(key, value) }
        }
        val listener = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(info: NsdServiceInfo) {
                Log.d(TAG, "mDNS registered as ${info.serviceName}")
            }

            override fun onRegistrationFailed(info: NsdServiceInfo, errorCode: Int) {
                Log.w(TAG, "mDNS registration failed: $errorCode")
            }

            override fun onServiceUnregistered(info: NsdServiceInfo) = Unit

            override fun onUnregistrationFailed(info: NsdServiceInfo, errorCode: Int) = Unit
        }
        registrationListener = listener
        try {
            nsdManager.registerService(info, NsdManager.PROTOCOL_DNS_SD, listener)
        } catch (error: Exception) {
            Log.w(TAG, "could not register mDNS", error)
        }
    }

    fun discover() {
        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(serviceType: String) = Unit

            override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                if (!serviceInfo.serviceType.startsWith(SERVICE_TYPE_PREFIX)) return
                enqueueResolve(serviceInfo)
            }

            override fun onServiceLost(serviceInfo: NsdServiceInfo) {
                val deviceId = synchronized(lock) {
                    deviceIdByInstance.remove(serviceInfo.serviceName)
                } ?: return
                onServiceLost(deviceId)
            }

            override fun onDiscoveryStopped(serviceType: String) = Unit

            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                Log.w(TAG, "mDNS discovery failed to start: $errorCode")
            }

            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) = Unit
        }
        discoveryListener = listener
        try {
            nsdManager.discoverServices(SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, listener)
        } catch (error: Exception) {
            Log.w(TAG, "could not start mDNS discovery", error)
        }
    }

    fun stop() {
        discoveryListener?.let { listener ->
            try {
                nsdManager.stopServiceDiscovery(listener)
            } catch (_: Exception) {
                // Discovery was never started or already stopped.
            }
        }
        discoveryListener = null
        registrationListener?.let { listener ->
            try {
                nsdManager.unregisterService(listener)
            } catch (_: Exception) {
                // Registration was never started or already stopped.
            }
        }
        registrationListener = null
    }

    // MARK: Resolution

    private fun enqueueResolve(info: NsdServiceInfo) {
        synchronized(lock) {
            resolveQueue.addLast(info)
            if (resolving) return
            resolving = true
        }
        resolveNext()
    }

    private fun resolveNext() {
        val next = synchronized(lock) {
            val item = resolveQueue.removeFirstOrNull()
            if (item == null) resolving = false
            item
        } ?: return

        @Suppress("DEPRECATION")
        nsdManager.resolveService(next, object : NsdManager.ResolveListener {
            override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                resolveNext()
            }

            override fun onServiceResolved(serviceInfo: NsdServiceInfo) {
                try {
                    publish(serviceInfo)
                } finally {
                    resolveNext()
                }
            }
        })
    }

    private fun publish(serviceInfo: NsdServiceInfo) {
        val txt = serviceInfo.attributes.mapValues { (_, value) ->
            value?.let { String(it, Charsets.UTF_8).trimEnd('\u0000') }
        }
        val deviceId = txt["id"] ?: return
        if (!isCanonicalUuid(deviceId) || deviceId == selfDeviceId) return
        if (txt["v"] != "1") return
        val name = txt["name"]?.takeIf { it.toByteArray(Charsets.UTF_8).size in 1..64 } ?: return
        val os = txt["os"] ?: return
        if (os != "macos" && os != "android") return
        val fingerprint = txt["fp"]?.takeIf { Hex.isValid(it, 16) } ?: return
        val host = preferredHost(serviceInfo) ?: return
        if (serviceInfo.port !in 1..65535) return

        synchronized(lock) { deviceIdByInstance[serviceInfo.serviceName] = deviceId }
        onServiceFound(
            DiscoveredDevice(
                deviceId = deviceId,
                name = name,
                host = host,
                port = serviceInfo.port,
                fingerprintPrefix = fingerprint
            )
        )
    }

    /**
     * Prefers an IPv4 address because some networks resolve the service to an
     * IPv6 link-local address the TLS client cannot reach. `hostAddresses` only
     * exists on Android 14 (API 34) and newer.
     */
    private fun preferredHost(serviceInfo: NsdServiceInfo): String? {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            serviceInfo.hostAddresses
                .firstOrNull { it is Inet4Address }
                ?.hostAddress
                ?.let { return it }
        }
        return serviceInfo.host?.hostAddress
    }

    private fun isCanonicalUuid(value: String): Boolean {
        val uuid = try {
            UUID.fromString(value)
        } catch (_: IllegalArgumentException) {
            return false
        }
        return uuid.toString() == value
    }

    private companion object {
        const val TAG = "AirBridgeMdns"
        const val SERVICE_TYPE = "_airbridge._tcp"
        const val SERVICE_TYPE_PREFIX = "_airbridge._tcp"
    }
}
