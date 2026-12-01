package io.github.androidimdad.agypocket.ui.session

import io.github.androidimdad.agypocket.protocol.ChatMessage

/**
 * The chat's rhythm and the look of its rows, kept free of Compose so they run on the JVM in
 * unit tests.
 *
 * The space between two rows depends on the pair, not on one gap for the whole list: a new
 * turn (the user's next prompt) gets the most room, agy's rows within a turn sit closer,
 * and a run of tool rows closer still.
 */
object ChatLayout {
    /** Side margin of the list. */
    const val GUTTER_DP = 20

    /** The chat's content is at most this wide, centred on wide screens. */
    const val MAX_WIDTH_DP = 720

    /** Before a user bubble that starts a new turn (and around a "Conversation cleared" line). */
    const val TURN_GAP_DP = 28

    /** After a user bubble. */
    const val AFTER_USER_DP = 16

    /** Between agy's rows in a turn. */
    const val IN_TURN_DP = 12

    /** Between consecutive tool rows. */
    const val TOOL_RUN_DP = 6

    /** What a row of the chat list is. */
    enum class Kind {
        USER,
        AGENT,
        TOOL,

        /** A notice, a gap or the "earlier messages are gone" line. */
        NOTICE,

        /** "Conversation cleared". */
        DIVIDER,

        /** The open prompt card. */
        CARD,

        /** A panel that holds agy's keyboard (`/usage`, `/model`). */
        PANEL,

        /** "agy is working" at the end of the list. */
        WORKING,
    }

    fun kindOf(message: ChatMessage): Kind = when (message) {
        is ChatMessage.User -> Kind.USER
        is ChatMessage.Agent -> Kind.AGENT
        is ChatMessage.Tool -> Kind.TOOL
        is ChatMessage.Divider -> Kind.DIVIDER
        is ChatMessage.Notice, is ChatMessage.Gap, is ChatMessage.Unknown -> Kind.NOTICE
    }

    /** The space above a [current] row that follows [previous] (null: it is the first row). */
    fun gapBefore(previous: Kind?, current: Kind): Int = when {
        previous == null -> 0
        previous == Kind.USER -> AFTER_USER_DP
        current == Kind.USER || current == Kind.DIVIDER || previous == Kind.DIVIDER -> TURN_GAP_DP
        previous == Kind.TOOL && current == Kind.TOOL -> TOOL_RUN_DP
        else -> IN_TURN_DP
    }

    /** Where a row goes: [gapDp] above it, and whether it starts with agy's name ([showsAgy]). */
    data class Placement(val gapDp: Int, val showsAgy: Boolean)

    /**
     * The placement of every row of [kinds], in order. agy's name shows once per turn, on
     * its first reply or tool row after the user's prompt (or after the start of the list or
     * a cleared conversation); notices, the card, a panel and the working line do not count.
     */
    fun place(kinds: List<Kind>): List<Placement> {
        var agyInTurn = false
        var previous: Kind? = null
        return kinds.map { kind ->
            if (kind == Kind.USER || kind == Kind.DIVIDER) agyInTurn = false
            val agy = kind == Kind.AGENT || kind == Kind.TOOL
            val placement = Placement(gapBefore(previous, kind), showsAgy = agy && !agyInTurn)
            if (agy) agyInTurn = true
            previous = kind
            placement
        }
    }

    /** Which glyph a tool row shows, from the tool's name. */
    enum class ToolType {
        /** Bash and other tools that run a command: `>_`. */
        COMMAND,

        /** Tools that create or change a file: a pencil. */
        FILE_EDIT,

        /** Other file tools (read, view, delete): a document. */
        FILE,

        /** agy's question tool: `?`. */
        QUESTION,

        /** Anything else: a generic tool. */
        OTHER,
    }

    private val COMMAND_WORDS = listOf("bash", "shell", "command", "terminal", "exec")
    private val COMMAND_NAMES = setOf("run", "sh", "zsh", "cmd")
    private val EDIT_WORDS = listOf("create", "edit", "write", "update", "patch", "replace", "insert", "append", "rename", "move")
    private val FILE_WORDS = listOf("read", "view", "delete", "remove", "file")

    fun toolType(name: String): ToolType {
        val n = name.trim().lowercase()
        return when {
            n.startsWith("question") || n.startsWith("ask") -> ToolType.QUESTION
            n in COMMAND_NAMES || COMMAND_WORDS.any { it in n } -> ToolType.COMMAND
            EDIT_WORDS.any { it in n } -> ToolType.FILE_EDIT
            FILE_WORDS.any { it in n } -> ToolType.FILE
            else -> ToolType.OTHER
        }
    }
}
