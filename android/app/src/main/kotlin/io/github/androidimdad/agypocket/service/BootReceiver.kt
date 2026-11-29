package io.github.androidimdad.agypocket.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import io.github.androidimdad.agypocket.appGraph
import kotlinx.coroutines.launch

/** Starts [ConnectionService] after boot when at least one Mac is paired. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return
        val graph = context.appGraph
        val pending = goAsync()
        graph.appScope.launch {
            try {
                if (graph.store.snapshot().isNotEmpty()) ConnectionService.start(context.applicationContext)
            } catch (e: IllegalStateException) {
                Log.w("BootReceiver", "could not start the connection service", e)
            } finally {
                pending.finish()
            }
        }
    }
}
