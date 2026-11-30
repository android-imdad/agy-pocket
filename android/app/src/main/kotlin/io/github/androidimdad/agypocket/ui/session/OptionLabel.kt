package io.github.androidimdad.agypocket.ui.session

/**
 * Shortening of option labels that quote something, kept free of Compose so it runs on the
 * JVM in unit tests.
 *
 * agy's command card puts what tells two of its options apart after the quoted command:
 * "Yes, and always allow for commands that start with 'echo hi' (Persist to settings.json)"
 * writes a permanent rule, the same label with "in this conversation" does not. An end
 * ellipsis would cut that off on a small screen, so a label with a quoted segment shortens
 * only the text between the quotes, with the ellipsis inside them:
 * "... start with 'echo h…' (Persist to settings.json)". Text outside the quotes is never
 * shortened.
 */
object OptionLabel {
    const val ELLIPSIS = "…"

    /**
     * The characters between the opening and the closing quote of [label], or null when it
     * has no quoted segment. The opening quote is the first `'` that does not follow a letter
     * or digit, the closing quote the last `'` after it that is not followed by one, so the
     * quoted command may itself contain quotes, and an apostrophe inside a word ("don't") is
     * not taken for a quote. A single quote with no partner means there is no segment.
     */
    fun quotedSegment(label: String): IntRange? {
        val open = label.indices.firstOrNull { label[it] == '\'' && (it == 0 || !label[it - 1].isLetterOrDigit()) }
            ?: return null
        val close = label.indices.lastOrNull {
            it > open && label[it] == '\'' && (it == label.lastIndex || !label[it + 1].isLetterOrDigit())
        } ?: return null
        return open + 1 until close
    }

    /**
     * [label] with its quoted segment cut to the first [keep] characters (trailing spaces
     * dropped) and an ellipsis, the quotes and everything outside them unchanged. [label]
     * itself when [keep] covers the whole segment or there is no segment. A cut never splits
     * a surrogate pair.
     */
    fun shorten(label: String, keep: Int): String {
        val segment = quotedSegment(label) ?: return label
        val length = segment.last - segment.first + 1
        if (keep >= length) return label
        var end = segment.first + keep.coerceAtLeast(0)
        if (end > segment.first && Character.isHighSurrogate(label[end - 1])) end--
        return label.substring(0, segment.first) + label.substring(segment.first, end).trimEnd() + ELLIPSIS +
            label.substring(segment.last + 1)
    }

    /** What [fit] chose: the [text] to show, and whether it is [shortened] from the label. */
    data class Fitted(val text: String, val shortened: Boolean)

    /**
     * The longest form of [label] that [fits] accepts, shortening only its quoted segment.
     * The whole label when it fits; otherwise the longest [shorten] that fits, found by a
     * binary search over the number of characters kept. When not even `'…'` fits, `'…'`
     * anyway: the text outside the quotes is never dropped, and the caller lets it take the
     * lines it needs. Null when the label has no quoted segment (the caller clamps it).
     */
    fun fit(label: String, fits: (String) -> Boolean): Fitted? {
        val segment = quotedSegment(label) ?: return null
        val length = segment.last - segment.first + 1
        if (fits(label)) return Fitted(label, shortened = false)
        // Invariant: shorten(lo) fits (lo == -1: nothing known to fit), shorten(hi) does not.
        var lo = -1
        var hi = length
        while (hi - lo > 1) {
            val mid = (lo + hi) / 2
            if (fits(shorten(label, mid))) lo = mid else hi = mid
        }
        val text = shorten(label, lo.coerceAtLeast(0))
        return Fitted(text, shortened = text != label)
    }
}
