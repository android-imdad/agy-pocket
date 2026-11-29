package io.github.androidimdad.agypocket.hub

import io.github.androidimdad.agypocket.protocol.Card
import io.github.androidimdad.agypocket.protocol.Session

/** User-visible alerts for Mac events. Implemented with Android notifications. */
interface Notifier {
    fun newSession(macId: String, macName: String, session: Session)

    fun needsInput(macId: String, macName: String, session: Session, card: Card)

    fun cancelNeedsInput(macId: String, sessionId: String)

    /** The session ended: removes its alert, whatever its kind, and updates the Mac's summary. */
    fun sessionEnded(macId: String, sessionId: String)

    fun finished(macId: String, macName: String, session: Session)

    /** Cancels every "needs input" alert for [macId] whose session is not in [openCardSessions]. */
    fun retainNeedsInput(macId: String, openCardSessions: Set<String>)

    /** Cancels every alert for [macId] (the Mac was forgotten). */
    fun cancelAll(macId: String)
}
