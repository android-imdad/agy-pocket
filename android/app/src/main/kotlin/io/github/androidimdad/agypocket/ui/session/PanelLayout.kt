package io.github.androidimdad.agypocket.ui.session

import io.github.androidimdad.agypocket.protocol.Input
import io.github.androidimdad.agypocket.protocol.Panel

/**
 * How a panel's rows fit the phone, kept free of Compose so it runs on the JVM in unit tests.
 *
 * agy draws a panel for a terminal about 120 columns wide; a phone shows about 45 of them.
 * Text rows wrap. A bar of block characters (`[██████░░░░] 12.00%`) would wrap too, and
 * leave its number on the next line, so a bar is drawn shorter instead: its run of block
 * characters is sampled down until the row fits, which keeps the share of filled cells to
 * within one cell.
 */
object PanelLayout {
    /**
     * The card's buttons for [panel], in agy's order: each of its actions with the input it
     * sends. Only actions the Mac listed, named by their id; never a key of the phone's own.
     */
    fun actionInputs(panel: Panel): List<Pair<String, Input>> =
        panel.actions.map { it.label.ifBlank { it.id } to Input.PanelAction(it.id, panel.id) }

    /** The close button's label: what the hint row calls Esc, or [fallback] without one. */
    fun closeLabel(panel: Panel, fallback: String): String = panel.closeLabel?.takeIf { it.isNotBlank() } ?: fallback

    /** A run of block characters shorter than this is left alone (it is not a bar). */
    const val MIN_BAR = 8

    private fun isBlock(c: Char): Boolean = c in '▀'..'▟'

    /**
     * [row] fitted to [columns] cells of the monospace font: when it is wider and holds a bar
     * (the longest run of at least [MIN_BAR] block characters), that run is sampled down so
     * the row fits, but never below [MIN_BAR]. A block character takes [blockWidth] cells: the
     * font may lack them, and the fallback draws them wider. Other rows come back unchanged.
     */
    fun fitBar(row: String, columns: Float, blockWidth: Float = 1f): String {
        val blocks = row.count(::isBlock)
        if ((row.length - blocks) + blocks * blockWidth <= columns) return row
        var best: IntRange? = null
        var start = -1
        for (i in 0..row.length) {
            val block = i < row.length && isBlock(row[i])
            if (block && start < 0) start = i
            if (!block && start >= 0) {
                if (best == null || i - start > best.count()) best = start until i
                start = -1
            }
        }
        val run = best ?: return row
        if (run.count() < MIN_BAR) return row
        // The cells left for the bar once the rest of the row is drawn.
        val rest = (row.length - run.count()) + (blocks - run.count()) * blockWidth
        val length = maxOf(MIN_BAR, ((columns - rest) / blockWidth).toInt())
        if (length >= run.count()) return row
        val cells = row.substring(run.first, run.last + 1)
        // Each new cell takes the old cell under its centre.
        val sampled = buildString { repeat(length) { i -> append(cells[(2 * i + 1) * cells.length / (2 * length)]) } }
        return row.substring(0, run.first) + sampled + row.substring(run.last + 1)
    }
}
