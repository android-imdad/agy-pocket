package io.github.androidimdad.agypocket.net

import io.github.androidimdad.agypocket.protocol.ChatAppend
import io.github.androidimdad.agypocket.protocol.ChatEvent
import io.github.androidimdad.agypocket.protocol.ChatMessage
import io.github.androidimdad.agypocket.protocol.ChatSnapshot
import io.github.androidimdad.agypocket.protocol.ErrorMessage
import io.github.androidimdad.agypocket.protocol.Event
import io.github.androidimdad.agypocket.protocol.HostPort
import io.github.androidimdad.agypocket.protocol.Input
import io.github.androidimdad.agypocket.protocol.InputMessage
import io.github.androidimdad.agypocket.protocol.Screen
import io.github.androidimdad.agypocket.protocol.Session
import io.github.androidimdad.agypocket.protocol.SessionState
import io.github.androidimdad.agypocket.protocol.Welcome
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.net.SocketFactory

/** End-to-end tests of the connection loop against a TLS WebSocket stand-in for the daemon. */
class MacConnectionTest {
    private val executor = Executors.newSingleThreadExecutor()
    private val scope = CoroutineScope(SupervisorJob() + executor.asCoroutineDispatcher())
    private val client = OkHttpClient.Builder().connectTimeout(2, TimeUnit.SECONDS).build()
    private val servers = mutableListOf<TlsWebSocketServer>()
    private val sessionId = "4f1c2b9a7e6d5c4b3a291807f6e5d4c3"

    @After
    fun tearDown() {
        scope.cancel()
        executor.shutdown()
        servers.forEach { it.close() }
        closers.forEach { it() }
        client.dispatcher.executorService.shutdown()
    }

    private class FakeHost(
        private val addrs: List<HostPort>,
        private val pin: String,
        private val subscriptions: Set<String> = emptySet(),
        /** When set, saving the address that won waits for it. */
        private val savingLastGood: CompletableDeferred<Unit>? = null,
    ) : MacConnection.Host {
        val statuses = CopyOnWriteArrayList<LinkStatus>()
        val welcomes = CopyOnWriteArrayList<Pair<Welcome, Boolean>>()
        val events = CopyOnWriteArrayList<Pair<Event, Boolean>>()
        val cursors = CopyOnWriteArrayList<Pair<String, Long>>()
        val screens = CopyOnWriteArrayList<Screen>()
        val errors = CopyOnWriteArrayList<ErrorMessage>()
        val blocked = CopyOnWriteArrayList<String>()
        val lastGood = CopyOnWriteArrayList<HostPort>()
        val advertised = CopyOnWriteArrayList<List<String>>()

        @Volatile
        var caughtUp = 0

        override suspend fun credentials(macId: String) =
            MacConnection.Credentials(addrs, pin, "d_1", "c2VjcmV0", blockedCode = blocked.lastOrNull())

        override suspend fun saveCursor(macId: String, epoch: String, ack: Long) {
            cursors += epoch to ack
        }

        override suspend fun saveLastGoodAddr(macId: String, addr: HostPort) {
            savingLastGood?.await()
            lastGood += addr
        }

        override suspend fun saveAdvertisedAddrs(macId: String, addrs: List<String>) {
            advertised += addrs
        }

        override suspend fun saveBlocked(macId: String, code: String) {
            blocked += code
        }

        override fun subscriptions(macId: String) = subscriptions
        override fun onStatus(macId: String, status: LinkStatus) {
            statuses += status
        }

        override fun onWelcome(macId: String, welcome: Welcome, epochChanged: Boolean) {
            welcomes += welcome to epochChanged
        }

        override fun onEvent(macId: String, event: Event, replayed: Boolean) {
            events += event to replayed
        }

        override fun onCaughtUp(macId: String) {
            caughtUp++
        }

        override fun onScreen(macId: String, screen: Screen) {
            screens += screen
        }

        val chats = CopyOnWriteArrayList<ChatEvent>()

        override fun onChat(macId: String, event: ChatEvent) {
            chats += event
        }

        override fun onServerError(macId: String, error: ErrorMessage) {
            errors += error
        }
    }

    private fun server(certificate: okhttp3.tls.HeldCertificate? = null) =
        (if (certificate != null) TlsWebSocketServer(certificate) else TlsWebSocketServer()).start().also { servers += it }

