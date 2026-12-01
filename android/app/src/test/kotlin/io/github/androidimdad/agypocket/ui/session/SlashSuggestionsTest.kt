package io.github.androidimdad.agypocket.ui.session

import io.github.androidimdad.agypocket.protocol.SlashCommand
import org.junit.Assert.assertEquals
import org.junit.Test

class SlashSuggestionsTest {
    // A few of agy's commands, in agy's order.
    private val commands = listOf(
        SlashCommand("add-dir", description = "Add a directory to the workspace"),
        SlashCommand("clear", listOf("new"), "Clear conversation and start a new one"),
        SlashCommand("model", description = "Set a model, or run a single prompt on another model"),
        SlashCommand("usage", listOf("quota"), "View model quota usage"),
        SlashCommand("agy-customizations", description = "Guide and reference for the Antigravity Customization System"),
    )

    private fun names(text: String) = SlashSuggestions.matching(text, commands).map { it.name }

    @Test
    fun aSlashAloneOffersEveryCommandInAgysOrder() {
        assertEquals(commands.map { it.name }, names("/"))
    }

    @Test
    fun nameStartsComeFirstThenAliasesThenNamesThatContainIt() {
        // "us": usage starts with it; agy-customizations has it inside.
        assertEquals(listOf("usage", "agy-customizations"), names("/us"))
        // "new" is clear's alias.
        assertEquals(listOf("clear"), names("/new"))
        // "mo": model starts with it, nothing else has it.
        assertEquals(listOf("model"), names("/mo"))
        // "a": add-dir and agy-... start with it; clear, usage and the rest contain it.
        assertEquals(listOf("add-dir", "agy-customizations", "clear", "usage"), names("/a"))
    }

    @Test
    fun caseIsIgnored() {
        assertEquals(listOf("usage", "agy-customizations"), names("/US"))
    }

    @Test
    fun theListIsOnlyForACommandsName() {
        assertEquals(emptyList<String>(), names(""))
        assertEquals(emptyList<String>(), names("hello /usage"))
        // A space ends the name: an argument follows.
        assertEquals(emptyList<String>(), names("/usage "))
        assertEquals(emptyList<String>(), names("/model gemini"))
        assertEquals(emptyList<String>(), names("/us\nage"))
        // Nothing matches.
        assertEquals(emptyList<String>(), names("/zzz"))
        // An old Mac sends no list.
        assertEquals(emptyList<SlashCommand>(), SlashSuggestions.matching("/", emptyList()))
    }

    @Test
    fun anExactNameStillShowsItsRow() {
        assertEquals(listOf("usage"), names("/usage"))
    }

    @Test
    fun pickingACommandLeavesTheSpaceAgysCompletionLeaves() {
        assertEquals("/usage ", SlashSuggestions.picked(commands[3]))
        // That text no longer shows the list.
        assertEquals(emptyList<String>(), names(SlashSuggestions.picked(commands[3])))
    }

    @Test
    fun theListIsSixRowsTallUnlessTheScreenIsShort() {
        // A tall screen: six rows of 52 dp.
        assertEquals(312f, SlashSuggestions.maxListHeight(availableDp = 1200f, rowDp = 52f), 0.01f)
        // A 360 dp phone with the keyboard up leaves about 380 dp: the list takes 40%.
        assertEquals(152f, SlashSuggestions.maxListHeight(availableDp = 380f, rowDp = 52f), 0.01f)
    }
}
