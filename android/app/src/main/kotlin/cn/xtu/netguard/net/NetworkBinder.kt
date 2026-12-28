package cn.xtu.netguard.net

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import java.net.Inet4Address
import java.util.concurrent.ConcurrentHashMap

data class WifiBinding(
    val network: Network,
    val ipv4: String,
    val vpnActive: Boolean,
    val isMetered: Boolean,
)

/**
 * Process-wide live Wi-Fi network tracker using ConnectivityManager.NetworkCallback
 * (replacing unreliable deprecated getAllNetworks() on Android 12-15 / ColorOS / HyperOS).
 *
 * - Tracks BOTH validated and unvalidated (captive portal!) Wi-Fi networks in real time.
 * - Explicitly ignores VPN/TUN and cellular transports.
 * - Scores candidates so an active Wi-Fi with IPv4 & VALIDATED wins over stale handles.
 * - Reports `isMetered` so phone hotspots are never misidentified as XTU campus Wi-Fi.
 */
class NetworkBinder(context: Context) {
    private val cm = context.applicationContext.getSystemService(ConnectivityManager::class.java)
    private val liveWifiNetworks = ConcurrentHashMap<Network, NetworkCapabilities>()
    private val liveLinkProps = ConcurrentHashMap<Network, LinkProperties>()

    @Volatile
    private var vpnObserved: Boolean = false

    private val wifiCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            val manager = cm ?: return
            manager.getNetworkCapabilities(network)?.let { caps ->
                if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
                    !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
                ) {
                    liveWifiNetworks[network] = caps
                }
            }
            manager.getLinkProperties(network)?.let { liveLinkProps[network] = it }
        }

        override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
            if (networkCapabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
                !networkCapabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
            ) {
                liveWifiNetworks[network] = networkCapabilities
            } else {
                liveWifiNetworks.remove(network)
            }
        }

        override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
            liveLinkProps[network] = linkProperties
        }

        override fun onLost(network: Network) {
            liveWifiNetworks.remove(network)
            liveLinkProps.remove(network)
        }
    }

    private val vpnCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            vpnObserved = true
        }

        override fun onLost(network: Network) {
            vpnObserved = checkVpnActiveFallback()
        }
    }

    init {
        registerCallbacks()
    }

    private fun registerCallbacks() {
        val manager = cm ?: return
        // Notice: do NOT require NET_CAPABILITY_INTERNET or VALIDATED so captive-portal Wi-Fi is tracked!
        val wifiReq = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .build()
        runCatching { manager.registerNetworkCallback(wifiReq, wifiCallback) }

        val vpnReq = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_VPN)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            .build()
        runCatching { manager.registerNetworkCallback(vpnReq, vpnCallback) }
    }

    @Suppress("DEPRECATION")
    private fun checkVpnActiveFallback(): Boolean {
        val manager = cm ?: return false
        return runCatching {
            manager.allNetworks.any { net ->
                manager.getNetworkCapabilities(net)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
            }
        }.getOrDefault(false)
    }

    @Suppress("DEPRECATION")
    fun findActiveWifi(): WifiBinding? {
        val manager = cm ?: return null
        val candidates = LinkedHashMap<Network, NetworkCapabilities>()

        // 1. Live callback-tracked Wi-Fi networks (most reliable across background/resume!)
        for ((net, cachedCaps) in liveWifiNetworks) {
            val freshCaps = manager.getNetworkCapabilities(net) ?: cachedCaps
            if (freshCaps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
                !freshCaps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) &&
                !freshCaps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)
            ) {
                candidates[net] = freshCaps
            }
        }

        // 2. Active default network (if Wi-Fi)
        manager.activeNetwork?.let { active ->
            val caps = manager.getNetworkCapabilities(active)
            if (caps != null &&
                caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
                !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) &&
                !caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)
            ) {
                candidates[active] = caps
            }
        }

        // 3. Fallback scan of allNetworks
        var vpnActive = vpnObserved
        runCatching {
            for (net in manager.allNetworks) {
                val caps = manager.getNetworkCapabilities(net) ?: continue
                if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) {
                    vpnActive = true
                    continue
                }
                if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
                    !caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)
                ) {
                    candidates.putIfAbsent(net, caps)
                }
            }
        }

        if (candidates.isEmpty()) return null

        // Pick best Wi-Fi candidate: prefer has IPv4 + VALIDATED + INTERNET + NOT_METERED
        val best = candidates.entries.maxByOrNull { (net, caps) ->
            val lp = manager.getLinkProperties(net) ?: liveLinkProps[net]
            val ip = extractIpv4(lp)
            var score = 0
            if (ip.isNotBlank()) score += 100
            if (caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) score += 40
            if (caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) score += 20
            if (caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)) score += 10
            if (lp?.interfaceName == "wlan0") score += 5
            score
        } ?: return null

        val targetNet = best.key
        val targetCaps = best.value
        val lp = manager.getLinkProperties(targetNet) ?: liveLinkProps[targetNet]
        val ipv4 = extractIpv4(lp)
        val isMetered = !targetCaps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)

        return WifiBinding(
            network = targetNet,
            ipv4 = ipv4,
            vpnActive = vpnActive,
            isMetered = isMetered,
        )
    }

    /**
     * Finds a network suitable for querying/managing XTU Self-Service (`https://zz.xtu.edu.cn/self/index`),
     * which is publicly reachable over BOTH campus Wi-Fi and 4G/5G mobile data!
     * Prefers active Wi-Fi first; falls back to active cellular/default network when Wi-Fi is off.
     */
    @Suppress("DEPRECATION")
    fun findAnyOnlineNetworkForSelfService(): WifiBinding? {
        findActiveWifi()?.let { return it }
        val manager = cm ?: return null

        // Prefer physical non-VPN cellular network so self-service bypasses slow/broken VPN routes
        val cellularNet = runCatching {
            manager.allNetworks.firstOrNull { net ->
                val caps = manager.getNetworkCapabilities(net)
                caps != null &&
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) &&
                    !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) &&
                    caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            }
        }.getOrNull()

        val targetNet = cellularNet ?: manager.activeNetwork ?: return null
        val caps = manager.getNetworkCapabilities(targetNet)
        val lp = manager.getLinkProperties(targetNet)
        return WifiBinding(
            network = targetNet,
            ipv4 = extractIpv4(lp),
            vpnActive = vpnObserved || (caps?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true),
            isMetered = caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) != true,
        )
    }

    private fun extractIpv4(lp: LinkProperties?): String {
        return lp?.linkAddresses
            ?.map { it.address }
            ?.firstOrNull { it is Inet4Address && !it.isLoopbackAddress }
            ?.hostAddress
            .orEmpty()
    }
}