    /** Accepts TCP connections and never answers, so a TLS handshake there hangs. */
    private fun blackHole(): Pair<HostPort, AtomicInteger> {
        val socket = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        val accepted = AtomicInteger()
        val held = CopyOnWriteArrayList<Socket>()
        Thread {
            while (!socket.isClosed) {
                try {
                    held += socket.accept()
                    accepted.incrementAndGet()
                } catch (e: java.io.IOException) {
                    break
                }
            }
        }.apply { isDaemon = true }.start()
        closers += { socket.close(); held.forEach { it.close() } }
        return HostPort("127.0.0.1", socket.localPort) to accepted
    }

    /** A port nothing listens on: connections are refused at once. */
    private fun refused(): HostPort {
        val socket = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        val port = socket.localPort
        socket.close()
        return HostPort("127.0.0.1", port)
    }

    private val closers = mutableListOf<() -> Unit>()

    private fun json(text: String): JsonObject = Json.parseToJsonElement(text).jsonObject

    private fun welcome(epoch: String, lastSeq: Long, sessions: List<String> = emptyList()) =
        """{"type":"welcome","v":1,"mac_id":"m_1","mac_name":"Studio Mac","epoch":"$epoch","last_seq":$lastSeq,""" +
            """"sessions":[${sessions.joinToString(",") { """{"id":"$it","state":"idle"}""" }}]}"""

    private fun finished(seq: Long) = """{"type":"finished","seq":$seq,"session_id":"$sessionId"}"""

    private fun connection(host: FakeHost, epoch: String?, ack: Long, dialer: Dialer = Dialer.DEFAULT) = MacConnection(
        macId = "m_1",
        initialEpoch = epoch,
        initialAck = ack,
        host = host,
        baseClient = client,
        scope = scope,
        backoff = Backoff(baseMillis = 50, capMillis = 200),
        timing = MacConnection.Timing(openTimeoutMillis = 3_000, welcomeTimeoutMillis = 3_000, replayIdleMillis = 300),
        dialer = dialer,
    )

    @Test
    fun helloCarriesEpochAndAckThenEventsAreDedupedAndAcked() {
        val mac = server()
        mac.enqueueWebSocket { socket, text ->
            if (json(text)["type"]?.jsonPrimitive?.content == "hello") {
                socket.send(welcome("e_1", 4, sessions = listOf(sessionId)))
                listOf(2L, 3L, 3L, 4L).forEach { socket.send(finished(it)) } // 2 was already handled
                socket.send("""{"type":"screen","session_id":"$sessionId","cols":2,"rows":1,"lines":[[{"t":"hi"}]]}""")
                socket.send("""{"type":"chat_snapshot","session_id":"$sessionId","part":0,"more":false,"trimmed":false,"messages":[{"id":1,"kind":"user","text":"hi"}]}""")
                socket.send("""{"type":"chat_append","session_id":"$sessionId","messages":[{"id":2,"kind":"gap"}]}""")
                socket.send("""{"type":"mystery","seq":99}""")
            }
        }
        val host = FakeHost(listOf(mac.addr), mac.pin, subscriptions = setOf(sessionId))
        val connection = connection(host, epoch = "e_1", ack = 2)
        connection.start()

        val hello = json(mac.nextReceived())
        assertEquals("hello", hello["type"]!!.jsonPrimitive.content)
        assertEquals("d_1", hello["device_id"]!!.jsonPrimitive.content)
        assertEquals("e_1", hello["epoch"]!!.jsonPrimitive.content)
        assertEquals(2L, hello["ack"]!!.jsonPrimitive.long)

        // Resubscribed after the welcome, with the chat view (a daemon before M4 ignores `chat`).
        assertEquals(json("""{"type":"subscribe","session_id":"$sessionId","chat":true}"""), json(mac.nextReceived()))
        eventually { host.statuses.lastOrNull() as? LinkStatus.Connected }
        eventually { host.events.takeIf { it.size >= 2 } }
        assertEquals(listOf(3L, 4L), host.events.map { it.first.seq })
        assertTrue("events up to last_seq are replays", host.events.all { it.second })
        assertEquals(1, eventually { host.caughtUp.takeIf { it > 0 } })
        assertEquals(
            listOf(
                Welcome(
                    macId = "m_1",
                    macName = "Studio Mac",
                    epoch = "e_1",
                    lastSeq = 4,
                    sessions = listOf(Session(sessionId, state = SessionState.IDLE)),
                ) to false,
            ),
            host.welcomes,
        )

        // The ack goes out once the queued frames are handled; there may be one per drained batch.
        val acks = generateSequence { mac.received.poll(2, TimeUnit.SECONDS) }
            .map { json(it) }
            .first { it["type"]!!.jsonPrimitive.content == "ack" && it["seq"]!!.jsonPrimitive.long == 4L }
        assertEquals(4L, acks["seq"]!!.jsonPrimitive.long)
        assertEquals("e_1" to 4L, eventually { host.cursors.lastOrNull()?.takeIf { it.second == 4L } })
        assertEquals("hi", eventually { host.screens.firstOrNull() }.lines[0][0].t)
        // Chat messages go to the host as they come; they carry no seq and are not acked.
        assertEquals(
            listOf(
                ChatSnapshot(sessionId, messages = listOf(ChatMessage.User(1, "hi"))),
                ChatAppend(sessionId, listOf(ChatMessage.Gap(2))),
            ),
            eventually { host.chats.takeIf { it.size >= 2 } }.toList(),
        )
        assertEquals(listOf(3L, 4L), host.events.map { it.first.seq })
        assertEquals(listOf(mac.addr), host.lastGood)

        // A subscribe from the UI asks for the chat view too.
        assertTrue(connection.subscribe("other"))
        val subscribe = generateSequence { mac.received.poll(2, TimeUnit.SECONDS) }
            .map { json(it) }
            .first { it["type"]!!.jsonPrimitive.content == "subscribe" }
        assertEquals(json("""{"type":"subscribe","session_id":"other","chat":true}"""), subscribe)

        assertTrue(connection.send(InputMessage(sessionId, Input.Option(4, cardId = "c3"))))
        val input = generateSequence { mac.received.poll(2, TimeUnit.SECONDS) }
            .map { json(it) }
            .first { it["type"]!!.jsonPrimitive.content == "input" }
        assertEquals(json("""{"type":"input","session_id":"$sessionId","input":{"kind":"option","index":4,"card_id":"c3"}}"""), input)
        connection.stop()
    }

