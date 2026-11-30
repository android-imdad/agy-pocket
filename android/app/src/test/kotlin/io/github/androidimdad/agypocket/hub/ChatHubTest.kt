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
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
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
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/** The real MacHub's chat view against a fake daemon: subscribe, snapshots, and when a chat goes. */
class ChatHubTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val client = OkHttpClient.Builder().connectTimeout(2, TimeUnit.SECONDS).build()
    private val servers = mutableListOf<TlsWebSocketServer>()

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

    private fun welcome(features: String?) =
        """{"type":"welcome","v":1,"mac_id":"m","mac_name":"Studio Mac","epoch":"e","last_seq":0,""" +
            (features?.let { """"features":$it,""" } ?: "") +
            """"sessions":[${session("shop")},${session("blog")}]}"""

    private fun snapshot(sessionId: String) =
        """{"type":"chat_snapshot","session_id":"$sessionId","part":0,"more":false,"trimmed":false,"messages":[{"id":1,"kind":"user","text":"hi"},{"id":2,"kind":"agent","text":"Hel"}]}"""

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
        val subscribes = generateSequence { mac.received.poll(2, TimeUnit.SECONDS) }
            .map { obj(it) }
            .filter { it["type"]?.jsonPrimitive?.content == "subscribe" }
            .take(2)
            .toList()
        assertEquals(setOf(obj("""{"type":"subscribe","session_id":"shop","chat":true}"""), obj("""{"type":"subscribe","session_id":"blog","chat":true}""")), subscribes.toSet())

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
}
