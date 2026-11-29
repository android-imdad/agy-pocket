package io.github.androidimdad.agypocket.ui.terminal

import io.github.androidimdad.agypocket.protocol.Screen
import io.github.androidimdad.agypocket.protocol.ScreenRun

/** Default terminal colours as ARGB ints. */
data class TerminalPalette(
    val foreground: Int = 0xFFE5E5E5.toInt(),
    val background: Int = 0xFF1E1E1E.toInt(),
)

/** A styled character range of [RenderedScreen.text]. Colours are ARGB; null bg means default. */
data class StyledRange(
    val start: Int,
    val end: Int,
    val foreground: Int,
    val background: Int?,
    val bold: Boolean = false,
    val italic: Boolean = false,
    val underline: Boolean = false,
)

/** A screen flattened to text (rows joined by '\n') plus style ranges, ready for a text view. */
data class RenderedScreen(
    val text: String,
    val ranges: List<StyledRange>,
    val cols: Int,
    val rows: Int,
)

/**
 * Turns a `screen` message into styled text without any Android types.
 *
 * Inverse swaps the effective foreground and background (defaults included), dim lowers
 * the foreground's alpha, and a visible cursor is drawn as an inverted cell (the line is
 * padded with spaces when the cursor sits past the trimmed text).
 */
object ScreenRenderer {
    private const val DIM_ALPHA = 0x99

    fun render(screen: Screen, palette: TerminalPalette = TerminalPalette()): RenderedScreen {
        val text = StringBuilder()
        val ranges = ArrayList<StyledRange>()
        val rows = screen.rows.coerceAtLeast(0)
        val cursor = screen.cursor
        for (row in 0 until rows) {
            val cursorCol = if (cursor.visible && cursor.row == row && cursor.col in 0 until screen.cols) cursor.col else -1
            var cursorOffset = -1
            var col = 0
            for (run in screen.lines.getOrNull(row).orEmpty()) {
                val start = text.length
                var i = 0
                while (i < run.t.length) {
                    val codePoint = run.t.codePointAt(i)
                    val width = cellWidth(codePoint)
                    if (cursorOffset < 0 && cursorCol >= 0 && cursorCol >= col && cursorCol < col + maxOf(width, 1)) {
                        cursorOffset = text.length
                    }
                    text.appendCodePoint(codePoint)
                    col += width
                    i += Character.charCount(codePoint)
                }
                styleOf(run, palette, start, text.length)?.let { ranges += it }
            }
            if (cursorCol >= 0 && cursorOffset < 0) {
                while (col < cursorCol) {
                    text.append(' ')
                    col++
                }
                cursorOffset = text.length
                text.append(' ')
            }
            if (cursorOffset >= 0) {
                val end = cursorOffset + Character.charCount(text.codePointAt(cursorOffset))
                ranges += StyledRange(cursorOffset, end, foreground = palette.background, background = palette.foreground)
            }
            if (row < rows - 1) text.append('\n')
        }
        return RenderedScreen(text.toString(), ranges, screen.cols, rows)
    }

    /** `#rrggbb` to opaque ARGB, or null when absent or malformed. */
    fun parseColor(hex: String?): Int? {
        if (hex == null || hex.length != 7 || hex[0] != '#') return null
        val rgb = hex.substring(1).toIntOrNull(16) ?: return null
        return (0xFF shl 24) or rgb
    }

    /** Terminal cell width of a code point: 0 for combining marks, 2 for wide CJK and emoji, else 1. */
    fun cellWidth(codePoint: Int): Int {
        if (codePoint == 0) return 0
        when (Character.getType(codePoint).toByte()) {
            Character.NON_SPACING_MARK, Character.ENCLOSING_MARK, Character.FORMAT -> return 0
        }
        if (codePoint == 0x200B) return 0
        return if (isWide(codePoint)) 2 else 1
    }

    private fun isWide(cp: Int): Boolean =
        cp in 0x1100..0x115F || cp in 0x2E80..0x303E || cp in 0x3041..0x33FF ||
            cp in 0x3400..0x4DBF || cp in 0x4E00..0x9FFF || cp in 0xA000..0xA4CF ||
            cp in 0xAC00..0xD7A3 || cp in 0xF900..0xFAFF || cp in 0xFE30..0xFE4F ||
            cp in 0xFF00..0xFF60 || cp in 0xFFE0..0xFFE6 || cp in 0x1F300..0x1F64F ||
            cp in 0x1F900..0x1F9FF || cp in 0x20000..0x2FFFD || cp in 0x30000..0x3FFFD

    private fun styleOf(run: ScreenRun, palette: TerminalPalette, start: Int, end: Int): StyledRange? {
        if (start == end) return null
        var foreground = parseColor(run.fg) ?: palette.foreground
        var background = parseColor(run.bg)
        if (run.inv) {
            val swapped = background ?: palette.background
            background = foreground
            foreground = swapped
        }
        if (run.d) foreground = (DIM_ALPHA shl 24) or (foreground and 0x00FFFFFF)
        val plain = foreground == palette.foreground && background == null && !run.b && !run.i && !run.u
        if (plain) return null
        return StyledRange(start, end, foreground, background, bold = run.b, italic = run.i, underline = run.u)
    }
}
