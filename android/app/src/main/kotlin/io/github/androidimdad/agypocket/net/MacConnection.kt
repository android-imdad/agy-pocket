package io.github.androidimdad.agypocket.net

import io.github.androidimdad.agypocket.protocol.Ack
import io.github.androidimdad.agypocket.protocol.ChatEvent
import io.github.androidimdad.agypocket.protocol.ClientMessage
import io.github.androidimdad.agypocket.protocol.ErrorCodes
import io.github.androidimdad.agypocket.protocol.ErrorMessage
import io.github.androidimdad.agypocket.protocol.Event
import io.github.androidimdad.agypocket.protocol.Hello
import io.github.androidimdad.agypocket.protocol.HostPort
import io.github.androidimdad.agypocket.protocol.PROTOCOL_VERSION
import io.github.androidimdad.agypocket.protocol.Paired
import io.github.androidimdad.agypocket.protocol.PanelMessage
import io.github.androidimdad.agypocket.protocol.ProtocolException
import io.github.androidimdad.agypocket.protocol.ProtocolJson
import io.github.androidimdad.agypocket.protocol.Screen
import io.github.androidimdad.agypocket.protocol.ServerMessage
import io.github.androidimdad.agypocket.protocol.Subscribe
import io.github.androidimdad.agypocket.protocol.Unpair
import io.github.androidimdad.agypocket.protocol.Unpaired
import io.github.androidimdad.agypocket.protocol.Unsubscribe
import io.github.androidimdad.agypocket.protocol.Welcome
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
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

    /** Trying [addr] (the newest attempt of a race). */
    data class Connecting(val addr: HostPort) : LinkStatus

    /** Authenticated over [addr], on the network [via] names. */
    data class Connected(val addr: HostPort, val via: Via = Via.NETWORK) : LinkStatus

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
 * Each attempt races the Mac's addresses, Happy Eyeballs style (PROTOCOL.md, Reaching the
 * Mac): the last good one starts first, the others [Timing.staggerMillis] apart (or at
 * once when every attempt so far failed), each with [Timing.openTimeoutMillis] to open.
 * Every attempt checks the pin and sends `hello`; the first `welcome` wins and the other
 * attempts are cancelled. [Dialer] picks the Android network for each address.
 *
 * On the winning link it handles events: duplicates (by `seq` within the epoch) are
 * dropped, a new epoch resets the cursor, and an `ack` goes back whenever the inbound
 * queue drains. When every address fails or a live link drops, it waits with [Backoff]
 * (reset once a `welcome` arrives). [reconnectNow] skips the wait, which is how network
 * changes trigger a new race.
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
    private val dialer: Dialer = Dialer.DEFAULT,
) {
    data class Timing(
        /** Per address: TCP connect, TLS with the pin check, and the WebSocket upgrade. */
        val openTimeoutMillis: Long = 4_000,
        val welcomeTimeoutMillis: Long = 10_000,
        /** Gap between starting one address and the next. */
        val staggerMillis: Long = 250,
        /** With no frame for this long after `welcome`, the replay is considered done. */
        val replayIdleMillis: Long = 2_000,
        /** The daemon blocks an address for 15 minutes after too many failures. */
        val rateLimitedWaitMillis: Long = 15 * 60_000L,
    )

    /** What the connection needs from the app to authenticate. */
    data class Credentials(
        /** Addresses to try, last good first. */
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

        /** The Mac's current address list, from `welcome`; merged into the stored one. */
        suspend fun saveAdvertisedAddrs(macId: String, addrs: List<String>)

        suspend fun saveBlocked(macId: String, code: String)

        /**
         * Sessions the UI is showing. After every `welcome`, those the welcome lists are
         * subscribed again (with the chat view).
         */
        fun subscriptions(macId: String): Collection<String>

        fun onStatus(macId: String, status: LinkStatus)

        fun onWelcome(macId: String, welcome: Welcome, epochChanged: Boolean)

        /** A new (not duplicate) event. [replayed] is true until the replay after `welcome` is done. */
        fun onEvent(macId: String, event: Event, replayed: Boolean)

        /** The replay of queued events after `welcome` is done. */
        fun onCaughtUp(macId: String)

        fun onScreen(macId: String, screen: Screen)

        /** A chat-view message (`chat_snapshot`, `chat_append`, `chat_update`). Not queued, no `seq`. */
        fun onChat(macId: String, event: ChatEvent)

        /** A session's panel opened, changed or closed. Not queued, no `seq`. */
        fun onPanel(macId: String, message: PanelMessage) = Unit

        fun onServerError(macId: String, error: ErrorMessage)
    }

    private sealed interface AttemptResult {
        data class Failed(val problem: LinkProblem) : AttemptResult

        /** The link was authenticated and then went away. */
        data object Dropped : AttemptResult

        data class Blocked(val code: String) : AttemptResult

        data object RateLimited : AttemptResult

        /** The Mac confirmed `unpair`: this phone is forgotten there. */
        data object Unpaired : AttemptResult
    }

    /** One address's attempt in a race. */
    private sealed interface Handshake {
        data class Won(val link: LinkSocket, val addr: HostPort, val via: Via, val welcome: Welcome) : Handshake

        data class Lost(val result: AttemptResult) : Handshake

        /** Closes the link of a winner that came too late. */
        fun dispose() {
            if (this is Won) link.cancel()
        }
    }

    private sealed interface RaceEvent {
        data class Done(val handshake: Handshake) : RaceEvent

        /** Time to start address [index], if it has not started yet. */
        data class Stagger(val index: Int) : RaceEvent
    }

    private val cursor = EventCursor(initialEpoch, initialAck)
    private val kick = Channel<Unit>(Channel.CONFLATED)
    private var job: Job? = null
    private var unpairWaiter: CompletableDeferred<Unit>? = null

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

    /**
     * Subscribes to the session's screen and chat view; a daemon from before M4 sends screens only.
     * Called from [scope], it never overlaps the subscribe after `welcome`, so the daemon does
     * not send the same snapshot twice.
     */
    fun subscribe(sessionId: String): Boolean = send(Subscribe(sessionId, chat = true))

    fun unsubscribe(sessionId: String): Boolean = send(Unsubscribe(sessionId))

    /**
     * Asks the Mac to forget this phone. Returns true when it confirmed with `unpaired`
     * within [timeoutMillis]; false when not connected, or no reply came.
     */
    suspend fun unpair(timeoutMillis: Long = 3_000): Boolean {
        val waiter = CompletableDeferred<Unit>()
        unpairWaiter = waiter
        if (!send(Unpair)) return false
        return withTimeoutOrNull(timeoutMillis) { waiter.await() } != null
    }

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
            val result = when (val race = race(credentials, secret)) {
                is Handshake.Won -> serve(race)
                is Handshake.Lost -> race.result
            }
            when (result) {
                is AttemptResult.Blocked -> {
                    host.saveBlocked(macId, result.code)
                    host.onStatus(macId, LinkStatus.Blocked(result.code))
                    return
                }
                AttemptResult.Unpaired -> return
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

    /** Races every address; returns the winner, or why none won. */
    private suspend fun race(credentials: Credentials, secret: String): Handshake = coroutineScope {
        val addrs = credentials.addrs
        if (addrs.isEmpty()) return@coroutineScope Handshake.Lost(AttemptResult.Failed(LinkProblem.UNREACHABLE))
        val events = Channel<RaceEvent>(Channel.UNLIMITED)
        var started = 0
        var running = 0
        val failures = ArrayList<AttemptResult>()

        fun startNext() {
            val addr = addrs[started++]
            running++
            host.onStatus(macId, LinkStatus.Connecting(addr))
            launch {
                val outcome = handshake(addr, credentials, secret)
                if (events.trySend(RaceEvent.Done(outcome)).isFailure) outcome.dispose()
            }
            val next = started
            if (next < addrs.size) {
                launch {
                    delay(timing.staggerMillis)
                    events.trySend(RaceEvent.Stagger(next))
                }
            }
        }

        try {
            startNext()
            while (true) {
                when (val event = events.receive()) {
                    is RaceEvent.Stagger -> if (event.index == started && started < addrs.size) startNext()
                    is RaceEvent.Done -> {
                        running--
                        when (val h = event.handshake) {
                            is Handshake.Won -> return@coroutineScope h
                            is Handshake.Lost -> {
                                // Credentials are per device, not per address: no other address can help.
                                if (h.result is AttemptResult.Blocked) return@coroutineScope h
                                failures += h.result
                                if (running == 0) {
                                    if (started < addrs.size) {
                                        startNext()
                                    } else {
                                        return@coroutineScope Handshake.Lost(summarise(failures))
                                    }
                                }
                            }
                        }
                    }
                }
            }
            @Suppress("UNREACHABLE_CODE")
            error("unreachable")
        } finally {
            // Cancel the other attempts, and close links that won after the winner.
            events.close()
            coroutineContext.cancelChildren()
            while (true) {
                val late = events.tryReceive().getOrNull() ?: break
                if (late is RaceEvent.Done) late.handshake.dispose()
            }
        }
    }

    /** Opens [addr], checks the pin, sends `hello` and waits for `welcome`. */
    private suspend fun handshake(addr: HostPort, credentials: Credentials, secret: String): Handshake {
        val route = dialer.route(addr)
        val link = LinkSocket.open(baseClient, addr, credentials.pin, route.socketFactory, timing.openTimeoutMillis)
        var won = false
        try {
            when (val first = receive(link, timing.openTimeoutMillis)) {
                null -> return lost(LinkProblem.TIMEOUT)
                is WsSignal.Failure -> return lost(LinkSocket.classify(first.error))
                is WsSignal.Closed, is WsSignal.Text -> return lost(LinkProblem.PROTOCOL)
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
            if (!link.send(ProtocolJson.encode(hello))) return lost(LinkProblem.DROPPED)
            while (true) {
                when (val signal = receive(link, timing.welcomeTimeoutMillis) ?: return lost(LinkProblem.PROTOCOL)) {
                    WsSignal.Open -> Unit
                    is WsSignal.Closed -> return lost(LinkProblem.PROTOCOL)
                    is WsSignal.Failure -> return lost(LinkSocket.classify(signal.error))
                    is WsSignal.Text -> {
                        val message = try {
                            ProtocolJson.decodeServer(signal.text)
                        } catch (e: ProtocolException) {
                            return lost(LinkProblem.PROTOCOL)
                        }
                        when (message) {
                            is Welcome -> {
                                won = true
                                return Handshake.Won(link, addr, route.via, message)
                            }
                            is ErrorMessage -> return Handshake.Lost(
                                when (message.code) {
                                    ErrorCodes.AUTH_FAILED, ErrorCodes.REVOKED, ErrorCodes.VERSION ->
                                        AttemptResult.Blocked(message.code)
                                    ErrorCodes.RATE_LIMITED -> AttemptResult.RateLimited
                                    else -> AttemptResult.Failed(LinkProblem.PROTOCOL)
                                },
                            )
                            else -> Unit
                        }
                    }
                }
            }
        } finally {
            if (!won) link.cancel()
        }
    }

    private fun lost(problem: LinkProblem) = Handshake.Lost(AttemptResult.Failed(problem))

    /** The result of a race nobody won: rate limiting first, then the most specific problem. */
    private fun summarise(failures: List<AttemptResult>): AttemptResult {
        if (failures.any { it == AttemptResult.RateLimited }) return AttemptResult.RateLimited
        val problems = failures.mapNotNull { (it as? AttemptResult.Failed)?.problem }
        return AttemptResult.Failed(PROBLEM_ORDER.firstOrNull { it in problems } ?: LinkProblem.UNREACHABLE)
    }

    /** Handles the winning link from its `welcome` until it drops. */
    private suspend fun serve(won: Handshake.Won): AttemptResult {
        val link = won.link
        currentLink = link
        var ackDirty = false
        try {
            val welcome = won.welcome
            val lastSeq = welcome.lastSeq
            val epochChanged = cursor.onWelcome(welcome.epoch, lastSeq)
            host.saveCursor(macId, welcome.epoch, cursor.ack)
            host.onWelcome(macId, welcome, epochChanged)
            authenticatedLink = link
            // Subscribe again with nothing that suspends since the line above, so a [subscribe]
            // from [scope] comes either before (not sent; listed here) or after: never both.
            // Only sessions the Mac runs: after a daemon restart a wrapper may register its
            // session a moment after this welcome, and a subscribe before that is refused
            // (unknown_session). The hub subscribes when its session_started arrives.
            val running = welcome.sessions.mapTo(HashSet()) { it.id }
            host.subscriptions(macId).filter { it in running }.forEach {
                link.send(ProtocolJson.encode(Subscribe(it, chat = true)))
            }
            backoff.reset()
            host.onStatus(macId, LinkStatus.Connected(won.addr, won.via))
            host.saveLastGoodAddr(macId, won.addr)
            if (welcome.addrs.isNotEmpty()) host.saveAdvertisedAddrs(macId, welcome.addrs)
            var caughtUp = cursor.ack >= lastSeq
            if (caughtUp) host.onCaughtUp(macId)

            var pending: WsSignal? = null
            while (true) {
                val signal = pending ?: receive(link, if (caughtUp) NO_TIMEOUT else timing.replayIdleMillis)
                pending = null
                if (signal == null) {
                    caughtUp = true
                    host.onCaughtUp(macId)
                    continue
                }
                when (signal) {
                    WsSignal.Open -> Unit
                    is WsSignal.Closed, is WsSignal.Failure -> return AttemptResult.Dropped
                    is WsSignal.Text -> {
                        val message: ServerMessage? = try {
                            ProtocolJson.decodeServer(signal.text)
                        } catch (e: ProtocolException) {
                            null // A malformed frame on a live link is skipped.
                        }
                        when (message) {
                            null, is Paired, is Welcome -> Unit
                            Unpaired -> {
                                unpairWaiter?.complete(Unit)
                                return AttemptResult.Unpaired
                            }
                            is ErrorMessage -> when (message.code) {
                                ErrorCodes.AUTH_FAILED, ErrorCodes.REVOKED, ErrorCodes.VERSION ->
                                    return AttemptResult.Blocked(message.code)
                                ErrorCodes.RATE_LIMITED -> return AttemptResult.RateLimited
                                else -> host.onServerError(macId, message)
                            }
                            is Screen -> host.onScreen(macId, message)
                            is ChatEvent -> host.onChat(macId, message)
                            is PanelMessage -> host.onPanel(macId, message)
                            else -> if (message is Event) {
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

        /** Most specific first: a pin mismatch says more than "unreachable". */
        private val PROBLEM_ORDER = listOf(
            LinkProblem.PIN_MISMATCH,
            LinkProblem.PROTOCOL,
            LinkProblem.TLS,
            LinkProblem.TIMEOUT,
            LinkProblem.DROPPED,
            LinkProblem.UNREACHABLE,
        )
    }
}
