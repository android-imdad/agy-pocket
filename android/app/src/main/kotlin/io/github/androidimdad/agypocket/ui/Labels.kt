package io.github.androidimdad.agypocket.ui

import android.text.format.DateUtils
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import io.github.androidimdad.agypocket.R
import io.github.androidimdad.agypocket.net.LinkProblem
import io.github.androidimdad.agypocket.net.LinkStatus
import io.github.androidimdad.agypocket.net.MacConnection
import io.github.androidimdad.agypocket.net.Via
import io.github.androidimdad.agypocket.protocol.ErrorCodes
import io.github.androidimdad.agypocket.protocol.SessionState
import kotlinx.coroutines.delay

/** Current time, ticking once a second while composed. */
@Composable
fun rememberNow(): Long {
    val now by produceState(System.currentTimeMillis()) {
        while (true) {
            delay(1_000)
            value = System.currentTimeMillis()
        }
    }
    return now
}

@Composable
fun linkStatusText(status: LinkStatus): String = when (status) {
    LinkStatus.Stopped -> stringResource(R.string.status_stopped)
    is LinkStatus.Connecting -> stringResource(R.string.status_connecting, status.addr.toString())
    is LinkStatus.Connected -> when (status.via) {
        Via.WIFI -> stringResource(R.string.status_connected_via, stringResource(R.string.via_wifi), status.addr.toString())
        Via.ETHERNET -> stringResource(R.string.status_connected_via, stringResource(R.string.via_ethernet), status.addr.toString())
        Via.TAILSCALE -> stringResource(R.string.status_connected_via, stringResource(R.string.via_tailscale), status.addr.toString())
        Via.NETWORK -> stringResource(R.string.status_connected, status.addr.toString())
    }
    is LinkStatus.Waiting -> {
        val seconds = ((status.retryAtMillis - rememberNow()) / 1000).coerceAtLeast(0)
        val problem = status.problem?.let { linkProblemText(it) } ?: stringResource(R.string.status_not_connected)
        stringResource(R.string.status_retrying, problem, seconds)
    }
    is LinkStatus.RateLimited -> stringResource(
        R.string.status_rate_limited,
        DateUtils.formatDateTime(LocalContext.current, status.retryAtMillis, DateUtils.FORMAT_SHOW_TIME),
    )
    is LinkStatus.Blocked -> blockedText(status.code)
}

/** Whether pairing again is the way out of [status]: the Mac removed this phone, or its secret is unreadable. */
fun offersRepair(status: LinkStatus): Boolean = status is LinkStatus.Blocked && status.code != ErrorCodes.VERSION

@Composable
fun blockedText(code: String): String = when (code) {
    ErrorCodes.REVOKED -> stringResource(R.string.blocked_revoked)
    ErrorCodes.AUTH_FAILED -> stringResource(R.string.blocked_auth_failed)
    ErrorCodes.VERSION -> stringResource(R.string.blocked_version)
    MacConnection.BLOCKED_SECRET_UNAVAILABLE -> stringResource(R.string.blocked_secret)
    else -> stringResource(R.string.blocked_other, code)
}

@Composable
fun linkProblemText(problem: LinkProblem): String = stringResource(
    when (problem) {
        LinkProblem.UNREACHABLE -> R.string.problem_unreachable
        LinkProblem.TIMEOUT -> R.string.problem_timeout
        LinkProblem.PIN_MISMATCH -> R.string.problem_pin_mismatch
        LinkProblem.TLS -> R.string.problem_tls
        LinkProblem.PROTOCOL -> R.string.problem_protocol
        LinkProblem.DROPPED -> R.string.problem_dropped
    },
)

@Composable
fun sessionStateText(state: SessionState): String = stringResource(
    when (state) {
        SessionState.STARTING -> R.string.state_starting
        SessionState.IDLE -> R.string.state_idle
        SessionState.WORKING -> R.string.state_working
        SessionState.CARD -> R.string.state_card
        SessionState.INTERRUPTED -> R.string.state_interrupted
        SessionState.EXIT_PENDING -> R.string.state_exit_pending
        SessionState.UNKNOWN -> R.string.state_unknown
    },
)

/** "14:32", or "12 Mar, 14:32" when not today. */
@Composable
fun startTimeText(millis: Long): String {
    val context = LocalContext.current
    val flags = if (DateUtils.isToday(millis)) {
        DateUtils.FORMAT_SHOW_TIME
    } else {
        DateUtils.FORMAT_SHOW_TIME or DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_ABBREV_MONTH
    }
    return DateUtils.formatDateTime(context, millis, flags)
}
