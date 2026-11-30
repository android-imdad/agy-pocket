package io.github.androidimdad.agypocket.ui.session

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.text
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import io.github.androidimdad.agypocket.R
import io.github.androidimdad.agypocket.protocol.Card
import io.github.androidimdad.agypocket.protocol.CardKind
import io.github.androidimdad.agypocket.protocol.CardOption

private val OptionShape = RoundedCornerShape(12.dp)
private val CardShape = RoundedCornerShape(16.dp)

/**
 * The open prompt card: a header with the card's kind and a details toggle, the question,
 * the summary, one button per option (agy's highlighted option is filled, the others are
 * outlined), and a write-in field when the card has one.
 *
 * It is compact so every option of a long command card fits on a small phone: option
 * labels are clamped to [PromptLayout.OPTION_MAX_LINES] lines with an ellipsis, except that
 * a label with a quoted part (agy quotes the command in its "always allow" options)
 * shortens only that part ([OptionLabel]), and the full text shows with "Show details" (all
 * options) or a long press (that option).
 */
@Composable
fun PromptCard(
    card: Card,
    enabled: Boolean,
    onOption: (CardOption) -> Unit,
    onWriteIn: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    var showDetail by rememberSaveable(card.id) { mutableStateOf(false) }
    var expandedOption by rememberSaveable(card.id) { mutableStateOf<Int?>(null) }
    var answer by rememberSaveable(card.id) { mutableStateOf("") }
    // What the clamping cut off; the toggle also shows for cards without detail rows.
    var clamped by remember(card.id) { mutableStateOf(emptySet<String>()) }
    fun reportClamp(key: String, overflow: Boolean) {
        if (overflow != key in clamped) clamped = if (overflow) clamped + key else clamped - key
    }

    val scheme = MaterialTheme.colorScheme
    Surface(
        shape = CardShape,
        color = scheme.surfaceContainerLow,
        contentColor = scheme.onSurface,
        border = BorderStroke(1.dp, scheme.primary.copy(alpha = 0.4f)),
        modifier = modifier.fillMaxWidth(),
    ) {
        Column(Modifier.verticalScroll(rememberScrollState()).padding(14.dp)) {
            // The header: what kind of prompt this is, and the details toggle.
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                CardKindTile(card.kind)
                Spacer(Modifier.width(10.dp))
                Text(
                    card.title,
                    style = MaterialTheme.typography.labelLarge,
                    color = scheme.primary,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                if (PromptLayout.showsDetailsToggle(card, clamped.isNotEmpty())) {
                    TextButton(
                        onClick = { showDetail = !showDetail },
                        contentPadding = PaddingValues(horizontal = 8.dp),
                    ) {
                        Icon(
                            if (showDetail) Icons.Filled.KeyboardArrowUp else Icons.Filled.KeyboardArrowDown,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                        )
                        Spacer(Modifier.width(4.dp))
                        Text(stringResource(if (showDetail) R.string.card_hide_detail else R.string.card_show_detail))
                    }
                }
            }
            if (card.question.isNotBlank()) {
                Spacer(Modifier.height(6.dp))
                Text(card.question, style = MaterialTheme.typography.titleMedium)
            }
            // The summary names what is being approved: the command, the file, the folder.
            val summary = card.summary?.takeIf { it.isNotBlank() && it != card.question }
            if (summary != null) {
                val code = card.kind == CardKind.COMMAND || card.kind == CardKind.FILE || card.kind == CardKind.TRUST
                Spacer(Modifier.height(4.dp))
                Text(
                    summary,
                    style = MaterialTheme.typography.bodyMedium,
                    color = scheme.onSurfaceVariant,
                    fontFamily = if (code) FontFamily.Monospace else null,
                    maxLines = if (showDetail) Int.MAX_VALUE else PromptLayout.SUMMARY_MAX_LINES,
                    overflow = TextOverflow.Ellipsis,
                    // Measured only while clamped, so expanding does not hide the toggle.
                    onTextLayout = { if (!showDetail) reportClamp("summary", it.hasVisualOverflow) },
                )
            }
            if (showDetail && card.detail.isNotEmpty()) {
                Spacer(Modifier.height(8.dp))
                Column(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState())) {
                    card.detail.forEach { row ->
                        Text(
                            row,
                            fontFamily = FontFamily.Monospace,
                            style = MaterialTheme.typography.bodySmall,
                            color = scheme.onSurfaceVariant,
                            softWrap = false,
                        )
                    }
                }
            }
            if (card.options.isNotEmpty()) {
                Spacer(Modifier.height(14.dp))
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    card.options.forEach { option ->
                        val label = if (card.kind == CardKind.TRUST) option.label else "${option.index}. ${option.label}"
                        OptionButton(
                            label = label,
                            highlighted = option.highlighted,
                            expanded = showDetail || expandedOption == option.index,
                            enabled = enabled,
                            onClick = { onOption(option) },
                            onLongClick = { expandedOption = if (expandedOption == option.index) null else option.index },
                            onClamped = { reportClamp("option ${option.index}", it) },
                        )
                    }
                }
            }
            if (card.answerOpen) {
                Spacer(Modifier.height(10.dp))
                Text(
                    stringResource(R.string.card_answer_open, card.answerText.orEmpty()),
                    style = MaterialTheme.typography.bodySmall,
                    color = scheme.onSurfaceVariant,
                )
            }
            if (card.writeIn) {
                val send = {
                    if (answer.isNotBlank()) {
                        onWriteIn(answer)
                        answer = ""
                    }
                }
                Spacer(Modifier.height(12.dp))
                OutlinedTextField(
                    value = answer,
                    onValueChange = { answer = it },
                    label = { Text(stringResource(R.string.card_write_in_label)) },
                    enabled = enabled,
                    singleLine = true,
                    shape = OptionShape,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                    keyboardActions = KeyboardActions(onSend = { send() }),
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(Modifier.height(8.dp))
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    Button(onClick = send, enabled = enabled && answer.isNotBlank()) {
                        Text(stringResource(R.string.card_write_in_send))
                    }
                }
            }
        }
    }
}

