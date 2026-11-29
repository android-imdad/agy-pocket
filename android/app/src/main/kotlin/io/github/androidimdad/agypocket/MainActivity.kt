package io.github.androidimdad.agypocket

import android.content.Context
import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.getValue
import androidx.core.net.toUri
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import io.github.androidimdad.agypocket.hub.AlertKeys
import io.github.androidimdad.agypocket.hub.AlertTarget
import io.github.androidimdad.agypocket.service.ConnectionService
import io.github.androidimdad.agypocket.ui.AppNavigation
import io.github.androidimdad.agypocket.ui.SessionTarget
import io.github.androidimdad.agypocket.ui.theme.AgyPocketTheme
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    /** A session to open, from a notification tap; cleared once navigated. */
    private val openTarget = MutableStateFlow<SessionTarget?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        if (savedInstanceState == null) openTarget.value = parseTarget(intent)?.also(::tapped)
        // Once per process (UpdateManager keeps track), if automatic checks are on.
        appGraph.appScope.launch { appGraph.updates.onAppStart() }
        setContent {
            val target by openTarget.collectAsStateWithLifecycle()
            AgyPocketTheme {
                AppNavigation(openTarget = target, onTargetHandled = { openTarget.value = null })
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        parseTarget(intent)?.let {
            tapped(it)
            openTarget.value = it
        }
    }

    /** A notification tap removed its alert: bring that Mac's group summary up to date. */
    private fun tapped(target: SessionTarget) {
        appGraph.notifier.reconcile(target.macId)
    }

    override fun onStart() {
        super.onStart()
        lifecycleScope.launch {
            if (appGraph.store.snapshot().isNotEmpty()) ConnectionService.start(this@MainActivity)
        }
    }

    companion object {
        const val ACTION_OPEN_SESSION = "io.github.androidimdad.agypocket.action.OPEN_SESSION"
        const val ACTION_OPEN_MAC = "io.github.androidimdad.agypocket.action.OPEN_MAC"
        const val EXTRA_MAC_ID = "io.github.androidimdad.agypocket.extra.MAC_ID"
        const val EXTRA_SESSION_ID = "io.github.androidimdad.agypocket.extra.SESSION_ID"

        /**
         * Intent for a notification tap. The data URI (see [AlertKeys.dataUri]) keeps
         * PendingIntents for different targets distinct, on top of their request codes.
         */
        fun intentFor(context: Context, target: AlertTarget): Intent {
            val intent = Intent(context, MainActivity::class.java)
                .setData(AlertKeys.dataUri(target).toUri())
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            return when (target) {
                is AlertTarget.Session -> intent.setAction(ACTION_OPEN_SESSION)
                    .putExtra(EXTRA_MAC_ID, target.macId)
                    .putExtra(EXTRA_SESSION_ID, target.sessionId)
                is AlertTarget.MacSessions -> intent.setAction(ACTION_OPEN_MAC)
                    .putExtra(EXTRA_MAC_ID, target.macId)
            }
        }

        private fun parseTarget(intent: Intent?): SessionTarget? {
            val macId = intent?.getStringExtra(EXTRA_MAC_ID) ?: return null
            return when (intent.action) {
                ACTION_OPEN_SESSION -> SessionTarget(macId, intent.getStringExtra(EXTRA_SESSION_ID) ?: return null)
                ACTION_OPEN_MAC -> SessionTarget(macId, null)
                else -> null
            }
        }
    }
}
