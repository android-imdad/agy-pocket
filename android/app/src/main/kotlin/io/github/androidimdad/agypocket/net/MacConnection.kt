package io.github.androidimdad.agypocket.net

import io.github.androidimdad.agypocket.protocol.Ack
import io.github.androidimdad.agypocket.protocol.ClientMessage
import io.github.androidimdad.agypocket.protocol.ErrorCodes
import io.github.androidimdad.agypocket.protocol.ErrorMessage
import io.github.androidimdad.agypocket.protocol.Event
import io.github.androidimdad.agypocket.protocol.Hello
import io.github.androidimdad.agypocket.protocol.HostPort
import io.github.androidimdad.agypocket.protocol.PROTOCOL_VERSION
import io.github.androidimdad.agypocket.protocol.Paired
import io.github.androidimdad.agypocket.protocol.ProtocolException
import io.github.androidimdad.agypocket.protocol.ProtocolJson
import io.github.androidimdad.agypocket.protocol.Screen
import io.github.androidimdad.agypocket.protocol.ServerMessage
import io.github.androidimdad.agypocket.protocol.Subscribe
import io.github.androidimdad.agypocket.protocol.Unsubscribe
import io.github.androidimdad.agypocket.protocol.Welcome
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import java.io.IOException

/** Connection state of one paired Mac, as shown in the UI and the service notification. */
sealed interface LinkStatus {
    /** The connection service is not running. */
    data object Stopped : LinkStatus

    data class Connecting(val addr: HostPort) : LinkStatus

    data class Connected(val addr: HostPort) : LinkStatus

    /** Waiting to retry after [problem]; the next attempt starts at [retryAtMillis]. */
    data class Waiting(val retryAtMillis: Long, val problem: LinkProblem?) : LinkStatus

    /** The daemon said `rate_limited`; retry at [retryAtMillis]. */
    data class RateLimited(val retryAtMillis: Long) : LinkStatus

    /** Reconnecting cannot help (revoked, unknown device, protocol version); re-pair. */
    data class Blocked(val code: String) : LinkStatus
}

/**
 * One authenticated WebSocket to one paired Mac, kept up with reconnects.
 *
 * Each attempt tries the Mac's addresses in order (last good one first). On open it
 * sends `hello` with the current `epoch` and `ack`, waits for `welcome`, then handles events:
 * duplicates (by `seq` within the epoch) are dropped, a new epoch resets the cursor,
 * and an `ack` goes back whenever the inbound queue drains. When every address fails
 * or a live link drops, it waits with [Backoff] (reset once a `welcome` arrives).
 * [reconnectNow] skips the wait, which is how network changes trigger a reconnect.
 *
 * All methods except [send], [subscribe] and [unsubscribe] must be called from the
 * single-threaded [scope] the hub owns; the [Host] callbacks run there too.
 */
