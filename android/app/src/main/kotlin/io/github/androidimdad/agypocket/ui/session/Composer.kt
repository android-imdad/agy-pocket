package io.github.androidimdad.agypocket.ui.session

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
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.androidimdad.agypocket.R
import io.github.androidimdad.agypocket.protocol.Key
import io.github.androidimdad.agypocket.protocol.SessionState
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
 */
@Composable
fun ChatComposer(
    enabled: Boolean,
    fieldOpen: Boolean,
    state: SessionState?,
    onSend: (String) -> Unit,
    onKey: (Key) -> Unit,
    modifier: Modifier = Modifier,
) {
    var keysOpen by rememberSaveable { mutableStateOf(false) }
    var text by rememberSaveable { mutableStateOf("") }
    val submit = {
        if (fieldOpen && text.isNotBlank()) {
            onSend(text)
            text = ""
        }
    }
    val scheme = MaterialTheme.colorScheme
    Column(modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
        AnimatedVisibility(
            visible = keysOpen,
            enter = expandVertically(tween(MOTION_MS)) + fadeIn(tween(MOTION_MS)),
            exit = shrinkVertically(tween(MOTION_MS)) + fadeOut(tween(MOTION_MS)),
        ) {
            KeyChips(enabled = enabled, onKey = onKey)
        }
        ComposerBox {
            RoundButton(
                icon = ChatGlyphs.Keyboard,
                description = stringResource(if (keysOpen) R.string.chat_keys_hide else R.string.chat_keys_show),
                container = if (keysOpen) scheme.secondaryContainer else scheme.surfaceContainerHighest,
                content = if (keysOpen) scheme.onSecondaryContainer else scheme.onSurfaceVariant,
                onClick = { keysOpen = !keysOpen },
            )
            ComposerField(
                value = text,
                onValueChange = { text = it },
                placeholder = stringResource(if (fieldOpen) R.string.chat_reply_hint else R.string.chat_reply_hint_card),
                enabled = enabled && fieldOpen,
                singleLine = false,
                onSubmit = null,
            )
            when (SessionView.composerAction(hasText = text.isNotBlank(), fieldOpen = fieldOpen, state = state)) {
                ComposerAction.SEND -> SendButton(enabled = enabled, onClick = submit)
                ComposerAction.SEND_DISABLED -> SendButton(enabled = false, onClick = submit)
                ComposerAction.STOP -> StopButton(enabled = enabled, onClick = { onKey(Key.ESC) })
            }
        }
    }
}

/**
 * The terminal view's text row, in the composer's container: one line of text sent with
 * Enter, for prompts the chat cannot show.
 */
@Composable
fun TerminalTextRow(enabled: Boolean, onSend: (String) -> Unit, modifier: Modifier = Modifier) {
    var text by rememberSaveable { mutableStateOf("") }
    val submit = {
        if (text.isNotEmpty()) {
            onSend(text)
            text = ""
        }
    }
    Box(modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
        ComposerBox(contentPadding = PaddingValues(start = 6.dp)) {
            ComposerField(
                value = text,
                onValueChange = { text = it },
                placeholder = stringResource(R.string.session_input_hint),
                enabled = enabled,
                singleLine = true,
                onSubmit = submit,
            )
            SendButton(enabled = enabled && text.isNotEmpty(), onClick = submit)
        }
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
    value: String,
    onValueChange: (String) -> Unit,
    placeholder: String,
    enabled: Boolean,
    singleLine: Boolean,
    onSubmit: (() -> Unit)?,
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
        modifier = Modifier.weight(1f),
        decorationBox = { field ->
            // The padding is part of the field, so a tap anywhere in the row focuses it.
            Box(Modifier.padding(horizontal = 6.dp, vertical = 12.dp)) {
                if (value.isEmpty()) {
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
