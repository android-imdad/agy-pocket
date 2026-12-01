package io.github.androidimdad.agypocket.ui.session

import io.github.androidimdad.agypocket.protocol.SlashCommand

/**
 * The reply box's `/` list, kept free of Compose so it runs on the JVM in unit tests.
 *
 * The commands are the ones agy ships with, as the Mac lists them in its `welcome`; the
 * user's own skills are never among them. A Mac without the list gives none, and the box
 * then offers nothing.
 */
object SlashSuggestions {
    /** The list is at most about this many rows tall; it scrolls beyond that. */
    const val MAX_VISIBLE_ROWS = 6

    /** Share of the reply box's area (the height above the keyboard) the list may take. */
    const val MAX_SHARE = 0.4f

    /**
     * How tall the list may be, in dp, with [availableDp] for the reply box and its list
     * and rows [rowDp] tall: [MAX_VISIBLE_ROWS] rows, but no more than [MAX_SHARE] of what
     * is there, so the box keeps its height on a short screen with the keyboard up.
     */
    fun maxListHeight(availableDp: Float, rowDp: Float): Float =
        minOf(rowDp * MAX_VISIBLE_ROWS, availableDp * MAX_SHARE)

    /**
     * The commands to offer while the box holds [text]: only while it starts with `/` and
     * has no whitespace yet (a space ends the command's name). Commands whose name starts
     * with what follows the slash come first, then those with an alias that does, then
     * those whose name merely contains it; each group keeps agy's order. Case is ignored.
     * Empty when nothing matches.
     */
    fun matching(text: String, commands: List<SlashCommand>): List<SlashCommand> {
        if (!text.startsWith("/") || text.any { it.isWhitespace() }) return emptyList()
        val typed = text.substring(1).lowercase()
        val byName = commands.filter { it.name.lowercase().startsWith(typed) }
        val byAlias = commands.filter { c -> c !in byName && c.aliases.any { it.lowercase().startsWith(typed) } }
        val inName = commands.filter { it !in byName && it !in byAlias && typed in it.name.lowercase() }
        return byName + byAlias + inName
    }

    /**
     * The box's text after picking [command]: `/name` and a space, the way agy completes a
     * command itself. agy runs `/usage ` on Enter (a recording shows it), and the space lets
     * the user type an argument straight away.
     */
    fun picked(command: SlashCommand): String = "/${command.name} "
}
