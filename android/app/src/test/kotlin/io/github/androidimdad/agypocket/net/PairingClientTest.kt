package io.github.androidimdad.agypocket.net

import io.github.androidimdad.agypocket.protocol.HostPort
import io.github.androidimdad.agypocket.protocol.PairingInfo
import io.github.androidimdad.agypocket.protocol.ProtocolJson
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.ServerSocket
import java.util.concurrent.TimeUnit

class PairingClientTest {
    private val token = "Zm9vYmFyYmF6cXV4cXV1eHF1dXhxdXV4cXV1eHF1dXg"
    private val client = OkHttpClient.Builder().connectTimeout(2, TimeUnit.SECONDS).build()
    private val pairing = PairingClient(client, replyTimeoutMillis = 5_000, welcomeTimeoutMillis = 1_000)
    private val servers = mutableListOf<TlsWebSocketServer>()

    @After
    fun tearDown() {
        servers.forEach { it.close() }
        client.dispatcher.executorService.shutdown()
    }

    private fun server() = TlsWebSocketServer().start().also { servers += it }

    private val pairedJson =
        """{"type":"paired","device_id":"d_1","device_secret":"c2VjcmV0","mac_id":"m_1","mac_name":"Studio Mac"}"""
    private val welcomeJson =
        """{"type":"welcome","v":1,"mac_id":"m_1","mac_name":"Studio Mac","epoch":"e_1","last_seq":7,"sessions":[]}"""

    @Test
    fun pairsAndSendsTheSpecPairMessage() = runBlocking {
        val mac = server()
        mac.enqueueWebSocket { socket, _ ->
            socket.send(pairedJson)
            socket.send(welcomeJson)
        }
        val info = PairingInfo("Studio Mac", listOf(mac.addr), mac.pin, token)

        val outcome = pairing.pair(info, "Pixel 8")

        assertTrue("got $outcome", outcome is PairingClient.Outcome.Success)
        outcome as PairingClient.Outcome.Success
        assertEquals("d_1", outcome.paired.deviceId)
        assertEquals("c2VjcmV0", outcome.paired.deviceSecret)
        assertEquals("e_1", outcome.welcome?.epoch)
        assertEquals(mac.addr, outcome.addr)
        assertEquals(
            Json.parseToJsonElement("""{"type":"pair","v":1,"token":"$token","device_name":"Pixel 8"}"""),
            Json.parseToJsonElement(mac.nextReceived()),
        )
    }

    @Test
    fun skipsAnAddressWithAnotherCertificate() = runBlocking {
        val impostor = server()
        impostor.enqueueWebSocket { socket, _ -> socket.send(pairedJson) }
        val mac = server()
        mac.enqueueWebSocket { socket, _ ->
            socket.send(pairedJson)
            socket.send(welcomeJson)
        }
        val tried = mutableListOf<HostPort>()
        val info = PairingInfo("Studio Mac", listOf(impostor.addr, mac.addr), mac.pin, token)

        val outcome = pairing.pair(info, "Pixel 8") { tried += it }

        assertEquals(listOf(impostor.addr, mac.addr), tried)
        assertTrue("got $outcome", outcome is PairingClient.Outcome.Success)
        assertEquals(mac.addr, (outcome as PairingClient.Outcome.Success).addr)
        assertTrue("the impostor must never see the token", impostor.received.isEmpty())
    }

    @Test
    fun stopsAtAnErrorReplyBecauseTheTokenIsSingleUse() = runBlocking {
        val first = server()
        first.enqueueWebSocket { socket, _ ->
            socket.send("""{"type":"error","code":"token_used","message":"this pairing code was already used"}""")
            socket.close(1000, null)
        }
        val second = server()
        val info = PairingInfo("Studio Mac", listOf(first.addr, second.addr), first.pin, token)

        val outcome = pairing.pair(info, "Pixel 8")

        assertEquals(
            PairingClient.Outcome.Rejected("token_used", "this pairing code was already used", first.addr),
            outcome,
        )
        assertEquals(0, second.connections)
    }

    @Test
    fun reportsEveryUnreachableAddress() = runBlocking {
        val closedPort = ServerSocket(0).use { it.localPort }
        val mac = server()
        val info = PairingInfo("Studio Mac", listOf(HostPort("127.0.0.1", closedPort)), mac.pin, token)

        val outcome = pairing.pair(info, "Pixel 8")

        assertEquals(
            PairingClient.Outcome.Unreachable(
                listOf(PairingClient.AddressFailure(HostPort("127.0.0.1", closedPort), LinkProblem.UNREACHABLE)),
            ),
            outcome,
        )
    }

    @Test
    fun succeedsWithoutWelcomeWhenTheMacClosesAfterPaired() = runBlocking {
        val mac = server()
        mac.enqueueWebSocket { socket, _ ->
            socket.send(pairedJson)
            socket.close(1000, null)
        }
        val outcome = pairing.pair(PairingInfo("Studio Mac", listOf(mac.addr), mac.pin, token), "Pixel 8")
        assertTrue("got $outcome", outcome is PairingClient.Outcome.Success)
        assertEquals(null, (outcome as PairingClient.Outcome.Success).welcome)
        // The request is still well formed.
        assertTrue(ProtocolJson.decodeClient(mac.nextReceived()).toString().contains("Pixel 8"))
    }
}
