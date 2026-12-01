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

    /** What the composer's one trailing button does. */
    enum class ComposerAction {
        /** Send the typed text (a filled Send). */
        SEND,

        /** Stop agy: sends Esc, agy's interrupt (a filled Stop). */
        STOP,

        /** Nothing to send and nothing to stop: a disabled Send. */
        SEND_DISABLED,
    }

    /**
     * The composer's trailing button. Send while there is text to send ([hasText]) and the
     * field takes it ([fieldOpen]: no card with options is open); otherwise Stop while agy
     * works, so an empty field never hides the way to interrupt agy; otherwise a disabled Send.
     */
    fun composerAction(hasText: Boolean, fieldOpen: Boolean, state: SessionState?): ComposerAction = when {
        fieldOpen && hasText -> ComposerAction.SEND
        state == SessionState.WORKING -> ComposerAction.STOP
        else -> ComposerAction.SEND_DISABLED
    }

    /** The colour of the status dot under the session's name in the top bar. */
    enum class Tone {
        /** agy is starting or working: primary, pulsing. */
        WORKING,

        /** A card waits for an answer: amber. */
        NEEDS_INPUT,

        /** A panel holds agy's keyboard (`/usage`, `/model`): tertiary. */
        PANEL,

        /** The turn ended and agy waits for the next prompt: green. */
        READY,

        /** Exiting, unknown, ended or not running: grey. */
        QUIET,
    }

    /**
     * The status dot's [Tone] for a session in [state] (null when it ended or is not running),
     * with a panel open ([panelOpen]) or not. A card waiting for an answer comes first.
     */
    fun tone(state: SessionState?, panelOpen: Boolean = false): Tone = when {
        state == SessionState.CARD -> Tone.NEEDS_INPUT
        panelOpen && state != null -> Tone.PANEL
        else -> when (state) {
            SessionState.STARTING, SessionState.WORKING -> Tone.WORKING
            SessionState.CARD -> Tone.NEEDS_INPUT
            SessionState.IDLE, SessionState.INTERRUPTED -> Tone.READY
            SessionState.EXIT_PENDING, SessionState.UNKNOWN, null -> Tone.QUIET
        }
    }
}
