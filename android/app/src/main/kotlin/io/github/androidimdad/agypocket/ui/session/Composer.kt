package io.github.androidimdad.agypocket.ui.session

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import io.github.androidimdad.agypocket.R
import io.github.androidimdad.agypocket.protocol.Key
import io.github.androidimdad.agypocket.protocol.SessionState
import io.github.androidimdad.agypocket.protocol.SlashCommand
import io.github.androidimdad.agypocket.ui.session.SessionView.ComposerAction

/** The composer is this much wider than the chat's content, so it lines up on wide screens too. */
private val ComposerMaxWidth = (ChatLayout.MAX_WIDTH_DP + 16).dp

private val ComposerShape = RoundedCornerShape(24.dp)

/**
 * The chat's reply box: one floating container with the keys button, a field that grows to
 * six lines, and one action button ([SessionView.composerAction]): Send while there is
 * text, Stop (it sends Esc) while agy works, a disabled Send otherwise. The keys button
 * shows the keys as chips above it.
 *
 * [fieldOpen] follows [PromptLayout.showsTextRow]: while a card with options is open the
 * card takes the answer, so the field is disabled and says so, and the keys still work.
 *
 * While the text is a `/` and a command's start, agy's [commands] that match show above the
 * box ([SlashSuggestions]); a tap puts the command in the box. Back hides the list until the
 * text changes. While a panel holds agy's keyboard ([panelOpen]) a line above the box says
 * that Send closes it first, which is what the Mac does.
 */
@Composable
fun ChatComposer(
    enabled: Boolean,
    fieldOpen: Boolean,
    state: SessionState?,
    onSend: (String) -> Unit,
    onKey: (Key) -> Unit,
    modifier: Modifier = Modifier,
    commands: List<SlashCommand> = emptyList(),
    panelOpen: Boolean = false,
) {
    var keysOpen by rememberSaveable { mutableStateOf(false) }
    var field by rememberSaveable(stateSaver = TextFieldValue.Saver) { mutableStateOf(TextFieldValue()) }
    val text = field.text
    val focus = remember { FocusRequester() }
    val slash = rememberSlashList(text, commands, enabled && fieldOpen)
    val submit = {
        if (fieldOpen && text.isNotBlank()) {
            onSend(text)
            field = TextFieldValue()
        }
    }
    val scheme = MaterialTheme.colorScheme
    BoxWithConstraints(modifier.fillMaxWidth(), contentAlignment = Alignment.TopCenter) {
        val listMax = slashListMax(maxHeight)
        Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
            AnimatedVisibility(
                visible = keysOpen,
                enter = expandVertically(tween(MOTION_MS)) + fadeIn(tween(MOTION_MS)),
                exit = shrinkVertically(tween(MOTION_MS)) + fadeOut(tween(MOTION_MS)),
            ) {
                KeyChips(enabled = enabled, onKey = onKey)
            }
            SlashList(slash.shown, listMax) { command ->
                val picked = SlashSuggestions.picked(command)
                field = TextFieldValue(picked, TextRange(picked.length))
                focus.requestFocus()
            }
            if (panelOpen && fieldOpen) ComposerNote(stringResource(R.string.chat_panel_send_hint))
            ComposerBox {
                RoundButton(
                    icon = ChatGlyphs.Keyboard,
                    description = stringResource(if (keysOpen) R.string.chat_keys_hide else R.string.chat_keys_show),
                    container = if (keysOpen) scheme.secondaryContainer else scheme.surfaceContainerHighest,
                    content = if (keysOpen) scheme.onSecondaryContainer else scheme.onSurfaceVariant,
                    onClick = { keysOpen = !keysOpen },
                )
                ComposerField(
                    value = field,
                    onValueChange = { field = it },
                    placeholder = stringResource(if (fieldOpen) R.string.chat_reply_hint else R.string.chat_reply_hint_card),
                    enabled = enabled && fieldOpen,
                    singleLine = false,
                    onSubmit = null,
                    focus = focus,
                )
                when (SessionView.composerAction(hasText = text.isNotBlank(), fieldOpen = fieldOpen, state = state)) {
                    ComposerAction.SEND -> SendButton(enabled = enabled, onClick = submit)
                    ComposerAction.SEND_DISABLED -> SendButton(enabled = false, onClick = submit)
                    ComposerAction.STOP -> StopButton(enabled = enabled, onClick = { onKey(Key.ESC) })
                }
            }
        }
    }
}

