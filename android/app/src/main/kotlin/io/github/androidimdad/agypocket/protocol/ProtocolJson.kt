package io.github.androidimdad.agypocket.protocol

import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/** A frame that is not valid protocol JSON (bad JSON, missing `type`, wrong field types, too big). */
class ProtocolException(message: String, cause: Throwable? = null) : Exception(message, cause)

/** JSON encoding and decoding for the phone link. */
object ProtocolJson {
    /** Frames over 1 MiB are an error (PROTOCOL.md, Transport). */
    const val MAX_FRAME_BYTES: Int = 1 shl 20

    val json: Json = Json {
        classDiscriminator = "type"
        ignoreUnknownKeys = true
        encodeDefaults = true
        explicitNulls = true
        // An unknown enum value (a future `state` or card `kind`) falls back to the
        // property's default (`unknown`) instead of failing the whole message.
        coerceInputValues = true
    }

    /** Every Mac-to-phone `type` this client understands. Others are ignored. */
    val serverTypes: Set<String> = setOf(
        "paired", "welcome", "unpaired", "error", "session_started", "state", "card",
        "card_resolved", "finished", "session_ended", "screen", "chat_snapshot", "chat_append", "chat_update",
        "panel",
    )

    fun encode(message: ClientMessage): String {
        val text = json.encodeToString(ClientMessage.serializer(), message)
        if (utf8Length(text) > MAX_FRAME_BYTES) {
            throw ProtocolException("outgoing frame exceeds ${MAX_FRAME_BYTES} bytes")
        }
        return text
    }

    /**
     * Decodes one text frame from the Mac.
     *
     * @return the message, or null when its `type` is unknown (the phone ignores those).
     * @throws ProtocolException when the frame is malformed or larger than [MAX_FRAME_BYTES].
     */
    fun decodeServer(text: String): ServerMessage? {
        if (utf8Length(text) > MAX_FRAME_BYTES) {
            throw ProtocolException("frame exceeds ${MAX_FRAME_BYTES} bytes")
        }
        val element = try {
            json.parseToJsonElement(text)
        } catch (e: SerializationException) {
            throw ProtocolException("invalid JSON", e)
        }
        val obj = element as? JsonObject ?: throw ProtocolException("frame is not a JSON object")
        val type = (obj["type"] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
            ?: throw ProtocolException("frame has no string `type`")
        if (type !in serverTypes) return null
        return try {
            json.decodeFromJsonElement(ServerMessage.serializer(), obj)
        } catch (e: SerializationException) {
            throw ProtocolException("malformed `$type` message", e)
        } catch (e: IllegalArgumentException) {
            throw ProtocolException("malformed `$type` message", e)
        }
    }

    /** Encodes a Mac-to-phone message. Used by tests and fakes. */
    fun encodeServer(message: ServerMessage): String =
        json.encodeToString(ServerMessage.serializer(), message)

    /** Decodes a phone-to-Mac message. Used by tests and fakes. */
    fun decodeClient(text: String): ClientMessage =
        json.decodeFromString(ClientMessage.serializer(), text)

    /** UTF-8 byte length without allocating the encoded bytes. */
    fun utf8Length(text: String): Int {
        var bytes = 0
        var i = 0
        while (i < text.length) {
            val c = text[i]
            bytes += when {
                c.code < 0x80 -> 1
                c.code < 0x800 -> 2
                Character.isHighSurrogate(c) && i + 1 < text.length && Character.isLowSurrogate(text[i + 1]) -> {
                    i++
                    4
                }
                else -> 3
            }
            i++
        }
        return bytes
    }
}
