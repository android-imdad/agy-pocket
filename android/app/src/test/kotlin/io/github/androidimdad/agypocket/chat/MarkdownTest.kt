package io.github.androidimdad.agypocket.chat

import io.github.androidimdad.agypocket.chat.MdBlock.CodeBlock
import io.github.androidimdad.agypocket.chat.MdBlock.ListItem
import io.github.androidimdad.agypocket.chat.MdBlock.Paragraph
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MarkdownTest {
    private fun plain(text: String) = MdText(text)

    private fun bold(text: MdText) = text.spans.filter { it.style == MdStyle.BOLD }.map { text.text.substring(it.start, it.end) }

    private fun code(text: MdText) = text.spans.filter { it.style == MdStyle.CODE }.map { text.text.substring(it.start, it.end) }

    @Test
    fun plainTextIsOneParagraph() {
        assertEquals(listOf(Paragraph(plain("Deleted hello.txt."))), Markdown.parse("Deleted hello.txt."))
        assertEquals(emptyList<MdBlock>(), Markdown.parse(""))
        assertEquals(emptyList<MdBlock>(), Markdown.parse("\n\n  \n"))
    }

    @Test
    fun blankLinesSeparateParagraphsAndASingleNewlineIsAHardBreak() {
        assertEquals(
            listOf(Paragraph(plain("one\ntwo")), Paragraph(plain("three"))),
            Markdown.parse("one\ntwo\n\nthree"),
        )
        // More than one blank line is still one break between paragraphs.
        assertEquals(listOf(Paragraph(plain("a")), Paragraph(plain("b"))), Markdown.parse("a\n\n\n\nb"))
    }

    @Test
    fun boldAndCodeSpans() {
        val p = (Markdown.parse("A **pseudo-terminal** (**PTY**) runs `ls -la`.").single() as Paragraph).content
        assertEquals("A pseudo-terminal (PTY) runs ls -la.", p.text)
        assertEquals(
            listOf(MdSpan(2, 17, MdStyle.BOLD), MdSpan(19, 22, MdStyle.BOLD), MdSpan(29, 35, MdStyle.CODE)),
            p.spans,
        )
    }

    @Test
    fun codeSpansWithBackticksInside() {
        // The Mac uses one more backtick than the longest run inside, and pads a span that
        // starts or ends with a backtick.
        assertEquals(listOf("a`b"), code(Markdown.inline(listOf("``a`b``"))))
        assertEquals(listOf("`x"), code(Markdown.inline(listOf("`` `x ``"))))
        assertEquals(listOf("x``"), code(Markdown.inline(listOf("``` x`` ```"))))
        assertEquals("run a`b now", Markdown.inline(listOf("run ``a`b`` now")).text)
        // A span of only spaces keeps them.
        assertEquals("  ", Markdown.inline(listOf("`  `")).text)
        // An unclosed run is text.
        assertEquals(MdText("`open"), Markdown.inline(listOf("`open")))
        assertEquals(MdText("``a`"), Markdown.inline(listOf("``a`")))
    }

    @Test
    fun noEscapesInsideCodeSpans() {
        val t = Markdown.inline(listOf("`a\\*b` and \\*c"))
        assertEquals("a\\*b and *c", t.text)
        assertEquals(listOf("a\\*b"), code(t))
    }

    @Test
    fun everyCharacterTheMacEscapes() {
        // `escape("a*b_c `d` [e](f) <g> & ~h | \\")` in mac/core/src/chat.rs.
        val written = "a\\*b\\_c \\`d\\` \\[e\\](f) \\<g\\> \\& \\~h \\| \\\\"
        assertEquals(listOf(Paragraph(plain("a*b_c `d` [e](f) <g> & ~h | \\"))), Markdown.parse(written))
        for (c in "\\`*_[]<>&~|") {
            assertEquals("$c", MdText("x${c}y"), Markdown.inline(listOf("x\\${c}y")))
        }
    }

    @Test
    fun lineStartEscapesAreTextNotBlocks() {
        val written = "\\# not a heading\n\\- not a list\n\\+ plus\n\\= equals\n2024\\. a year\n1\\) one\n1\\. first"
        assertEquals(
            listOf(Paragraph(plain("# not a heading\n- not a list\n+ plus\n= equals\n2024. a year\n1) one\n1. first"))),
            Markdown.parse(written),
        )
    }

    @Test
    fun aBackslashBeforeAnythingElseStays() {
        assertEquals(MdText("C:\\path a\\b \\ end\\"), Markdown.inline(listOf("C:\\path a\\b \\ end\\")))
        assertTrue(Markdown.isAsciiPunctuation('!') && Markdown.isAsciiPunctuation('~') && Markdown.isAsciiPunctuation('`'))
        assertFalse(Markdown.isAsciiPunctuation('a') || Markdown.isAsciiPunctuation(' ') || Markdown.isAsciiPunctuation('·'))
    }

    @Test
    fun anUnclosedBoldIsText() {
        assertEquals(MdText("**open"), Markdown.inline(listOf("**open")))
        val t = Markdown.inline(listOf("**a** and **b `c`"))
        assertEquals("a and **b c", t.text)
        assertEquals(listOf(MdSpan(0, 1, MdStyle.BOLD), MdSpan(10, 11, MdStyle.CODE)), t.spans)
        // Bold does not cross a line break.
        assertEquals(MdText("**a\nb**"), Markdown.inline(listOf("**a", "b**")))
        // Escaped stars inside bold.
        assertEquals(listOf("2*3"), bold(Markdown.inline(listOf("**2\\*3** = 6"))))
    }

    @Test
    fun listsAndNesting() {
        // What the Mac writes for bullets, a nested bullet, a numbered list, a code block.
        val written = "A **pseudo-terminal** (**PTY**) runs `ls -la`.\n\n" +
            "- Terminal emulators, which connect a graphical window to the master side of the pair.\n" +
            "- SSH\n  - nested\n\n" +
            "1. first\n2. second\n\n" +
            "```\ntty\n\n  indented\n```\n\n" +
            "After."
        val blocks = Markdown.parse(written)
        assertEquals(8, blocks.size)
        assertEquals(
            listOf(
                ListItem(0, "-", plain("Terminal emulators, which connect a graphical window to the master side of the pair.")),
                ListItem(0, "-", plain("SSH")),
                ListItem(1, "-", plain("nested")),
                ListItem(0, "1.", plain("first")),
                ListItem(0, "2.", plain("second")),
                CodeBlock(listOf("tty", "", "  indented")),
                Paragraph(plain("After.")),
            ),
            blocks.drop(1),
        )
        assertTrue((blocks[4] as ListItem).ordered)
        assertFalse((blocks[1] as ListItem).ordered)
    }

    @Test
    fun nestedIndentationFollowsTheMarkerWidth() {
        val blocks = Markdown.parse("1. one\n   - under one\n     - deeper\n   - again\n10. ten\n    1. under ten\n- back")
        assertEquals(
            listOf(0 to "1.", 1 to "-", 2 to "-", 1 to "-", 0 to "10.", 1 to "1.", 0 to "-"),
            blocks.map { (it as ListItem).depth to it.marker },
        )
    }

    @Test
    fun anIndentedLineIsAnotherLineOfTheItemAbove() {
        assertEquals(
            listOf(
                ListItem(0, "-", plain("first\nits second line")),
                ListItem(1, "-", plain("nested\nunder nested")),
                ListItem(0, "-", plain("next")),
            ),
            Markdown.parse("- first\n  its second line\n  - nested\n    under nested\n- next"),
        )
        // A line at column 0 ends the list.
        assertEquals(
            listOf(ListItem(0, "-", plain("item")), Paragraph(plain("text"))),
            Markdown.parse("- item\ntext"),
        )
    }

    @Test
    fun fencesLongerThanThreeBackticks() {
        assertEquals(
            listOf(CodeBlock(listOf("```", "inner", "```")), Paragraph(plain("after"))),
            Markdown.parse("````\n```\ninner\n```\n````\n\nafter"),
        )
        // A closing fence may be longer than the opening one; code keeps its escapes.
        assertEquals(listOf(CodeBlock(listOf("a \\* b", "**not bold**"))), Markdown.parse("```\na \\* b\n**not bold**\n`````"))
        // A run of backticks followed by more backticks on the line is not a fence: here it is
        // the code span the Mac writes for "```".
        assertEquals(
            listOf(Paragraph(MdText("```", listOf(MdSpan(0, 3, MdStyle.CODE)))), Paragraph(plain("x"))),
            Markdown.parse("```` ``` ````\n\nx"),
        )
    }

    @Test
    fun anUnclosedFenceRunsToTheEnd() {
        // A reply still streaming.
        assertEquals(
            listOf(Paragraph(plain("Here:")), CodeBlock(listOf("tty", "ls"))),
            Markdown.parse("Here:\n\n```\ntty\nls"),
        )
    }

    @Test
    fun allPlainTextWithNumbersIsOneParagraph() {
        val numbers = (1..90).joinToString("\n")
        assertEquals(listOf(Paragraph(plain(numbers))), Markdown.parse(numbers))
    }
}
