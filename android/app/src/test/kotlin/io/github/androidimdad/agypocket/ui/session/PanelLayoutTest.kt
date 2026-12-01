package io.github.androidimdad.agypocket.ui.session

import io.github.androidimdad.agypocket.protocol.Input
import io.github.androidimdad.agypocket.protocol.Panel
import io.github.androidimdad.agypocket.protocol.PanelAction
import org.junit.Assert.assertEquals
import org.junit.Test

class PanelLayoutTest {
    private val bar = "    [" + "█".repeat(10) + "░".repeat(40) + "] 20.00%"

    @Test
    fun aBarIsDrawnShorterSoItsNumberStaysOnItsRow() {
        assertEquals(63, bar.length)
        val fitted = PanelLayout.fitBar(bar, 45f)
        assertEquals(45, fitted.length)
        assertEquals("    [" + "█".repeat(6) + "░".repeat(26) + "] 20.00%", fitted)
    }

    @Test
    fun theShareOfFilledCellsStays() {
        for (filled in listOf(0, 2, 25, 48, 50)) {
            val row = "[" + "█".repeat(filled) + "░".repeat(50 - filled) + "] x"
            val cells = PanelLayout.fitBar(row, 28f).drop(1).takeWhile { it != ']' }
            assertEquals(row, 24, cells.length)
            val share = cells.count { it == '█' } / 24.0
            assertEquals(row, filled / 50.0, share, 1.0 / 24)
        }
    }

    @Test
    fun rowsThatFitAndRowsWithoutABarStayAsTheyAre() {
        assertEquals(bar, PanelLayout.fitBar(bar, 80f))
        val text = "  Models within this group: Model One, Model Two, Model Three, Model Four"
        assertEquals(text, PanelLayout.fitBar(text, 30f))
        // A short run of block characters is not a bar.
        assertEquals("  ▄▀▀▄ a long row of text that does not fit", PanelLayout.fitBar("  ▄▀▀▄ a long row of text that does not fit", 20f))
    }

    @Test
    fun aBarIsNeverShorterThanTheMinimum() {
        val fitted = PanelLayout.fitBar(bar, 10f)
        assertEquals("    [" + "█".repeat(2) + "░".repeat(6) + "] 20.00%", fitted)
        assertEquals(PanelLayout.MIN_BAR, fitted.count { it == '█' || it == '░' })
    }

    @Test
    fun widerBlockCharactersLeaveFewerCells() {
        // Block characters drawn 1.25 cells wide: 13 cells of text leave 32, room for 25 blocks.
        val fitted = PanelLayout.fitBar(bar, 45f, blockWidth = 1.25f)
        assertEquals("    [" + "█".repeat(5) + "░".repeat(20) + "] 20.00%", fitted)
        assertEquals(bar, PanelLayout.fitBar(bar, 76f, blockWidth = 1.25f))
    }

    private val review = Panel(
        id = "p2",
        title = "Action required (1 left)",
        hint = "Keyboard: ↑/↓ Navigate  y/n Approve/reject  shift+a Approve all  p Preview  ctrl+g open in editor  esc Done",
        actions = listOf(
            PanelAction("y", "Approve"),
            PanelAction("n", "Reject"),
            PanelAction("shift+a", "Approve all"),
            PanelAction("p", "Preview"),
        ),
        closeLabel = "Done",
    )

    @Test
    fun eachActionIsAButtonThatNamesItAndItsPanel() {
        assertEquals(
            listOf(
                "Approve" to Input.PanelAction("y", "p2"),
                "Reject" to Input.PanelAction("n", "p2"),
                "Approve all" to Input.PanelAction("shift+a", "p2"),
                "Preview" to Input.PanelAction("p", "p2"),
            ),
            PanelLayout.actionInputs(review),
        )
        // A panel without actions has none; one without a label shows its key.
        assertEquals(emptyList<Pair<String, Input>>(), PanelLayout.actionInputs(Panel(id = "p1")))
        assertEquals(
            listOf("enter" to Input.PanelAction("enter", "p3")),
            PanelLayout.actionInputs(Panel(id = "p3", actions = listOf(PanelAction("enter")))),
        )
    }

    @Test
    fun closeTakesAgysNameForEsc() {
        assertEquals("Done", PanelLayout.closeLabel(review, "Close"))
        assertEquals("Go Back", PanelLayout.closeLabel(Panel(closeLabel = "Go Back"), "Close"))
        // An older Mac sends no label.
        assertEquals("Close", PanelLayout.closeLabel(Panel(), "Close"))
        assertEquals("Close", PanelLayout.closeLabel(Panel(closeLabel = " "), "Close"))
    }
}
