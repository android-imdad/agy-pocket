package io.github.androidimdad.agypocket.ui.session

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OptionLabelTest {
    private val command = "echo hello from the phone > hello.txt"

    /** The four options of the `command-approval-wrapped` fixture card, as agy sends them. */
    private val yes = "Yes, run command"
    private val conversation = "Yes, and always allow in this conversation for commands that start with '$command'"
    private val persist = "Yes, and always allow for commands that start with '$command' (Persist to settings.json)"
    private val no = "No, cancel"

    private fun segmentOf(label: String): String? = OptionLabel.quotedSegment(label)?.let { label.substring(it.first, it.last + 1) }

    /**
     * Lines [text] takes when wrapped at spaces into [columns] characters a line: a model of
     * a narrow button, where the real one measures the text.
     */
    private fun lineCount(text: String, columns: Int): Int {
        var lines = 1
        var used = 0
        for (word in text.split(' ')) {
            val needed = if (used == 0) word.length else used + 1 + word.length
            if (needed <= columns || used == 0) {
                used = needed
            } else {
                lines++
                used = word.length
            }
        }
        return lines
    }

    private fun fitsIn(columns: Int): (String) -> Boolean = { lineCount(it, columns) <= PromptLayout.OPTION_MAX_LINES }

    @Test
    fun findsTheQuotedCommandInTheRealLabels() {
        assertNull(segmentOf(yes))
        assertEquals(command, segmentOf(conversation))
        assertEquals(command, segmentOf(persist))
        assertNull(segmentOf(no))
        // The number PromptCard puts in front changes nothing.
        assertEquals(command, segmentOf("3. $persist"))
    }

    @Test
    fun aLabelThatFitsIsShownWhole() {
        assertEquals(OptionLabel.Fitted(conversation, shortened = false), OptionLabel.fit(conversation) { true })
        assertEquals(OptionLabel.Fitted(persist, shortened = false), OptionLabel.fit(persist) { true })
    }

    @Test
    fun onlyTheQuotedPartIsShortened() {
        assertEquals(
            "Yes, and always allow for commands that start with 'echo hello fro…' (Persist to settings.json)",
            OptionLabel.shorten(persist, 14),
        )
        // A cut after a space drops the space before the ellipsis.
        assertEquals(
            "Yes, and always allow in this conversation for commands that start with 'echo…'",
            OptionLabel.shorten(conversation, 5),
        )
        assertEquals(persist, OptionLabel.shorten(persist, command.length))
        assertEquals(persist, OptionLabel.shorten(persist, command.length + 10))
    }

    @Test
    fun aLabelWithoutQuotesIsLeftToTheClamp() {
        assertNull(OptionLabel.quotedSegment(yes))
        assertEquals(yes, OptionLabel.shorten(yes, 0))
        assertNull(OptionLabel.fit(yes) { false })
        assertNull(OptionLabel.fit(no) { false })
    }

    @Test
    fun aLongCommandShortensToTheLongestFormThatFits() {
        val long = "git log --oneline --graph --decorate --all --since=2.weeks --author=someone -- src/main/kotlin"
        val label = "Yes, and always allow for commands that start with '$long' (Persist to settings.json)"
        val fits = { text: String -> text.length <= 100 }
        val fitted = OptionLabel.fit(label, fits)!!
        val longest = (long.length downTo 0).map { OptionLabel.shorten(label, it) }.first(fits)
        assertEquals(longest, fitted.text)
        assertTrue(fitted.shortened)
        assertTrue(fitted.text.startsWith("Yes, and always allow for commands that start with 'git log --oneline"))
        assertTrue(fitted.text.endsWith("…' (Persist to settings.json)"))
        assertTrue(fitted.text.length <= 100)
    }

    @Test
    fun theSearchMeasuresOnlyAFewTimes() {
        var calls = 0
        OptionLabel.fit(persist) {
            calls++
            it.length <= 80
        }
        // The whole label, then a binary search over the shorter keep lengths (0 to 36).
        assertTrue("measured $calls times", calls <= 7)
    }

    @Test
    fun anUnmatchedQuoteIsNoSegment() {
        assertNull(OptionLabel.quotedSegment("Yes, and always allow for commands that start with 'echo hi"))
        assertNull(OptionLabel.fit("Yes, and always allow for commands that start with 'echo hi") { false })
        // An apostrophe inside a word is not a quote, so prose is not shortened.
        assertNull(OptionLabel.quotedSegment("No, don't run it"))
        assertNull(OptionLabel.quotedSegment("Don't change it, it's fine"))
    }

    @Test
    fun quotesInsideTheCommandStayInTheSegment() {
        val label = "Yes, and always allow for commands that start with 'echo it's 'here'' (Persist to settings.json)"
        assertEquals("echo it's 'here'", segmentOf(label))
        // An apostrophe in the text after the command does not end the segment.
        assertEquals("echo", segmentOf("Yes, allow 'echo' (don't ask again)"))
    }

    @Test
    fun anEmptyQuotedSegmentHasNothingToShorten() {
        val label = "Yes, and always allow for commands that start with '' (Persist to settings.json)"
        assertEquals("", segmentOf(label))
        assertEquals(label, OptionLabel.shorten(label, 0))
        assertEquals(OptionLabel.Fitted(label, shortened = false), OptionLabel.fit(label) { false })
    }

    @Test
    fun whenNothingFitsTheQuoteBecomesAnEllipsisAndTheRestStays() {
        assertEquals(
            OptionLabel.Fitted("Yes, and always allow for commands that start with '…' (Persist to settings.json)", shortened = true),
            OptionLabel.fit(persist) { false },
        )
        assertEquals(
            OptionLabel.Fitted("Yes, and always allow in this conversation for commands that start with '…'", shortened = true),
            OptionLabel.fit(conversation) { false },
        )
    }

    @Test
    fun persistToSettingsSurvivesAtANarrowWidth() {
        // The label as PromptCard shows it. 46 characters a line is about a 360 dp phone.
        val label = "3. $persist"
        assertFalse(fitsIn(46)(label))
        val fitted = OptionLabel.fit(label, fitsIn(46))!!
        assertEquals("3. Yes, and always allow for commands that start with 'echo…' (Persist to settings.json)", fitted.text)
        assertTrue(fitted.shortened)
        assertEquals(2, lineCount(fitted.text, 46))
        // Narrower still, the command goes and the rest stays, on as many lines as it needs.
        val narrow = OptionLabel.fit(label, fitsIn(40))!!
        assertEquals("3. Yes, and always allow for commands that start with '…' (Persist to settings.json)", narrow.text)
        assertTrue(narrow.text.endsWith(" (Persist to settings.json)"))
    }

    @Test
    fun aCutNeverSplitsASurrogatePair() {
        val label = "Allow 'ab😀cd' always"
        assertEquals("Allow 'ab…' always", OptionLabel.shorten(label, 3))
        assertEquals("Allow 'ab😀…' always", OptionLabel.shorten(label, 4))
    }
}
