package io.github.androidimdad.agypocket.chat

import org.junit.Assert.assertEquals
import org.junit.Test

class ChatSupportTest {
    @Test
    fun beforeTheFirstWelcomeItIsUnknown() {
        assertEquals(ChatSupport.UNKNOWN, ChatSupport.of(null))
    }

    @Test
    fun aDaemonThatListsChatHasIt() {
        assertEquals(ChatSupport.YES, ChatSupport.of(listOf("chat")))
        assertEquals(ChatSupport.YES, ChatSupport.of(setOf("hologram", "chat")))
    }

    @Test
    fun aDaemonWithoutChatInItsFeaturesIsAnOldOne() {
        // A v0.1.0 daemon leaves `features` out, which decodes as an empty list.
        assertEquals(ChatSupport.NO, ChatSupport.of(emptyList()))
        assertEquals(ChatSupport.NO, ChatSupport.of(listOf("hologram")))
        assertEquals(ChatSupport.NO, ChatSupport.of(listOf("Chat")))
    }
}
