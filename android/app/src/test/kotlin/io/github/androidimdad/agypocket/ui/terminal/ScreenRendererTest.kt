package io.github.androidimdad.agypocket.ui.terminal

import io.github.androidimdad.agypocket.protocol.Cursor
import io.github.androidimdad.agypocket.protocol.Screen
import io.github.androidimdad.agypocket.protocol.ScreenRun
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ScreenRendererTest {
    private val palette = TerminalPalette(foreground = 0xFFE5E5E5.toInt(), background = 0xFF1E1E1E.toInt())

    private fun screen(lines: List<List<ScreenRun>>, rows: Int = lines.size, cursor: Cursor = Cursor()) =
        Screen(sessionId = "s", cols = 20, rows = rows, cursor = cursor, lines = lines)

    @Test
    fun joinsRowsAndStylesRuns() {
        val rendered = ScreenRenderer.render(
            screen(
                listOf(
                    listOf(ScreenRun("● ", fg = "#cdcd00"), ScreenRun("Bash", fg = "#cdcd00", b = true), ScreenRun("(x)")),
                    emptyList(),
                    listOf(ScreenRun("> 1. Yes", fg = "#5c5cff", u = true, i = true)),
                ),
            ),
            palette,
        )
        assertEquals("● Bash(x)\n\n> 1. Yes", rendered.text)
        assertEquals(
            listOf(
                StyledRange(0, 2, 0xFFCDCD00.toInt(), null),
                StyledRange(2, 6, 0xFFCDCD00.toInt(), null, bold = true),
                StyledRange(11, 19, 0xFF5C5CFF.toInt(), null, italic = true, underline = true),
            ),
            rendered.ranges,
        )
    }

    @Test
    fun padsMissingRows() {
        val rendered = ScreenRenderer.render(screen(listOf(listOf(ScreenRun("a"))), rows = 3), palette)
        assertEquals("a\n\n", rendered.text)
        assertEquals(3, rendered.rows)
    }

    @Test
    fun inverseSwapsEffectiveColoursIncludingDefaults() {
        val rendered = ScreenRenderer.render(screen(listOf(listOf(ScreenRun("x", inv = true)))), palette)
        assertEquals(listOf(StyledRange(0, 1, palette.background, palette.foreground)), rendered.ranges)

        val coloured = ScreenRenderer.render(screen(listOf(listOf(ScreenRun("x", fg = "#ff0000", bg = "#0000ff", inv = true)))), palette)
        assertEquals(listOf(StyledRange(0, 1, 0xFF0000FF.toInt(), 0xFFFF0000.toInt())), coloured.ranges)
    }

    @Test
    fun dimLowersForegroundAlpha() {
        val rendered = ScreenRenderer.render(screen(listOf(listOf(ScreenRun("x", fg = "#ffffff", d = true)))), palette)
        assertEquals(0x99FFFFFF.toInt(), rendered.ranges.single().foreground)
    }

    @Test
    fun cursorPastTheTextPadsWithSpaces() {
        val rendered = ScreenRenderer.render(
            screen(listOf(listOf(ScreenRun("> "))), cursor = Cursor(row = 0, col = 4, visible = true)),
            palette,
        )
        assertEquals(">    ", rendered.text)
        assertEquals(StyledRange(4, 5, palette.background, palette.foreground), rendered.ranges.last())
    }

    @Test
    fun cursorCountsWideCharactersAsTwoColumns() {
        val rendered = ScreenRenderer.render(
            screen(listOf(listOf(ScreenRun("工a"))), cursor = Cursor(row = 0, col = 2, visible = true)),
            palette,
        )
        assertEquals("工a", rendered.text)
        assertEquals(StyledRange(1, 2, palette.background, palette.foreground), rendered.ranges.single())
    }

    @Test
    fun hiddenCursorIsNotDrawn() {
        val rendered = ScreenRenderer.render(
            screen(listOf(listOf(ScreenRun("abc"))), cursor = Cursor(row = 0, col = 1, visible = false)),
            palette,
        )
        assertTrue(rendered.ranges.isEmpty())
    }

    @Test
    fun parsesOnlyHashRrggbb() {
        assertEquals(0xFF12AB34.toInt(), ScreenRenderer.parseColor("#12ab34"))
        assertNull(ScreenRenderer.parseColor("12ab34"))
        assertNull(ScreenRenderer.parseColor("#12ab3"))
        assertNull(ScreenRenderer.parseColor("#zzzzzz"))
        assertNull(ScreenRenderer.parseColor(null))
    }

    @Test
    fun cellWidths() {
        assertEquals(1, ScreenRenderer.cellWidth('a'.code))
        assertEquals(2, ScreenRenderer.cellWidth('工'.code))
        assertEquals(2, ScreenRenderer.cellWidth(0x1F4BB)) // laptop emoji
        assertEquals(0, ScreenRenderer.cellWidth(0x0301)) // combining acute accent
    }
}
