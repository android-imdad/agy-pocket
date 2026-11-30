package io.github.androidimdad.agypocket.ui.session

import io.github.androidimdad.agypocket.protocol.Card

/**
 * Layout decisions for the session screen, kept free of Compose so they run on the JVM in
 * unit tests.
 *
 * The card gets priority over the terminal mirror: it may take up to [CARD_SHARE] of the
 * area the two share, and the mirror takes the rest. On a 360x640 dp phone with a 3-button
 * bar the card and mirror share 448 dp once the text row is hidden, so the card may use
 * 313 dp. The wrapped command card from the fixtures needs about 400 dp at 360 dp wide
 * (12 dp outer and 14 dp inner margins, a 48 dp header with the details toggle, the
 * question, a two-line monospace summary, four options of 48 to 68 dp, 8 dp apart), so on
 * that phone it scrolls inside to show its last options; on a 360x800 dp phone it about
 * fits. In the chat view the card may take 85% of the list's height.
 *
 * Options 2 and 3 keep the text around their quoted command because only the command
 * shortens ([OptionLabel]). Option labels get 278 dp of width in the terminal view at
 * 360 dp (360 less 12 + 1 + 14 + 14 dp on each side) and 262 dp in the chat view, whose
 * gutter is 20 dp. There option 2 needs three lines even with the command cut to `'…'`,
 * and option 3 two; a label whose text outside the quotes needs three lines takes 68 dp,
 * and the card scrolls rather than hide that text.
 */
object PromptLayout {
    /** Share of the card-and-mirror area the open card may take. */
    const val CARD_SHARE = 0.7f

    /**
     * Option labels are clamped to this many lines until expanded. A label with a quoted
     * segment shortens that segment to fit instead ([OptionLabel]).
     */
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

    /**
     * Max lines for an option label: clamped unless the details are shown or it was
     * long-pressed. Never for a label with a quoted segment: [OptionLabel.fit] already
     * shortened the quote to fit, and when the text outside the quotes needs more lines it
     * gets them instead of being cut off.
     */
    fun optionMaxLines(expanded: Boolean, quoted: Boolean = false): Int =
        if (expanded || quoted) Int.MAX_VALUE else OPTION_MAX_LINES

    /** Whether the details toggle shows: there are detail rows, or some text was clamped. */
    fun showsDetailsToggle(card: Card, anythingClamped: Boolean): Boolean = card.detail.isNotEmpty() || anythingClamped
}
