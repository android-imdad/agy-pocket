package io.github.androidimdad.agypocket.net

import io.github.androidimdad.agypocket.protocol.HostPort
import kotlinx.coroutines.channels.Channel
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import java.io.InterruptedIOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.PortUnreachableException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit
import javax.net.SocketFactory
import javax.net.ssl.SSLException
import javax.net.ssl.SSLPeerUnverifiedException

/** Why a connection attempt or a live link failed. Mapped to user-facing text by the UI. */
enum class LinkProblem {
    /** Nothing answered at the address (refused, no route, host down). */
    UNREACHABLE,

    /** The address did not answer in time. */
    TIMEOUT,

    /** A TLS server answered, but its certificate is not the paired Mac's. */
    PIN_MISMATCH,

    /** TLS failed for another reason (for example no TLS 1.3). */
    TLS,

    /** The server spoke, but not the agy-pocket protocol (bad upgrade, bad frames, no welcome). */
    PROTOCOL,

    /** The connection dropped after it was established. */
    DROPPED,
}

/** Events from one WebSocket, delivered in order through a channel. */
sealed interface WsSignal {
    data object Open : WsSignal

    data class Text(val text: String) : WsSignal

    data class Closed(val code: Int, val reason: String) : WsSignal

    data class Failure(val error: Throwable) : WsSignal
}

/** One pinned WebSocket to `wss://<addr>/v1`; its listener feeds [signals]. */
class LinkSocket private constructor(
    val webSocket: WebSocket,
    val signals: Channel<WsSignal>,
    val tls: PinnedTls,
) {
    companion object {
        const val PATH = "/v1"

        /**
         * Opens a pinned WebSocket to [addr]. [socketFactory] binds the socket to an Android
         * network (null: the default network); [connectTimeoutMillis] overrides the base
         * client's TCP connect timeout.
         */
        fun open(
            baseClient: OkHttpClient,
            addr: HostPort,
            pin: String,
            socketFactory: SocketFactory? = null,
            connectTimeoutMillis: Long? = null,
        ): LinkSocket {
            val tls = PinnedTls(pin)
            val builder = tls.applyTo(baseClient.newBuilder())
            socketFactory?.let { builder.socketFactory(it) }
            connectTimeoutMillis?.let { builder.connectTimeout(it, TimeUnit.MILLISECONDS) }
            val client = builder.build()
            val signals = Channel<WsSignal>(Channel.UNLIMITED)
            val request = Request.Builder().url("wss://${addr.host}:${addr.port}$PATH").build()
            val socket = client.newWebSocket(
                request,
                object : WebSocketListener() {
                    override fun onOpen(webSocket: WebSocket, response: Response) {
                        signals.trySend(WsSignal.Open)
                    }

                    override fun onMessage(webSocket: WebSocket, text: String) {
                        signals.trySend(WsSignal.Text(text))
                    }

                    override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                        // The protocol uses text frames only; binary frames are ignored.
                    }

                    override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                        webSocket.close(1000, null)
                        signals.trySend(WsSignal.Closed(code, reason))
                    }

                    override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                        signals.trySend(WsSignal.Closed(code, reason))
                    }

                    override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                        signals.trySend(WsSignal.Failure(t))
                    }
                },
            )
            return LinkSocket(socket, signals, tls)
        }

        /** Classifies a failure from a socket that never reached the open state. */
        fun classify(error: Throwable): LinkProblem {
            val chain = generateSequence(error) { it.cause }.take(10).toList()
            return when {
                chain.any { it is PinMismatchException || it is SSLPeerUnverifiedException } -> LinkProblem.PIN_MISMATCH
                chain.any { it is SSLException } -> LinkProblem.TLS
                chain.any { it is SocketTimeoutException } -> LinkProblem.TIMEOUT
                chain.any {
                    it is ConnectException || it is NoRouteToHostException ||
                        it is PortUnreachableException || it is UnknownHostException
                } -> LinkProblem.UNREACHABLE
                chain.any { it is java.net.ProtocolException } -> LinkProblem.PROTOCOL
                chain.any { it is InterruptedIOException } -> LinkProblem.TIMEOUT
                else -> LinkProblem.UNREACHABLE
            }
        }
    }

    fun send(text: String): Boolean = webSocket.send(text)

    /** Starts a graceful close (OkHttp force-closes after its own timeout). */
    fun close() {
        webSocket.close(1000, null)
        signals.close()
    }

    /** Drops the connection at once, without a close handshake. */
    fun cancel() {
        webSocket.cancel()
        signals.close()
    }
}
