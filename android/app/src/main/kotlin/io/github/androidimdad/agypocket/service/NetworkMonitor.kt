package io.github.androidimdad.agypocket.service

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network

/**
 * Watches the default network and reports changes so connections retry at once instead
 * of waiting out their backoff.
 *
 * The first `onAvailable` after registering only reports the current network and is not
 * a change. When a different network becomes the default, sockets on the old one are
 * probably dead, so [onChange] asks for open links to be dropped too.
 */
class NetworkMonitor(
    context: Context,
    private val onChange: (dropExisting: Boolean) -> Unit,
) {
    private val connectivity = context.getSystemService(ConnectivityManager::class.java)
    private val lock = Any()
    private var current: Network? = null
    private var registered = false
    private var sawInitial = false

    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            val dropExisting: Boolean
            synchronized(lock) {
                if (network == current) return
                val previous = current
                current = network
                if (!sawInitial) {
                    sawInitial = true
                    return
                }
                dropExisting = previous != null
            }
            onChange(dropExisting)
        }

        override fun onLost(network: Network) {
            synchronized(lock) {
                if (network == current) current = null
                sawInitial = true
            }
        }
    }

    fun start() {
        synchronized(lock) {
            if (registered) return
            registered = true
        }
        connectivity.registerDefaultNetworkCallback(callback)
    }

    fun stop() {
        synchronized(lock) {
            if (!registered) return
            registered = false
        }
        connectivity.unregisterNetworkCallback(callback)
    }
}
