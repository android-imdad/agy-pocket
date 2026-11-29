package io.github.androidimdad.agypocket.ui.pair

import android.os.Build
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import io.github.androidimdad.agypocket.AppGraph
import io.github.androidimdad.agypocket.net.PairingClient
import io.github.androidimdad.agypocket.protocol.HostPort
import io.github.androidimdad.agypocket.protocol.PairingUri
import io.github.androidimdad.agypocket.protocol.PairingUriError
import io.github.androidimdad.agypocket.protocol.PairingUriResult
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

class PairViewModel(private val graph: AppGraph) : ViewModel() {
    sealed interface State {
        data object Idle : State

        data class InvalidCode(val error: PairingUriError, val detail: String) : State

        data class Connecting(val macName: String, val addr: HostPort) : State

        data class Rejected(val code: String, val message: String?) : State

        data class Unreachable(val failures: List<PairingClient.AddressFailure>) : State

        data class Paired(val macName: String) : State
    }

    private val mutableState = MutableStateFlow<State>(State.Idle)
    val state: StateFlow<State> = mutableState.asStateFlow()

    /** The last payload a pairing attempt was made with; repeated scans of it are ignored. */
    private var lastAttempt: String? = null

    val busy: Boolean get() = mutableState.value is State.Connecting || mutableState.value is State.Paired

    fun onScanned(text: String) {
        if (busy || text == lastAttempt) return
        submit(text)
    }

    fun onPasted(text: String) {
        if (busy) return
        submit(text)
    }

    /** Allows the same code to be tried again (after a network failure, for example). */
    fun retry() {
        lastAttempt = null
        mutableState.value = State.Idle
    }

    private fun submit(raw: String) {
        lastAttempt = raw
        when (val parsed = PairingUri.parse(raw)) {
            is PairingUriResult.Invalid -> mutableState.value = State.InvalidCode(parsed.error, parsed.detail)
            is PairingUriResult.Valid -> {
                val info = parsed.info
                mutableState.value = State.Connecting(info.name, info.addrs.first())
                viewModelScope.launch {
                    val outcome = graph.pairing.pair(info, deviceName()) { addr ->
                        mutableState.value = State.Connecting(info.name, addr)
                    }
                    mutableState.value = when (outcome) {
                        is PairingClient.Outcome.Success -> {
                            graph.hub.addPairedMac(info, outcome, System.currentTimeMillis())
                            State.Paired(outcome.paired.macName.ifBlank { info.name })
                        }
                        is PairingClient.Outcome.Rejected -> State.Rejected(outcome.code, outcome.message)
                        is PairingClient.Outcome.Unreachable -> State.Unreachable(outcome.failures)
                    }
                }
            }
        }
    }

    private fun deviceName(): String = Build.MODEL?.takeIf { it.isNotBlank() } ?: "Android"
}
