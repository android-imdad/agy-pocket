package io.github.androidimdad.agypocket.ui.session

import io.github.androidimdad.agypocket.protocol.ChatMessage
import io.github.androidimdad.agypocket.ui.session.ChatLayout.Kind
import io.github.androidimdad.agypocket.ui.session.ChatLayout.Placement
import io.github.androidimdad.agypocket.ui.session.ChatLayout.ToolType
import org.junit.Assert.assertEquals
import org.junit.Test

class ChatLayoutTest {
    @Test
    fun theFirstRowHasNoGap() {
        Kind.entries.forEach { assertEquals(it.name, 0, ChatLayout.gapBefore(null, it)) }
    }

    @Test
    fun aNewTurnGetsTheMostRoom() {
        for (previous in listOf(Kind.AGENT, Kind.TOOL, Kind.NOTICE, Kind.CARD, Kind.WORKING)) {
            assertEquals(previous.name, 28, ChatLayout.gapBefore(previous, Kind.USER))
        }
    }

    @Test
    fun agyAnswersSixteenBelowThePrompt() {
        for (current in listOf(Kind.AGENT, Kind.TOOL, Kind.NOTICE, Kind.CARD, Kind.WORKING, Kind.USER, Kind.DIVIDER)) {
            assertEquals(current.name, 16, ChatLayout.gapBefore(Kind.USER, current))
        }
    }

    @Test
    fun agyRowsInATurnSitTwelveApartAndToolRunsSix() {
        assertEquals(12, ChatLayout.gapBefore(Kind.AGENT, Kind.TOOL))
        assertEquals(12, ChatLayout.gapBefore(Kind.TOOL, Kind.AGENT))
        assertEquals(12, ChatLayout.gapBefore(Kind.AGENT, Kind.AGENT))
        assertEquals(12, ChatLayout.gapBefore(Kind.TOOL, Kind.CARD))
        assertEquals(12, ChatLayout.gapBefore(Kind.AGENT, Kind.WORKING))
        assertEquals(12, ChatLayout.gapBefore(Kind.NOTICE, Kind.AGENT))
        assertEquals(6, ChatLayout.gapBefore(Kind.TOOL, Kind.TOOL))
    }

    @Test
    fun aClearedConversationIsSetApartLikeANewTurn() {
        assertEquals(28, ChatLayout.gapBefore(Kind.AGENT, Kind.DIVIDER))
        assertEquals(28, ChatLayout.gapBefore(Kind.DIVIDER, Kind.AGENT))
        assertEquals(28, ChatLayout.gapBefore(Kind.DIVIDER, Kind.USER))
    }

    @Test
    fun agysNameShowsOncePerTurnOnItsFirstRow() {
        val kinds = listOf(
            Kind.USER, Kind.AGENT, Kind.TOOL, Kind.TOOL, Kind.AGENT,
            Kind.USER, Kind.NOTICE, Kind.TOOL, Kind.CARD,
            Kind.USER, Kind.WORKING,
        )
        assertEquals(
            listOf(
                Placement(0, false), Placement(16, true), Placement(12, false), Placement(6, false), Placement(12, false),
                Placement(28, false), Placement(16, false), Placement(12, true), Placement(12, false),
                Placement(28, false), Placement(16, false),
            ),
            ChatLayout.place(kinds),
        )
    }

    @Test
    fun aChatThatStartsMidTurnOrAfterAClearShowsTheName() {
        // The Mac dropped the start of the history: the first agy row still says who it is.
        assertEquals(
            listOf(Placement(0, false), Placement(12, true), Placement(12, false)),
            ChatLayout.place(listOf(Kind.NOTICE, Kind.AGENT, Kind.AGENT)),
        )
        assertEquals(
            listOf(Placement(0, true), Placement(28, false), Placement(28, true)),
            ChatLayout.place(listOf(Kind.TOOL, Kind.DIVIDER, Kind.AGENT)),
        )
        assertEquals(emptyList<Placement>(), ChatLayout.place(emptyList()))
    }

    @Test
    fun everyMessageKindHasARow() {
        assertEquals(Kind.USER, ChatLayout.kindOf(ChatMessage.User(1, "hi")))
        assertEquals(Kind.AGENT, ChatLayout.kindOf(ChatMessage.Agent(2, "hello")))
        assertEquals(Kind.TOOL, ChatLayout.kindOf(ChatMessage.Tool(3, "Bash", "ls")))
        assertEquals(Kind.NOTICE, ChatLayout.kindOf(ChatMessage.Notice(4, "Interrupted")))
        assertEquals(Kind.NOTICE, ChatLayout.kindOf(ChatMessage.Gap(5)))
        assertEquals(Kind.DIVIDER, ChatLayout.kindOf(ChatMessage.Divider(6)))
    }

    @Test
    fun toolGlyphsFollowTheToolsName() {
        assertEquals(ToolType.COMMAND, ChatLayout.toolType("Bash"))
        assertEquals(ToolType.COMMAND, ChatLayout.toolType("RunCommand"))
        assertEquals(ToolType.COMMAND, ChatLayout.toolType("Shell"))
        assertEquals(ToolType.FILE_EDIT, ChatLayout.toolType("Create"))
        assertEquals(ToolType.FILE_EDIT, ChatLayout.toolType("Edit"))
        assertEquals(ToolType.FILE_EDIT, ChatLayout.toolType("Write"))
        assertEquals(ToolType.FILE, ChatLayout.toolType("Read"))
        assertEquals(ToolType.FILE, ChatLayout.toolType("Delete"))
        assertEquals(ToolType.QUESTION, ChatLayout.toolType("Question"))
        assertEquals(ToolType.OTHER, ChatLayout.toolType("WebSearch"))
        assertEquals(ToolType.OTHER, ChatLayout.toolType(""))
    }

    @Test
    fun aPanelSitsLikeTheCardAndDoesNotNameAgy() {
        assertEquals(12, ChatLayout.gapBefore(Kind.AGENT, Kind.PANEL))
        assertEquals(16, ChatLayout.gapBefore(Kind.USER, Kind.PANEL))
        val placements = ChatLayout.place(listOf(Kind.USER, Kind.PANEL, Kind.AGENT))
        assertEquals(listOf(false, false, true), placements.map { it.showsAgy })
    }
}
