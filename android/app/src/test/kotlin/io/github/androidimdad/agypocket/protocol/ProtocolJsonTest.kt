package io.github.androidimdad.agypocket.protocol

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * Round-trips every phone-link message type using the example JSON from PROTOCOL.md.
 *
 * Mac-to-phone examples: decode, check fields, re-encode, and compare the JSON trees.
 * Phone-to-Mac examples: build the message in Kotlin, encode, and compare the JSON tree
 * with the doc (that is what the daemon parses), then decode it back.
 */
class ProtocolJsonTest {
    private fun tree(text: String): JsonElement = Json.parseToJsonElement(text)

    private inline fun <reified T : ServerMessage> decodeAs(text: String): T {
        val message = ProtocolJson.decodeServer(text)
        assertTrue("expected ${T::class.simpleName}, got $message", message is T)
        return message as T
    }

    private fun assertServerRoundTrip(docJson: String, message: ServerMessage) {
        val encoded = ProtocolJson.encodeServer(message)
        assertEquals(tree(docJson), tree(encoded))
        assertEquals(message, ProtocolJson.decodeServer(encoded))
    }

    private fun assertClientRoundTrip(docJson: String, message: ClientMessage) {
        val encoded = ProtocolJson.encode(message)
        assertEquals(tree(docJson), tree(encoded))
        assertEquals(message, ProtocolJson.decodeClient(encoded))
    }

    // --- Phone to Mac ------------------------------------------------------

    @Test
    fun pair() {
        val doc = """{"type":"pair","v":1,"token":"Zm9vYmFyYmF6cXV4cXV1eHF1dXhxdXV4cXV1eHF1dXg","device_name":"Pixel 8"}"""
        assertClientRoundTrip(doc, PairRequest(1, "Zm9vYmFyYmF6cXV4cXV1eHF1dXhxdXV4cXV1eHF1dXg", "Pixel 8"))
    }

    @Test
    fun hello() {
        val doc = """{"type":"hello","v":1,"device_id":"d_3Jk9Qm2LxV8aPz1R","secret":"Q2hhbmdlIG1lIHRvIGEgcmVhbCAzMi1ieXRlIHNlY3JldCE","epoch":"e_Lw0q8Rk2","ack":41}"""
        assertClientRoundTrip(
            doc,
            Hello(1, "d_3Jk9Qm2LxV8aPz1R", "Q2hhbmdlIG1lIHRvIGEgcmVhbCAzMi1ieXRlIHNlY3JldCE", epoch = "e_Lw0q8Rk2", ack = 41),
        )
    }

    @Test
    fun helloBeforeTheFirstWelcomeOmitsEpochAndAck() {
        val encoded = ProtocolJson.encode(Hello(1, "d_1", "s"))
        assertEquals(tree("""{"type":"hello","v":1,"device_id":"d_1","secret":"s"}"""), tree(encoded))
    }

    @Test
    fun helloToStringRedactsTheSecret() {
        assertFalse("Q2hhbmdl" in Hello(1, "d_1", "Q2hhbmdl", "e", 1).toString())
    }

    @Test
    fun ack() {
        assertClientRoundTrip("""{"type":"ack","seq":57}""", Ack(57))
    }

    @Test
    fun subscribeAndUnsubscribe() {
        val id = "4f1c2b9a7e6d5c4b3a291807f6e5d4c3"
        assertClientRoundTrip("""{"type":"subscribe","session_id":"$id"}""", Subscribe(id))
        assertClientRoundTrip("""{"type":"unsubscribe","session_id":"$id"}""", Unsubscribe(id))
    }

    @Test
    fun subscribeWithTheChatView() {
        val id = "4f1c2b9a7e6d5c4b3a291807f6e5d4c3"
        assertClientRoundTrip("""{"type":"subscribe","session_id":"$id","chat":true}""", Subscribe(id, chat = true))
    }

