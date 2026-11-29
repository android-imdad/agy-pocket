package io.github.androidimdad.agypocket.net

import io.github.androidimdad.agypocket.protocol.ErrorMessage
import io.github.androidimdad.agypocket.protocol.HostPort
import io.github.androidimdad.agypocket.protocol.PROTOCOL_VERSION
import io.github.androidimdad.agypocket.protocol.PairRequest
import io.github.androidimdad.agypocket.protocol.Paired
import io.github.androidimdad.agypocket.protocol.PairingInfo
import io.github.androidimdad.agypocket.protocol.ProtocolException
import io.github.androidimdad.agypocket.protocol.ProtocolJson
import io.github.androidimdad.agypocket.protocol.Welcome
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient

/**
 * First pairing (PROTOCOL.md, Authentication): tries each address from the pairing URI
 * in order with the pinned certificate, sends `pair`, and returns the `paired` reply
 * (plus the `welcome` that follows it, when it arrives in time).
 *
 * An address that cannot be reached or presents another certificate is skipped. An
 * `error` reply ends pairing at once: the token is single use, so other addresses
 * would only report `token_used`.
 */
class PairingClient(
    private val baseClient: OkHttpClient,
    private val replyTimeoutMillis: Long = 15_000,
    private val welcomeTimeoutMillis: Long = 3_000,
) {
    data class AddressFailure(val addr: HostPort, val problem: LinkProblem)

    sealed interface Outcome {
        data class Success(val paired: Paired, val welcome: Welcome?, val addr: HostPort) : Outcome

        data class Rejected(val code: String, val message: String?, val addr: HostPort) : Outcome

        data class Unreachable(val failures: List<AddressFailure>) : Outcome
    }

    private sealed interface AttemptResult {
        data class Done(val outcome: Outcome) : AttemptResult

        data class Failed(val problem: LinkProblem) : AttemptResult
    }

    suspend fun pair(
        info: PairingInfo,
        deviceName: String,
        onAttempt: (HostPort) -> Unit = {},
    ): Outcome {
        val failures = ArrayList<AddressFailure>()
        for (addr in info.addrs) {
            onAttempt(addr)
            when (val result = attempt(info, addr, deviceName)) {
                is AttemptResult.Done -> return result.outcome
                is AttemptResult.Failed -> failures += AddressFailure(addr, result.problem)
            }
        }
        return Outcome.Unreachable(failures)
    }

    private suspend fun attempt(info: PairingInfo, addr: HostPort, deviceName: String): AttemptResult {
        val link = LinkSocket.open(baseClient, addr, info.pin)
        try {
            when (val first = withTimeoutOrNull(replyTimeoutMillis) { link.signals.receive() }) {
                null -> return AttemptResult.Failed(LinkProblem.TIMEOUT)
                is WsSignal.Failure -> return AttemptResult.Failed(LinkSocket.classify(first.error))
                is WsSignal.Closed, is WsSignal.Text -> return AttemptResult.Failed(LinkProblem.PROTOCOL)
                WsSignal.Open -> Unit
            }
            val request = ProtocolJson.encode(PairRequest(PROTOCOL_VERSION, info.token, deviceName))
            if (!link.send(request)) return AttemptResult.Failed(LinkProblem.DROPPED)

            var paired: Paired? = null
            while (true) {
                val timeout = if (paired == null) replyTimeoutMillis else welcomeTimeoutMillis
                val signal = withTimeoutOrNull(timeout) { link.signals.receive() }
                    ?: return paired.toSuccess(addr) ?: AttemptResult.Failed(LinkProblem.TIMEOUT)
                when (signal) {
                    is WsSignal.Text -> {
                        val message = try {
                            ProtocolJson.decodeServer(signal.text)
                        } catch (e: ProtocolException) {
                            return paired.toSuccess(addr) ?: AttemptResult.Failed(LinkProblem.PROTOCOL)
                        }
                        when (message) {
                            is Paired -> if (paired == null) paired = message
                            is Welcome -> paired?.let {
                                return AttemptResult.Done(Outcome.Success(it, message, addr))
                            }
                            is ErrorMessage -> return paired.toSuccess(addr)
                                ?: AttemptResult.Done(Outcome.Rejected(message.code, message.message, addr))
                            else -> Unit
                        }
                    }
                    is WsSignal.Closed -> return paired.toSuccess(addr) ?: AttemptResult.Failed(LinkProblem.PROTOCOL)
                    is WsSignal.Failure -> return paired.toSuccess(addr)
                        ?: AttemptResult.Failed(LinkSocket.classify(signal.error))
                    WsSignal.Open -> Unit
                }
            }
        } finally {
            link.close()
        }
    }

    private fun Paired?.toSuccess(addr: HostPort): AttemptResult? =
        this?.let { AttemptResult.Done(Outcome.Success(it, null, addr)) }
}
