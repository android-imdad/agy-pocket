package io.github.androidimdad.agypocket.ui.session

import io.github.androidimdad.agypocket.chat.ChatSupport
import io.github.androidimdad.agypocket.protocol.SessionState
import io.github.androidimdad.agypocket.ui.session.SessionView.ComposerAction
import io.github.androidimdad.agypocket.ui.session.SessionView.Layout
import io.github.androidimdad.agypocket.ui.session.SessionView.Mode
import io.github.androidimdad.agypocket.ui.session.SessionView.Tone
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SessionViewTest {
    @Test
    fun aMacWithTheChatShowsWhatTheUserPickedWithTheToggle() {
        assertEquals(Layout(Mode.CHAT, showsToggle = true, showsUpdateHint = false), SessionView.layout(ChatSupport.YES, Mode.CHAT))
        assertEquals(Layout(Mode.TERMINAL, showsToggle = true, showsUpdateHint = false), SessionView.layout(ChatSupport.YES, Mode.TERMINAL))
    }

    @Test
    fun anOldMacGetsTheTerminalOnlyAndTheHint() {
        // Whatever was picked: a v0.1.0 Mac sends no chat.
        for (chosen in Mode.entries) {
            assertEquals(Layout(Mode.TERMINAL, showsToggle = false, showsUpdateHint = true), SessionView.layout(ChatSupport.NO, chosen))
        }
    }

    @Test
    fun beforeTheFirstWelcomeTheHintWaits() {
        for (chosen in Mode.entries) {
            val layout = SessionView.layout(ChatSupport.UNKNOWN, chosen)
            assertFalse(layout.showsUpdateHint)
            assertEquals(chosen, layout.mode)
            assertTrue(layout.showsToggle)
        }
    }

    @Test
    fun stopShowsOnlyWhileAgyWorksAndTheFieldIsEmpty() {
        assertEquals(ComposerAction.STOP, SessionView.composerAction(hasText = false, fieldOpen = true, state = SessionState.WORKING))
        SessionState.entries.filter { it != SessionState.WORKING }.forEach {
            assertEquals(it.name, ComposerAction.SEND_DISABLED, SessionView.composerAction(hasText = false, fieldOpen = true, state = it))
        }
        assertEquals(ComposerAction.SEND_DISABLED, SessionView.composerAction(hasText = false, fieldOpen = true, state = null))
    }

    @Test
    fun typedTextTurnsTheButtonIntoSend() {
        // Even while agy works: the text goes to agy, as typed text always did.
        for (state in SessionState.entries + null) {
            assertEquals("$state", ComposerAction.SEND, SessionView.composerAction(hasText = true, fieldOpen = true, state = state))
        }
    }

    @Test
    fun whileACardHidesTheFieldADraftIsNotSendable() {
        // A card with options is open (PromptLayout.showsTextRow is false): the draft waits.
        assertEquals(ComposerAction.SEND_DISABLED, SessionView.composerAction(hasText = true, fieldOpen = false, state = SessionState.CARD))
        assertEquals(ComposerAction.SEND_DISABLED, SessionView.composerAction(hasText = false, fieldOpen = false, state = SessionState.CARD))
        // The card's state is CARD, but if agy were working the way to stop it stays.
        assertEquals(ComposerAction.STOP, SessionView.composerAction(hasText = true, fieldOpen = false, state = SessionState.WORKING))
    }

    @Test
    fun theStatusDotFollowsTheSessionState() {
        assertEquals(Tone.WORKING, SessionView.tone(SessionState.WORKING))
        assertEquals(Tone.WORKING, SessionView.tone(SessionState.STARTING))
        assertEquals(Tone.NEEDS_INPUT, SessionView.tone(SessionState.CARD))
        assertEquals(Tone.READY, SessionView.tone(SessionState.IDLE))
        assertEquals(Tone.READY, SessionView.tone(SessionState.INTERRUPTED))
        assertEquals(Tone.QUIET, SessionView.tone(SessionState.EXIT_PENDING))
        assertEquals(Tone.QUIET, SessionView.tone(SessionState.UNKNOWN))
        // Ended, or not running on the Mac.
        assertEquals(Tone.QUIET, SessionView.tone(null))
    }

    @Test
    fun aPanelHasItsOwnToneButACardComesFirst() {
        // The Mac says "unknown" while a panel holds agy's keyboard.
        assertEquals(Tone.PANEL, SessionView.tone(SessionState.UNKNOWN, panelOpen = true))
        for (state in SessionState.entries.filter { it != SessionState.CARD }) {
            assertEquals("$state", Tone.PANEL, SessionView.tone(state, panelOpen = true))
        }
        assertEquals(Tone.NEEDS_INPUT, SessionView.tone(SessionState.CARD, panelOpen = true))
        // A panel left over from a session that is gone does not count.
        assertEquals(Tone.QUIET, SessionView.tone(null, panelOpen = true))
        // Without a panel, as before.
        assertEquals(Tone.QUIET, SessionView.tone(SessionState.UNKNOWN, panelOpen = false))
    }
}
