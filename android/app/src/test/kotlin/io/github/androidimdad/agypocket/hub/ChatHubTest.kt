package io.github.androidimdad.agypocket.hub

import io.github.androidimdad.agypocket.chat.Chat
import io.github.androidimdad.agypocket.chat.ChatSupport
import io.github.androidimdad.agypocket.data.KeystoreSecretBox
import io.github.androidimdad.agypocket.data.MacRecord
import io.github.androidimdad.agypocket.data.MacStore
import io.github.androidimdad.agypocket.data.SealedSecret
import io.github.androidimdad.agypocket.data.SecretBox
import io.github.androidimdad.agypocket.net.LinkStatus
import io.github.androidimdad.agypocket.net.MacConnection
import io.github.androidimdad.agypocket.net.TlsWebSocketServer
import io.github.androidimdad.agypocket.protocol.Card
import io.github.androidimdad.agypocket.protocol.ChatMessage
import io.github.androidimdad.agypocket.protocol.Session
import io.github.androidimdad.agypocket.protocol.SlashCommand
import io.github.androidimdad.agypocket.net.eventually
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.WebSocket
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * The real MacHub's chat view against a fake daemon: subscribe, snapshots, and when a chat
 * goes; and the panels and slash commands that come with it.
 */
class ChatHubTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val client = OkHttpClient.Builder().connectTimeout(2, TimeUnit.SECONDS).build()
    private val servers = mutableListOf<TlsWebSocketServer>()

    /** The fake daemon runs "shop" again (its wrapper registered after the restart). */
    @Volatile
    private var registered = false

    @After
    fun tearDown() {
        servers.forEach { it.close() }
        client.dispatcher.executorService.shutdown()
    }

    private object PlainBox : SecretBox {
        override fun seal(plaintext: String, aad: String) = SealedSecret(plaintext, aad)

        override fun open(sealed: SealedSecret, aad: String): String? = sealed.ciphertext.takeIf { sealed.iv == aad }
    }

    private object QuietNotifier : Notifier {
        override fun newSession(macId: String, macName: String, session: Session) = Unit
        override fun needsInput(macId: String, macName: String, session: Session, card: Card) = Unit
        override fun cancelNeedsInput(macId: String, sessionId: String) = Unit
        override fun sessionEnded(macId: String, sessionId: String) = Unit
        override fun finished(macId: String, macName: String, session: Session) = Unit
        override fun retainNeedsInput(macId: String, openCardSessions: Set<String>) = Unit
        override fun cancelAll(macId: String) = Unit
    }

    private fun obj(text: String): JsonObject = Json.parseToJsonElement(text).jsonObject

    private fun session(id: String) =
        """{"id":"$id","cwd":"/Volumes/work/$id","project":"$id","started_at":1,"state":"idle","card":null}"""

    private fun welcome(
        features: String?,
        epoch: String = "e",
        sessions: List<String> = listOf("shop", "blog"),
        commands: String? = null,
    ) =
        """{"type":"welcome","v":1,"mac_id":"m","mac_name":"Studio Mac","epoch":"$epoch","last_seq":0,""" +
            (features?.let { """"features":$it,""" } ?: "") +
            (commands?.let { """"commands":$it,""" } ?: "") +
            """"sessions":[${sessions.joinToString(",") { session(it) }}]}"""

    private fun snapshot(sessionId: String, reply: String = "Hel") =
        """{"type":"chat_snapshot","session_id":"$sessionId","part":0,"more":false,"trimmed":false,"messages":[{"id":1,"kind":"user","text":"hi"},{"id":2,"kind":"agent","text":"$reply"}]}"""

    private fun screen(sessionId: String, text: String) =
        """{"type":"screen","session_id":"$sessionId","cols":20,"rows":1,"lines":[[{"t":"$text"}]]}"""

    private fun hub(server: TlsWebSocketServer): MacHub = runBlocking {
        val store = MacStore { tmp.root.resolve("macs.json") }
        store.upsert(
            MacRecord(
                macId = "m",
                macName = "Studio Mac",
                addrs = listOf(server.addr.toString()),
                pin = server.pin,
                deviceId = "d_m",
                deviceSecret = PlainBox.seal("secret", KeystoreSecretBox.aadFor("m", "d_m")),
                pairedAt = 1,
            ),
        )
        MacHub(
            store,
            PlainBox,
            client,
            QuietNotifier,
            timing = MacConnection.Timing(openTimeoutMillis = 3_000, welcomeTimeoutMillis = 3_000, replayIdleMillis = 300),
            chatReleaseGraceMillis = 200,
        )
    }

    @Test
    fun subscribesWithTheChatViewAndDropsAChatOnceItsSessionEndedUnlessAScreenHoldsIt() = runBlocking {
        val mac = TlsWebSocketServer().start().also { servers += it }
        val socket = AtomicReference<WebSocket>()
        mac.enqueueWebSocket { ws, text ->
            val msg = obj(text)
            when (msg["type"]?.jsonPrimitive?.content) {
                "hello" -> {
                    socket.set(ws)
                    ws.send(welcome("""["chat"]"""))
                }
                "subscribe" -> if (msg["chat"]?.jsonPrimitive?.content == "true") {
                    ws.send(snapshot(msg["session_id"]!!.jsonPrimitive.content))
                }
            }
        }
        val hub = hub(mac)
        assertEquals(ChatSupport.UNKNOWN, hub.chatSupportNow("m"))
        hub.start()
        withTimeout(10_000) { hub.status("m").first { it is LinkStatus.Connected } }
        assertEquals(ChatSupport.YES, withTimeout(5_000) { hub.chatSupport("m").first { it != ChatSupport.UNKNOWN } })

        // A screen shows "shop"; "blog" is subscribed without a screen holding its chat.
        hub.holdChat("m", "shop")
        hub.subscribe("m", "shop")
        hub.subscribe("m", "blog")
        // Each once: the fake daemon answers every subscribe with the same snapshot, so a
        // second one arriving late would undo the updates below.
        val subscribes = generateSequence { mac.received.poll(5, TimeUnit.SECONDS) }
            .map { obj(it) }
            .filter { it["type"]?.jsonPrimitive?.content == "subscribe" }
            .take(2)
            .toList()
        assertEquals(
            listOf("shop", "blog").map { obj("""{"type":"subscribe","session_id":"$it","chat":true}""") }.toSet(),
            subscribes.toSet(),
        )

        val expected = Chat(listOf(ChatMessage.User(1, "hi"), ChatMessage.Agent(2, "Hel")), trimmed = false, loaded = true)
        assertEquals(expected, withTimeout(5_000) { hub.chat("m", "shop").first { it.loaded } })
        assertEquals(expected, withTimeout(5_000) { hub.chat("m", "blog").first { it.loaded } })

        // Streaming and new messages.
        socket.get().send("""{"type":"chat_update","session_id":"shop","message":{"id":2,"kind":"agent","text":"Hello"}}""")
        socket.get().send("""{"type":"chat_append","session_id":"shop","messages":[{"id":3,"kind":"tool","name":"Bash","args":"ls","status":"running","output":[]}]}""")
        val grown = withTimeout(5_000) { hub.chat("m", "shop").first { it.messages.size == 3 } }
        assertEquals(ChatMessage.Agent(2, "Hello"), grown.messages[1])

        // "blog" ends with nobody holding its chat: it goes at once.
        socket.get().send("""{"type":"session_ended","seq":1,"session_id":"blog","exit_code":0}""")
        assertEquals(Chat(), withTimeout(5_000) { hub.chat("m", "blog").first { !it.loaded } })

        // "shop" ends while its screen is open: the chat stays, read-only.
        socket.get().send("""{"type":"session_ended","seq":2,"session_id":"shop","exit_code":0}""")
        withTimeout(5_000) { hub.ended("m", "shop").first { it } }
        delay(400)
        assertEquals(grown, hub.chat("m", "shop").value)

        // The screen goes, and comes back within the grace period (a rotation): still there.
        hub.releaseChat("m", "shop")
        delay(50)
        hub.holdChat("m", "shop")
        delay(400)
        assertEquals(grown, hub.chat("m", "shop").value)

        // The screen goes for good: the chat goes after the grace period.
        hub.releaseChat("m", "shop")
        assertEquals(Chat(), withTimeout(5_000) { hub.chat("m", "shop").first { !it.loaded } })
        // No session was subscribed a second time.
        val later = mac.received.map { obj(it) }.filter { it["type"]?.jsonPrimitive?.content == "subscribe" }
        assertEquals(emptyList<JsonObject>(), later)
        hub.stop()
    }

    @Test
    fun aSessionThatRegistersAfterTheWelcomeIsSubscribedWhenItComesBack() = runBlocking {
        val mac = TlsWebSocketServer().start().also { servers += it }
        val before = AtomicReference<WebSocket>()
        val after = AtomicReference<WebSocket>()
        val sentAfter = CopyOnWriteArrayList<JsonObject>()
        mac.enqueueWebSocket { ws, text ->
            when (obj(text)["type"]?.jsonPrimitive?.content) {
                "hello" -> {
                    before.set(ws)
                    ws.send(welcome("""["chat"]""", epoch = "e1"))
                }
                "subscribe" -> {
                    ws.send(screen("shop", "before"))
                    ws.send(snapshot("shop"))
                }
            }
        }
        // The daemon restarted: the phone is back before the wrapper registered "shop" again.
        mac.enqueueWebSocket { ws, text ->
            val msg = obj(text)
            sentAfter += msg
            when (msg["type"]?.jsonPrimitive?.content) {
                "hello" -> {
                    after.set(ws)
                    ws.send(welcome("""["chat"]""", epoch = "e2", sessions = listOf("blog")))
                }
                // A daemon refuses a session it does not run.
                "subscribe" -> if (msg["session_id"]?.jsonPrimitive?.content == "shop" && registered) {
                    ws.send(screen("shop", "after"))
                    ws.send(snapshot("shop", reply = "Hello again"))
                } else {
                    ws.send("""{"type":"error","code":"unknown_session","message":"no such session"}""")
                }
            }
        }
        val hub = hub(mac)
        hub.start()
        withTimeout(10_000) { hub.status("m").first { it is LinkStatus.Connected } }
        hub.holdChat("m", "shop")
        hub.subscribe("m", "shop")
        withTimeout(5_000) { hub.chat("m", "shop").first { it.loaded } }
        assertEquals("before", withTimeout(5_000) { hub.screen("m", "shop").first { it != null } }!!.lines[0][0].t)
        val notices = CopyOnWriteArrayList<HubNotice>()
        val collector = launch(Dispatchers.Default) { hub.notices.collect { notices += it } }

        before.get().close(1001, "daemon restart")
        eventually(15_000) { after.get() }
        withTimeout(10_000) { hub.status("m").first { it is LinkStatus.Connected } }
        delay(500)
        // The welcome left "shop" out: no subscribe, so no unknown_session.
        assertTrue(sentAfter.toString(), sentAfter.none { it["type"]?.jsonPrimitive?.content == "subscribe" })
        // The screen still shows the chat it held.
        assertTrue(hub.chat("m", "shop").value.loaded)

        // The wrapper registers again.
        registered = true
        after.get().send("""{"type":"session_started","seq":1,"resumed":true,"session":${session("shop")}}""")
        val subscribe = eventually { sentAfter.firstOrNull { it["type"]?.jsonPrimitive?.content == "subscribe" } }
        assertEquals(obj("""{"type":"subscribe","session_id":"shop","chat":true}"""), subscribe)
        assertEquals("after", withTimeout(5_000) { hub.screen("m", "shop").first { it?.lines?.get(0)?.get(0)?.t == "after" } }!!.lines[0][0].t)
        val chat = withTimeout(5_000) { hub.chat("m", "shop").first { it.messages.size == 2 && it.messages[1] == ChatMessage.Agent(2, "Hello again") } }
        assertTrue(chat.loaded)
        assertTrue(notices.toString(), notices.none { it is HubNotice.ServerError })
        collector.cancel()
        hub.stop()
    }

    @Test
    fun aMacWithoutTheChatFeatureIsAnOldMac() = runBlocking {
        val mac = TlsWebSocketServer().start().also { servers += it }
        mac.enqueueWebSocket { ws, text ->
            if (obj(text)["type"]?.jsonPrimitive?.content == "hello") ws.send(welcome(features = null))
        }
        val hub = hub(mac)
        hub.start()
        assertEquals(ChatSupport.NO, withTimeout(10_000) { hub.chatSupport("m").first { it != ChatSupport.UNKNOWN } })
        assertEquals(ChatSupport.NO, hub.chatSupportNow("m"))
        // Forgetting the Mac forgets what it supports.
        hub.forget("m")
        assertEquals(ChatSupport.UNKNOWN, withTimeout(5_000) { hub.chatSupport("m").first { it == ChatSupport.UNKNOWN } })
        assertTrue(hub.chat("m", "shop").value == Chat())
        hub.stop()
    }

    private fun panel(sessionId: String, first: Int = 1) =
        """{"type":"panel","session_id":"$sessionId","panel":{"title":"Models & Quota","rows":["  Account: someone@example.com"],"hint":"↑/↓ Scroll · esc Close","scroll":{"first":$first,"last":12,"total":20}}}"""

    @Test
    fun panelsAndSlashCommandsComeFromTheMac() = runBlocking {
        val mac = TlsWebSocketServer().start().also { servers += it }
        val socket = AtomicReference<WebSocket>()
        mac.enqueueWebSocket { ws, text ->
            val msg = obj(text)
            when (msg["type"]?.jsonPrimitive?.content) {
                "hello" -> {
                    socket.set(ws)
                    ws.send(
                        welcome(
                            """["chat","panel","commands"]""",
                            commands = """[{"name":"usage","aliases":["quota"],"description":"View model quota usage"}]""",
                        ),
                    )
                }
                // A subscribe gets the open panel (or null) after the screen.
                "subscribe" -> ws.send(panel(msg["session_id"]!!.jsonPrimitive.content))
            }
        }
        val hub = hub(mac)
        hub.start()
        withTimeout(10_000) { hub.status("m").first { it is LinkStatus.Connected } }
        assertEquals(
            listOf(SlashCommand("usage", listOf("quota"), "View model quota usage")),
            withTimeout(5_000) { hub.commands("m").first { it.isNotEmpty() } },
        )

        hub.subscribe("m", "shop")
        val open = withTimeout(5_000) { hub.panel("m", "shop").first { it != null } }!!
        assertEquals("Models & Quota", open.title)
        assertEquals(1, open.scroll!!.first)
        // Scrolled, then closed.
        socket.get().send(panel("shop", first = 9))
        withTimeout(5_000) { hub.panel("m", "shop").first { it?.scroll?.first == 9 } }
        socket.get().send("""{"type":"panel","session_id":"shop","panel":null}""")
        withTimeout(5_000) { hub.panel("m", "shop").first { it == null } }
        // Open again; the session ends: the panel goes with it.
        socket.get().send(panel("shop"))
        withTimeout(5_000) { hub.panel("m", "shop").first { it != null } }
        socket.get().send("""{"type":"session_ended","seq":1,"session_id":"shop","exit_code":0}""")
        withTimeout(5_000) { hub.panel("m", "shop").first { it == null } }
        // Another session never had one.
        assertEquals(null, hub.panel("m", "blog").value)

        // Forgetting the Mac forgets its commands.
        hub.forget("m")
        assertEquals(emptyList<SlashCommand>(), withTimeout(5_000) { hub.commands("m").first { it.isEmpty() } })
        hub.stop()
    }

    @Test
    fun aMacWithoutPanelsOrCommandsGivesNone() = runBlocking {
        val mac = TlsWebSocketServer().start().also { servers += it }
        mac.enqueueWebSocket { ws, text ->
            if (obj(text)["type"]?.jsonPrimitive?.content == "hello") ws.send(welcome("""["chat"]"""))
        }
        val hub = hub(mac)
        hub.start()
        withTimeout(10_000) { hub.status("m").first { it is LinkStatus.Connected } }
        hub.subscribe("m", "shop")
        delay(300)
        assertEquals(emptyList<SlashCommand>(), hub.commands("m").first())
        assertEquals(null, hub.panel("m", "shop").value)
        hub.stop()
    }
}
