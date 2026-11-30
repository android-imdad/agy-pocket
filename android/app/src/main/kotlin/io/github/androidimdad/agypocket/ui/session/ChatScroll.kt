package io.github.androidimdad.agypocket.ui.session

/**
 * The chat list's "follow the newest message" decisions, kept free of Compose so they run
 * on the JVM in unit tests.
 *
 * The list follows new messages and streaming updates while the user is at the bottom, or
 * within [NEAR_BOTTOM_DP] of it. Once they scroll up past that, it stays where they are
 * and offers "Jump to latest" instead.
 */
object ChatScroll {
    /** How close to the bottom still counts as at the bottom. */
    const val NEAR_BOTTOM_DP = 48

    /**
     * Where the end of the list is, from the list's layout: [totalItems] items, the last
     * visible one at [lastVisibleIndex] ending at [lastVisibleEnd] px, and the content area
     * ending at [contentEnd] px (both from the content's start, after the top padding).
     */
    data class Geometry(val totalItems: Int, val lastVisibleIndex: Int, val lastVisibleEnd: Int, val contentEnd: Int)

    /**
     * Pixels the list must still scroll to show its end: 0 at the bottom (or with nothing
     * to show), [Int.MAX_VALUE] while the last item is not even visible.
     */
    fun distanceToBottom(g: Geometry): Int = when {
        g.totalItems == 0 -> 0
        g.lastVisibleIndex < g.totalItems - 1 -> Int.MAX_VALUE
        else -> (g.lastVisibleEnd - g.contentEnd).coerceAtLeast(0)
    }

    /** Whether the user is at, or within [thresholdPx] of, the bottom. */
    fun isNearBottom(g: Geometry, thresholdPx: Int): Boolean = distanceToBottom(g) <= thresholdPx
}
