package io.github.androidimdad.agypocket.hub

import io.github.androidimdad.agypocket.data.KeystoreSecretBox
import io.github.androidimdad.agypocket.data.MacRecord
import io.github.androidimdad.agypocket.data.MacStore
import io.github.androidimdad.agypocket.data.SealedSecret
import io.github.androidimdad.agypocket.data.SecretBox
import io.github.androidimdad.agypocket.net.LinkStatus
import io.github.androidimdad.agypocket.net.MacConnection
import io.github.androidimdad.agypocket.net.TlsWebSocketServer
import io.github.androidimdad.agypocket.net.eventually
import io.github.androidimdad.agypocket.protocol.Card
import io.github.androidimdad.agypocket.protocol.Input
import io.github.androidimdad.agypocket.protocol.Session
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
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

/** The real MacHub against two fake daemons: one phone, two Macs. */
class TwoMacsHubTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val client = OkHttpClient.Builder().connectTimeout(2, TimeUnit.SECONDS).build()
    private val servers = mutableListOf<TlsWebSocketServer>()

    @After
    fun tearDown() {
        servers.forEach { it.close() }
        client.dispatcher.executorService.shutdown()
    }

    /** Stores the secret in the clear, bound to its record (no Android Keystore on the JVM). */
    private object PlainBox : SecretBox {
        override fun seal(plaintext: String, aad: String) = SealedSecret(plaintext, aad)

        override fun open(sealed: SealedSecret, aad: String): String? = sealed.ciphertext.takeIf { sealed.iv == aad }
    }

    private class RecordingNotifier : Notifier {
        val calls = CopyOnWriteArrayList<String>()

        override fun newSession(macId: String, macName: String, session: Session) {
            calls += "new $macId $macName ${session.id}"
        }

        override fun needsInput(macId: String, macName: String, session: Session, card: Card) {
            calls += "input $macId $macName ${session.id} ${card.id}"
        }

        override fun cancelNeedsInput(macId: String, sessionId: String) {
            calls += "cancel $macId $sessionId"
        }

        override fun sessionEnded(macId: String, sessionId: String) {
            calls += "ended $macId $sessionId"
        }

        override fun finished(macId: String, macName: String, session: Session) {
            calls += "finished $macId ${session.id}"
        }

        override fun retainNeedsInput(macId: String, openCardSessions: Set<String>) = Unit

        override fun cancelAll(macId: String) {
            calls += "cancelAll $macId"
        }
    }

    private fun type(text: String) = Json.parseToJsonElement(text).jsonObject["type"]?.jsonPrimitive?.content

    private fun welcome(macId: String, name: String, sessions: String = "") =
        """{"type":"welcome","v":1,"mac_id":"$macId","mac_name":"$name","epoch":"e_$macId","last_seq":0,"sessions":[$sessions]}"""

    private fun session(id: String) =
        """{"id":"$id","cwd":"/Users/me/src/$id","project":"$id","started_at":1,"state":"idle","card":null}"""

    private fun card(seq: Int, sessionId: String, cardId: String) =
        """{"type":"card","seq":$seq,"session_id":"$sessionId","card":{"id":"$cardId","kind":"command","title":"Command","question":"Run this command?","summary":"echo hi","detail":[],"options":[{"index":1,"label":"Yes, run command","highlighted":true,"write_in":false},{"index":2,"label":"No, cancel","highlighted":false,"write_in":false}],"write_in":false,"answer_open":false,"answer_text":null}}"""

    private fun record(macId: String, name: String, server: TlsWebSocketServer, pairedAt: Long) = MacRecord(
        macId = macId,
        macName = name,
        addrs = listOf(server.addr.toString()),
        pin = server.pin,
        deviceId = "d_$macId",
        deviceSecret = PlainBox.seal("secret-$macId", KeystoreSecretBox.aadFor(macId, "d_$macId")),
        pairedAt = pairedAt,
    )

    @Test
    fun twoMacsKeepTheirOwnSessionsAlertsAndConnections() = runBlocking {
        val studio = TlsWebSocketServer().start().also { servers += it }
        val laptop = TlsWebSocketServer().start().also { servers += it }
        val studioSocket = AtomicReference<WebSocket>()
        val laptopSocket = AtomicReference<WebSocket>()
        studio.enqueueWebSocket { socket, text ->
            if (type(text) == "hello") {
                studioSocket.set(socket)
                socket.send(welcome("m_studio", "Studio Mac", session("shop")))
                socket.send(card(1, "shop", "c1"))
            }
        }
        // After the drop: the reconnect.
        studio.enqueueWebSocket { socket, text ->
            when (type(text)) {
                "hello" -> socket.send(welcome("m_studio", "Studio Mac", session("shop")))
                "unpair" -> {
                    socket.send("""{"type":"unpaired"}""")
                    socket.close(1000, null)
                }
            }
        }
        laptop.enqueueWebSocket { socket, text ->
            if (type(text) == "hello") {
                laptopSocket.set(socket)
                socket.send(welcome("m_laptop", "Laptop"))
                socket.send("""{"type":"session_started","seq":1,"session":${session("blog")}}""")
                socket.send(card(2, "blog", "c1"))
            }
        }

        val store = MacStore { tmp.root.resolve("macs.json") }
        store.upsert(record("m_studio", "Studio Mac", studio, pairedAt = 1))
        store.upsert(record("m_laptop", "Laptop", laptop, pairedAt = 2))
        val notifier = RecordingNotifier()
        val hub = MacHub(
            store,
            PlainBox,
            client,
            notifier,
            timing = MacConnection.Timing(openTimeoutMillis = 3_000, welcomeTimeoutMillis = 3_000, replayIdleMillis = 300),
        )
        hub.start()

        // Both connected, listed in pairing order, each with its own sessions.
        val macs = withTimeout(10_000) {
            hub.macs.first { list -> list.size == 2 && list.all { it.status is LinkStatus.Connected } }
        }
        assertEquals(listOf("Studio Mac", "Laptop"), macs.map { it.name })
        assertEquals(listOf("shop"), withTimeout(5_000) { hub.sessions("m_studio").first { it.isNotEmpty() } }.map { it.id })
        assertEquals(listOf("blog"), withTimeout(5_000) { hub.sessions("m_laptop").first { it.isNotEmpty() } }.map { it.id })

        // Alerts name their Mac, which keeps one notification group per Mac. Same card id, different Macs.
        eventually { notifier.calls.takeIf { it.size >= 3 } }
        assertTrue(notifier.calls.toString(), "input m_studio Studio Mac shop c1" in notifier.calls)
        assertTrue(notifier.calls.toString(), "new m_laptop Laptop blog" in notifier.calls)
        assertTrue(notifier.calls.toString(), "input m_laptop Laptop blog c1" in notifier.calls)

        // Input goes to the Mac that runs the session, with its card id.
        assertTrue(hub.sendInput("m_laptop", "blog", Input.Option(2, cardId = "c1")))
        val sent = generateSequence { laptop.received.poll(2, TimeUnit.SECONDS) }.first { type(it) == "input" }
        assertEquals(
            Json.parseToJsonElement("""{"type":"input","session_id":"blog","input":{"kind":"option","index":2,"card_id":"c1"}}"""),
            Json.parseToJsonElement(sent),
        )
        assertTrue(studio.received.none { type(it) == "input" })

        // The studio link drops: it reconnects, and the laptop link is untouched.
        studioSocket.get().close(1001, "going away")
        eventually(10_000) { studio.connections.takeIf { it == 2 } }
        withTimeout(10_000) { hub.status("m_studio").first { it is LinkStatus.Connected } }
        assertEquals(1, laptop.connections)
        assertTrue(hub.status("m_laptop").first() is LinkStatus.Connected)

        // The laptop revokes this phone: only that Mac is removed, with its sessions and alerts.
        laptopSocket.get().send("""{"type":"error","code":"revoked","message":"this phone was removed on the Mac"}""")
        assertEquals(LinkStatus.Blocked("revoked"), withTimeout(5_000) { hub.status("m_laptop").first { it is LinkStatus.Blocked } })
        assertEquals(emptyList<Session>(), hub.sessions("m_laptop").first())
        assertTrue("cancelAll m_laptop" in notifier.calls)
        assertEquals("revoked", store.get("m_laptop")?.blockedCode)
        assertTrue(hub.status("m_studio").first() is LinkStatus.Connected)
        assertEquals(listOf("shop"), hub.sessions("m_studio").first().map { it.id })

        // Forgetting the studio tells it first; forgetting the removed laptop needs no Mac.
        assertEquals(ForgetResult.REMOVED_ON_MAC, hub.forget("m_studio"))
        assertTrue(studio.received.any { type(it) == "unpair" })
        assertEquals(ForgetResult.ALREADY_REMOVED, hub.forget("m_laptop"))
        assertEquals(emptyList<MacRecord>(), store.snapshot())
        hub.stop()
    }
}