    @Test
    fun inputOfEveryKind() {
        val id = "4f1c2b9a7e6d5c4b3a291807f6e5d4c3"
        assertClientRoundTrip(
            """{"type":"input","session_id":"$id","input":{"kind":"option","index":4,"card_id":"c3"}}""",
            InputMessage(id, Input.Option(4, cardId = "c3")),
        )
        assertClientRoundTrip(
            """{"type":"input","session_id":"$id","input":{"kind":"text","text":"Teal","submit":true,"card_id":"c4"}}""",
            InputMessage(id, Input.Text("Teal", submit = true, cardId = "c4")),
        )
        assertClientRoundTrip(
            """{"type":"input","session_id":"$id","input":{"kind":"text","text":"Explain the diff","submit":true}}""",
            InputMessage(id, Input.Text("Explain the diff", submit = true)),
        )
        // An option always carries its card: the Mac refuses one without (card_required).
        val encoded = ProtocolJson.encode(InputMessage(id, Input.Option(4, "c3")))
        assertTrue(encoded, "\"card_id\":\"c3\"" in encoded)
        assertClientRoundTrip(
            """{"type":"input","session_id":"$id","input":{"kind":"key","key":"shift-tab"}}""",
            InputMessage(id, Input.KeyPress(Key.SHIFT_TAB)),
        )
        // A panel's action, by the id the Mac gave it.
        assertClientRoundTrip(
            """{"type":"input","session_id":"$id","input":{"kind":"panel_action","action":"y","panel_id":"p2"}}""",
            InputMessage(id, Input.PanelAction("y", "p2")),
        )
    }

