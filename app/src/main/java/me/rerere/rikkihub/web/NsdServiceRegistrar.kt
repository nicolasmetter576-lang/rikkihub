package me.rerere.rikkihub.web

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import android.os.Build
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import javax.jmdns.JmDNS
import javax.jmdns.ServiceInfo

private const val TAG = "NsdServiceRegistrar"
private const val DEFAULT_SERVICE_TYPE = "_https._tcp.local."
const val DEFAULT_SERVICE_NAME = "rikkihub"

data class RegisteredServiceInfo(
    val serviceName: String,
    val hostname: String,
    val port: Int,
    val address: InetAddress
)

internal data class NetworkInterfaceCandidate(
    val name: String,
    val isUp: Boolean,
    val isLoopback: Boolean,
    val isPointToPoint: Boolean,
    val addresses: List<InetAddress>,
)

class NsdServiceRegistrar(
    private val context: Context
) {
    private val mutex = Mutex()
    private var jmdns: JmDNS? = null
    private var multicastLock: WifiManager.MulticastLock? = null

    suspend fun register(
        port: Int,
        serviceName: String = DEFAULT_SERVICE_NAME,
        serviceType: String = DEFAULT_SERVICE_TYPE,
        onRegistered: ((RegisteredServiceInfo) -> Unit)? = null
    ) = withContext(Dispatchers.IO) {
        mutex.withLock {
            if (jmdns != null || multicastLock != null) {
                cleanup()
            }

            try {
                val address = resolveLanIpv4Address()
                if (address == null) {
                    Log.e(TAG, "Failed to get local IP address")
                    cleanup()
                    return@withLock
                }

                // Acquire non-reference-counted multicast lock for JmDNS .local queries
                val wifiManager = context.applicationContext
                    .getSystemService(Context.WIFI_SERVICE) as? WifiManager
                multicastLock = wifiManager?.createMulticastLock("jmdns-lock")?.apply {
                    setReferenceCounted(false)
                    acquire()
                }

                Log.i(TAG, "Creating JmDNS with hostname=$serviceName, address=$address")

                // Create JmDNS instance with custom hostname
                // This will register hostname.local -> IP address
                val mdns = JmDNS.create(address, serviceName)
                jmdns = mdns

                // Register HTTP/HTTPS service
                val serviceInfo = ServiceInfo.create(
                    serviceType,
                    serviceName,
                    port,
                    "Rikkihub Web Server"
                )
                mdns.registerService(serviceInfo)

                Log.i(
                    TAG,
                    "Service registered: $serviceName.$serviceType port=$port, hostname=$serviceName.local"
                )

                onRegistered?.invoke(
                    RegisteredServiceInfo(
                        serviceName = serviceName,
                        hostname = "$serviceName.local",
                        port = port,
                        address = address
                    )
                )
            } catch (e: Exception) {
                Log.e(TAG, "Failed to register service", e)
                cleanup()
            }
        }
    }

    suspend fun unregister() = withContext(Dispatchers.IO) {
        mutex.withLock {
            cleanup()
        }
    }

    fun resolveLanIpv4Address(): InetAddress? {
        val activeLan = runCatching { resolveActiveNetworkLanIpv4() }.getOrNull()
        if (activeLan != null) return activeLan

        return runCatching {
            val candidates = NetworkInterface.getNetworkInterfaces()
                ?.toList()
                .orEmpty()
                .map { intf ->
                    NetworkInterfaceCandidate(
                        name = intf.name.orEmpty(),
                        isUp = runCatching { intf.isUp }.getOrDefault(false),
                        isLoopback = runCatching { intf.isLoopback }.getOrDefault(false),
                        isPointToPoint = runCatching { intf.isPointToPoint }.getOrDefault(false),
                        addresses = intf.inetAddresses?.toList().orEmpty(),
                    )
                }
            selectFallbackLanIpv4(candidates)
        }.onFailure {
            Log.e(TAG, "Failed to resolve LAN IPv4 address", it)
        }.getOrNull()
    }

    private fun resolveActiveNetworkLanIpv4(): Inet4Address? {
        val connectivityManager = context.applicationContext
            .getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return null
        val activeNetwork = connectivityManager.activeNetwork ?: return null
        val capabilities = connectivityManager.getNetworkCapabilities(activeNetwork) ?: return null
        if (capabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) ||
            capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
        ) {
            return null
        }
        val isLanTransport = capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
            capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) ||
            (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                capabilities.hasTransport(NetworkCapabilities.TRANSPORT_USB))
        if (!isLanTransport) return null

        val linkProperties = connectivityManager.getLinkProperties(activeNetwork) ?: return null
        if (isExcludedNonLanInterfaceName(linkProperties.interfaceName.orEmpty())) return null

        val candidates = linkProperties.linkAddresses
            .mapNotNull { it.address as? Inet4Address }
            .filter(::isUsableLanIpv4)
        return candidates.firstOrNull { it.isSiteLocalAddress } ?: candidates.firstOrNull()
    }

    private fun cleanup() {
        runCatching {
            jmdns?.unregisterAllServices()
            jmdns?.close()
        }.onFailure {
            Log.w(TAG, "Failed to close JmDNS", it)
        }
        jmdns = null

        runCatching {
            if (multicastLock?.isHeld == true) {
                multicastLock?.release()
            }
        }.onFailure {
            Log.w(TAG, "Failed to release multicast lock", it)
        }
        multicastLock = null

        Log.i(TAG, "Service unregistered")
    }
}

