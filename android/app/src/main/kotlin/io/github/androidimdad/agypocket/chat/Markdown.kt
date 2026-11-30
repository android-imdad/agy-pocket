package io.github.androidimdad.agypocket.chat

/** How a span of [MdText] is drawn. */
enum class MdStyle { BOLD, CODE }

/** [style] over `text[start until end]`. */
data class MdSpan(val start: Int, val end: Int, val style: MdStyle)

/**
 * Inline text with its escapes resolved: [text] holds the characters as shown, with a hard
 * line break as `\n`, and [spans] mark the bold and code parts. The UI turns it into an
 * AnnotatedString; this type keeps the parser free of Compose.
 */
data class MdText(val text: String, val spans: List<MdSpan> = emptyList())

/** One block of an agy reply. */
sealed interface MdBlock {
    data class Paragraph(val content: MdText) : MdBlock

    /**
     * A list item. [depth] is 0 for a top-level item, 1 for one nested in it, and so on.
     * [marker] is `-` for a bullet, or the number with its dot (`1.`) as written.
     */
    data class ListItem(val depth: Int, val marker: String, val content: MdText) : MdBlock {
        val ordered: Boolean get() = marker != "-"
    }

    /** A fenced code block's lines, as written (no escapes). */
    data class CodeBlock(val lines: List<String>) : MdBlock
}

/**
 * Parses the Markdown subset the Mac writes for agy's replies (PROTOCOL.md, "Markdown in
 * `agent` text") and nothing more:
 *
 * - paragraphs, separated by a blank line; a single `\n` is a hard line break;
 * - `- ` and `1. ` list items, one per line, nested by indenting to the content column of
 *   the item above (2 spaces under `- `, 3 under `1. `); an indented line that is not an
 *   item is another line of the item above;
 * - code blocks fenced by three or more backticks; the fence closes at a line of at least
 *   as many backticks, or the end of the text (a reply still streaming);
 * - `**bold**` and `` `code` `` spans; a code span opened by n backticks closes at the next
 *   run of exactly n, and loses one space at each end when it has both;
 * - a backslash before ASCII punctuation stands for that character, so `\-`, `\#` and
 *   `1\.` at the start of a line are text, not a list item.
 *
 * There are no headings, links, images, tables or HTML: such text shows as written.
 */
object Markdown {
    private val ITEM = Regex("""^( *)(-|\d{1,9}\.)(?: +|$)(.*)$""")
    private val OPEN_FENCE = Regex("""^ {0,3}(`{3,})[^`]*$""")
    private val CLOSE_FENCE = Regex("""^ {0,3}(`{3,}) *$""")

    private class Item(val indent: Int, val content: Int)

    private class OpenItem(val depth: Int, val marker: String, val lines: MutableList<String>)

    fun parse(text: String): List<MdBlock> {
        val lines = text.split('\n')
        val blocks = ArrayList<MdBlock>()
        // The open list items, outermost first: where each marker sits and its content column.
        val stack = ArrayList<Item>()
        var paragraph: MutableList<String>? = null
        var item: OpenItem? = null

        fun flush() {
            paragraph?.let { blocks += MdBlock.Paragraph(inline(it)) }
            item?.let { blocks += MdBlock.ListItem(it.depth, it.marker, inline(it.lines)) }
            paragraph = null
            item = null
        }

        var i = 0
        while (i < lines.size) {
            val line = lines[i]
            val fence = OPEN_FENCE.matchEntire(line)
            if (fence != null) {
                flush()
                stack.clear()
                val length = fence.groupValues[1].length
                val code = ArrayList<String>()
                i++
                while (i < lines.size) {
                    val close = CLOSE_FENCE.matchEntire(lines[i])
                    if (close != null && close.groupValues[1].length >= length) break
                    code += lines[i]
                    i++
                }
                blocks += MdBlock.CodeBlock(code)
                i++ // the closing fence
                continue
            }
            if (line.isBlank()) {
                flush()
                stack.clear()
                i++
                continue
            }
            val match = ITEM.matchEntire(line)
            if (match != null) {
                flush()
                val indent = match.groupValues[1].length
                val marker = match.groupValues[2]
                // Close the items this one is not nested in.
                while (stack.isNotEmpty() && indent < stack.last().content) stack.removeAt(stack.lastIndex)
                val depth = stack.size
                stack += Item(indent, indent + marker.length + 1)
                item = OpenItem(depth, marker, mutableListOf(match.groupValues[3].trimStart(' ')))
                i++
                continue
            }
            val open = item
            if (open != null && line.startsWith(' ')) {
                // Another line of the item above, indented to its content column.
                open.lines += line.trimStart(' ')
                i++
                continue
            }
            if (item != null) {
                flush()
                stack.clear()
            }
            (paragraph ?: mutableListOf<String>().also { paragraph = it }) += line.trimStart(' ')
            i++
        }
        flush()
        return blocks
    }