    @Test
    fun afterAWelcomeOnlySessionsItListsAreSubscribedAgain() {
        val mac = server()
        mac.enqueueWebSocket { socket, text ->
            if (json(text)["type"]?.jsonPrimitive?.content == "hello") {
                // "gone" is not running (yet): its wrapper may register a moment later.
                socket.send(welcome("e_1", 0, sessions = listOf("shop", "blog")))
                socket.send(finished(1))
            }
        }
        val host = FakeHost(listOf(mac.addr), mac.pin, subscriptions = linkedSetOf("shop", "gone", "blog"))
        val connection = connection(host, epoch = null, ack = 0)
        connection.start()

        assertEquals("hello", json(mac.nextReceived())["type"]!!.jsonPrimitive.content)
        eventually { host.events.takeIf { it.isNotEmpty() } }
        // Everything the phone sent once the welcome's replay was handled.
        val sent = generateSequence { mac.received.poll(1, TimeUnit.SECONDS) }.map { json(it) }.toList()
        assertEquals(
            listOf(
                json("""{"type":"subscribe","session_id":"shop","chat":true}"""),
                json("""{"type":"subscribe","session_id":"blog","chat":true}"""),
            ),
            sent.filter { it["type"]!!.jsonPrimitive.content == "subscribe" },
        )
        connection.stop()
    }

    @Test
    fun aSubscribeWhileTheWelcomeIsHandledIsSentOnce() {
        val mac = server()
        mac.enqueueWebSocket { socket, text ->
            if (json(text)["type"]?.jsonPrimitive?.content == "hello") {
                socket.send(welcome("e_1", 0, sessions = listOf("shop")))
            }
        }
        val subscriptions = CopyOnWriteArraySet<String>()
        val saving = CompletableDeferred<Unit>()
        val host = FakeHost(listOf(mac.addr), mac.pin, subscriptions = subscriptions, savingLastGood = saving)
        val connection = connection(host, epoch = null, ack = 0)
        connection.start()
        eventually { host.statuses.lastOrNull() as? LinkStatus.Connected }

        // As the hub does, on the connection's thread: the UI subscribes while the
        // connection still saves the address that won.
        val sent = runBlocking {
            scope.async {
                subscriptions += "shop"
                connection.subscribe("shop")
            }.await()
        }
        assertTrue(sent)
        saving.complete(Unit)
        eventually { host.lastGood.takeIf { it.isNotEmpty() } }
        // The UI leaves. Frames arrive in order, so a second subscribe would come before this.
        assertTrue(runBlocking { scope.async { connection.unsubscribe("shop") }.await() })

        val frames = generateSequence { json(mac.nextReceived()) }
            .takeWhile { it["type"]!!.jsonPrimitive.content != "unsubscribe" }
            .toList()
        assertEquals(
            listOf(json("""{"type":"subscribe","session_id":"shop","chat":true}""")),
            frames.filter { it["type"]!!.jsonPrimitive.content == "subscribe" },
        )
        connection.stop()
    }

