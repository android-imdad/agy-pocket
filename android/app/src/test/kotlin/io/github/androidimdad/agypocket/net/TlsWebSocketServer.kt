package io.github.androidimdad.agypocket.net

import io.github.androidimdad.agypocket.protocol.HostPort
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import java.net.InetAddress
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * A stand-in daemon for tests: MockWebServer over TLS (self-signed ECDSA P-256 like the
 * real one) that upgrades each queued connection to a WebSocket handled by [onText].
 */
class TlsWebSocketServer(
    val certificate: HeldCertificate = HeldCertificate.Builder()
        .ecdsa256()
        .commonName("agy-pocket")
        .addSubjectAlternativeName("agy-pocket.invalid")
        .build(),
) : AutoCloseable {
    private val server = MockWebServer()

    /** Every text frame the client sent, across connections. */
    val received = LinkedBlockingQueue<String>()

    val pin: String get() = CertificatePins.pinOf(certificate.certificate)

    lateinit var addr: HostPort
        private set

    val connections: Int get() = server.requestCount

    fun start(): TlsWebSocketServer {
        server.useHttps(HandshakeCertificates.Builder().heldCertificate(certificate).build().sslSocketFactory(), false)
        server.start(InetAddress.getByName("127.0.0.1"), 0)
        addr = HostPort("127.0.0.1", server.port)
        return this
    }

    /** Queues one WebSocket connection. [onText] gets each client frame and may answer on the socket. */
    fun enqueueWebSocket(onOpen: (WebSocket) -> Unit = {}, onText: (WebSocket, String) -> Unit) {
        server.enqueue(
            MockResponse().withWebSocketUpgrade(
                object : WebSocketListener() {
                    override fun onOpen(webSocket: WebSocket, response: Response) = onOpen(webSocket)

                    override fun onMessage(webSocket: WebSocket, text: String) {
                        received.add(text)
                        onText(webSocket, text)
                    }

                    override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                        webSocket.close(1000, null)
                    }
                },
            ),
        )
    }

    fun nextReceived(timeoutMillis: Long = 5_000): String =
        received.poll(timeoutMillis, TimeUnit.MILLISECONDS) ?: error("no frame from the client within $timeoutMillis ms")

    override fun close() {
        server.shutdown()
    }
}

/** Polls [check] until it returns non-null or [timeoutMillis] passes. */
fun <T : Any> eventually(timeoutMillis: Long = 5_000, check: () -> T?): T {
    val deadline = System.currentTimeMillis() + timeoutMillis
    while (true) {
        check()?.let { return it }
        if (System.currentTimeMillis() > deadline) error("condition not met within $timeoutMillis ms")
        Thread.sleep(10)
    }
}
