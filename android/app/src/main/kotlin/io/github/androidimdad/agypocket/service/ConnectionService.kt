package io.github.androidimdad.agypocket.service

import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.util.Log
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleService
import androidx.lifecycle.lifecycleScope
import io.github.androidimdad.agypocket.appGraph
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/**
 * Foreground service that keeps one WebSocket per paired Mac open (through [MacHub]).
 *
 * Type `connectedDevice`, not `dataSync` or `remoteMessaging`: the service exists to hold
 * a live link to another device the user owns (their Mac, over the LAN) and relay its
 * prompts and the user's keystrokes, which is the "interaction with an external device
 * over a network connection" that `connectedDevice` covers. `remoteMessaging` is for
 * moving text messages between devices; `dataSync` is for bounded transfers, has a
 * 6-hour daily limit on Android 15 and may not be started from BOOT_COMPLETED, which this
 * service needs. On Android 14+ `connectedDevice` requires the
 * FOREGROUND_SERVICE_CONNECTED_DEVICE permission plus a prerequisite permission; the
 * manifest declares CHANGE_NETWORK_STATE for that.
 */
class ConnectionService : LifecycleService() {
    private var running = false
    private var networkMonitor: NetworkMonitor? = null
    private val notificationState = ServiceNotificationState()

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        // Every startForegroundService() call must be followed by startForeground(), which
        // replaces the notification: post the counts already known, not zeros.
        if (!enterForeground(notificationState.forStartCommand())) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (!running) {
            running = true
            begin()
        }
        return START_STICKY
    }

    private fun begin() {
        val graph = appGraph
        graph.hub.start()
        networkMonitor = NetworkMonitor(this) { dropExisting -> graph.hub.onNetworkChanged(dropExisting) }
            .also { it.start() }

        lifecycleScope.launch {
            combine(graph.hub.connectedCount, graph.store.records.map { it.size }) { connected, paired ->
                ServiceCounts(connected, paired)
            }.distinctUntilChanged().collect { counts ->
                // Calling startForeground() again replaces the persistent notification.
                if (notificationState.onCounts(counts)) enterForeground(counts)
            }
        }
        lifecycleScope.launch {
            graph.store.records.map { it.isEmpty() }.distinctUntilChanged().collect { empty ->
                if (empty) stopSelf()
            }
        }
    }

    private fun enterForeground(counts: ServiceCounts?): Boolean = try {
        ServiceCompat.startForeground(
            this,
            AndroidNotifier.ID_SERVICE,
            appGraph.notifier.serviceNotification(counts),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE,
        )
        true
    } catch (e: IllegalStateException) {
        // ForegroundServiceStartNotAllowedException (Android 12+): started from the background
        // without an exemption, for example a sticky restart.
        Log.w(TAG, "cannot enter the foreground", e)
        false
    } catch (e: SecurityException) {
        Log.w(TAG, "foreground service permission missing", e)
        false
    }

    override fun onDestroy() {
        networkMonitor?.stop()
        networkMonitor = null
        if (running) appGraph.hub.stop()
        running = false
        super.onDestroy()
    }

    companion object {
        private const val TAG = "ConnectionService"

        fun start(context: Context) {
            ContextCompat.startForegroundService(context, Intent(context, ConnectionService::class.java))
        }
    }
}
