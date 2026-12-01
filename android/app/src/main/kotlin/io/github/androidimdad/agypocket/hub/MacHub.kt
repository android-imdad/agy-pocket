package io.github.androidimdad.agypocket.hub

import io.github.androidimdad.agypocket.chat.Chat
import io.github.androidimdad.agypocket.chat.ChatState
import io.github.androidimdad.agypocket.chat.ChatSupport
import io.github.androidimdad.agypocket.data.KeystoreSecretBox
import io.github.androidimdad.agypocket.data.MacRecord
import io.github.androidimdad.agypocket.data.MacStore
import io.github.androidimdad.agypocket.data.SealedSecret
import io.github.androidimdad.agypocket.data.SecretBox
import io.github.androidimdad.agypocket.net.AddressBook
import io.github.androidimdad.agypocket.net.Dialer
import io.github.androidimdad.agypocket.net.LinkStatus
import io.github.androidimdad.agypocket.net.MacConnection
import io.github.androidimdad.agypocket.net.PairingClient
import io.github.androidimdad.agypocket.protocol.CardOpened
import io.github.androidimdad.agypocket.protocol.CardResolved
import io.github.androidimdad.agypocket.protocol.ChatEvent
import io.github.androidimdad.agypocket.protocol.ErrorCodes
import io.github.androidimdad.agypocket.protocol.ErrorMessage
import io.github.androidimdad.agypocket.protocol.Event
import io.github.androidimdad.agypocket.protocol.Finished
import io.github.androidimdad.agypocket.protocol.HostPort
import io.github.androidimdad.agypocket.protocol.Input
import io.github.androidimdad.agypocket.protocol.InputMessage
import io.github.androidimdad.agypocket.protocol.PairingInfo
import io.github.androidimdad.agypocket.protocol.Panel
import io.github.androidimdad.agypocket.protocol.PanelMessage
import io.github.androidimdad.agypocket.protocol.Screen
import io.github.androidimdad.agypocket.protocol.Session
import io.github.androidimdad.agypocket.protocol.SessionEnded
import io.github.androidimdad.agypocket.protocol.SessionStarted
import io.github.androidimdad.agypocket.protocol.SessionState
import io.github.androidimdad.agypocket.protocol.SlashCommand
import io.github.androidimdad.agypocket.protocol.StateChanged
import io.github.androidimdad.agypocket.protocol.Welcome
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import java.util.concurrent.ConcurrentHashMap

/** A paired Mac as the UI shows it. */
data class MacView(
    val macId: String,
    val name: String,
    val addrs: List<HostPort>,
    val status: LinkStatus,
    val sessionCount: Int,
    val openCardCount: Int,
)

data class SessionKey(val macId: String, val sessionId: String)

/** One-off things the UI may want to show (snackbars). */
sealed interface HubNotice {
    val macId: String

    data class ServerError(override val macId: String, val code: String, val message: String?) : HubNotice

    /** An answer arrived after another phone, or the Mac's keyboard, had answered the card. */
    data class AlreadyAnswered(override val macId: String, val sessionId: String) : HubNotice
}

/** What became of "Forget" on this phone. */
enum class ForgetResult {
    /** The Mac confirmed and no longer lists this phone. */
    REMOVED_ON_MAC,

    /** The Mac had already removed this phone (revoked, or it no longer knew it). */
    ALREADY_REMOVED,

    /** The Mac could not be told; it lists this phone until it is revoked there. */
    MAC_NOT_TOLD,
}

