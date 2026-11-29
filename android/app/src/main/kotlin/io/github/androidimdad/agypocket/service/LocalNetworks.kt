package io.github.androidimdad.agypocket.service

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import io.github.androidimdad.agypocket.net.DialPlan
import io.github.androidimdad.agypocket.net.Dialer
import io.github.androidimdad.agypocket.net.Ipv4Prefix
import io.github.androidimdad.agypocket.net.LocalNetwork
import io.github.androidimdad.agypocket.net.NetTransport
import io.github.androidimdad.agypocket.net.Route
import io.github.androidimdad.agypocket.net.Via
import io.github.androidimdad.agypocket.protocol.HostPort
import java.net.Inet4Address
import java.util.concurrent.ConcurrentHashMap

/**
 * Tracks the phone's Wi-Fi and Ethernet networks, validated or not, and dials each Mac
 * address on the network [DialPlan] picks: a LAN address on a Wi-Fi or Ethernet network
 * (through that network's socket factory), everything else on the default network.
 *
 * The request drops the INTERNET capability, so a Wi-Fi without internet access (a travel
 * router, say) is still seen even when Android moved the default network to mobile data.
 * It only listens: it does not ask Android to bring a network up or keep it.
 */
class LocalNetworks(context: Context) : Dialer {
    private val connectivity = context.getSystemService(ConnectivityManager::class.java)
    private val handles = ConcurrentHashMap<Long, Network>()
    private val transports = ConcurrentHashMap<Long, Set<NetTransport>>()
    private val prefixes = ConcurrentHashMap<Long, List<Ipv4Prefix>>()
    private val lock = Any()
    private var registered = false

    @Volatile
    private var onChange: () -> Unit = {}

    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
            val id = network.networkHandle
            handles[id] = network
            val fresh = transports.put(id, transportsOf(capabilities)) == null
            if (fresh) onChange()
        }

        override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
            val id = network.networkHandle
            handles[id] = network
            prefixes[id] = linkProperties.linkAddresses
                .filter { it.address is Inet4Address }
                .mapNotNull { la -> la.address.hostAddress?.let { Ipv4Prefix(it, la.prefixLength) } }
        }

        override fun onLost(network: Network) {
            val id = network.networkHandle
            handles.remove(id)
            prefixes.remove(id)
            if (transports.remove(id) != null) onChange()
        }
    }

    /** Starts tracking; [onChange] runs when a Wi-Fi or Ethernet network appears or goes. */
    fun start(onChange: () -> Unit) {
        synchronized(lock) {
            if (registered) return
            registered = true
        }
        this.onChange = onChange
        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .addTransportType(NetworkCapabilities.TRANSPORT_ETHERNET)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .build()
        connectivity.registerNetworkCallback(request, callback)
    }

    fun stop() {
        synchronized(lock) {
            if (!registered) return
            registered = false
        }
        onChange = {}
        connectivity.unregisterNetworkCallback(callback)
        handles.clear()
        transports.clear()
        prefixes.clear()
    }

    override fun route(addr: HostPort): Route {
        val known = transports.map { (id, t) -> LocalNetwork(id, t, prefixes[id].orEmpty()) }
        val choice = DialPlan.choose(addr.host, known)
        val id = choice.networkId ?: return Route(choice.via, null)
        // The network went between the snapshot and now: fall back to the default one.
        val network = handles[id] ?: return Route(Via.NETWORK, null)
        return Route(choice.via, network.socketFactory)
    }

    private fun transportsOf(c: NetworkCapabilities): Set<NetTransport> = buildSet {
        if (c.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) add(NetTransport.WIFI)
        if (c.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) add(NetTransport.ETHERNET)
        if (c.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) add(NetTransport.CELLULAR)
        if (c.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) add(NetTransport.VPN)
        if (isEmpty()) add(NetTransport.OTHER)
    }
}
