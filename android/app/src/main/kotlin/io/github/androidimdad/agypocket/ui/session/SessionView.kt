package io.github.androidimdad.agypocket.ui.session

import io.github.androidimdad.agypocket.chat.ChatSupport
import io.github.androidimdad.agypocket.protocol.SessionState

/** Which view of a session shows, kept free of Compose so it runs on the JVM in unit tests. */
object SessionView {
    enum class Mode {
        /** The conversation as a chat, with the open card as its newest bubble. */
        CHAT,

        /** The terminal mirror, with the card above it (the M1 to M3 layout). */
        TERMINAL,
    }

    /**
     * What the screen shows: the [mode], whether the top bar offers the chat/terminal
     * toggle, and whether the "update agy-pocket on this Mac" hint shows.
     */
    data class Layout(val mode: Mode, val showsToggle: Boolean, val showsUpdateHint: Boolean)

    /**
     * The layout for a Mac with [support], when the user picked [chosen] (chat unless they
     * switched). A Mac from before M4 sends no chat, so it gets the terminal only, without
     * the toggle, and the hint. Until the Mac's first `welcome` it is not known yet: the
     * user's pick shows, and the hint waits, so it does not flash up for a Mac that has
     * the chat.
     */
    fun layout(support: ChatSupport, chosen: Mode): Layout = when (support) {
        ChatSupport.NO -> Layout(Mode.TERMINAL, showsToggle = false, showsUpdateHint = true)
        ChatSupport.YES, ChatSupport.UNKNOWN -> Layout(chosen, showsToggle = true, showsUpdateHint = false)
    }

    /** Whether the chat's reply bar offers Stop, which sends Esc (agy's interrupt). */
    fun showsStop(state: SessionState?): Boolean = state == SessionState.WORKING
}
