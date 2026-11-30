package io.github.androidimdad.agypocket.ui.session

import io.github.androidimdad.agypocket.protocol.Card
import io.github.androidimdad.agypocket.protocol.CardKind
import io.github.androidimdad.agypocket.protocol.CardOption
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PromptLayoutTest {
    /** The `command-approval-wrapped` fixture card. */
    private val wrapped = Card(
        id = "c1",
        kind = CardKind.COMMAND,
        title = "Command",
        question = "Run this command?",
        summary = "echo hello from the phone > hello.txt",
        detail = listOf("Requesting permission for:", "   echo hello from the phone > hello.txt"),
        options = listOf(
            CardOption(1, "Yes, run command", highlighted = true),
            CardOption(2, "Yes, and always allow in this conversation for commands that start with 'echo hello from the phone > hello.txt'"),
            CardOption(3, "Yes, and always allow for commands that start with 'echo hello from the phone > hello.txt' (Persist to settings.json)"),
            CardOption(4, "No, cancel"),
        ),
    )

    @Test
    fun theCardMayTakeMostOfTheSharedHeight() {
        assertEquals(313.6f, PromptLayout.cardMaxHeight(448f), 0.01f)
        // On a 360x640 dp phone the card may use 313 dp of the 448 dp it shares with the
        // mirror; the wrapped command card needs more and scrolls (see PromptLayout).
        assertTrue(PromptLayout.cardMaxHeight(448f) >= 300f)
    }

    @Test
    fun optionsAreClampedToTwoLinesUntilExpanded() {
        assertEquals(2, PromptLayout.optionMaxLines(expanded = false))
        assertEquals(Int.MAX_VALUE, PromptLayout.optionMaxLines(expanded = true))
    }

    @Test
    fun aLabelWithAQuoteIsNotClamped() {
        // Its quote is shortened to fit instead (OptionLabel), and the rest is never cut off.
        assertEquals(Int.MAX_VALUE, PromptLayout.optionMaxLines(expanded = false, quoted = true))
        assertEquals(Int.MAX_VALUE, PromptLayout.optionMaxLines(expanded = true, quoted = true))
        assertEquals(2, PromptLayout.optionMaxLines(expanded = false, quoted = false))
    }

    @Test
    fun theTextRowHidesWhileACardWithOptionsIsOpen() {
        assertTrue(PromptLayout.showsTextRow(null))
        assertFalse(PromptLayout.showsTextRow(wrapped))
        // agy asked for input in a way the parser did not recognise: typing is the way out.
        assertTrue(PromptLayout.showsTextRow(Card(id = "c2", kind = CardKind.UNKNOWN)))
    }

    @Test
    fun keysAndTextHideOnceTheSessionIsGone() {
        // Running: shown, connected or not (disabled while not connected).
        assertTrue(PromptLayout.showsInputControls(sessionRunning = true, ended = false, connected = true))
        assertTrue(PromptLayout.showsInputControls(sessionRunning = true, ended = false, connected = false))
        // "This session has ended."
        assertFalse(PromptLayout.showsInputControls(sessionRunning = false, ended = true, connected = true))
        assertFalse(PromptLayout.showsInputControls(sessionRunning = false, ended = true, connected = false))
        // "This session isn't running.": the connected Mac does not list it.
        assertFalse(PromptLayout.showsInputControls(sessionRunning = false, ended = false, connected = true))
        // Still connecting, nothing known yet: kept, disabled.
        assertTrue(PromptLayout.showsInputControls(sessionRunning = false, ended = false, connected = false))
    }

    @Test
    fun theDetailsToggleShowsForDetailRowsOrClampedText() {
        assertTrue(PromptLayout.showsDetailsToggle(wrapped, anythingClamped = false))
        val noDetail = wrapped.copy(detail = emptyList())
        assertTrue(PromptLayout.showsDetailsToggle(noDetail, anythingClamped = true))
        assertFalse(PromptLayout.showsDetailsToggle(noDetail, anythingClamped = false))
    }
}
