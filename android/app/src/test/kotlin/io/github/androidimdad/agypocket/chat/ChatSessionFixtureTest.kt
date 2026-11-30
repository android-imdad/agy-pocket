package io.github.androidimdad.agypocket.chat

import io.github.androidimdad.agypocket.chat.MdBlock.CodeBlock
import io.github.androidimdad.agypocket.chat.MdBlock.ListItem
import io.github.androidimdad.agypocket.chat.MdBlock.Paragraph
import io.github.androidimdad.agypocket.protocol.ChatMessage
import io.github.androidimdad.agypocket.protocol.ChatSnapshot
import io.github.androidimdad.agypocket.protocol.ProtocolJson
import io.github.androidimdad.agypocket.protocol.ToolStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The chat a phone gets for the chat-session fixture (agy 1.5.20, three turns), as the Mac
 * code builds it: src/test/resources/chat-session-snapshot.json, made by
 * `cargo run -p agy-pocket-core --example chat_snapshot -- fixtures/agy-1.5.20/chat-session`
 * in mac/. Decoded, assembled and parsed the way the app does it.
 */
class ChatSessionFixtureTest {
    private val chat: Chat by lazy {
        val text = checkNotNull(javaClass.classLoader?.getResource("chat-session-snapshot.json")) { "fixture" }.readText()
        val state = ChatState()
        text.lines().filter { it.isNotBlank() }.forEach { line ->
            state.apply(ProtocolJson.decodeServer(line) as ChatSnapshot)
        }
        state.chat
    }

    private fun agent(id: Long) = Markdown.parse((chat.messages.single { it.id == id } as ChatMessage.Agent).text)

    private fun spans(text: MdText, style: MdStyle) = text.spans.filter { it.style == style }.map { text.text.substring(it.start, it.end) }

    @Test
    fun theWholeChatArrives() {
        assertTrue(chat.loaded)
        assertEquals(false, chat.trimmed)
        assertEquals(
            listOf("user", "agent", "user", "tool", "agent", "user", "agent"),
            chat.messages.map { it::class.simpleName!!.lowercase() },
        )
        assertEquals((1L..7L).toList(), chat.messages.map { it.id })
        assertTrue(chat.messages.none { it.trimmed })
    }

    @Test
    fun turnOneHasThreeParagraphsBoldTermsThreeBulletsAndACodeBlock() {
        val blocks = agent(2)
        assertEquals(
            listOf(Paragraph::class, Paragraph::class, Paragraph::class, ListItem::class, ListItem::class, ListItem::class, CodeBlock::class),
            blocks.map { it::class },
        )
        val paragraphs = blocks.filterIsInstance<Paragraph>().map { it.content }
        assertTrue(paragraphs[0].text.startsWith("A pseudo-terminal (PTY) is a virtual device pair"))
        // A paragraph is one line: the Mac joined the rows agy wrapped.
        assertTrue(paragraphs.none { '\n' in it.text })
        val bold = paragraphs.flatMap { spans(it, MdStyle.BOLD) }
        assertTrue(
            bold.toString(),
            bold.containsAll(listOf("pseudo-terminal", "PTY", "operating system kernel", "TTY", "master", "slave", "line discipline", "job control")),
        )
        assertEquals(listOf("SIGINT", "Ctrl+C"), spans(paragraphs[1], MdStyle.CODE))
        assertEquals(listOf("isatty()", "SIGWINCH"), spans(paragraphs[2], MdStyle.CODE))

        val items = blocks.filterIsInstance<ListItem>()
        assertTrue(items.all { it.depth == 0 && it.marker == "-" })
        assertEquals(listOf("Terminal emulators", "Remote login services", "Terminal multiplexers and automation tools"), items.map { spans(it.content, MdStyle.BOLD).first() })
        assertTrue(items[0].content.text.endsWith("a local shell to the slave side."))

        assertEquals(CodeBlock(listOf("tty", "ls -l \"$(tty)\"", "stty size")), blocks.last())
    }

    @Test
    fun turnTwoIsACollapsedToolRowThenFourBullets() {
        assertEquals(ChatMessage.Tool(4, "Bash", "ls -la", ToolStatus.DONE, emptyList()), chat.messages[3])
        val blocks = agent(5)
        assertEquals(5, blocks.size)
        val intro = (blocks[0] as Paragraph).content
        assertEquals("ls -la lists 4 entries:", intro.text)
        assertEquals(listOf("ls -la"), spans(intro, MdStyle.CODE))
        assertEquals(listOf("4 entries"), spans(intro, MdStyle.BOLD))
        val items = blocks.drop(1).map { it as ListItem }
        assertEquals(4, items.size)
        assertEquals(listOf(". (current directory)", ".. (parent directory)", "notes.txt", "src"), items.map { it.content.text })
        assertEquals(listOf("."), spans(items[0].content, MdStyle.CODE))
        assertEquals(listOf(".."), spans(items[1].content, MdStyle.CODE))
    }

    @Test
    fun turnThreeIsTheNumbersOneToNinety() {
        assertEquals(listOf(Paragraph(MdText((1..90).joinToString("\n")))), agent(7))
    }

    @Test
    fun theCacheParsesOnlyTheMessageThatChanged() {
        val cache = ParseCache(Markdown::parse)
        val agents = chat.messages.filterIsInstance<ChatMessage.Agent>()
        agents.forEach { cache.get(it.id, it.text) }
        assertEquals(3, cache.parses)
        // Recomposing with the same chat parses nothing.
        agents.forEach { cache.get(it.id, it.text) }
        assertEquals(3, cache.parses)
        // A streaming update to the newest reply re-parses that one only.
        val grown = agents.last().text + "\n91"
        assertEquals(Markdown.parse(grown), cache.get(7, grown))
        agents.dropLast(1).forEach { cache.get(it.id, it.text) }
        assertEquals(4, cache.parses)
        cache.retain(setOf(5L, 7L))
        assertEquals(2, cache.size)
    }
}