/**
 * The terminal view's text row, in the composer's container: one line of text sent with
 * Enter, for prompts the chat cannot show. It offers agy's [commands] after a `/` too.
 */
@Composable
fun TerminalTextRow(
    enabled: Boolean,
    onSend: (String) -> Unit,
    modifier: Modifier = Modifier,
    commands: List<SlashCommand> = emptyList(),
) {
    var field by rememberSaveable(stateSaver = TextFieldValue.Saver) { mutableStateOf(TextFieldValue()) }
    val text = field.text
    val focus = remember { FocusRequester() }
    val slash = rememberSlashList(text, commands, enabled)
    val submit = {
        if (text.isNotEmpty()) {
            onSend(text)
            field = TextFieldValue()
        }
    }
    BoxWithConstraints(modifier.fillMaxWidth(), contentAlignment = Alignment.TopCenter) {
        val listMax = slashListMax(maxHeight)
        Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
            SlashList(slash.shown, listMax) { command ->
                val picked = SlashSuggestions.picked(command)
                field = TextFieldValue(picked, TextRange(picked.length))
                focus.requestFocus()
            }
            ComposerBox(contentPadding = PaddingValues(start = 6.dp)) {
                ComposerField(
                    value = field,
                    onValueChange = { field = it },
                    placeholder = stringResource(R.string.session_input_hint),
                    enabled = enabled,
                    singleLine = true,
                    onSubmit = submit,
                    focus = focus,
                )
                SendButton(enabled = enabled && text.isNotEmpty(), onClick = submit)
            }
        }
    }
}

/** The `/` list for a box: what it shows, after Back dismissed it or not. */
private class SlashListState(val shown: List<SlashCommand>)

/**
 * The commands to show for [text] ([SlashSuggestions.matching]) while [active]. Back hides
 * the list until the text changes, so it does not come back by itself.
 */
@Composable
private fun rememberSlashList(text: String, commands: List<SlashCommand>, active: Boolean): SlashListState {
    var dismissedAt by rememberSaveable { mutableStateOf<String?>(null) }
    val matching = remember(text, commands) { SlashSuggestions.matching(text, commands) }
    val shown = if (active && dismissedAt != text) matching else emptyList()
    BackHandler(enabled = shown.isNotEmpty()) { dismissedAt = text }
    return SlashListState(shown)
}

/** Height of one row of the `/` list: the name over its description. */
private val SlashRowHeight = 52.dp

/** The list's height cap with [available] for the box and its list ([SlashSuggestions.maxListHeight]). */
private fun slashListMax(available: Dp): Dp =
    if (available == Dp.Infinity) {
        SlashRowHeight * SlashSuggestions.MAX_VISIBLE_ROWS
    } else {
        SlashSuggestions.maxListHeight(available.value, SlashRowHeight.value).dp
    }

/**
 * agy's commands that match the box, above it: at most [maxHeight] tall (about
 * [SlashSuggestions.MAX_VISIBLE_ROWS] rows), scrolling beyond that. Each row has the command's name and its description on
 * one line; a tap picks it.
 */