    @Test
    fun firstHelloOmitsEpochAndAck() {
        val mac = server()
        mac.enqueueWebSocket { socket, _ -> socket.send(welcome("e_1", 0)) }
        val host = FakeHost(listOf(mac.addr), mac.pin)
        val connection = connection(host, epoch = null, ack = 0)
        connection.start()

        val hello = json(mac.nextReceived())
        assertFalse("epoch" in hello)
        assertFalse("ack" in hello)
        assertEquals(listOf(true), eventually { host.welcomes.takeIf { it.isNotEmpty() } }.map { it.second })
        connection.stop()
    }

    @Test
    fun newEpochResetsTheCursor() {
        val mac = server()
        mac.enqueueWebSocket { socket, _ ->
            socket.send(welcome("e_new", 2))
            socket.send(finished(1))
            socket.send(finished(2))
        }
        val host = FakeHost(listOf(mac.addr), mac.pin)
        val connection = connection(host, epoch = "e_old", ack = 40)
        connection.start()

        val hello = json(mac.nextReceived())
        assertEquals("e_old", hello["epoch"]!!.jsonPrimitive.content)
        assertEquals(40L, hello["ack"]!!.jsonPrimitive.long)
        eventually { host.events.takeIf { it.size == 2 } }
        assertTrue(host.welcomes.single().second)
        assertEquals("e_new" to 0L, host.cursors.first())
        assertEquals("e_new" to 2L, eventually { host.cursors.lastOrNull()?.takeIf { it.second == 2L } })
        connection.stop()
    }

    @Test
    fun reconnectsAfterADropAndResumesFromTheNewAck() {
        val mac = server()
        mac.enqueueWebSocket { socket, _ ->
            socket.send(welcome("e_1", 5))
            socket.send(finished(5))
            Thread.sleep(200)
            socket.close(1001, "going away")
        }
        mac.enqueueWebSocket { socket, _ -> socket.send(welcome("e_1", 5)) }
        val host = FakeHost(listOf(mac.addr), mac.pin)
        val connection = connection(host, epoch = "e_1", ack = 4)
        connection.start()

        assertEquals(4L, json(mac.nextReceived())["ack"]!!.jsonPrimitive.long)
        val second = generateSequence { mac.received.poll(5, TimeUnit.SECONDS) }
            .map { json(it) }
            .first { it["type"]!!.jsonPrimitive.content == "hello" }
        assertEquals(5L, second["ack"]!!.jsonPrimitive.long)
        assertTrue(host.statuses.any { it is LinkStatus.Waiting && it.problem == LinkProblem.DROPPED })
        eventually { host.statuses.lastOrNull() as? LinkStatus.Connected }
        assertEquals(2, mac.connections)
        connection.stop()
    }

    @Test
    fun authFailureBlocksTheMacAndStopsRetrying() {
        val mac = server()
        mac.enqueueWebSocket { socket, _ ->
            socket.send("""{"type":"error","code":"auth_failed","message":"unknown device"}""")
            socket.close(1008, null)
        }
        val host = FakeHost(listOf(mac.addr), mac.pin)
        connection(host, epoch = "e_1", ack = 0).start()

        assertEquals(LinkStatus.Blocked("auth_failed"), eventually { host.statuses.lastOrNull() as? LinkStatus.Blocked })
        assertEquals(listOf("auth_failed"), host.blocked)
        Thread.sleep(300)
        assertEquals(1, mac.connections)
    }

    @Test
    fun pinMismatchIsReportedAndTheNextAddressIsTried() {
        val impostor = server()
        val mac = server()
        mac.enqueueWebSocket { socket, _ -> socket.send(welcome("e_1", 0)) }
        val host = FakeHost(listOf(impostor.addr, mac.addr), mac.pin)
        val connection = connection(host, epoch = null, ack = 0)
        connection.start()

        assertEquals(LinkStatus.Connected(mac.addr), eventually { host.statuses.lastOrNull() as? LinkStatus.Connected })
        assertTrue(impostor.received.isEmpty())
        assertEquals(listOf(LinkStatus.Connecting(impostor.addr), LinkStatus.Connecting(mac.addr)), host.statuses.take(2))
        connection.stop()
    }

