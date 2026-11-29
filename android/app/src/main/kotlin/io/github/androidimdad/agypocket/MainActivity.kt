package io.github.androidimdad.agypocket

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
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
        if (savedInstanceState == null) openTarget.value = parseTarget(intent)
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
        parseTarget(intent)?.let { openTarget.value = it }
    }

    override fun onStart() {
        super.onStart()
        lifecycleScope.launch {
            if (appGraph.store.snapshot().isNotEmpty()) ConnectionService.start(this@MainActivity)
        }
    }

    companion object {
        const val ACTION_OPEN_SESSION = "io.github.androidimdad.agypocket.action.OPEN_SESSION"
        const val EXTRA_MAC_ID = "io.github.androidimdad.agypocket.extra.MAC_ID"
        const val EXTRA_SESSION_ID = "io.github.androidimdad.agypocket.extra.SESSION_ID"

        /** Intent that opens one session; the data URI keeps PendingIntents for different sessions distinct. */
        fun sessionIntent(context: Context, macId: String, sessionId: String): Intent =
            Intent(context, MainActivity::class.java)
                .setAction(ACTION_OPEN_SESSION)
                .setData(
                    Uri.Builder().scheme("agypocket-app").authority("session")
                        .appendPath(macId).appendPath(sessionId).build(),
                )
                .putExtra(EXTRA_MAC_ID, macId)
                .putExtra(EXTRA_SESSION_ID, sessionId)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)

        private fun parseTarget(intent: Intent?): SessionTarget? {
            if (intent?.action != ACTION_OPEN_SESSION) return null
            val macId = intent.getStringExtra(EXTRA_MAC_ID) ?: return null
            val sessionId = intent.getStringExtra(EXTRA_SESSION_ID) ?: return null
            return SessionTarget(macId, sessionId)
        }
    }
}