/**
 * Owns one [MacConnection] per paired Mac while the connection service runs, and the
 * live state built from `welcome` and events: sessions per Mac, screen mirrors, chat views,
 * the panels that hold agy's keyboard, each Mac's slash commands, and the bookkeeping for
 * notifications.
 *
 * A session's chat lives in memory only: it is never stored, logged or put in a
 * notification. It goes once the session no longer runs on the Mac (it ended, or the
 * Mac's session list lacks it), unless a session screen holds it ([holdChat]); then it
 * stays, read-only, until the screen lets go.
 *
 * All mutable state is confined to a single-threaded dispatcher; public methods hop onto
 * it. Notifications for replayed events (queued while the phone was away) are held until
 * the replay is done and posted only if still relevant, so a card answered at the Mac in
 * the meantime does not buzz the phone.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class MacHub(
    private val store: MacStore,
    private val secrets: SecretBox,
    private val baseClient: OkHttpClient,
    private val notifier: Notifier,
    /** Picks the Android network for each address (Wi-Fi for LAN addresses). */
    private val dialer: Dialer = Dialer.DEFAULT,
    /** Connection timings; tests shorten them. */
    private val timing: MacConnection.Timing = MacConnection.Timing(),
    /**
     * How long an ended session's chat outlives the last screen that held it, so a screen
     * that is only being recreated (rotation) finds it again.
     */
    private val chatReleaseGraceMillis: Long = 5_000,
) : MacConnection.Host {

    private val dispatcher = Dispatchers.Default.limitedParallelism(1)
    private val scope = CoroutineScope(SupervisorJob() + dispatcher)

    // The address list is not part of the key: it changes with every welcome, and each
    // connection attempt reads the current one.
    private data class ConnectionKey(
        val deviceId: String,
        val pin: String,
        val secret: SealedSecret,
        val blockedCode: String?,
    )

    private class Entry(val connection: MacConnection, val key: ConnectionKey)

    private enum class AlertKind { NEW_SESSION, NEEDS_INPUT, FINISHED }

    private data class PendingAlert(val kind: AlertKind, val sessionId: String, val cardId: String?)

    // Confined to [dispatcher].
    private var reconcileJob: Job? = null
    private val connections = HashMap<String, Entry>()
    private val macNames = HashMap<String, String>()
    private val subscriptionCounts = HashMap<SessionKey, Int>()
    private val notifiedCards = HashMap<SessionKey, String>()
    private val pendingAlerts = HashMap<String, LinkedHashMap<Pair<String, AlertKind>, PendingAlert>>()

    private val statuses = MutableStateFlow<Map<String, LinkStatus>>(emptyMap())
    private val sessionsByMac = MutableStateFlow<Map<String, Map<String, Session>>>(emptyMap())
    private val endedSessions = MutableStateFlow<Map<SessionKey, Int?>>(emptyMap())
    private val screens = ConcurrentHashMap<SessionKey, MutableStateFlow<Screen?>>()

    // The chat view. The flows are read from the UI; the rest is confined to [dispatcher].
    private val chats = ConcurrentHashMap<SessionKey, MutableStateFlow<Chat>>()
    private val chatStates = HashMap<SessionKey, ChatState>()
    private val chatHolders = HashMap<SessionKey, Int>()
    private val chatDrops = HashMap<SessionKey, Job>()

    /** Each Mac's `features` from its last `welcome` in this process; absent before the first. */
    private val features = MutableStateFlow<Map<String, Set<String>>>(emptyMap())

    /** Each Mac's slash commands from its last `welcome`. */
    private val commandLists = MutableStateFlow<Map<String, List<SlashCommand>>>(emptyMap())

    /** The open panel per session, from `panel` messages (subscribed sessions only). */
    private val panels = ConcurrentHashMap<SessionKey, MutableStateFlow<Panel?>>()
    private val noticeFlow = MutableSharedFlow<HubNotice>(extraBufferCapacity = 32)

    val macs: Flow<List<MacView>> = combine(store.records, statuses, sessionsByMac) { records, status, sessions ->
        records.sortedBy { it.pairedAt }.map { record ->
            val macSessions = sessions[record.macId].orEmpty().values
            MacView(
                macId = record.macId,
                name = record.macName,
                addrs = record.dialOrder(),
                status = status[record.macId]
                    ?: record.blockedCode?.let { LinkStatus.Blocked(it) }
                    ?: LinkStatus.Stopped,
                sessionCount = macSessions.size,
                openCardCount = macSessions.count { it.card != null },
            )
        }
    }

    val connectedCount: Flow<Int> =
        statuses.map { all -> all.values.count { it is LinkStatus.Connected } }.distinctUntilChanged()

    /** True while some Mac is disconnected and a reconnect is pending or running. */
    val reconnecting: Flow<Boolean> =
        statuses.map { all -> all.values.any { it is LinkStatus.Connecting || it is LinkStatus.Waiting } }
            .distinctUntilChanged()

    val notices: SharedFlow<HubNotice> = noticeFlow.asSharedFlow()

    fun status(macId: String): Flow<LinkStatus> =
        statuses.map { it[macId] ?: LinkStatus.Stopped }.distinctUntilChanged()

    fun sessions(macId: String): Flow<List<Session>> =
        sessionsByMac.map { all -> all[macId].orEmpty().values.sortedByDescending { it.startedAt } }
            .distinctUntilChanged()

    fun session(macId: String, sessionId: String): Flow<Session?> =
        sessionsByMac.map { it[macId]?.get(sessionId) }.distinctUntilChanged()

    /** True once a `session_ended` for this session arrived in this process. */
    fun ended(macId: String, sessionId: String): Flow<Boolean> =
        endedSessions.map { SessionKey(macId, sessionId) in it }.distinctUntilChanged()

    fun screen(macId: String, sessionId: String): StateFlow<Screen?> =
        screens.getOrPut(SessionKey(macId, sessionId)) { MutableStateFlow(null) }

    /** The session's chat view, kept up to date while the session is subscribed. */
    fun chat(macId: String, sessionId: String): StateFlow<Chat> = chatFlow(SessionKey(macId, sessionId))

    /** The panel that holds the session's keyboard, or null; known while the session is subscribed. */
    fun panel(macId: String, sessionId: String): StateFlow<Panel?> = panelFlow(SessionKey(macId, sessionId))

    /** agy's built-in slash commands, from [macId]'s last `welcome`; empty from a Mac without them. */
    fun commands(macId: String): Flow<List<SlashCommand>> =
        commandLists.map { it[macId].orEmpty() }.distinctUntilChanged()

    /** Whether [macId] sends the chat view; [ChatSupport.UNKNOWN] until its first `welcome`. */
    fun chatSupport(macId: String): Flow<ChatSupport> =
        features.map { ChatSupport.of(it[macId]) }.distinctUntilChanged()

    /** [chatSupport] as it is now, for a screen's first frame. */
    fun chatSupportNow(macId: String): ChatSupport = ChatSupport.of(features.value[macId])

    /**
     * A session screen shows this chat: keep it after the session ends, until [releaseChat].
     * Calls nest.
     */
    fun holdChat(macId: String, sessionId: String) {
        scope.launch {
            val key = SessionKey(macId, sessionId)
            chatHolders[key] = (chatHolders[key] ?: 0) + 1
            chatDrops.remove(key)?.cancel()
        }
    }

    /** Undoes one [holdChat]. An ended session's chat goes [chatReleaseGraceMillis] later. */
    fun releaseChat(macId: String, sessionId: String) {
        scope.launch {
            val key = SessionKey(macId, sessionId)
            val count = (chatHolders[key] ?: 0) - 1
            if (count > 0) {
                chatHolders[key] = count
                return@launch
            }
            chatHolders.remove(key)
            if (isRunning(key)) return@launch
            chatDrops.remove(key)?.cancel()
            chatDrops[key] = scope.launch {
                delay(chatReleaseGraceMillis)
                chatDrops.remove(key)
                if (key !in chatHolders && !isRunning(key)) dropChat(key)
            }
        }
    }

    /** Starts connecting to every paired Mac. Called by the connection service. */
    fun start() {
        scope.launch {
            if (reconcileJob?.isActive == true) return@launch
            reconcileJob = launch { store.records.collect { reconcile(it) } }
        }
    }

    /** Closes every connection. Called when the connection service stops. */
    fun stop() {
        scope.launch {
            reconcileJob?.cancel()
            reconcileJob = null
            connections.values.forEach { it.connection.stop() }
            connections.clear()
            pendingAlerts.clear()
            statuses.value = emptyMap()
        }
    }

    /** Network changed: retry now; with [dropExisting], also replace links that look connected. */
    fun onNetworkChanged(dropExisting: Boolean) {
        scope.launch { connections.values.forEach { it.connection.reconnectNow(dropExisting) } }
    }

    fun subscribe(macId: String, sessionId: String) {
        scope.launch {
            val key = SessionKey(macId, sessionId)
            val count = (subscriptionCounts[key] ?: 0) + 1
            subscriptionCounts[key] = count
            if (count == 1) connections[macId]?.connection?.subscribe(sessionId)
        }
    }

    fun unsubscribe(macId: String, sessionId: String) {
        scope.launch {
            val key = SessionKey(macId, sessionId)
            val count = (subscriptionCounts[key] ?: 0) - 1
            if (count > 0) {
                subscriptionCounts[key] = count
            } else {
                subscriptionCounts.remove(key)
                connections[macId]?.connection?.unsubscribe(sessionId)
            }
        }
    }

    /** Sends [input] to a session. Returns false when the Mac is not connected. */
    suspend fun sendInput(macId: String, sessionId: String, input: Input): Boolean = withContext(dispatcher) {
        connections[macId]?.connection?.send(InputMessage(sessionId, input)) ?: false
    }

    /** Stores a newly paired Mac. The hub connects to it once the service runs. */
    suspend fun addPairedMac(info: PairingInfo, success: PairingClient.Outcome.Success, now: Long) {
        val paired = success.paired
        val sealed = withContext(Dispatchers.IO) {
            secrets.seal(paired.deviceSecret, KeystoreSecretBox.aadFor(paired.macId, paired.deviceId))
        }
        val addrs = AddressBook.merge(
            stored = info.addrs.map { it.toString() },
            advertised = success.welcome?.addrs.orEmpty(),
            lastGood = success.addr.toString(),
        )
        store.upsert(
            MacRecord(
                macId = paired.macId,
                macName = paired.macName.ifBlank { info.name },
                addrs = addrs,
                pin = info.pin,
                deviceId = paired.deviceId,
                deviceSecret = sealed,
                lastGoodAddr = success.addr.toString(),
                epoch = success.welcome?.epoch,
                ack = 0,
                pairedAt = now,
            ),
        )
    }

    /**
     * Removes a paired Mac from this phone. When connected, it first asks the Mac to
     * forget this phone too (`unpair`); otherwise the Mac keeps the phone until it is
     * revoked there. The phone forgets the Mac either way.
     */
    suspend fun forget(macId: String): ForgetResult {
        val result = withContext(dispatcher) {
            val connection = connections[macId]?.connection
            when {
                statuses.value[macId] is LinkStatus.Blocked -> ForgetResult.ALREADY_REMOVED
                connection != null && connection.unpair() -> ForgetResult.REMOVED_ON_MAC
                else -> ForgetResult.MAC_NOT_TOLD
            }
        }
        val blocked = store.get(macId)?.blockedCode
        store.remove(macId)
        withContext(dispatcher) { dropRuntime(macId) }
        return if (blocked != null && result == ForgetResult.MAC_NOT_TOLD) ForgetResult.ALREADY_REMOVED else result
    }

    // -----------------------------------------------------------------------
    // Connection lifecycle
    // -----------------------------------------------------------------------

    private fun reconcile(records: List<MacRecord>) {
        val ids = records.mapTo(HashSet()) { it.macId }
        connections.keys.filter { it !in ids }.forEach { macId ->
            connections.remove(macId)?.connection?.stop()
            dropRuntime(macId)
        }
        for (record in records) {
            macNames[record.macId] = record.macName
            val key = ConnectionKey(record.deviceId, record.pin, record.deviceSecret, record.blockedCode)
            val existing = connections[record.macId]
            if (existing != null && existing.key == key) continue
            existing?.connection?.stop()
            val connection = MacConnection(
                macId = record.macId,
                initialEpoch = record.epoch,
                initialAck = record.ack,
                host = this,
                baseClient = baseClient,
                scope = scope,
                timing = timing,
                dialer = dialer,
            )
            connections[record.macId] = Entry(connection, key)
            connection.start()
        }
    }

    private fun dropRuntime(macId: String) {
        statuses.update { it - macId }
        sessionsByMac.update { it - macId }
        endedSessions.update { all -> all.filterKeys { it.macId != macId } }
        screens.keys.removeAll { it.macId == macId }
        panels.keys.filter { it.macId == macId }.forEach { panels.remove(it)?.value = null }
        commandLists.update { it - macId }
        chats.keys.filter { it.macId == macId }.forEach { chats.remove(it)?.value = Chat() }
        chatStates.keys.removeAll { it.macId == macId }
        chatHolders.keys.removeAll { it.macId == macId }
        chatDrops.keys.filter { it.macId == macId }.forEach { chatDrops.remove(it)?.cancel() }
        features.update { it - macId }
        notifiedCards.keys.removeAll { it.macId == macId }
        subscriptionCounts.keys.removeAll { it.macId == macId }
        pendingAlerts.remove(macId)
        macNames.remove(macId)
        notifier.cancelAll(macId)
    }

    // -----------------------------------------------------------------------
    // MacConnection.Host (called on [dispatcher])
    // -----------------------------------------------------------------------

    override suspend fun credentials(macId: String): MacConnection.Credentials? {
        val record = store.get(macId) ?: return null
        val secret = withContext(Dispatchers.IO) {
            secrets.open(record.deviceSecret, KeystoreSecretBox.aadFor(record.macId, record.deviceId))
        }
        return MacConnection.Credentials(
            addrs = record.dialOrder(),
            pin = record.pin,
            deviceId = record.deviceId,
            secret = secret,
            blockedCode = record.blockedCode,
        )
    }

    override suspend fun saveCursor(macId: String, epoch: String, ack: Long) {
        store.update(macId) { if (it.epoch == epoch && it.ack == ack) it else it.copy(epoch = epoch, ack = ack) }
    }

    override suspend fun saveLastGoodAddr(macId: String, addr: HostPort) {
        val text = addr.toString()
        store.update(macId) { if (it.lastGoodAddr == text) it else it.copy(lastGoodAddr = text) }
    }

    override suspend fun saveAdvertisedAddrs(macId: String, addrs: List<String>) {
        store.update(macId) { it.copy(addrs = AddressBook.merge(it.addrs, addrs, it.lastGoodAddr)) }
    }

    override suspend fun saveBlocked(macId: String, code: String) {
        store.update(macId) { it.copy(blockedCode = code) }
    }

    override fun subscriptions(macId: String): Collection<String> =
        subscriptionCounts.keys.filter { it.macId == macId }.map { it.sessionId }

    override fun onStatus(macId: String, status: LinkStatus) {
        if (status is LinkStatus.Blocked) {
            // Removed by the Mac (or unusable): its sessions and alerts go before the status
            // says so, so nothing that sees "removed" still finds them.
            sessionsByMac.update { it - macId }
            chatStates.keys.filter { it.macId == macId }.forEach { chatSessionGone(it) }
            panels.filterKeys { it.macId == macId }.values.forEach { it.value = null }
            notifiedCards.keys.removeAll { it.macId == macId }
            pendingAlerts.remove(macId)
            notifier.cancelAll(macId)
        }
        statuses.update { it + (macId to status) }
    }

    override fun onWelcome(macId: String, welcome: Welcome, epochChanged: Boolean) {
        val sessions = LinkedHashMap<String, Session>()
        welcome.sessions.forEach { sessions[it.id] = it }
        sessionsByMac.update { it + (macId to sessions) }
        features.update { it + (macId to welcome.features.toSet()) }
        commandLists.update { it + (macId to welcome.commands) }
        // Sessions that ended while this phone was away.
        chatStates.keys.filter { it.macId == macId && it.sessionId !in sessions }.forEach { chatSessionGone(it) }
        panels.filterKeys { it.macId == macId && it.sessionId !in sessions }.values.forEach { it.value = null }
        if (epochChanged) {
            // Card ids restart with the daemon, so an old id must not suppress a new alert.
            notifiedCards.keys.removeAll { it.macId == macId }
            pendingAlerts.remove(macId)
        }
        notifiedCards.entries.removeAll { (key, cardId) ->
            key.macId == macId && sessions[key.sessionId]?.card?.id != cardId
        }
        notifier.retainNeedsInput(macId, sessions.values.filter { it.card != null }.mapTo(HashSet()) { it.id })
        if (welcome.macName.isNotBlank() && welcome.macName != macNames[macId]) {
            macNames[macId] = welcome.macName
            scope.launch { store.update(macId) { it.copy(macName = welcome.macName) } }
        }
    }

    override fun onEvent(macId: String, event: Event, replayed: Boolean) {
        val key = SessionKey(macId, event.sessionId)
        when (event) {
            is SessionStarted -> {
                sessionsByMac.update { all -> all + (macId to (all[macId].orEmpty() + (event.session.id to event.session))) }
                endedSessions.update { it - key }
                // A session the UI still shows came back (registered again after a daemon
                // restart, after the welcome that left it out): subscribe now. A replayed
                // start is older than the welcome, which already decided.
                if (!replayed && (subscriptionCounts[key] ?: 0) > 0) {
                    connections[macId]?.connection?.subscribe(event.session.id)
                }
                val card = event.session.card
                if (!event.resumed) {
                    alert(macId, AlertKind.NEW_SESSION, event.session.id, null, replayed)
                } else if (card != null && notifiedCards[key] != card.id) {
                    // Back after a daemon restart with a card still waiting.
                    notifiedCards[key] = card.id
                    alert(macId, AlertKind.NEEDS_INPUT, event.session.id, card.id, replayed)
                }
            }
            is StateChanged -> updateSession(macId, event.sessionId) { it.copy(state = event.state) }
            is CardOpened -> {
                updateSession(macId, event.sessionId) { it.copy(state = SessionState.CARD, card = event.card) }
                if (notifiedCards[key] != event.card.id) {
                    notifiedCards[key] = event.card.id
                    alert(macId, AlertKind.NEEDS_INPUT, event.sessionId, event.card.id, replayed)
                }
            }
            is CardResolved -> {
                updateSession(macId, event.sessionId) { if (it.card?.id == event.cardId) it.copy(card = null) else it }
                pendingAlerts[macId]?.remove(event.sessionId to AlertKind.NEEDS_INPUT)
                notifier.cancelNeedsInput(macId, event.sessionId)
            }
            is Finished -> alert(macId, AlertKind.FINISHED, event.sessionId, null, replayed)
            is SessionEnded -> {
                sessionsByMac.update { all -> all + (macId to (all[macId].orEmpty() - event.sessionId)) }
                endedSessions.update { it + (key to event.exitCode) }
                pendingAlerts[macId]?.keys?.removeAll { it.first == event.sessionId }
                notifiedCards.remove(key)
                chatSessionGone(key)
                panels[key]?.value = null
                // Any alert of an ended session is stale, "finished" included.
                notifier.sessionEnded(macId, event.sessionId)
            }
        }
    }

    override fun onCaughtUp(macId: String) {
        pendingAlerts.remove(macId)?.values?.forEach { postAlert(macId, it) }
    }

    override fun onScreen(macId: String, screen: Screen) {
        screens.getOrPut(SessionKey(macId, screen.sessionId)) { MutableStateFlow(null) }.value = screen
    }

    override fun onPanel(macId: String, message: PanelMessage) {
        panelFlow(SessionKey(macId, message.sessionId)).value = message.panel
    }

    override fun onChat(macId: String, event: ChatEvent) {
        val key = SessionKey(macId, event.sessionId)
        val state = chatStates.getOrPut(key) { ChatState() }
        if (state.apply(event)) chatFlow(key).value = state.chat
    }

    override fun onServerError(macId: String, error: ErrorMessage) {
        val sessionId = error.sessionId
        if (error.code == ErrorCodes.CARD_STALE && sessionId != null) {
            // Someone else answered first: drop the card from view until the next card event.
            updateSession(macId, sessionId) { if (it.card?.id == error.cardId) it.copy(card = null) else it }
            pendingAlerts[macId]?.remove(sessionId to AlertKind.NEEDS_INPUT)
            notifier.cancelNeedsInput(macId, sessionId)
            noticeFlow.tryEmit(HubNotice.AlreadyAnswered(macId, sessionId))
            return
        }
        noticeFlow.tryEmit(HubNotice.ServerError(macId, error.code, error.message))
    }

    // -----------------------------------------------------------------------
    // Chat view
    // -----------------------------------------------------------------------

    private fun chatFlow(key: SessionKey): MutableStateFlow<Chat> = chats.getOrPut(key) { MutableStateFlow(Chat()) }

    private fun panelFlow(key: SessionKey): MutableStateFlow<Panel?> = panels.getOrPut(key) { MutableStateFlow(null) }

    private fun isRunning(key: SessionKey): Boolean = sessionsByMac.value[key.macId]?.containsKey(key.sessionId) == true

    /** The session no longer runs on the Mac: its chat goes, unless a screen holds it. */
    private fun chatSessionGone(key: SessionKey) {
        if (key !in chatHolders) dropChat(key)
    }

    /**
     * Forgets the session's chat. The flow stays, empty, so a screen that already has it
     * still gets the chat if the session comes back (registered again after a restart).
     */
    private fun dropChat(key: SessionKey) {
        chatStates.remove(key)
        chats[key]?.value = Chat()
    }

    // -----------------------------------------------------------------------
    // Alerts
    // -----------------------------------------------------------------------

    private fun updateSession(macId: String, sessionId: String, transform: (Session) -> Session) {
        sessionsByMac.update { all ->
            val macSessions = all[macId] ?: return@update all
            val session = macSessions[sessionId] ?: return@update all
            all + (macId to (macSessions + (sessionId to transform(session))))
        }
    }

    private fun alert(macId: String, kind: AlertKind, sessionId: String, cardId: String?, replayed: Boolean) {
        val alert = PendingAlert(kind, sessionId, cardId)
        if (!replayed) {
            postAlert(macId, alert)
            return
        }
        val pending = pendingAlerts.getOrPut(macId) { LinkedHashMap() }
        pending.remove(sessionId to kind) // keep the newest, in arrival order
        pending[sessionId to kind] = alert
    }

    private fun postAlert(macId: String, alert: PendingAlert) {
        val session = sessionsByMac.value[macId]?.get(alert.sessionId) ?: return
        val macName = macNames[macId].orEmpty()
        when (alert.kind) {
            AlertKind.NEW_SESSION -> notifier.newSession(macId, macName, session)
            AlertKind.NEEDS_INPUT -> {
                val card = session.card?.takeIf { it.id == alert.cardId } ?: return
                notifier.needsInput(macId, macName, session, card)
            }
            AlertKind.FINISHED -> notifier.finished(macId, macName, session)
        }
    }
}