/** What kind of prompt the card is, as a glyph on a small tinted tile. */
@Composable
private fun CardKindTile(kind: CardKind) {
    val scheme = MaterialTheme.colorScheme
    val icon = when (kind) {
        CardKind.COMMAND -> ChatGlyphs.Terminal
        CardKind.FILE -> Icons.Filled.Edit
        CardKind.QUESTION -> ChatGlyphs.Question
        CardKind.TRUST -> Icons.Filled.Lock
        CardKind.APPROVAL -> Icons.Filled.Check
        CardKind.UNKNOWN -> Icons.Outlined.Info
    }
    Box(
        Modifier.size(28.dp).background(scheme.primaryContainer, RoundedCornerShape(8.dp)),
        contentAlignment = Alignment.Center,
    ) {
        Icon(icon, contentDescription = null, tint = scheme.onPrimaryContainer, modifier = Modifier.size(16.dp))
    }
}

/**
 * One option: filled when agy highlights it, outlined otherwise. At least 48 dp tall (the
 * touch target), label clamped to two lines unless [expanded]. A label with a quoted
 * segment is not clamped: its quote shortens to the longest form whose label fits in two
 * lines at the button's width, measured with the label's own style ([OptionLabel.fit]), so
 * the text around the quote always shows. TalkBack reads the full label. A long press shows
 * the full label.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun OptionButton(
    label: String,
    highlighted: Boolean,
    expanded: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
    onClamped: (Boolean) -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val container = when {
        !highlighted -> scheme.surface.copy(alpha = 0f)
        enabled -> scheme.primary
        else -> scheme.onSurface.copy(alpha = 0.12f)
    }
    val content = when {
        !enabled -> scheme.onSurface.copy(alpha = 0.38f)
        highlighted -> scheme.onPrimary
        else -> scheme.onSurface
    }
    val border = if (highlighted) null else BorderStroke(1.dp, if (enabled) scheme.outlineVariant else scheme.onSurface.copy(alpha = 0.12f))
    Surface(
        shape = OptionShape,
        color = container,
        contentColor = content,
        border = border,
        modifier = Modifier
            .fillMaxWidth()
            .clip(OptionShape)
            .combinedClickable(
                enabled = enabled,
                role = Role.Button,
                onLongClickLabel = stringResource(R.string.card_option_full_text),
                onLongClick = onLongClick,
                onClick = onClick,
            ),
    ) {
        BoxWithConstraints(Modifier.heightIn(min = 48.dp).padding(horizontal = 14.dp, vertical = 4.dp), contentAlignment = Alignment.CenterStart) {
            val style = MaterialTheme.typography.labelLarge
            val measurer = rememberTextMeasurer()
            val width = constraints.maxWidth
            // Null without a quoted segment: that label is clamped with an end ellipsis.
            val fitted = remember(label, style, width, measurer) {
                OptionLabel.fit(label) { candidate ->
                    measurer.measure(candidate, style, constraints = Constraints(maxWidth = width)).lineCount <=
                        PromptLayout.OPTION_MAX_LINES
                }
            }
            val shown = if (expanded || fitted == null) label else fitted.text
            // A shortened quote counts as clamped, so the details toggle shows the full label.
            if (!expanded && fitted != null) SideEffect { onClamped(fitted.shortened) }
            // TalkBack reads the full label: the shortened text below is cleared from the
            // semantics and the label set in its place, merged into the button like the text.
            Box(if (shown == label) Modifier else Modifier.clearAndSetSemantics { text = AnnotatedString(label) }) {
                Text(
                    shown,
                    style = style,
                    maxLines = PromptLayout.optionMaxLines(expanded, quoted = fitted != null),
                    overflow = TextOverflow.Ellipsis,
                    onTextLayout = { if (!expanded && fitted == null) onClamped(it.hasVisualOverflow) },
                )
            }
        }
    }
}
