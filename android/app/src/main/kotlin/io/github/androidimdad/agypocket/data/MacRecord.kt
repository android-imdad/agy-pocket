package io.github.androidimdad.agypocket.data

import androidx.datastore.core.CorruptionException
import androidx.datastore.core.Serializer
import io.github.androidimdad.agypocket.protocol.HostPort
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import java.io.InputStream
import java.io.OutputStream

/** The device secret, encrypted with the Keystore key: base64 ciphertext (with GCM tag) and IV. */
@Serializable
data class SealedSecret(
    @SerialName("ct") val ciphertext: String,
    @SerialName("iv") val iv: String,
)

/** One paired Mac, as stored in DataStore. The device secret is only stored sealed. */
@Serializable
data class MacRecord(
    @SerialName("mac_id") val macId: String,
    @SerialName("mac_name") val macName: String,
    /** `ipv4:port` candidates from the pairing URI, in the Mac's order. */
    val addrs: List<String>,
    val pin: String,
    @SerialName("device_id") val deviceId: String,
    @SerialName("device_secret") val deviceSecret: SealedSecret,
    @SerialName("last_good_addr") val lastGoodAddr: String? = null,
    /** Daemon epoch of [ack]; null until the first `welcome`. */
    val epoch: String? = null,
    /** Highest event `seq` handled in [epoch]. */
    val ack: Long = 0,
    @SerialName("paired_at") val pairedAt: Long = 0,
    /** Set when the daemon answered `auth_failed`, `revoked` or `version`; stops reconnects. */
    @SerialName("blocked_code") val blockedCode: String? = null,
) {
    /** Addresses to dial: the last one that worked first, then the rest in pairing order. */
    fun dialOrder(): List<HostPort> {
        val parsed = addrs.mapNotNull { HostPort.parseIpv4(it) }
        val last = lastGoodAddr?.let { HostPort.parseIpv4(it) }?.takeIf { it in parsed } ?: return parsed
        return listOf(last) + (parsed - last)
    }
}

@Serializable
data class StoredState(
    val version: Int = 1,
    val macs: List<MacRecord> = emptyList(),
)

/** DataStore serializer: [StoredState] as JSON. */
object StoredStateSerializer : Serializer<StoredState> {
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    override val defaultValue: StoredState = StoredState()

    override suspend fun readFrom(input: InputStream): StoredState {
        val text = input.readBytes().toString(Charsets.UTF_8)
        if (text.isBlank()) return defaultValue
        return try {
            json.decodeFromString(StoredState.serializer(), text)
        } catch (e: SerializationException) {
            throw CorruptionException("unreadable Mac store", e)
        } catch (e: IllegalArgumentException) {
            throw CorruptionException("unreadable Mac store", e)
        }
    }

    override suspend fun writeTo(t: StoredState, output: OutputStream) {
        output.write(json.encodeToString(StoredState.serializer(), t).toByteArray(Charsets.UTF_8))
    }
}