    @Test
    fun everyKeyNameMatchesTheSpec() {
        val expected = listOf(
            "enter", "esc", "up", "down", "left", "right", "tab", "shift-tab", "backspace", "ctrl-c", "page-up", "page-down",
        )
        val actual = Key.entries.map { key ->
            val encoded = ProtocolJson.encode(InputMessage("s", Input.KeyPress(key)))
            Regex(""""key":"([^"]+)"""").find(encoded)!!.groupValues[1]
        }
        assertEquals(expected, actual)
    }

    // --- Mac to phone ------------------------------------------------------

    @Test
    fun paired() {
        val doc = """{"type":"paired","device_id":"d_3Jk9Qm2LxV8aPz1R","device_secret":"Q2hhbmdlIG1lIHRvIGEgcmVhbCAzMi1ieXRlIHNlY3JldCE","mac_id":"m_7Hc2Wq9ZsK4bNy0T","mac_name":"Studio Mac"}"""
        val message = decodeAs<Paired>(doc)
        assertEquals("d_3Jk9Qm2LxV8aPz1R", message.deviceId)
        assertEquals("Q2hhbmdlIG1lIHRvIGEgcmVhbCAzMi1ieXRlIHNlY3JldCE", message.deviceSecret)
        assertEquals("m_7Hc2Wq9ZsK4bNy0T", message.macId)
        assertEquals("Studio Mac", message.macName)
        assertFalse(message.deviceSecret in message.toString())
        assertServerRoundTrip(doc, message)
    }

    @Test
    fun error() {
        val doc = """{"type":"error","code":"token_used","message":"this pairing code was already used"}"""
        val message = decodeAs<ErrorMessage>(doc)
        assertEquals(ErrorCodes.TOKEN_USED, message.code)
        assertEquals("this pairing code was already used", message.message)
        assertServerRoundTrip(doc, message)
    }

    @Test
    fun welcome() {
        val doc = """
            {
              "type": "welcome",
              "v": 1,
              "mac_id": "m_7Hc2Wq9ZsK4bNy0T",
              "mac_name": "Studio Mac",
              "addrs": ["192.168.1.20:47347", "100.101.102.103:47347"],
              "epoch": "e_Lw0q8Rk2",
              "last_seq": 57,
              "features": ["chat", "panel", "commands"],
              "commands": [
                {"name": "add-dir", "description": "Add a directory to the workspace"},
                {"name": "clear", "aliases": ["new"], "description": "Clear conversation and start a new one"},
                {"name": "usage", "aliases": ["quota"], "description": "View model quota usage"}
              ],
              "sessions": [
                {
                  "id": "4f1c2b9a7e6d5c4b3a291807f6e5d4c3",
                  "cwd": "/Users/me/src/shop",
                  "project": "shop",
                  "started_at": 1795955930322,
                  "state": "card",
                  "card": {"id": "c3", "kind": "command", "title": "Command", "question": "Run this command?",
                           "summary": "echo hello",
                           "detail": ["Requesting permission for:", "echo hello"],
                           "options": [{"index": 1, "label": "Yes, run command", "highlighted": true, "write_in": false},
                                       {"index": 4, "label": "No, cancel", "highlighted": false, "write_in": false}],
                           "write_in": false, "answer_open": false, "answer_text": null}
                }
              ]
            }
        """.trimIndent()
        val message = decodeAs<Welcome>(doc)
        assertEquals(listOf("192.168.1.20:47347", "100.101.102.103:47347"), message.addrs)
        assertEquals("e_Lw0q8Rk2", message.epoch)
        assertEquals(57L, message.lastSeq)
        assertEquals(listOf(FEATURE_CHAT, FEATURE_PANEL, FEATURE_COMMANDS), message.features)
        assertEquals(
            listOf(
                SlashCommand("add-dir", description = "Add a directory to the workspace"),
                SlashCommand("clear", listOf("new"), "Clear conversation and start a new one"),
                SlashCommand("usage", listOf("quota"), "View model quota usage"),
            ),
            message.commands,
        )
        val session = message.sessions.single()
        assertEquals("shop", session.project)
        assertEquals(1795955930322L, session.startedAt)
        assertEquals(SessionState.CARD, session.state)
        val card = session.card!!
        assertEquals(CardKind.COMMAND, card.kind)
        assertEquals(listOf("Requesting permission for:", "echo hello"), card.detail)
        assertEquals(CardOption(4, "No, cancel", highlighted = false, writeIn = false), card.options[1])
        assertTrue(card.options[0].highlighted)
        assertNull(card.answerText)
        assertServerRoundTrip(doc, message)
    }

    @Test
    fun sessionStarted() {
        val doc = """{"type":"session_started","seq":51,"session":{"id":"4f1c2b9a7e6d5c4b3a291807f6e5d4c3","cwd":"/Users/me/src/shop","project":"shop","started_at":1795955930322,"state":"starting","card":null}}"""
        val message = decodeAs<SessionStarted>(doc)
        assertEquals(51L, message.seq)
        assertEquals("4f1c2b9a7e6d5c4b3a291807f6e5d4c3", message.sessionId)
        assertEquals(SessionState.STARTING, message.session.state)
        assertNull(message.session.card)
        assertFalse(message.resumed)
        assertServerRoundTrip(doc, message)
    }

    @Test
    fun sessionStartedAfterADaemonRestartIsResumed() {
        val doc = """{"type":"session_started","seq":3,"resumed":true,"session":{"id":"9a8b7c6d5e4f30211f2e3d4c5b6a7980","cwd":"/Volumes/work/blog","project":"blog","started_at":1795955930322,"state":"card","card":{"id":"c3","kind":"command","title":"Command","question":"Run this command?","summary":"echo hello","detail":["Requesting permission for:","echo hello"],"options":[{"index":1,"label":"Yes, run command","highlighted":true,"write_in":false},{"index":4,"label":"No, cancel","highlighted":false,"write_in":false}],"write_in":false,"answer_open":false,"answer_text":null}}}"""
        val message = decodeAs<SessionStarted>(doc)
        assertTrue(message.resumed)
        assertEquals("c3", message.session.card!!.id)
        assertServerRoundTrip(doc, message)
    }

    @Test
    fun welcomeFromAnM1DaemonHasNoAddresses() {
        val message = decodeAs<Welcome>("""{"type":"welcome","v":1,"mac_id":"m","mac_name":"n","epoch":"e","last_seq":0,"sessions":[]}""")
        assertEquals(emptyList<String>(), message.addrs)
        // Nor features: a daemon from before M4 has no chat view.
        assertEquals(emptyList<String>(), message.features)
        // Nor commands, so the reply box offers none.
        assertEquals(emptyList<SlashCommand>(), message.commands)
    }

    @Test
    fun welcomeFeaturesKeepNamesThisAppDoesNotKnow() {
        val message = decodeAs<Welcome>("""{"type":"welcome","v":1,"mac_id":"m","mac_name":"n","epoch":"e","last_seq":0,"sessions":[],"features":["hologram","chat"]}""")
        assertEquals(listOf("hologram", FEATURE_CHAT), message.features)
        assertEquals(emptyList<String>(), decodeAs<Welcome>("""{"type":"welcome","mac_id":"m","mac_name":"n","epoch":"e","features":[]}""").features)
    }

    @Test
    fun unpairAndUnpaired() {
        assertClientRoundTrip("""{"type":"unpair"}""", Unpair)
        assertEquals(Unpaired, decodeAs<Unpaired>("""{"type":"unpaired"}"""))
        assertServerRoundTrip("""{"type":"unpaired"}""", Unpaired)
    }

    @Test
    fun aPanelOpensAndCloses() {
        val open = """{"type":"panel","session_id":"4f1c2b9a7e6d5c4b3a291807f6e5d4c3","panel":{"id":"p1","title":"Models & Quota","rows":["  Account: someone@example.com","","  Weekly Limit Remaining","    [██████████░░░░░░░░░░░░░░░░░░░░░░░░░░░░░░░░░░░░░░░░] 20.00%","    Refreshes in 2d 4h"],"hint":"↑/↓ Scroll · pgup/pgdown Page · ctrl+end Bottom · ctrl+home Top · esc Close","scroll":{"first":1,"last":27,"total":30},"close_label":"Close"}}"""
        val message = decodeAs<PanelMessage>(open)
        assertEquals("4f1c2b9a7e6d5c4b3a291807f6e5d4c3", message.sessionId)
        val panel = message.panel!!
        assertEquals("p1", panel.id)
        assertEquals("Close", panel.closeLabel)
        assertEquals(emptyList<PanelAction>(), panel.actions)
        assertEquals("Models & Quota", panel.title)
        assertEquals(5, panel.rows.size)
        assertTrue(panel.rows[3].endsWith("] 20.00%"))
        assertEquals(PanelScroll(1, 27, 30), panel.scroll)
        assertTrue(panel.hint.endsWith("esc Close"))
        assertServerRoundTrip(open, message)

        val review = """{"type":"panel","session_id":"4f1c2b9a7e6d5c4b3a291807f6e5d4c3","panel":{"id":"p2","title":"Action required (1 left)","rows":["› □ new implementation_plan.md   open  approve reject"],"hint":"Keyboard: ↑/↓ Navigate  y/n Approve/reject  shift+a Approve all  p Preview  ctrl+g open in editor  esc Done","actions":[{"id":"y","label":"Approve"},{"id":"n","label":"Reject"},{"id":"shift+a","label":"Approve all"},{"id":"p","label":"Preview"}],"close_label":"Done"}}"""
        val withActions = decodeAs<PanelMessage>(review).panel!!
        assertEquals(
            listOf(PanelAction("y", "Approve"), PanelAction("n", "Reject"), PanelAction("shift+a", "Approve all"), PanelAction("p", "Preview")),
            withActions.actions,
        )
        assertEquals("Done", withActions.closeLabel)
        assertServerRoundTrip(review, decodeAs<PanelMessage>(review))

        val closed = """{"type":"panel","session_id":"4f1c2b9a7e6d5c4b3a291807f6e5d4c3","panel":null}"""
        val gone = decodeAs<PanelMessage>(closed)
        assertNull(gone.panel)
        assertServerRoundTrip(closed, gone)
        // A panel that does not scroll leaves `scroll` out; unknown fields are skipped.
        val picker = decodeAs<PanelMessage>("""{"type":"panel","session_id":"s","panel":{"title":"Switch Model","rows":["> Model One"],"hint":"Keyboard: esc Go Back","colour":"x"}}""")
        assertNull(picker.panel!!.scroll)
        assertFalse("scroll" in ProtocolJson.encodeServer(picker))
    }

    @Test
    fun panelOpenNamesTheSession() {
        val doc = """{"type":"error","code":"panel_open","message":"an agy panel stayed open, so nothing was typed","session_id":"4f1c2b9a7e6d5c4b3a291807f6e5d4c3"}"""
        val message = decodeAs<ErrorMessage>(doc)
        assertEquals(ErrorCodes.PANEL_OPEN, message.code)
        assertEquals("4f1c2b9a7e6d5c4b3a291807f6e5d4c3", message.sessionId)
        assertServerRoundTrip(doc, message)
    }

    @Test
    fun panelStaleNamesTheSession() {
        val doc = """{"type":"error","code":"panel_stale","message":"this panel is no longer open on the Mac","session_id":"4f1c2b9a7e6d5c4b3a291807f6e5d4c3"}"""
        val message = decodeAs<ErrorMessage>(doc)
        assertEquals(ErrorCodes.PANEL_STALE, message.code)
        assertServerRoundTrip(doc, message)
    }

    @Test
    fun cardRequiredNamesTheSession() {
        val doc = """{"type":"error","code":"card_required","message":"an answer must name its card (card_id)","session_id":"4f1c2b9a7e6d5c4b3a291807f6e5d4c3"}"""
        val message = decodeAs<ErrorMessage>(doc)
        assertEquals(ErrorCodes.CARD_REQUIRED, message.code)
        assertEquals("4f1c2b9a7e6d5c4b3a291807f6e5d4c3", message.sessionId)
        assertNull(message.cardId)
        assertServerRoundTrip(doc, message)
    }

    @Test
    fun cardStaleNamesTheSessionAndCard() {
        val doc = """{"type":"error","code":"card_stale","message":"this card was already answered","session_id":"4f1c2b9a7e6d5c4b3a291807f6e5d4c3","card_id":"c3"}"""
        val message = decodeAs<ErrorMessage>(doc)
        assertEquals(ErrorCodes.CARD_STALE, message.code)
        assertEquals("4f1c2b9a7e6d5c4b3a291807f6e5d4c3", message.sessionId)
        assertEquals("c3", message.cardId)
        assertServerRoundTrip(doc, message)
    }

    @Test
    fun state() {
        val doc = """{"type":"state","seq":52,"session_id":"4f1c2b9a7e6d5c4b3a291807f6e5d4c3","state":"working"}"""
        val message = decodeAs<StateChanged>(doc)
        assertEquals(52L, message.seq)
        assertEquals(SessionState.WORKING, message.state)
        assertServerRoundTrip(doc, message)
    }

    @Test
    fun everyStateNameDecodes() {
        val names = mapOf(
            "starting" to SessionState.STARTING,
            "idle" to SessionState.IDLE,
            "working" to SessionState.WORKING,
            "card" to SessionState.CARD,
            "interrupted" to SessionState.INTERRUPTED,
            "exit_pending" to SessionState.EXIT_PENDING,
            "unknown" to SessionState.UNKNOWN,
        )
        names.forEach { (name, state) ->
            val message = decodeAs<StateChanged>("""{"type":"state","seq":1,"session_id":"s","state":"$name"}""")
            assertEquals(state, message.state)
        }
    }

    @Test
    fun card() {
        val doc = """
            {
              "type": "card", "seq": 53, "session_id": "4f1c2b9a7e6d5c4b3a291807f6e5d4c3",
              "card": {
                "id": "c4",
                "kind": "question",
                "title": "Question",
                "question": "Question 1/1: Which colour do you prefer?",
                "summary": "Question 1/1: Which colour do you prefer?",
                "detail": [],
                "options": [
                  {"index": 1, "label": "(Recommended) Blue", "highlighted": true, "write_in": false},
                  {"index": 2, "label": "Green", "highlighted": false, "write_in": false},
                  {"index": 3, "label": "Red", "highlighted": false, "write_in": false},
                  {"index": 4, "label": "Yellow", "highlighted": false, "write_in": false},
                  {"index": 5, "label": "Write-in...", "highlighted": false, "write_in": true}
                ],
                "write_in": true,
                "answer_open": false,
                "answer_text": null
              }
            }
        """.trimIndent()
        val message = decodeAs<CardOpened>(doc)
        assertEquals(53L, message.seq)
        assertEquals("c4", message.card.id)
        assertEquals(CardKind.QUESTION, message.card.kind)
        assertEquals(5, message.card.options.size)
        assertEquals("Question 1/1: Which colour do you prefer?", message.card.summary)
        assertTrue(message.card.writeIn)
        assertTrue(message.card.options.last().writeIn)
        assertServerRoundTrip(doc, message)
    }

    @Test
    fun cardResolved() {
        val doc = """{"type":"card_resolved","seq":54,"session_id":"4f1c2b9a7e6d5c4b3a291807f6e5d4c3","card_id":"c4"}"""
        val message = decodeAs<CardResolved>(doc)
        assertEquals("c4", message.cardId)
        assertServerRoundTrip(doc, message)
    }

    @Test
    fun finished() {
        val doc = """{"type":"finished","seq":55,"session_id":"4f1c2b9a7e6d5c4b3a291807f6e5d4c3"}"""
        val message = decodeAs<Finished>(doc)
        assertEquals(55L, message.seq)
        assertServerRoundTrip(doc, message)
    }

    @Test
    fun sessionEnded() {
        val doc = """{"type":"session_ended","seq":56,"session_id":"4f1c2b9a7e6d5c4b3a291807f6e5d4c3","exit_code":0}"""
        val message = decodeAs<SessionEnded>(doc)
        assertEquals(0, message.exitCode)
        assertServerRoundTrip(doc, message)

        val unknownExit = """{"type":"session_ended","seq":57,"session_id":"s","exit_code":null}"""
        assertServerRoundTrip(unknownExit, decodeAs<SessionEnded>(unknownExit))
    }

    @Test
    fun screen() {
        val doc = """
            {
              "type": "screen",
              "session_id": "4f1c2b9a7e6d5c4b3a291807f6e5d4c3",
              "cols": 120, "rows": 40,
              "cursor": {"row": 37, "col": 2, "visible": true},
              "alt_screen": true,
              "lines": [
                [{"t": "● ", "fg": "#cdcd00"}, {"t": "Bash", "fg": "#cdcd00", "b": true}, {"t": "(echo hello)", "fg": "#e5e5e5"}],
                [],
                [{"t": "> 1. Yes, run command", "fg": "#5c5cff"}]
              ]
            }
        """.trimIndent()
        val message = decodeAs<Screen>(doc)
        assertEquals(120, message.cols)
        assertEquals(40, message.rows)
        assertEquals(Cursor(37, 2, true), message.cursor)
        assertTrue(message.altScreen)
        assertEquals(ScreenRun(t = "Bash", fg = "#cdcd00", b = true), message.lines[0][1])
        assertTrue(message.lines[1].isEmpty())
        assertServerRoundTrip(doc, message)
    }

    @Test
    fun screenRunStyleFlagsRoundTripAndDefaultsStayOmitted() {
        val doc = """{"type":"screen","session_id":"s","cols":2,"rows":1,"cursor":{"row":0,"col":0,"visible":false},"alt_screen":false,"lines":[[{"t":"x","bg":"#000000","d":true,"i":true,"u":true,"inv":true}]]}"""
        val message = decodeAs<Screen>(doc)
        assertEquals(ScreenRun("x", bg = "#000000", d = true, i = true, u = true, inv = true), message.lines[0][0])
        assertServerRoundTrip(doc, message)
    }

    // --- Chat view ------------------------------------------------------------

    @Test
    fun chatSnapshot() {
        val doc = """
            {
              "type": "chat_snapshot", "session_id": "4f1c2b9a7e6d5c4b3a291807f6e5d4c3",
              "part": 0, "more": false, "trimmed": false,
              "messages": [
                {"id": 1, "kind": "user", "text": "Run `ls -la` in the terminal and tell me how many entries it lists."},
                {"id": 2, "kind": "tool", "name": "Bash", "args": "ls -la", "status": "done", "output": []},
                {"id": 3, "kind": "agent", "text": "`ls -la` lists **4 entries**:\n\n- `.` (current directory)\n- `..` (parent directory)\n- notes.txt\n- src"}
              ]
            }
        """.trimIndent()
        val message = decodeAs<ChatSnapshot>(doc)
        assertEquals("4f1c2b9a7e6d5c4b3a291807f6e5d4c3", message.sessionId)
        assertEquals(0, message.part)
        assertFalse(message.more)
        assertFalse(message.trimmed)
        assertEquals(
            listOf(
                ChatMessage.User(1, "Run `ls -la` in the terminal and tell me how many entries it lists."),
                ChatMessage.Tool(2, "Bash", "ls -la", ToolStatus.DONE, emptyList()),
                ChatMessage.Agent(3, "`ls -la` lists **4 entries**:\n\n- `.` (current directory)\n- `..` (parent directory)\n- notes.txt\n- src"),
            ),
            message.messages,
        )
        assertServerRoundTrip(doc, message)
    }

    @Test
    fun chatAppend() {
        val doc = """{"type":"chat_append","session_id":"4f1c2b9a7e6d5c4b3a291807f6e5d4c3","messages":[{"id":4,"kind":"user","text":"Thanks, now delete notes.txt"},{"id":5,"kind":"tool","name":"Bash","args":"rm notes.txt","status":"waiting","output":[]}]}"""
        val message = decodeAs<ChatAppend>(doc)
        assertEquals(
            listOf(ChatMessage.User(4, "Thanks, now delete notes.txt"), ChatMessage.Tool(5, "Bash", "rm notes.txt", ToolStatus.WAITING)),
            message.messages,
        )
        assertServerRoundTrip(doc, message)
    }

    @Test
    fun chatUpdate() {
        val doc = """{"type":"chat_update","session_id":"4f1c2b9a7e6d5c4b3a291807f6e5d4c3","message":{"id":5,"kind":"tool","name":"Bash","args":"rm notes.txt","status":"done","output":[]}}"""
        val message = decodeAs<ChatUpdate>(doc)
        assertEquals(ChatMessage.Tool(5, "Bash", "rm notes.txt", ToolStatus.DONE), message.message)
        assertServerRoundTrip(doc, message)
    }

    private fun chatOf(vararg messages: String): List<ChatMessage> =
        decodeAs<ChatAppend>("""{"type":"chat_append","session_id":"s","messages":[${messages.joinToString(",")}]}""").messages

    @Test
    fun moreMessageShapesFromTheSpec() {
        val doc = listOf(
            """{"id":6,"kind":"notice","text":"Interrupted · What should Antigravity CLI do instead?"}""",
            """{"id":7,"kind":"gap"}""",
            """{"id":8,"kind":"divider"}""",
            """{"id":9,"kind":"agent","text":"…the end of a very long reply","trimmed":true}""",
        )
        assertEquals(
            listOf(
                ChatMessage.Notice(6, "Interrupted · What should Antigravity CLI do instead?"),
                ChatMessage.Gap(7),
                ChatMessage.Divider(8),
                ChatMessage.Agent(9, "…the end of a very long reply", trimmed = true),
            ),
            chatOf(*doc.toTypedArray()),
        )
        // Each shape encodes back to what the Mac wrote: `trimmed` only when true.
        val frame = """{"type":"chat_append","session_id":"s","messages":[${doc.joinToString(",")}]}"""
        assertServerRoundTrip(frame, decodeAs<ChatAppend>(frame))
    }

    @Test
    fun everyToolStatusDecodesAndAnUnknownOneReadsAsDone() {
        val names = mapOf(
            "running" to ToolStatus.RUNNING,
            "waiting" to ToolStatus.WAITING,
            "done" to ToolStatus.DONE,
            "cancelled" to ToolStatus.CANCELLED,
            "failed" to ToolStatus.FAILED,
            "exploded" to ToolStatus.DONE,
        )
        names.forEach { (name, status) ->
            val tool = chatOf("""{"id":1,"kind":"tool","name":"Bash","args":"x","status":"$name","output":["a"]}""").single()
            assertEquals(name, ChatMessage.Tool(1, "Bash", "x", status, listOf("a")), tool)
        }
    }

    @Test
    fun anUnknownKindDecodesAsUnknownAndTheRestOfTheFrameStill() {
        val messages = chatOf(
            """{"id":1,"kind":"user","text":"hi"}""",
            """{"id":2,"kind":"hologram","text":"x","sparkle":true}""",
            """{"id":3,"text":"no kind at all"}""",
            """{"id":4,"kind":"gap"}""",
        )
        assertEquals(
            listOf(ChatMessage.User(1, "hi"), ChatMessage.Unknown(2, "hologram"), ChatMessage.Unknown(3, ""), ChatMessage.Gap(4)),
            messages,
        )
        val update = decodeAs<ChatUpdate>("""{"type":"chat_update","session_id":"s","message":{"id":2,"kind":"hologram"}}""")
        assertEquals(ChatMessage.Unknown(2, "hologram"), update.message)
    }

    @Test
    fun missingOptionalChatFieldsTakeTheirDefaults() {
        assertEquals(
            listOf(
                ChatMessage.User(1, ""),
                ChatMessage.Agent(2, ""),
                ChatMessage.Tool(3, "", "", ToolStatus.DONE, emptyList()),
                ChatMessage.Notice(4, ""),
                ChatMessage.Tool(5, "Read", "", ToolStatus.RUNNING, emptyList()),
            ),
            chatOf(
                """{"id":1,"kind":"user"}""",
                """{"id":2,"kind":"agent"}""",
                """{"id":3,"kind":"tool"}""",
                """{"id":4,"kind":"notice","text":null}""",
                """{"id":5,"kind":"tool","name":"Read","status":"running","output":null}""",
            ),
        )
        assertEquals(ChatSnapshot("s"), decodeAs<ChatSnapshot>("""{"type":"chat_snapshot","session_id":"s"}"""))
        assertEquals(ChatAppend("s"), decodeAs<ChatAppend>("""{"type":"chat_append","session_id":"s"}"""))
        val unknownFields = decodeAs<ChatSnapshot>("""{"type":"chat_snapshot","session_id":"s","part":2,"more":true,"trimmed":true,"messages":[],"later":1}""")
        assertEquals(ChatSnapshot("s", part = 2, more = true, trimmed = true), unknownFields)
    }

    @Test
    fun chatMessagesWithoutAnIdOrUpdatesWithoutAMessageAreMalformed() {
        listOf(
            """{"type":"chat_append","session_id":"s","messages":[{"kind":"user","text":"no id"}]}""",
            """{"type":"chat_update","session_id":"s"}""",
            """{"type":"chat_snapshot","messages":[]}""",
        ).forEach { frame ->
            try {
                ProtocolJson.decodeServer(frame)
                fail("expected ProtocolException for $frame")
            } catch (expected: ProtocolException) {
                // expected
            }
        }
    }

    // --- Robustness ---------------------------------------------------------

    @Test
    fun unknownTypesAreIgnored() {
        assertNull(ProtocolJson.decodeServer("""{"type":"telemetry","x":1}"""))
        // Local-link messages never reach the phone; they are unknown here too.
        assertNull(ProtocolJson.decodeServer("""{"type":"wrapper_hello","v":1}"""))
    }

    @Test
    fun unknownFieldsAreIgnored() {
        val message = decodeAs<Finished>("""{"type":"finished","seq":9,"session_id":"s","new_field":{"a":[1]}}""")
        assertEquals(Finished(9, "s"), message)
    }

    @Test
    fun unknownEnumValuesFallBackToUnknown() {
        assertEquals(SessionState.UNKNOWN, decodeAs<StateChanged>("""{"type":"state","seq":1,"session_id":"s","state":"dreaming"}""").state)
        val card = decodeAs<CardOpened>("""{"type":"card","seq":1,"session_id":"s","card":{"id":"c1","kind":"hologram"}}""").card
        assertEquals(CardKind.UNKNOWN, card.kind)
        assertTrue(card.options.isEmpty())
    }

    @Test
    fun malformedFramesThrow() {
        listOf(
            "not json",
            "[1,2]",
            """{"no_type":1}""",
            """{"type":7}""",
            """{"type":"state","session_id":"s"}""",
            """{"type":"ack_wrong","seq":"x"}""".replace("ack_wrong", "finished"),
        ).forEach { frame ->
            try {
                ProtocolJson.decodeServer(frame)
                fail("expected ProtocolException for $frame")
            } catch (expected: ProtocolException) {
                // expected
            }
        }
    }

    @Test
    fun framesOverOneMebibyteAreRejected() {
        val big = """{"type":"finished","seq":1,"session_id":"${"x".repeat(ProtocolJson.MAX_FRAME_BYTES)}"}"""
        try {
            ProtocolJson.decodeServer(big)
            fail("expected ProtocolException")
        } catch (expected: ProtocolException) {
            // expected
        }
        assertEquals(4, ProtocolJson.utf8Length("💻"))
        assertEquals(3, ProtocolJson.utf8Length("●"))
        assertEquals(2, ProtocolJson.utf8Length("é"))
    }
}