    /** [lines] as one [MdText], joined by hard line breaks. Spans do not cross lines. */
    fun inline(lines: List<String>): MdText {
        val out = StringBuilder()
        val spans = ArrayList<MdSpan>()
        lines.forEachIndexed { index, line ->
            if (index > 0) out.append('\n')
            inlineLine(line, out, spans)
        }
        return MdText(out.toString(), spans)
    }

    private fun inlineLine(line: String, out: StringBuilder, spans: MutableList<MdSpan>) {
        var boldStart = -1
        // Spans recorded before an unclosed `**` opened stay put if it turns out to be text.
        var spansBeforeBold = 0
        var i = 0
        while (i < line.length) {
            val c = line[i]
            when {
                c == '\\' && i + 1 < line.length && isAsciiPunctuation(line[i + 1]) -> {
                    out.append(line[i + 1])
                    i += 2
                }
                c == '`' -> {
                    val run = runLength(line, i, '`')
                    val close = closingRun(line, i + run, run)
                    if (close < 0) {
                        out.append(line, i, i + run)
                    } else {
                        var code = line.substring(i + run, close)
                        if (code.length >= 2 && code.first() == ' ' && code.last() == ' ' && code.isNotBlank()) {
                            code = code.substring(1, code.length - 1)
                        }
                        val start = out.length
                        out.append(code)
                        if (code.isNotEmpty()) spans += MdSpan(start, out.length, MdStyle.CODE)
                    }
                    i = if (close < 0) i + run else close + run
                }
                c == '*' && i + 1 < line.length && line[i + 1] == '*' -> {
                    if (boldStart < 0) {
                        boldStart = out.length
                        spansBeforeBold = spans.size
                    } else {
                        if (out.length > boldStart) spans.add(spansBeforeBold, MdSpan(boldStart, out.length, MdStyle.BOLD))
                        boldStart = -1
                    }
                    i += 2
                }
                else -> {
                    out.append(c)
                    i++
                }
            }
        }
        if (boldStart >= 0) {
            // No closing `**` on this line: the opener was text.
            out.insert(boldStart, "**")
            for (k in spansBeforeBold until spans.size) {
                val s = spans[k]
                spans[k] = s.copy(start = s.start + 2, end = s.end + 2)
            }
        }
    }

    private fun runLength(line: String, from: Int, c: Char): Int {
        var n = 0
        while (from + n < line.length && line[from + n] == c) n++
        return n
    }

    /** Start of the next run of exactly [length] backticks at or after [from], or -1. */
    private fun closingRun(line: String, from: Int, length: Int): Int {
        var i = from
        while (i < line.length) {
            if (line[i] == '`') {
                val run = runLength(line, i, '`')
                if (run == length) return i
                i += run
            } else {
                i++
            }
        }
        return -1
    }

    /** CommonMark's ASCII punctuation: the characters a backslash escapes. */
    fun isAsciiPunctuation(c: Char): Boolean = c in '!'..'/' || c in ':'..'@' || c in '['..'`' || c in '{'..'~'
}