    @Test
    fun allAddressesFailingWaitsWithBackoffAndReconnectNowSkipsTheWait() {
        val impostor = server()
        val host = FakeHost(listOf(impostor.addr), CertificatePins.pinOf(TlsWebSocketServer().certificate.certificate))
        val connection = MacConnection(
            macId = "m_1",
            initialEpoch = null,
            initialAck = 0,
            host = host,
            baseClient = client,
            scope = scope,
            backoff = Backoff(baseMillis = 60_000, capMillis = 60_000),
        )
        connection.start()

        val waiting = eventually { host.statuses.lastOrNull() as? LinkStatus.Waiting }
        assertEquals(LinkProblem.PIN_MISMATCH, waiting.problem)
        val attemptsBefore = host.statuses.count { it is LinkStatus.Connecting }
        connection.reconnectNow(dropExisting = false)
        eventually { host.statuses.count { it is LinkStatus.Connecting }.takeIf { it > attemptsBefore } }
        connection.stop()
    }

    @Test
    fun aSilentAddressDoesNotHoldUpTheNextOne() {
        // The last good address is a black hole (an old DHCP lease, a Wi-Fi the Mac left).
        val (silent, accepted) = blackHole()
        val mac = server()
        mac.enqueueWebSocket { socket, _ -> socket.send(welcome("e_1", 0)) }
        val host = FakeHost(listOf(silent, mac.addr), mac.pin)
        val started = System.currentTimeMillis()
        val connection = connection(host, epoch = null, ack = 0)
        connection.start()

        assertEquals(LinkStatus.Connected(mac.addr), eventually { host.statuses.lastOrNull() as? LinkStatus.Connected })
        val took = System.currentTimeMillis() - started
        assertTrue("the next address starts after the stagger, not the 3 s timeout: $took ms", took < 2_000)
        assertEquals(listOf(LinkStatus.Connecting(silent), LinkStatus.Connecting(mac.addr)), host.statuses.take(2))
        assertEquals(1, accepted.get())
        connection.stop()
    }

    @Test
    fun whenTwoAddressesReachTheMacOnlyTheFirstWelcomeCounts() {
        val cert = TlsWebSocketServer().certificate
        val lan = server(cert)
        val tailscale = server(cert)
        lan.enqueueWebSocket { socket, _ -> socket.send(welcome("e_1", 0)) }
        tailscale.enqueueWebSocket { socket, _ -> socket.send(welcome("e_1", 0)) }
        val host = FakeHost(listOf(lan.addr, tailscale.addr), lan.pin)
        val connection = MacConnection(
            macId = "m_1",
            initialEpoch = null,
            initialAck = 0,
            host = host,
            baseClient = client,
            scope = scope,
            // Both start at once, so both may get a welcome.
            timing = MacConnection.Timing(openTimeoutMillis = 3_000, welcomeTimeoutMillis = 3_000, staggerMillis = 0),
        )
        connection.start()

        eventually { host.statuses.lastOrNull() as? LinkStatus.Connected }
        Thread.sleep(500)
        assertEquals("one welcome handled", 1, host.welcomes.size)
        assertEquals(1, host.statuses.count { it is LinkStatus.Connected })
        assertTrue(connection.isConnected)
        connection.stop()
    }

    @Test
    fun theDialerPicksTheSocketFactoryAndThePathShown() {
        val mac = server()
        mac.enqueueWebSocket { socket, _ -> socket.send(welcome("e_1", 0)) }
        val made = AtomicInteger()
        val counting = object : SocketFactory() {
            private val base = getDefault()
            override fun createSocket(): Socket = base.createSocket().also { made.incrementAndGet() }
            override fun createSocket(host: String, port: Int) = base.createSocket(host, port).also { made.incrementAndGet() }
            override fun createSocket(host: String, port: Int, local: InetAddress, localPort: Int) =
                base.createSocket(host, port, local, localPort).also { made.incrementAndGet() }
            override fun createSocket(host: InetAddress, port: Int) = base.createSocket(host, port).also { made.incrementAndGet() }
            override fun createSocket(host: InetAddress, port: Int, local: InetAddress, localPort: Int) =
                base.createSocket(host, port, local, localPort).also { made.incrementAndGet() }
        }
        val host = FakeHost(listOf(mac.addr), mac.pin)
        val connection = connection(host, epoch = null, ack = 0, dialer = { Route(Via.WIFI, counting) })
        connection.start()

        assertEquals(LinkStatus.Connected(mac.addr, Via.WIFI), eventually { host.statuses.lastOrNull() as? LinkStatus.Connected })
        assertTrue("the socket came from the network's factory", made.get() >= 1)
        connection.stop()
    }

