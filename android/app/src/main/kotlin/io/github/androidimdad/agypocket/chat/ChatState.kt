package io.github.androidimdad.agypocket.chat

import io.github.androidimdad.agypocket.protocol.ChatAppend
import io.github.androidimdad.agypocket.protocol.ChatEvent
import io.github.androidimdad.agypocket.protocol.ChatMessage
import io.github.androidimdad.agypocket.protocol.ChatSnapshot
import io.github.androidimdad.agypocket.protocol.ChatUpdate

/** A session's chat as the phone shows it. Kept in memory only. */
data class Chat(
    /** Oldest first, sorted by id, without kinds this app does not know. */
    val messages: List<ChatMessage> = emptyList(),
    /** The Mac dropped older messages, so earlier history is missing. */
    val trimmed: Boolean = false,
    /** A whole snapshot arrived: empty [messages] is an empty chat, not one still on its way. */
    val loaded: Boolean = false,
)

/**
 * Builds one session's [Chat] from `chat_snapshot`, `chat_append` and `chat_update`
 * (PROTOCOL.md, "Chat view"). Plain Kotlin, so it runs in JVM unit tests; the hub keeps one
 * per session and calls it from its single thread.
 *
 * - Part 0 of a snapshot replaces the chat and later parts add to it, but [chat] keeps the
 *   old list until the last part (`more` false) arrived, so a half-assembled snapshot never
 *   shows as if it were the whole chat. A part out of order abandons the assembly; the old
 *   list stays until the next part 0.
 * - A snapshot that arrives without a new subscribe (the wrapper registered again) is
 *   handled the same way.
 * - An append adds at the end. An update replaces the message with its id and is ignored
 *   for an id the chat does not have. Changes that arrive while a snapshot is being
 *   assembled come after it on the wire, so they go into the assembly.
 * - Messages stay sorted by id: an appended message with an id the chat already has
 *   replaces it, and one older than the newest goes in its place.
 * - Messages of a kind this app does not know are skipped.
 */
class ChatState {
    var chat: Chat = Chat()
        private set

    private var assembly: Assembly? = null

    private class Assembly(var messages: List<ChatMessage>, var trimmed: Boolean, var nextPart: Int)

    /** Applies [event]; returns true when [chat] changed. */
    fun apply(event: ChatEvent): Boolean {
        val before = chat
        when (event) {
            is ChatSnapshot -> snapshot(event)
            is ChatAppend -> {
                val added = known(event.messages)
                if (added.isNotEmpty()) {
                    val pending = assembly
                    if (pending != null) {
                        pending.messages = merge(pending.messages, added)
                    } else {
                        chat = chat.copy(messages = merge(chat.messages, added))
                    }
                }
            }
            is ChatUpdate -> {
                val message = event.message
                if (message !is ChatMessage.Unknown) {
                    val pending = assembly
                    if (pending != null) {
                        replace(pending.messages, message)?.let { pending.messages = it }
                    } else {
                        replace(chat.messages, message)?.let { chat = chat.copy(messages = it) }
                    }
                }
            }
        }
        return chat != before
    }

    private fun snapshot(part: ChatSnapshot) {
        val pending = when {
            part.part == 0 -> Assembly(emptyList(), part.trimmed, nextPart = 0)
            assembly?.nextPart == part.part -> assembly
            else -> null
        }
        if (pending == null) {
            // A later part without its start (or out of order): wait for the next part 0.
            assembly = null
            return
        }
        pending.messages = merge(pending.messages, known(part.messages))
        pending.trimmed = pending.trimmed || part.trimmed
        pending.nextPart = part.part + 1
        if (part.more) {
            assembly = pending
        } else {
            assembly = null
            chat = Chat(pending.messages, pending.trimmed, loaded = true)
        }
    }

    companion object {
        private fun known(messages: List<ChatMessage>): List<ChatMessage> =
            if (messages.none { it is ChatMessage.Unknown }) messages else messages.filter { it !is ChatMessage.Unknown }

        /** [base] (sorted by id) with [added] put in id order; an id [base] has is replaced. */
        internal fun merge(base: List<ChatMessage>, added: List<ChatMessage>): List<ChatMessage> {
            if (added.isEmpty()) return base
            val out = ArrayList<ChatMessage>(base.size + added.size)
            out.addAll(base)
            for (m in added) {
                val last = out.lastOrNull()
                if (last == null || m.id > last.id) {
                    out.add(m)
                    continue
                }
                val i = out.binarySearch { it.id.compareTo(m.id) }
                if (i >= 0) out[i] = m else out.add(-(i + 1), m)
            }
            return out
        }

        /** [messages] with the message of [message]'s id replaced, or null when there is none or it is unchanged. */
        internal fun replace(messages: List<ChatMessage>, message: ChatMessage): List<ChatMessage>? {
            val i = messages.binarySearch { it.id.compareTo(message.id) }
            if (i < 0 || messages[i] == message) return null
            return messages.toMutableList().also { it[i] = message }
        }
    }
}
