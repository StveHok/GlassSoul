package wtf.mahdi.glassesconnect.soul.pc

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import androidx.annotation.RequiresApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.net.Inet4Address
import java.net.InetAddress
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * Discovered LAN GlassSoul PC plugin advertised over mDNS (`_glasssoul._tcp.`).
 */
data class DiscoveredPcHost(
    val serviceName: String,
    val displayName: String,
    val host: String,
    val port: Int,
    val url: String,
)

/**
 * Android `NsdManager` wrapper scanning `_glasssoul._tcp.` for local PC plugins.
 *
 * - API 34+ uses `registerServiceInfoCallback` (modern non-deprecated API).
 * - API 24–33 serializes legacy `resolveService` calls so Android never drops concurrent resolves
 *   with `FAILURE_ALREADY_ACTIVE`.
 * - Safe if NSD is unavailable, `start()` is called while running, or `stop()` is called repeatedly.
 */
class PcMdnsDiscovery(
    context: Context?,
    private val log: ((String) -> Unit)? = null,
) {
    private val nsdManager: NsdManager? = runCatching {
        context?.applicationContext?.getSystemService(Context.NSD_SERVICE) as? NsdManager
    }.getOrNull()

    private val lock = Any()
    private val _hosts = MutableStateFlow<List<DiscoveredPcHost>>(emptyList())
    val hosts: StateFlow<List<DiscoveredPcHost>> = _hosts.asStateFlow()

    private val _scanning = MutableStateFlow(false)
    val scanning: StateFlow<Boolean> = _scanning.asStateFlow()

    private val discoveredByEndpoint = LinkedHashMap<String, DiscoveredPcHost>()
    private val serviceToEndpoint = LinkedHashMap<String, String>()

    // Active discovery state (guarded by lock)
    private var discoveryListener: NsdManager.DiscoveryListener? = null
    private var callbackExecutor: ExecutorService? = null
    private val activeInfoCallbacks = LinkedHashMap<String, Any>() // NsdManager.ServiceInfoCallback on API 34+
    private val legacyPendingResolve = ArrayDeque<NsdServiceInfo>()
    private var legacyResolving = false

    fun start() {
        val mgr = nsdManager
        if (mgr == null) {
            log?.invoke("PcMdnsDiscovery: NsdManager unavailable")
            return
        }
        synchronized(lock) {
            if (discoveryListener != null) return
            val listener = createDiscoveryListener()
            discoveryListener = listener
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE && callbackExecutor == null) {
                callbackExecutor = Executors.newSingleThreadExecutor { runnable ->
                    Thread(runnable, "glasssoul-mdns").apply { isDaemon = true }
                }
            }
            try {
                mgr.discoverServices(SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, listener)
            } catch (e: Exception) {
                log?.invoke("PcMdnsDiscovery: discoverServices failed: ${e.message}")
                discoveryListener = null
                _scanning.value = false
            }
        }
    }

    fun stop() {
        val mgr = nsdManager
        val listenerToStop: NsdManager.DiscoveryListener?
        val callbacksToUnregister: List<Any>
        val execToShutdown: ExecutorService?

        synchronized(lock) {
            listenerToStop = discoveryListener
            discoveryListener = null
            callbacksToUnregister = activeInfoCallbacks.values.toList()
            activeInfoCallbacks.clear()
            legacyPendingResolve.clear()
            legacyResolving = false
            execToShutdown = callbackExecutor
            callbackExecutor = null
            _scanning.value = false
        }

        if (mgr != null && listenerToStop != null) {
            runCatching { mgr.stopServiceDiscovery(listenerToStop) }
        }
        if (mgr != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            unregisterApi34Callbacks(mgr, callbacksToUnregister)
        }
        runCatching { execToShutdown?.shutdownNow() }
    }

    fun clear() {
        synchronized(lock) {
            discoveredByEndpoint.clear()
            serviceToEndpoint.clear()
            _hosts.value = emptyList()
        }
    }

    private fun createDiscoveryListener(): NsdManager.DiscoveryListener =
        object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(regType: String) {
                _scanning.value = true
            }

            override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                val type = serviceInfo.serviceType.orEmpty()
                if (!type.contains("_glasssoul", ignoreCase = true)) return
                enqueueResolve(serviceInfo)
            }

            override fun onServiceLost(serviceInfo: NsdServiceInfo) {
                val svcName = serviceInfo.serviceName.orEmpty()
                if (svcName.isEmpty()) return
                val cbToUnregister: Any?
                synchronized(lock) {
                    val endpointKey = serviceToEndpoint.remove(svcName)
                    if (endpointKey != null) {
                        discoveredByEndpoint.remove(endpointKey)
                        publishHostsLocked()
                    }
                    cbToUnregister = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                        activeInfoCallbacks.remove(svcName)
                    } else {
                        null
                    }
                }
                if (cbToUnregister != null && nsdManager != null &&
                    Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE
                ) {
                    unregisterApi34Callbacks(nsdManager, listOf(cbToUnregister))
                }
            }

            override fun onDiscoveryStopped(serviceType: String) {
                _scanning.value = false
            }

            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                log?.invoke("PcMdnsDiscovery: startDiscoveryFailed ($errorCode)")
                val execToShutdown: ExecutorService?
                synchronized(lock) {
                    discoveryListener = null
                    execToShutdown = callbackExecutor
                    callbackExecutor = null
                    _scanning.value = false
                }
                runCatching { execToShutdown?.shutdownNow() }
            }

            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {
                log?.invoke("PcMdnsDiscovery: stopDiscoveryFailed ($errorCode)")
                synchronized(lock) {
                    discoveryListener = null
                    _scanning.value = false
                }
            }
        }

    private fun enqueueResolve(serviceInfo: NsdServiceInfo) {
        val mgr = nsdManager ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            registerApi34Resolve(mgr, serviceInfo)
        } else {
            synchronized(lock) {
                if (discoveryListener == null) return
                legacyPendingResolve.addLast(serviceInfo)
                if (!legacyResolving) {
                    drainNextLegacyResolveLocked(mgr)
                }
            }
        }
    }

    @RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
    private fun registerApi34Resolve(mgr: NsdManager, serviceInfo: NsdServiceInfo) {
        val svcName = serviceInfo.serviceName.orEmpty().ifEmpty { return }
        val exec: ExecutorService
        synchronized(lock) {
            if (discoveryListener == null) return
            if (activeInfoCallbacks.containsKey(svcName)) return
            exec = callbackExecutor ?: return
        }

        val callback = object : NsdManager.ServiceInfoCallback {
            override fun onServiceInfoCallbackRegistrationFailed(errorCode: Int) {
                synchronized(lock) { activeInfoCallbacks.remove(svcName) }
            }

            override fun onServiceUpdated(updatedInfo: NsdServiceInfo) {
                val chosenHost = pickPreferredAddress(updatedInfo.hostAddresses) ?: return
                val port = updatedInfo.port
                if (port <= 0) return
                val displayName = extractDisplayName(updatedInfo, svcName)
                recordResolved(svcName, displayName, chosenHost, port)
                // One-shot resolve complete; unregister to avoid holding system callbacks indefinitely
                val removed = synchronized(lock) { activeInfoCallbacks.remove(svcName) }
                if (removed != null) {
                    runCatching { mgr.unregisterServiceInfoCallback(this) }
                }
            }

            override fun onServiceLost() {
                synchronized(lock) {
                    activeInfoCallbacks.remove(svcName)
                    serviceToEndpoint.remove(svcName)?.let { discoveredByEndpoint.remove(it) }
                    publishHostsLocked()
                }
            }

            override fun onServiceInfoCallbackUnregistered() {
                synchronized(lock) { activeInfoCallbacks.remove(svcName) }
            }
        }

        synchronized(lock) {
            if (discoveryListener == null) return
            activeInfoCallbacks[svcName] = callback
        }
        try {
            mgr.registerServiceInfoCallback(serviceInfo, exec, callback)
        } catch (e: Exception) {
            log?.invoke("PcMdnsDiscovery: registerServiceInfoCallback failed: ${e.message}")
            synchronized(lock) { activeInfoCallbacks.remove(svcName) }
        }
    }

    @RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
    private fun unregisterApi34Callbacks(mgr: NsdManager, callbacks: List<Any>) {
        for (cb in callbacks) {
            val typed = cb as? NsdManager.ServiceInfoCallback ?: continue
            runCatching { mgr.unregisterServiceInfoCallback(typed) }
        }
    }

    @Suppress("DEPRECATION")
    private fun drainNextLegacyResolveLocked(mgr: NsdManager) {
        if (discoveryListener == null) {
            legacyPendingResolve.clear()
            legacyResolving = false
            return
        }
        val next = legacyPendingResolve.removeFirstOrNull()
        if (next == null) {
            legacyResolving = false
            return
        }
        legacyResolving = true
        try {
            mgr.resolveService(
                next,
                object : NsdManager.ResolveListener {
                    override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                        log?.invoke("PcMdnsDiscovery: resolveFailed (${serviceInfo.serviceName}, $errorCode)")
                        synchronized(lock) { drainNextLegacyResolveLocked(mgr) }
                    }

                    override fun onServiceResolved(resolved: NsdServiceInfo) {
                        val hostAddr = resolved.host?.hostAddress?.trim().orEmpty()
                        val port = resolved.port
                        val svcName = resolved.serviceName.orEmpty()
                        if (hostAddr.isNotEmpty() && port > 0 && svcName.isNotEmpty()) {
                            val displayName = extractDisplayName(resolved, svcName)
                            recordResolved(svcName, displayName, hostAddr, port)
                        }
                        synchronized(lock) { drainNextLegacyResolveLocked(mgr) }
                    }
                },
            )
        } catch (e: Exception) {
            log?.invoke("PcMdnsDiscovery: resolveService threw: ${e.message}")
            drainNextLegacyResolveLocked(mgr)
        }
    }

    private fun extractDisplayName(info: NsdServiceInfo, fallback: String): String {
        val txtBytes = runCatching { info.attributes?.get("name") }.getOrNull()
        val fromTxt = txtBytes?.toString(Charsets.UTF_8)?.trim().orEmpty()
        return fromTxt.ifEmpty { fallback }
    }

    private fun recordResolved(serviceName: String, displayName: String, host: String, port: Int) {
        val cleanHost = host.substringBefore('%').trim()
        if (cleanHost.isEmpty() || port <= 0) return
        val key = endpointKey(cleanHost, port)
        val entry = DiscoveredPcHost(
            serviceName = serviceName,
            displayName = displayName.ifBlank { serviceName },
            host = cleanHost,
            port = port,
            url = buildHostUrl(cleanHost, port),
        )
        synchronized(lock) {
            serviceToEndpoint[serviceName] = key
            discoveredByEndpoint[key] = entry
            publishHostsLocked()
        }
    }

    private fun publishHostsLocked() {
        _hosts.value = discoveredByEndpoint.values
            .sortedWith(compareBy({ it.displayName.lowercase(Locale.US) }, { it.url }))
    }

    companion object {
        const val SERVICE_TYPE = "_glasssoul._tcp."

        internal fun endpointKey(host: String, port: Int): String =
            "${host.trim().lowercase(Locale.US)}:$port"

        fun buildHostUrl(host: String, port: Int): String {
            val clean = host.trim().substringBefore('%')
            val formattedHost = if (clean.contains(':') && !clean.startsWith("[")) "[$clean]" else clean
            return "http://$formattedHost:$port"
        }

        internal fun pickPreferredAddress(addresses: List<InetAddress>): String? {
            val ipv4 = addresses.firstOrNull { it is Inet4Address && !it.isLoopbackAddress }
            if (ipv4 != null) return ipv4.hostAddress
            val anyNonLoopback = addresses.firstOrNull { !it.isLoopbackAddress }
            return (anyNonLoopback ?: addresses.firstOrNull())?.hostAddress
        }

        internal fun deduplicateHosts(items: List<DiscoveredPcHost>): List<DiscoveredPcHost> {
            val map = LinkedHashMap<String, DiscoveredPcHost>()
            for (item in items) {
                map[endpointKey(item.host, item.port)] = item
            }
            return map.values.sortedWith(compareBy({ it.displayName.lowercase(Locale.US) }, { it.url }))
        }
    }
}
