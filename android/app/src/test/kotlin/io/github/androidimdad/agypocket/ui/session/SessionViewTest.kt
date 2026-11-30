package io.github.androidimdad.agypocket.ui.session

import io.github.androidimdad.agypocket.chat.ChatSupport
import io.github.androidimdad.agypocket.protocol.SessionState
import io.github.androidimdad.agypocket.ui.session.SessionView.Layout
import io.github.androidimdad.agypocket.ui.session.SessionView.Mode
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
    fun stopShowsOnlyWhileAgyWorks() {
        assertTrue(SessionView.showsStop(SessionState.WORKING))
        SessionState.entries.filter { it != SessionState.WORKING }.forEach { assertFalse(it.name, SessionView.showsStop(it)) }
        assertFalse(SessionView.showsStop(null))
    }
}
