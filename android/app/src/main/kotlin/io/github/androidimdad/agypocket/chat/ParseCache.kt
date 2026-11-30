package io.github.androidimdad.agypocket.chat

/**
 * Parsed text per message id, parsed again only when that message's text changed: while
 * agy streams a reply, each `chat_update` re-parses that one message and no other. Use it
 * from one thread (the UI's).
 */
class ParseCache<T>(private val parse: (String) -> T) {
    private class Entry<T>(val text: String, val value: T)

    private val entries = HashMap<Long, Entry<T>>()

    /** How many times [parse] ran. */
    var parses: Int = 0
        private set

    fun get(id: Long, text: String): T {
        entries[id]?.let { if (it.text == text) return it.value }
        val value = parse(text)
        parses++
        entries[id] = Entry(text, value)
        return value
    }

    /** Forgets the messages not in [ids] (dropped from the chat). */
    fun retain(ids: Set<Long>) {
        entries.keys.retainAll(ids)
    }

    val size: Int get() = entries.size
}