    @Test
    fun welcomeAddressesAreSavedForTheNextRace() {
        val mac = server()
        mac.enqueueWebSocket { socket, _ ->
            socket.send(
                """{"type":"welcome","v":1,"mac_id":"m_1","mac_name":"Studio Mac","addrs":["192.168.1.37:47347","100.101.102.103:47347"],"epoch":"e_1","last_seq":0,"sessions":[]}""",
            )
        }
        val host = FakeHost(listOf(mac.addr), mac.pin)
        val connection = connection(host, epoch = null, ack = 0)
        connection.start()

        assertEquals(listOf("192.168.1.37:47347", "100.101.102.103:47347"), eventually { host.advertised.firstOrNull() })
        connection.stop()
    }

    @Test
    fun unpairWaitsForTheMacAndStopsReconnecting() {
        val mac = server()
        mac.enqueueWebSocket { socket, text ->
            when (json(text)["type"]?.jsonPrimitive?.content) {
                "hello" -> socket.send(welcome("e_1", 0))
                "unpair" -> {
                    socket.send("""{"type":"unpaired"}""")
                    socket.close(1000, null)
                }
            }
        }
        val host = FakeHost(listOf(mac.addr), mac.pin)
        val connection = connection(host, epoch = null, ack = 0)
        connection.start()
        eventually { host.statuses.lastOrNull() as? LinkStatus.Connected }

        val confirmed = java.util.concurrent.CompletableFuture<Boolean>()
        scope.launch { confirmed.complete(connection.unpair()) }
        assertTrue(confirmed.get(5, TimeUnit.SECONDS))
        Thread.sleep(400)
        assertEquals("no reconnect after unpaired", 1, mac.connections)
    }

    @Test
    fun unpairWithoutALinkReturnsFalseAtOnce() {
        val host = FakeHost(listOf(refused()), CertificatePins.pinOf(TlsWebSocketServer().certificate.certificate))
        val connection = connection(host, epoch = null, ack = 0)
        val confirmed = java.util.concurrent.CompletableFuture<Boolean>()
        scope.launch { confirmed.complete(connection.unpair()) }
        assertFalse(confirmed.get(2, TimeUnit.SECONDS))
    }

    @Test
    fun revokedOnALiveLinkMarksTheMacRemovedAndStopsReconnecting() {
        val mac = server()
        mac.enqueueWebSocket { socket, _ ->
            socket.send(welcome("e_1", 0))
            Thread.sleep(200)
            socket.send("""{"type":"error","code":"revoked","message":"this phone was removed on the Mac"}""")
            socket.close(1000, null)
        }
        val host = FakeHost(listOf(mac.addr), mac.pin)
        connection(host, epoch = null, ack = 0).start()

        assertEquals(LinkStatus.Blocked("revoked"), eventually { host.statuses.lastOrNull() as? LinkStatus.Blocked })
        assertEquals(listOf("revoked"), host.blocked)
        Thread.sleep(400)
        assertEquals(1, mac.connections)
        assertFalse(host.statuses.drop(host.statuses.indexOfFirst { it is LinkStatus.Blocked }).any { it is LinkStatus.Waiting })
    }

    @Test
    fun whenEveryAddressFailsTheMostSpecificProblemIsShown() {
        val impostor = server()
        val host = FakeHost(listOf(refused(), impostor.addr), CertificatePins.pinOf(TlsWebSocketServer().certificate.certificate))
        val connection = MacConnection(
            macId = "m_1",
            initialEpoch = null,
            initialAck = 0,
            host = host,
            baseClient = client,
            scope = scope,
            backoff = Backoff(baseMillis = 60_000, capMillis = 60_000),
        )
        connection.start()

        assertEquals(LinkProblem.PIN_MISMATCH, eventually { host.statuses.lastOrNull() as? LinkStatus.Waiting }.problem)
        connection.stop()
    }
}
