package io.github.androidimdad.agypocket.chat

import io.github.androidimdad.agypocket.protocol.ChatAppend
import io.github.androidimdad.agypocket.protocol.ChatMessage
import io.github.androidimdad.agypocket.protocol.ChatSnapshot
import io.github.androidimdad.agypocket.protocol.ChatUpdate
import io.github.androidimdad.agypocket.protocol.ToolStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatStateTest {
    private val sid = "s"

    private fun user(id: Long, text: String = "u$id") = ChatMessage.User(id, text)

    private fun agent(id: Long, text: String = "a$id") = ChatMessage.Agent(id, text)

    private fun snapshot(vararg messages: ChatMessage, part: Int = 0, more: Boolean = false, trimmed: Boolean = false) =
        ChatSnapshot(sid, part, more, trimmed, messages.toList())

    private fun ids(state: ChatState) = state.chat.messages.map { it.id }

    @Test
    fun startsEmptyAndNotLoaded() {
        val state = ChatState()
        assertEquals(Chat(), state.chat)
        assertFalse(state.chat.loaded)
    }

    @Test
    fun aSnapshotReplacesTheChat() {
        val state = ChatState()
        assertTrue(state.apply(snapshot(user(1), agent(2))))
        assertEquals(Chat(listOf(user(1), agent(2)), trimmed = false, loaded = true), state.chat)

        assertTrue(state.apply(snapshot(user(5), agent(6), trimmed = true)))
        assertEquals(Chat(listOf(user(5), agent(6)), trimmed = true, loaded = true), state.chat)
    }

    @Test
    fun anEmptySnapshotIsALoadedEmptyChat() {
        val state = ChatState()
        state.apply(ChatAppend(sid, listOf(user(1))))
        assertTrue(state.apply(snapshot()))
        assertEquals(Chat(emptyList(), trimmed = false, loaded = true), state.chat)
        // The same snapshot again changes nothing.
        assertFalse(state.apply(snapshot()))
    }

    @Test
    fun aMultiPartSnapshotShowsTheOldListUntilItsLastPart() {
        val state = ChatState()
        state.apply(snapshot(user(1), agent(2)))
        val old = state.chat

        assertFalse(state.apply(snapshot(user(10), agent(11), part = 0, more = true)))
        assertEquals(old, state.chat)
        assertFalse(state.apply(snapshot(user(12), part = 1, more = true, trimmed = true)))
        assertEquals(old, state.chat)
        assertTrue(state.apply(snapshot(agent(13), part = 2, more = false)))
        assertEquals(Chat(listOf(user(10), agent(11), user(12), agent(13)), trimmed = true, loaded = true), state.chat)
    }

    @Test
    fun changesDuringAnAssemblyGoIntoIt() {
        val state = ChatState()
        state.apply(snapshot(user(1)))
        state.apply(snapshot(user(10), agent(11, "par"), part = 0, more = true))
        assertFalse(state.apply(ChatUpdate(sid, agent(11, "partial"))))
        assertFalse(state.apply(ChatAppend(sid, listOf(user(20)))))
        assertEquals(listOf(1L), ids(state))
        assertTrue(state.apply(snapshot(agent(12), part = 1, more = false)))
        assertEquals(listOf(user(10), agent(11, "partial"), agent(12), user(20)), state.chat.messages)
    }

    @Test
    fun aPartOutOfOrderAbandonsTheAssemblyUntilTheNextPartZero() {
        val state = ChatState()
        state.apply(snapshot(user(1)))
        val old = state.chat
        // A later part with no part 0 before it.
        assertFalse(state.apply(snapshot(user(7), part = 1, more = false)))
        assertEquals(old, state.chat)
        // Part 0, then part 2 (part 1 missing): the assembly is dropped.
        state.apply(snapshot(user(10), part = 0, more = true))
        assertFalse(state.apply(snapshot(user(12), part = 2, more = false)))
        assertEquals(old, state.chat)
        // Appends go to the shown chat again.
        assertTrue(state.apply(ChatAppend(sid, listOf(agent(2)))))
        assertEquals(listOf(1L, 2L), ids(state))
        // A new part 0 starts over.
        assertTrue(state.apply(snapshot(user(10), agent(11))))
        assertEquals(listOf(10L, 11L), ids(state))
    }

    @Test
    fun anAppendAddsAtTheEnd() {
        val state = ChatState()
        state.apply(snapshot(user(1)))
        assertTrue(state.apply(ChatAppend(sid, listOf(ChatMessage.Tool(2, "Bash", "ls", ToolStatus.RUNNING), agent(3)))))
        assertEquals(listOf(1L, 2L, 3L), ids(state))
        assertTrue(state.chat.loaded)
        assertFalse(state.apply(ChatAppend(sid, emptyList())))
    }

    @Test
    fun anUpdateReplacesByIdAndAnUnknownIdIsIgnored() {
        val state = ChatState()
        state.apply(snapshot(user(1), ChatMessage.Tool(2, "Bash", "ls", ToolStatus.RUNNING), agent(3, "Hel")))
        assertTrue(state.apply(ChatUpdate(sid, agent(3, "Hello"))))
        assertTrue(state.apply(ChatUpdate(sid, ChatMessage.Tool(2, "Bash", "ls", ToolStatus.DONE, listOf("a")))))
        assertEquals(
            listOf(user(1), ChatMessage.Tool(2, "Bash", "ls", ToolStatus.DONE, listOf("a")), agent(3, "Hello")),
            state.chat.messages,
        )
        val before = state.chat
        assertFalse(state.apply(ChatUpdate(sid, agent(4, "never appended"))))
        assertFalse(state.apply(ChatUpdate(sid, agent(0, "before the first"))))
        // The same message again changes nothing.
        assertFalse(state.apply(ChatUpdate(sid, agent(3, "Hello"))))
        assertEquals(before, state.chat)
    }

    @Test
    fun anUnsolicitedSnapshotReplacesTheChatToo() {
        // The wrapper registered again: a snapshot arrives without a new subscribe, in the middle
        // of appends and updates.
        val state = ChatState()
        state.apply(snapshot(user(1), agent(2)))
        state.apply(ChatAppend(sid, listOf(user(3), agent(4, "Wor"))))
        state.apply(ChatUpdate(sid, agent(4, "Working")))
        assertTrue(state.apply(snapshot(user(1), agent(2), user(3), agent(4, "Working on it"), trimmed = false)))
        assertEquals(listOf(user(1), agent(2), user(3), agent(4, "Working on it")), state.chat.messages)
        // A snapshot that no longer has the oldest messages drops them.
        assertTrue(state.apply(snapshot(user(3), agent(4, "Working on it"), trimmed = true)))
        assertEquals(listOf(3L, 4L), ids(state))
        assertTrue(state.chat.trimmed)
    }

    @Test
    fun messagesStaySortedById() {
        val state = ChatState()
        // A snapshot out of order, with a repeated id: sorted, the later one wins.
        state.apply(snapshot(agent(3), user(1), agent(2, "first"), agent(2, "second")))
        assertEquals(listOf(user(1), agent(2, "second"), agent(3)), state.chat.messages)
        // An append with an id already there replaces it; an older one goes in its place.
        assertTrue(state.apply(ChatAppend(sid, listOf(agent(3, "again"), ChatMessage.Gap(0), user(9), user(5)))))
        assertEquals(listOf(0L, 1L, 2L, 3L, 5L, 9L), ids(state))
        assertEquals(agent(3, "again"), state.chat.messages[3])
    }

    @Test
    fun unknownKindsAreSkipped() {
        val state = ChatState()
        state.apply(snapshot(user(1), ChatMessage.Unknown(2, "hologram"), agent(3)))
        assertEquals(listOf(1L, 3L), ids(state))
        assertFalse(state.apply(ChatAppend(sid, listOf(ChatMessage.Unknown(4, "hologram")))))
        // An update to a kind this app does not know leaves the message as it was.
        assertFalse(state.apply(ChatUpdate(sid, ChatMessage.Unknown(3, "hologram"))))
        assertEquals(listOf(user(1), agent(3)), state.chat.messages)
    }

    @Test
    fun aTrimmedMessageKeepsItsFlag() {
        val state = ChatState()
        state.apply(snapshot(ChatMessage.Agent(9, "…the end", trimmed = true)))
        assertTrue(state.chat.messages.single().trimmed)
        assertFalse(state.chat.trimmed)
    }
}
