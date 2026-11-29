package io.github.androidimdad.agypocket.ui.session

import io.github.androidimdad.agypocket.protocol.Card

/**
 * Layout decisions for the session screen, kept free of Compose so they run on the JVM in
 * unit tests.
 *
 * The card gets priority over the terminal mirror: it may take up to [CARD_SHARE] of the
 * area the two share, and the mirror takes the rest. Budget for the target (a 360x640 dp
 * phone with a 3-button bar, the wrapped command card from the fixtures): the card and
 * mirror share 448 dp once the text row is hidden, so the card may use 313 dp; it needs
 * about 296 dp (8 outer + 16 inner padding, a 48 dp header with the details toggle, a
 * one-line summary, four 48 dp options and 4 dp gaps), so all four options show without
 * scrolling.
 */
object PromptLayout {
    /** Share of the card-and-mirror area the open card may take. */
    const val CARD_SHARE = 0.7f

    /** Option labels are clamped to this many lines until expanded. */
    const val OPTION_MAX_LINES = 2

    /** The summary is clamped to this many lines until the details are shown. */
    const val SUMMARY_MAX_LINES = 3

    /** Largest height the card may take, given the height the card and the mirror share. */
    fun cardMaxHeight(sharedHeight: Float): Float = sharedHeight * CARD_SHARE

    /**
     * Whether the free-text row shows. While a card with options is open the wrapper does
     * not type free text into agy (a digit would answer the card); the card's own write-in
     * field answers it. A card without options (agy asked for input in a way the parser did
     * not recognise) keeps the row so the user can still type.
     */
    fun showsTextRow(card: Card?): Boolean = card == null || card.options.isEmpty()

    /**
     * Whether the keys bar and the text row show. Not once the session is gone: it ended,
     * or the connected Mac does not list it (the screen says so instead). While the phone
     * is still connecting they stay, disabled, so the screen does not jump when the
     * session arrives.
     */
    fun showsInputControls(sessionRunning: Boolean, ended: Boolean, connected: Boolean): Boolean =
        sessionRunning || (!ended && !connected)

    /** Max lines for an option label: clamped unless the details are shown or it was long-pressed. */
    fun optionMaxLines(expanded: Boolean): Int = if (expanded) Int.MAX_VALUE else OPTION_MAX_LINES

    /** Whether the details toggle shows: there are detail rows, or some text was clamped. */
    fun showsDetailsToggle(card: Card, anythingClamped: Boolean): Boolean = card.detail.isNotEmpty() || anythingClamped
}