private val NON_LAN_INTERFACE_PREFIXES = listOf(
    "lo",
    "tun",
    "tap",
    "ppp",
    "pptp",
    "l2tp",
    "ipsec",
    "wg",
    "tailscale",
    "utun",
    "rmnet",
    "ccmni",
    "pdp",
    "clat",
    "v4-",
    "dummy",
    "docker",
    "veth",
    "virbr",
)

internal fun isExcludedNonLanInterfaceName(name: String): Boolean {
    val lower = name.trim().lowercase()
    if (lower.isEmpty()) return false
    return NON_LAN_INTERFACE_PREFIXES.any { prefix ->
        if (prefix == "lo") lower == "lo" || lower.startsWith("lo:") else lower.startsWith(prefix)
    }
}

internal fun isUsableLanIpv4(address: Inet4Address): Boolean =
    !address.isLoopbackAddress &&
        !address.isAnyLocalAddress &&
        !address.isLinkLocalAddress &&
        !address.isMulticastAddress

private fun lanInterfacePriority(name: String): Int {
    val lower = name.trim().lowercase()
    return when {
        lower.startsWith("wlan") || lower.startsWith("eth") || lower.startsWith("en") -> 0
        lower.startsWith("ap") || lower.startsWith("swlan") || lower.startsWith("softap") || lower.startsWith("uap") -> 1
        lower.startsWith("rndis") || lower.startsWith("ncm") || lower.startsWith("usb") ||
            lower.startsWith("bt-pan") || lower.startsWith("bnep") || lower.startsWith("pan") -> 2
        else -> 3
    }
}

internal fun selectFallbackLanIpv4(candidates: List<NetworkInterfaceCandidate>): Inet4Address? {
    var bestPriority = Int.MAX_VALUE
    var bestSiteLocal: Inet4Address? = null
    var bestOtherLan: Inet4Address? = null

    for (candidate in candidates) {
        if (!candidate.isUp || candidate.isLoopback || candidate.isPointToPoint) continue
        if (isExcludedNonLanInterfaceName(candidate.name)) continue

        val priority = lanInterfacePriority(candidate.name)
        val ipv4s = candidate.addresses
            .filterIsInstance<Inet4Address>()
            .filter(::isUsableLanIpv4)
        if (ipv4s.isEmpty()) continue

        val siteLocal = ipv4s.firstOrNull { it.isSiteLocalAddress }
        // Unknown interface names (priority 3) require RFC 1918 site-local addresses.
        val nonSiteLocal = if (priority < 3) ipv4s.firstOrNull() else null
        if (siteLocal == null && nonSiteLocal == null) continue

        if (priority < bestPriority) {
            bestPriority = priority
            bestSiteLocal = siteLocal
            bestOtherLan = nonSiteLocal
        } else if (priority == bestPriority) {
            if (bestSiteLocal == null && siteLocal != null) bestSiteLocal = siteLocal
            if (bestOtherLan == null && nonSiteLocal != null) bestOtherLan = nonSiteLocal
        }
    }
    return bestSiteLocal ?: bestOtherLan
}
