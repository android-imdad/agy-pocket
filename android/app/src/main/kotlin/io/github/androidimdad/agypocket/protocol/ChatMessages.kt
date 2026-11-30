@file:OptIn(ExperimentalSerializationApi::class)

package io.github.androidimdad.agypocket.protocol

import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder

/**
 * The chat view (PROTOCOL.md, "Chat view (Mac to phone, not queued)"): the session's
 * conversation as messages, rebuilt by the Mac from agy's screen. Like screens, chat
 * messages have no `seq` and are never queued or replayed.
 *
 * The chat holds the user's prompts and agy's replies, so it stays in memory: nothing here
 * is written to storage, logs or notifications.
 */

/** A tool row's dot. A `status` this app does not know reads as [DONE]. */
enum class ToolStatus(val wire: String) {
    /** agy draws `○`. */
    RUNNING("running"),

    /** A yellow `●`: an open card asks about this tool. */
    WAITING("waiting"),

    /** A green `●`. */
    DONE("done"),

    /** A grey `●`: declined or interrupted. */
    CANCELLED("cancelled"),

    /** A red `●`. */
    FAILED("failed"),
    ;

    companion object {
        fun fromWire(value: String?): ToolStatus = entries.firstOrNull { it.wire == value } ?: DONE
    }
}

/**
 * One message of a session's chat. [id] is unique in the session and increasing, so the
 * chat is in [id] order. [trimmed] means the Mac dropped the start of this message to keep
 * it under 256 KiB.
 *
 * Decoded with [ChatMessageSerializer]: a missing optional field takes its default, and a
 * `kind` this app does not know becomes [Unknown], which the chat skips.
 */
sealed interface ChatMessage {
    val id: Long
    val trimmed: Boolean

    /** A prompt, slash command or card answer the user typed. Plain text. */
    data class User(override val id: Long, val text: String, override val trimmed: Boolean = false) : ChatMessage

    /** agy's reply, in PROTOCOL.md's Markdown subset. */
    data class Agent(override val id: Long, val text: String, override val trimmed: Boolean = false) : ChatMessage

    /**
     * A tool call, `● Name(args)`. [output] holds the rows agy drew under the row; it is
     * empty while agy shows the output collapsed, which is its default.
     */
    data class Tool(
        override val id: Long,
        val name: String,
        val args: String,
        val status: ToolStatus = ToolStatus.DONE,
        val output: List<String> = emptyList(),
        override val trimmed: Boolean = false,
    ) : ChatMessage

    /** A short status line (`Review submitted`, `Interrupted · ...`). Plain text. */
    data class Notice(override val id: Long, val text: String, override val trimmed: Boolean = false) : ChatMessage

    /** Rows went past that the Mac did not see. */
    data class Gap(override val id: Long, override val trimmed: Boolean = false) : ChatMessage

    /** The conversation was cleared (`/clear`); a new one starts below. */
    data class Divider(override val id: Long, override val trimmed: Boolean = false) : ChatMessage

    /** A `kind` this app does not know. Decoded so the rest of the frame still is; never shown. */
    data class Unknown(override val id: Long, val kind: String, override val trimmed: Boolean = false) : ChatMessage
}

/** The flat wire shape of a [ChatMessage]: every field but `id` is optional. */
@Serializable
internal data class ChatMessageWire(
    val id: Long,
    val kind: String = "",
    @EncodeDefault(EncodeDefault.Mode.NEVER) val text: String? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val name: String? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val args: String? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val status: String? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val output: List<String>? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val trimmed: Boolean = false,
)

/** Maps the flat `{"id":..,"kind":..}` objects of the chat view to [ChatMessage]. */
object ChatMessageSerializer : KSerializer<ChatMessage> {
    override val descriptor: SerialDescriptor = ChatMessageWire.serializer().descriptor

    override fun deserialize(decoder: Decoder): ChatMessage {
        val w = decoder.decodeSerializableValue(ChatMessageWire.serializer())
        return when (w.kind) {
            "user" -> ChatMessage.User(w.id, w.text.orEmpty(), w.trimmed)
            "agent" -> ChatMessage.Agent(w.id, w.text.orEmpty(), w.trimmed)
            "tool" -> ChatMessage.Tool(
                id = w.id,
                name = w.name.orEmpty(),
                args = w.args.orEmpty(),
                status = ToolStatus.fromWire(w.status),
                output = w.output.orEmpty(),
                trimmed = w.trimmed,
            )
            "notice" -> ChatMessage.Notice(w.id, w.text.orEmpty(), w.trimmed)
            "gap" -> ChatMessage.Gap(w.id, w.trimmed)
            "divider" -> ChatMessage.Divider(w.id, w.trimmed)
            else -> ChatMessage.Unknown(w.id, w.kind, w.trimmed)
        }
    }

    override fun serialize(encoder: Encoder, value: ChatMessage) {
        val wire = when (value) {
            is ChatMessage.User -> ChatMessageWire(value.id, "user", text = value.text, trimmed = value.trimmed)
            is ChatMessage.Agent -> ChatMessageWire(value.id, "agent", text = value.text, trimmed = value.trimmed)
            is ChatMessage.Tool -> ChatMessageWire(
                id = value.id,
                kind = "tool",
                name = value.name,
                args = value.args,
                status = value.status.wire,
                output = value.output,
                trimmed = value.trimmed,
            )
            is ChatMessage.Notice -> ChatMessageWire(value.id, "notice", text = value.text, trimmed = value.trimmed)
            is ChatMessage.Gap -> ChatMessageWire(value.id, "gap", trimmed = value.trimmed)
            is ChatMessage.Divider -> ChatMessageWire(value.id, "divider", trimmed = value.trimmed)
            is ChatMessage.Unknown -> ChatMessageWire(value.id, value.kind, trimmed = value.trimmed)
        }
        encoder.encodeSerializableValue(ChatMessageWire.serializer(), wire)
    }
}

/** A chat-view message for one session: [ChatSnapshot], [ChatAppend] or [ChatUpdate]. */
sealed interface ChatEvent {
    val sessionId: String
}

/**
 * The whole chat, oldest first, in one or more parts. [part] counts from 0 and [more] is
 * true on every part but the last; part 0 replaces the chat and later parts add to it.
 * [trimmed]: the Mac dropped older messages, so earlier history is missing.
 */
@Serializable
@SerialName("chat_snapshot")
data class ChatSnapshot(
    @SerialName("session_id") override val sessionId: String,
    val part: Int = 0,
    val more: Boolean = false,
    val trimmed: Boolean = false,
    val messages: List<@Serializable(with = ChatMessageSerializer::class) ChatMessage> = emptyList(),
) : ServerMessage, ChatEvent

/** New messages at the end of the chat, oldest first. */
@Serializable
@SerialName("chat_append")
data class ChatAppend(
    @SerialName("session_id") override val sessionId: String,
    val messages: List<@Serializable(with = ChatMessageSerializer::class) ChatMessage> = emptyList(),
) : ServerMessage, ChatEvent

/** A message changed; it replaces the message with the same id. Ignored for an id the phone does not have. */
@Serializable
@SerialName("chat_update")
data class ChatUpdate(
    @SerialName("session_id") override val sessionId: String,
    @Serializable(with = ChatMessageSerializer::class) val message: ChatMessage,
) : ServerMessage, ChatEvent