class MacConnection(
    val macId: String,
    initialEpoch: String?,
    initialAck: Long,
    private val host: Host,
    private val baseClient: OkHttpClient,
    private val scope: CoroutineScope,
    private val backoff: Backoff = Backoff(),
    private val timing: Timing = Timing(),
    private val clock: () -> Long = System::currentTimeMillis,
) {
    data class Timing(
        val openTimeoutMillis: Long = 15_000,
        val welcomeTimeoutMillis: Long = 15_000,
        /** With no frame for this long after `welcome`, the replay is considered done. */
        val replayIdleMillis: Long = 2_000,
        /** The daemon blocks an address for 15 minutes after too many failures. */
        val rateLimitedWaitMillis: Long = 15 * 60_000L,
    )

    /** What the connection needs from the app to authenticate. */
    data class Credentials(
        /** Addresses to try, in order. */
        val addrs: List<HostPort>,
        val pin: String,
        val deviceId: String,
        /** Decrypted device secret, or null if it could not be decrypted. */
        val secret: String?,
        /** Set when an earlier `error` made reconnecting pointless. */
        val blockedCode: String?,
    )

    interface Host {
        /** Current credentials, or null when the Mac was forgotten. */
        suspend fun credentials(macId: String): Credentials?

        suspend fun saveCursor(macId: String, epoch: String, ack: Long)

        suspend fun saveLastGoodAddr(macId: String, addr: HostPort)

        suspend fun saveBlocked(macId: String, code: String)

        /** Sessions the UI is showing; re-subscribed after every `welcome`. */
        fun subscriptions(macId: String): Collection<String>

        fun onStatus(macId: String, status: LinkStatus)

        fun onWelcome(macId: String, welcome: Welcome, epochChanged: Boolean)

        /** A new (not duplicate) event. [replayed] is true until the replay after `welcome` is done. */
        fun onEvent(macId: String, event: Event, replayed: Boolean)

        /** The replay of queued events after `welcome` is done. */
        fun onCaughtUp(macId: String)

        fun onScreen(macId: String, screen: Screen)

        fun onServerError(macId: String, error: ErrorMessage)
    }

    private sealed interface AttemptResult {
        data class Failed(val problem: LinkProblem) : AttemptResult

        /** The link was authenticated and then went away. */
        data object Dropped : AttemptResult

        data class Blocked(val code: String) : AttemptResult

        data object RateLimited : AttemptResult
    }

    private val cursor = EventCursor(initialEpoch, initialAck)
    private val kick = Channel<Unit>(Channel.CONFLATED)
    private var job: Job? = null

    @Volatile
    private var currentLink: LinkSocket? = null

    @Volatile
    private var authenticatedLink: LinkSocket? = null

    val isConnected: Boolean get() = authenticatedLink != null

    fun start() {
        if (job?.isActive == true) return
        job = scope.launch { runLoop() }
    }

    fun stop() {
        job?.cancel()
        job = null
        currentLink?.close()
    }

    /**
     * Retries at once with a fresh backoff. With [dropExisting], an open link is dropped
     * first (used when the default network changed under it).
     */
    fun reconnectNow(dropExisting: Boolean) {
        if (dropExisting) currentLink?.cancel()
        kick.trySend(Unit)
    }

    /** Sends [message] on the authenticated link. Returns false when not connected. */
    fun send(message: ClientMessage): Boolean {
        val link = authenticatedLink ?: return false
        val text = try {
            ProtocolJson.encode(message)
        } catch (e: ProtocolException) {
            return false
        }
        return link.send(text)
    }

    fun subscribe(sessionId: String): Boolean = send(Subscribe(sessionId))

    fun unsubscribe(sessionId: String): Boolean = send(Unsubscribe(sessionId))

    private suspend fun runLoop() {
        while (true) {
            val credentials = host.credentials(macId) ?: return
            credentials.blockedCode?.let {
                host.onStatus(macId, LinkStatus.Blocked(it))
                return
            }
            val secret = credentials.secret ?: run {
                host.onStatus(macId, LinkStatus.Blocked(BLOCKED_SECRET_UNAVAILABLE))
                return
            }
            var result: AttemptResult = AttemptResult.Failed(LinkProblem.UNREACHABLE)
            for (addr in credentials.addrs) {
                host.onStatus(macId, LinkStatus.Connecting(addr))
                result = attempt(addr, credentials, secret)
                if (result !is AttemptResult.Failed) break
            }
            when (result) {
                is AttemptResult.Blocked -> {
                    host.saveBlocked(macId, result.code)
                    host.onStatus(macId, LinkStatus.Blocked(result.code))
                    return
                }
                AttemptResult.RateLimited -> {
                    val wait = timing.rateLimitedWaitMillis
                    host.onStatus(macId, LinkStatus.RateLimited(clock() + wait))
                    // Retrying early would only extend the block, so a kick does not cut this short.
                    delay(wait)
                    kick.tryReceive()
                }
                is AttemptResult.Failed, AttemptResult.Dropped -> {
                    val wait = backoff.nextDelayMillis()
                    val problem = (result as? AttemptResult.Failed)?.problem ?: LinkProblem.DROPPED
                    host.onStatus(macId, LinkStatus.Waiting(clock() + wait, problem))
                    val kicked = withTimeoutOrNull(wait) { kick.receive() } != null
                    if (kicked) backoff.reset()
                }
            }
        }
    }

    private suspend fun attempt(addr: HostPort, credentials: Credentials, secret: String): AttemptResult {
        val link = LinkSocket.open(baseClient, addr, credentials.pin)
        currentLink = link
        var ackDirty = false
        try {
            when (val first = receive(link, timing.openTimeoutMillis)) {
                null -> return AttemptResult.Failed(LinkProblem.TIMEOUT)
                is WsSignal.Failure -> return AttemptResult.Failed(LinkSocket.classify(first.error))
                is WsSignal.Closed, is WsSignal.Text -> return AttemptResult.Failed(LinkProblem.PROTOCOL)
                WsSignal.Open -> Unit
            }
            // `epoch` and `ack` go together: the daemon applies the ack only when the epoch
            // is still its current one. Before the first welcome there is neither.
            val epoch = cursor.epoch
            val hello = Hello(
                v = PROTOCOL_VERSION,
                deviceId = credentials.deviceId,
                secret = secret,
                epoch = epoch,
                ack = if (epoch != null) cursor.ack else null,
            )
            if (!link.send(ProtocolJson.encode(hello))) return AttemptResult.Failed(LinkProblem.DROPPED)

            var welcomed = false
            var caughtUp = false
            var lastSeq = 0L
            var pending: WsSignal? = null
            while (true) {
                val signal = pending ?: receive(
                    link,
                    when {
                        !welcomed -> timing.welcomeTimeoutMillis
                        !caughtUp -> timing.replayIdleMillis
                        else -> NO_TIMEOUT
                    },
                )
                pending = null
                if (signal == null) {
                    if (!welcomed) return AttemptResult.Failed(LinkProblem.PROTOCOL)
                    caughtUp = true
                    host.onCaughtUp(macId)
                    continue
                }
                when (signal) {
                    WsSignal.Open -> Unit
                    is WsSignal.Closed ->
                        return if (welcomed) AttemptResult.Dropped else AttemptResult.Failed(LinkProblem.PROTOCOL)
                    is WsSignal.Failure ->
                        return if (welcomed) {
                            AttemptResult.Dropped
                        } else {
                            AttemptResult.Failed(LinkSocket.classify(signal.error))
                        }
                    is WsSignal.Text -> {
                        val message: ServerMessage? = try {
                            ProtocolJson.decodeServer(signal.text)
                        } catch (e: ProtocolException) {
                            if (!welcomed) return AttemptResult.Failed(LinkProblem.PROTOCOL)
                            null // A malformed frame on a live link is skipped.
                        }
                        when (message) {
                            null, is Paired -> Unit
                            is Welcome -> if (!welcomed) {
                                welcomed = true
                                lastSeq = message.lastSeq
                                val epochChanged = cursor.onWelcome(message.epoch, message.lastSeq)
                                host.saveCursor(macId, message.epoch, cursor.ack)
                                host.onWelcome(macId, message, epochChanged)
                                authenticatedLink = link
                                backoff.reset()
                                host.onStatus(macId, LinkStatus.Connected(addr))
                                host.saveLastGoodAddr(macId, addr)
                                host.subscriptions(macId).forEach { link.send(ProtocolJson.encode(Subscribe(it))) }
                                if (cursor.ack >= lastSeq) {
                                    caughtUp = true
                                    host.onCaughtUp(macId)
                                }
                            }
                            is ErrorMessage -> when (message.code) {
                                ErrorCodes.AUTH_FAILED, ErrorCodes.REVOKED, ErrorCodes.VERSION ->
                                    return AttemptResult.Blocked(message.code)
                                ErrorCodes.RATE_LIMITED -> return AttemptResult.RateLimited
                                else -> if (welcomed) {
                                    host.onServerError(macId, message)
                                } else {
                                    return AttemptResult.Failed(LinkProblem.PROTOCOL)
                                }
                            }
                            is Screen -> if (welcomed) host.onScreen(macId, message)
                            else -> if (welcomed && message is Event) {
                                if (cursor.accept(message.seq)) {
                                    host.onEvent(macId, message, replayed = !caughtUp)
                                    ackDirty = true
                                }
                                if (!caughtUp && message.seq >= lastSeq) {
                                    caughtUp = true
                                    host.onCaughtUp(macId)
                                }
                            }
                        }
                        // Acknowledge once the frames that already arrived are handled.
                        pending = link.signals.tryReceive().getOrNull()
                        if (pending == null && ackDirty) {
                            link.send(ProtocolJson.encode(Ack(cursor.ack)))
                            cursor.epoch?.let { host.saveCursor(macId, it, cursor.ack) }
                            ackDirty = false
                        }
                    }
                }
            }
        } finally {
            if (authenticatedLink === link) authenticatedLink = null
            if (currentLink === link) currentLink = null
            link.cancel()
            if (ackDirty) {
                val epoch = cursor.epoch
                val ack = cursor.ack
                if (epoch != null) withContext(NonCancellable) { host.saveCursor(macId, epoch, ack) }
            }
        }
    }

    /** Next signal, or null on timeout. A closed channel (link cancelled) reads as a failure. */
    private suspend fun receive(link: LinkSocket, timeoutMillis: Long): WsSignal? {
        val result = if (timeoutMillis == NO_TIMEOUT) {
            link.signals.receiveCatching()
        } else {
            withTimeoutOrNull(timeoutMillis) { link.signals.receiveCatching() } ?: return null
        }
        return result.getOrNull() ?: WsSignal.Failure(IOException("link cancelled"))
    }

    companion object {
        /** [LinkStatus.Blocked] code when the stored device secret cannot be decrypted. */
        const val BLOCKED_SECRET_UNAVAILABLE = "secret_unavailable"

        private const val NO_TIMEOUT = Long.MAX_VALUE
    }
}
