package com.github.kr328.clash.service.clash.module

import android.app.Service
import android.net.*
import android.os.Build
import androidx.core.content.getSystemService
import com.github.kr328.clash.common.log.Log
import com.github.kr328.clash.core.BuildConfig
import com.github.kr328.clash.core.Clash
import com.github.kr328.clash.service.util.asSocketAddressText
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.net.InetAddress
import java.util.concurrent.ConcurrentHashMap

class NetworkObserveModule(service: Service) : Module<Network>(service) {
    private val connectivity = service.getSystemService<ConnectivityManager>()!!
    private val networks: Channel<Network> = Channel(Channel.UNLIMITED)
    private val underlayChanges = if (BuildConfig.WITH_MPQUIC) Channel<Unit>(Channel.CONFLATED) else null
    private val request = NetworkRequest.Builder().apply {
        addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
        addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            addCapability(NetworkCapabilities.NET_CAPABILITY_FOREGROUND)
        }
        addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_RESTRICTED)
    }.build()

    private data class NetworkInfo(
        @Volatile var losingMs: Long = 0,
        @Volatile var dnsList: List<InetAddress> = emptyList()
    ) {
        fun isAvailable(): Boolean = losingMs < System.currentTimeMillis()
    }

    private val networkInfos = ConcurrentHashMap<Network, NetworkInfo>()

    @Volatile
    private var curDnsList = emptyList<String>()

    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            Log.i("NetworkObserve onAvailable network=$network")
            networkInfos[network] = NetworkInfo()
            underlayChanges?.trySend(Unit)
        }

        override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
            // Validation can complete after the last link properties callback.
            underlayChanges?.trySend(Unit)
        }

        override fun onLosing(network: Network, maxMsToLive: Int) {
            Log.i("NetworkObserve onLosing network=$network")
            networkInfos[network]?.losingMs = System.currentTimeMillis() + maxMsToLive
            notifyDnsChange()

            networks.trySend(network)
        }

        override fun onLost(network: Network) {
            Log.i("NetworkObserve onLost network=$network")
            networkInfos.remove(network)
            notifyDnsChange()

            networks.trySend(network)
        }

        override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
            Log.i("NetworkObserve onLinkPropertiesChanged network=$network $linkProperties")
            networkInfos[network]?.dnsList = linkProperties.dnsServers
            notifyDnsChange()

            networks.trySend(network)
        }

        override fun onUnavailable() {
            Log.i("NetworkObserve onUnavailable")
            underlayChanges?.trySend(Unit)
        }
    }

    private fun register(): Boolean {
        Log.i("NetworkObserve start register")
        return try {
            connectivity.registerNetworkCallback(request, callback)

            true
        } catch (e: Exception) {
            Log.w("NetworkObserve register failed", e)

            false
        }
    }

    private fun unregister(): Boolean {
        Log.i("NetworkObserve start unregister")
        try {
            connectivity.unregisterNetworkCallback(callback)
        } catch (e: Exception) {
            Log.w("NetworkObserve unregister failed", e)
        }

        return false
    }

    private fun networkToInt(entry: Map.Entry<Network, NetworkInfo>): Int {
        val capabilities = connectivity.getNetworkCapabilities(entry.key)
        // calculate priority based on transport type, available state
        // lower value means higher priority
        // wifi > ethernet > usb tethering > bluetooth tethering > cellular > satellite > other
        return when {
            capabilities == null -> 100
            capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN) -> 90
            capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> 0
            capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> 1
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && capabilities.hasTransport(NetworkCapabilities.TRANSPORT_USB) -> 2
            capabilities.hasTransport(NetworkCapabilities.TRANSPORT_BLUETOOTH) -> 3
            capabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> 4
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM && capabilities.hasTransport(NetworkCapabilities.TRANSPORT_SATELLITE) -> 5
            // TRANSPORT_LOWPAN / TRANSPORT_THREAD / TRANSPORT_WIFI_AWARE are not for general internet access, which will not set as default route.
            else -> 20
        } + (if (entry.value.isAvailable()) 0 else 10)
    }

    private fun notifyDnsChange() {
        underlayChanges?.trySend(Unit)
        val dnsList = (networkInfos.asSequence().minByOrNull { networkToInt(it) }?.value?.dnsList
            ?: emptyList()).map { x -> x.asSocketAddressText(53) }
        val prevDnsList = curDnsList
        if (dnsList.isNotEmpty() && prevDnsList != dnsList) {
            Log.i("notifyDnsChange $prevDnsList -> $dnsList")
            curDnsList = dnsList
            Clash.notifyDnsChanged(dnsList)
        }
    }

    // Only consider networks from the existing NOT_VPN request. Do not
    // request cellular connectivity or bind the application to a network.
    private fun readyUnderlay(recovering: Boolean): Network? {
        val ready = networkInfos.entries.filter { (network, info) ->
            val caps = connectivity.getNetworkCapabilities(network) ?: return@filter false
            info.isAvailable() && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) &&
                !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) &&
                (recovering || Build.VERSION.SDK_INT < 23 || caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) &&
                connectivity.getLinkProperties(network)?.routes?.any { it.isDefaultRoute } == true
        }
        if (ready.isEmpty()) return null
        if (Build.VERSION.SDK_INT >= 23) {
            val active = connectivity.activeNetwork
            if (ready.any { it.key == active }) return active
            if (!recovering) {
                val caps = connectivity.getNetworkCapabilities(active ?: return null) ?: return null
                if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) return null
            }
        }
        // When Android reports only the VPN, infer a candidate from the existing non-VPN list.
        // This is only a hint: the native core still validates the new path.
        return ready.minByOrNull { networkToInt(it) }?.key
    }

    // A missing VALIDATED flag or a failed lookup is not evidence of an outage.
    // Double-check the empty callback set (including startup) before pausing.
    @Suppress("DEPRECATION")
    private fun noUnderlay(): Boolean = connectivity.allNetworks.none { network ->
        val caps = connectivity.getNetworkCapabilities(network) ?: return@none true
        !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) &&
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_RESTRICTED)
    } && networkInfos.isEmpty()

    private suspend fun observeUnderlay(changes: Channel<Unit>) {
        var previous: Network? = null
        var offline = false
        try {
            changes.trySend(Unit) // No onAvailable callback if started in airplane mode.
            for (event in changes) {
                // Don't delay a confirmed total loss behind the handover debounce.
                if (networkInfos.isNotEmpty()) delay(200)
                if (networkInfos.isEmpty()) {
                    if (!offline && runCatching { noUnderlay() }.getOrDefault(false)) {
                        offline = true
                        Clash.notifyNetworkChanged(false)
                    }
                    continue
                }
                // A default route is enough to resume. Native path validation still
                // gates handover if Android's own connectivity probe is blocked.
                val current = runCatching { readyUnderlay(offline) }.getOrNull()
                if (current == null) {
                    // Route installation can trail the last callback. Only poll
                    // while resuming and while a physical network exists.
                    if (offline) {
                        delay(800)
                        changes.trySend(Unit)
                    }
                    continue
                }
                if (offline || (previous != null && current != previous)) Clash.notifyNetworkChanged()
                offline = false
                previous = current
            }
        } finally {
            // The native core can outlive this service in the same process.
            if (offline) Clash.notifyNetworkChanged()
        }
    }

    override suspend fun run() {
        val registered = register()

        try {
            coroutineScope {
                if (registered) underlayChanges?.let { launch { observeUnderlay(it) } }
                for (network in networks) enqueueEvent(network)
            }
        } finally {
            withContext(NonCancellable) {
                unregister()

                Log.i("NetworkObserve dns = []")
                Clash.notifyDnsChanged(emptyList())
            }
        }
    }
}
