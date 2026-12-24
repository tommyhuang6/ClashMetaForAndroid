package com.github.kr328.clash.service.clash.module

import android.app.Service
import android.net.*
import android.os.Build
import android.os.SystemClock
import androidx.core.content.getSystemService
import com.github.kr328.clash.common.log.Log
import com.github.kr328.clash.core.BuildConfig
import com.github.kr328.clash.core.Clash
import com.github.kr328.clash.service.util.asSocketAddressText
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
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

    // A network handle can survive a source-address change. Ignore DNS,
    // address order, link-local addresses and other non-routing metadata.
    private data class Underlay(
        val network: Network,
        val iface: String?,
        val addresses: Set<InetAddress>
    )

    // Only consider networks from the existing NOT_VPN request. Do not
    // request cellular connectivity or bind the application to a network.
    private fun readyUnderlay(recovering: Boolean, settling: Boolean): Underlay? {
        val ready = networkInfos.entries.mapNotNull { entry ->
            val (network, info) = entry
            val caps = connectivity.getNetworkCapabilities(network) ?: return@mapNotNull null
            if (!info.isAvailable() || !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) ||
                caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) ||
                (!recovering && Build.VERSION.SDK_INT >= 23 && !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED))
            ) return@mapNotNull null
            val link = connectivity.getLinkProperties(network) ?: return@mapNotNull null
            if (link.routes.none { it.isDefaultRoute }) return@mapNotNull null
            val addresses = link.linkAddresses.map { it.address }.filterNot {
                it.isAnyLocalAddress || it.isLoopbackAddress || it.isLinkLocalAddress || it.isMulticastAddress
            }.toSet()
            if (addresses.isEmpty()) return@mapNotNull null
            entry to Underlay(network, link.interfaceName, addresses)
        }
        if (ready.isEmpty()) return null
        if (Build.VERSION.SDK_INT >= 23) {
            val active = connectivity.activeNetwork
            ready.firstOrNull { it.first.key == active }?.let { return it.second }
            val caps = active?.let { connectivity.getNetworkCapabilities(it) }
            if (caps?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true) {
                // Wi-Fi may already be validated while protected sockets still
                // use cellular. Prefer the VPN's reported physical transport.
                val wifi = caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
                val cell = caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)
                if (wifi != cell) {
                    val transport = if (wifi) NetworkCapabilities.TRANSPORT_WIFI else NetworkCapabilities.TRANSPORT_CELLULAR
                    ready.firstOrNull {
                        connectivity.getNetworkCapabilities(it.first.key)?.hasTransport(transport) == true
                    }?.let { return it.second }
                }
                // Give an ambiguous or stale VPN hint a short chance to settle.
                if (settling && !recovering && (wifi != cell || ready.size > 1)) return null
            } else if (!recovering) {
                return null
            }
        }
        // When Android reports only the VPN, infer a candidate from the existing non-VPN list.
        // This is only a hint: the native core still validates the new path.
        return ready.minByOrNull { networkToInt(it.first) }?.second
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
        // The default can change while both physical networks remain available.
        // Only wake the observer; never insert the VPN into the physical set.
        val defaults = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) { changes.trySend(Unit) }
            override fun onLost(network: Network) { changes.trySend(Unit) }
            override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
                changes.trySend(Unit)
            }
        }
        val watching = Build.VERSION.SDK_INT >= 24 && runCatching {
            connectivity.registerDefaultNetworkCallback(defaults)
        }.isSuccess
        val backoff = longArrayOf(40, 100, 250, 600)
        var retry = 0
        var previous: Underlay? = null
        var candidate: Underlay? = null
        var settleUntil = 0L
        var confirmAt = 0L
        var nextAllowed = 0L
        var offline = false
        try {
            while (true) {
                // Sample immediately, including at startup in airplane mode.
                val now = SystemClock.elapsedRealtime()
                // Bound ambiguous VPN hints by elapsed time, even when new
                // callbacks keep interrupting the 40/100 ms backoff.
                val settling = candidate == null && (settleUntil == 0L || now < settleUntil)
                val current = runCatching { readyUnderlay(offline, settling) }.getOrNull()
                if (current != null) settleUntil = 0L
                if (current == null || networkInfos.isEmpty()) {
                    if (settleUntil == 0L) settleUntil = now + 140L
                    candidate = null
                    if (!offline && networkInfos.isEmpty() && runCatching { noUnderlay() }.getOrDefault(false)) {
                        offline = true
                        Clash.notifyNetworkChanged(false)
                    }
                } else if (offline || (previous != null && current != previous)) {
                    // Sample a replacement twice, except on recovery from a
                    // confirmed outage. Never restart the timer for the same
                    // candidate: noisy capability callbacks must not starve it.
                    if (candidate != current) {
                        candidate = current
                        confirmAt = maxOf(nextAllowed, if (offline) now else now + 40L)
                    }
                    if (now >= confirmAt) {
                        Clash.notifyNetworkChanged()
                        nextAllowed = now + 200L
                        offline = false
                        previous = current
                        candidate = null
                    }
                } else {
                    previous = current
                    candidate = null
                }

                // Routes and onLosing deadlines can settle after the last
                // callback. Recheck unresolved states, not a stable pair of
                // networks or a confirmed outage with no network to probe.
                val wait = when {
                    candidate != null -> maxOf(1L, confirmAt - now)
                    current == null && (!offline || networkInfos.isNotEmpty()) -> backoff.getOrElse(retry) { 2_000L }
                    networkInfos.size > 1 && retry < backoff.size -> backoff[retry]
                    else -> null
                }
                if (wait != null) {
                    if (withTimeoutOrNull(wait) { changes.receive() } == null) {
                        if (retry < backoff.size) retry++
                        continue
                    }
                } else {
                    changes.receive()
                }
                retry = 0
            }
        } finally {
            if (watching) runCatching { connectivity.unregisterNetworkCallback(defaults) }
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