@Composable
private fun SlashList(commands: List<SlashCommand>, maxHeight: Dp, onPick: (SlashCommand) -> Unit) {
    AnimatedVisibility(
        visible = commands.isNotEmpty(),
        enter = expandVertically(tween(MOTION_MS)) + fadeIn(tween(MOTION_MS)),
        exit = shrinkVertically(tween(MOTION_MS)) + fadeOut(tween(MOTION_MS)),
    ) {
        val scheme = MaterialTheme.colorScheme
        val shape = RoundedCornerShape(16.dp)
        // The last list keeps showing while it slides away.
        var last by remember { mutableStateOf(commands) }
        if (commands.isNotEmpty()) last = commands
        LazyColumn(
            Modifier
                .widthIn(max = ComposerMaxWidth)
                .fillMaxWidth()
                .padding(start = 12.dp, end = 12.dp, top = 4.dp)
                .heightIn(max = maxHeight)
                .background(scheme.surfaceContainerHigh, shape)
                .border(1.dp, scheme.outlineVariant, shape),
        ) {
            items(last, key = { it.name }) { command ->
                val description = stringResource(R.string.slash_row_description, command.name, command.description)
                Column(
                    Modifier
                        .fillMaxWidth()
                        .heightIn(min = SlashRowHeight)
                        .clickable(role = Role.Button, onClick = { onPick(command) })
                        .semantics(mergeDescendants = true) { contentDescription = description }
                        .padding(horizontal = 16.dp, vertical = 7.dp),
                    verticalArrangement = Arrangement.Center,
                ) {
                    Text(
                        "/${command.name}",
                        style = MaterialTheme.typography.bodyMedium,
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.Medium,
                        color = scheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        command.description,
                        style = MaterialTheme.typography.bodySmall,
                        color = scheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

/** A short note just above the reply box, with an info glyph. */
@Composable
private fun ComposerNote(text: String) {
    val scheme = MaterialTheme.colorScheme
    Row(
        Modifier
            .widthIn(max = ComposerMaxWidth)
            .fillMaxWidth()
            .padding(start = 24.dp, end = 24.dp, top = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(Icons.Outlined.Info, contentDescription = null, tint = scheme.onSurfaceVariant, modifier = Modifier.size(14.dp))
        Spacer(Modifier.width(6.dp))
        Text(text, style = MaterialTheme.typography.labelMedium, color = scheme.onSurfaceVariant)
    }
}

/** The floating container: 24 dp corners, 12 dp from the screen's edges. */
@Composable
private fun ComposerBox(
    modifier: Modifier = Modifier,
    contentPadding: PaddingValues = PaddingValues(),
    content: @Composable RowScope.() -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    Row(
        modifier
            .widthIn(max = ComposerMaxWidth)
            .fillMaxWidth()
            .padding(start = 12.dp, end = 12.dp, top = 4.dp, bottom = 12.dp)
            .background(scheme.surfaceContainerHigh, ComposerShape)
            .border(1.dp, scheme.outlineVariant, ComposerShape)
            .heightIn(min = 48.dp)
            .padding(contentPadding),
        verticalAlignment = Alignment.Bottom,
        content = content,
    )
}

/** A borderless field with a placeholder; [onSubmit] non-null makes Enter send. */
@Composable
private fun RowScope.ComposerField(
    value: TextFieldValue,
    onValueChange: (TextFieldValue) -> Unit,
    placeholder: String,
    enabled: Boolean,
    singleLine: Boolean,
    onSubmit: (() -> Unit)?,
    focus: FocusRequester,
) {
    val scheme = MaterialTheme.colorScheme
    val style = MaterialTheme.typography.bodyLarge
    BasicTextField(
        value = value,
        onValueChange = onValueChange,
        enabled = enabled,
        singleLine = singleLine,
        maxLines = if (singleLine) 1 else 6,
        textStyle = style.copy(color = if (enabled) scheme.onSurface else scheme.onSurface.copy(alpha = 0.38f)),
        cursorBrush = SolidColor(scheme.primary),
        keyboardOptions = if (onSubmit != null) KeyboardOptions(imeAction = ImeAction.Send) else KeyboardOptions.Default,
        keyboardActions = if (onSubmit != null) KeyboardActions(onSend = { onSubmit() }) else KeyboardActions.Default,
        modifier = Modifier.weight(1f).focusRequester(focus),
        decorationBox = { field ->
            // The padding is part of the field, so a tap anywhere in the row focuses it.
            Box(Modifier.padding(horizontal = 6.dp, vertical = 12.dp)) {
                if (value.text.isEmpty()) {
                    Text(
                        placeholder,
                        style = style,
                        color = scheme.onSurfaceVariant.copy(alpha = if (enabled) 1f else 0.6f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                field()
            }
        },
    )
}

/**
 * A 36 dp circle in a 48 dp touch target, so the container's edge sits 6 dp from the
 * circle. It shows [icon] tinted [content], or [glyph] when given.
 */
@Composable
private fun RoundButton(
    icon: ImageVector?,
    description: String,
    container: Color,
    content: Color,
    enabled: Boolean = true,
    onClick: () -> Unit,
    glyph: (@Composable () -> Unit)? = null,
) {
    Box(
        Modifier
            .size(48.dp)
            .clickable(
                interactionSource = null,
                indication = ripple(bounded = false, radius = 18.dp),
                enabled = enabled,
                role = Role.Button,
                onClick = onClick,
            )
            .semantics { contentDescription = description },
        contentAlignment = Alignment.Center,
    ) {
        Box(Modifier.size(36.dp).background(container, CircleShape), contentAlignment = Alignment.Center) {
            when {
                glyph != null -> glyph()
                icon != null -> Icon(icon, contentDescription = null, tint = content, modifier = Modifier.size(20.dp))
            }
        }
    }
}

@Composable
private fun SendButton(enabled: Boolean, onClick: () -> Unit) {
    val scheme = MaterialTheme.colorScheme
    RoundButton(
        icon = Icons.AutoMirrored.Filled.Send,
        description = stringResource(R.string.session_send),
        container = if (enabled) scheme.primary else scheme.onSurface.copy(alpha = 0.1f),
        content = if (enabled) scheme.onPrimary else scheme.onSurface.copy(alpha = 0.38f),
        enabled = enabled,
        onClick = onClick,
    )
}

/** Stop: a square on a filled circle. material-icons-core has no stop icon. */
@Composable
private fun StopButton(enabled: Boolean, onClick: () -> Unit) {
    val scheme = MaterialTheme.colorScheme
    val square = if (enabled) scheme.surface else scheme.onSurface.copy(alpha = 0.38f)
    RoundButton(
        icon = null,
        description = stringResource(R.string.chat_stop_description),
        container = if (enabled) scheme.onSurface else scheme.onSurface.copy(alpha = 0.1f),
        content = square,
        enabled = enabled,
        onClick = onClick,
        glyph = { Box(Modifier.size(12.dp).background(square, RoundedCornerShape(2.dp))) },
    )
}

private data class KeyButton(val key: Key, val label: Int, val description: Int)

private val KeyButtons = listOf(
    KeyButton(Key.ENTER, R.string.key_enter, R.string.key_enter_description),
    KeyButton(Key.ESC, R.string.key_esc, R.string.key_esc_description),
    KeyButton(Key.UP, R.string.key_up, R.string.key_up_description),
    KeyButton(Key.DOWN, R.string.key_down, R.string.key_down_description),
    KeyButton(Key.TAB, R.string.key_tab, R.string.key_tab_description),
    KeyButton(Key.SHIFT_TAB, R.string.key_shift_tab, R.string.key_shift_tab_description),
    KeyButton(Key.CTRL_C, R.string.key_ctrl_c, R.string.key_ctrl_c_description),
)

/**
 * The keys agy reads that a phone keyboard lacks, as small tonal chips that scroll
 * sideways. Each is 32 dp tall and 48 dp to touch.
 */
@Composable
fun KeyChips(enabled: Boolean, onKey: (Key) -> Unit, modifier: Modifier = Modifier) {
    val scheme = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(12.dp)
    Row(
        modifier
            .widthIn(max = ComposerMaxWidth)
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState())
            .padding(horizontal = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        KeyButtons.forEach { button ->
            val description = stringResource(button.description)
            Surface(
                onClick = { onKey(button.key) },
                enabled = enabled,
                shape = shape,
                color = if (enabled) scheme.surfaceContainerHighest else scheme.onSurface.copy(alpha = 0.08f),
                contentColor = if (enabled) scheme.onSurface else scheme.onSurface.copy(alpha = 0.38f),
                modifier = Modifier.semantics { contentDescription = description },
            ) {
                Box(
                    Modifier.height(32.dp).widthIn(min = 48.dp).padding(horizontal = 14.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(stringResource(button.label), style = MaterialTheme.typography.labelLarge, maxLines = 1)
                }
            }
        }
    }
}
