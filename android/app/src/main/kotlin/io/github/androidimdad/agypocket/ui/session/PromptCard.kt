package io.github.androidimdad.agypocket.ui.session

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material3.Button
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import io.github.androidimdad.agypocket.R
import io.github.androidimdad.agypocket.protocol.Card
import io.github.androidimdad.agypocket.protocol.CardKind
import io.github.androidimdad.agypocket.protocol.CardOption

/**
 * The open prompt card: title, question, summary, collapsible detail rows, one button per option
 * (agy's highlighted option is filled), and a write-in field when the card has one.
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
    var answer by rememberSaveable(card.id) { mutableStateOf("") }

    ElevatedCard(modifier = modifier.fillMaxWidth()) {
        Column(
            Modifier.verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(card.title, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
            if (card.question.isNotBlank()) {
                Text(card.question, style = MaterialTheme.typography.titleMedium)
            }
            // The summary names what is being approved: the command, the file, the folder.
            val summary = card.summary?.takeIf { it.isNotBlank() && it != card.question }
            if (summary != null) {
                val code = card.kind == CardKind.COMMAND || card.kind == CardKind.FILE || card.kind == CardKind.TRUST
                Text(
                    summary,
                    style = MaterialTheme.typography.bodyMedium,
                    fontFamily = if (code) FontFamily.Monospace else null,
                )
            }
            if (card.detail.isNotEmpty()) {
                TextButton(onClick = { showDetail = !showDetail }) {
                    Icon(
                        if (showDetail) Icons.Filled.KeyboardArrowUp else Icons.Filled.KeyboardArrowDown,
                        contentDescription = null,
                    )
                    Text(
                        if (showDetail) {
                            stringResource(R.string.card_hide_detail)
                        } else {
                            pluralStringResource(R.plurals.card_show_detail, card.detail.size, card.detail.size)
                        },
                    )
                }
                if (showDetail) {
                    Column(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState())) {
                        card.detail.forEach { row ->
                            Text(row, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall, softWrap = false)
                        }
                    }
                }
            }
            card.options.forEach { option ->
                val label = if (card.kind == CardKind.TRUST) option.label else "${option.index}. ${option.label}"
                if (option.highlighted) {
                    Button(onClick = { onOption(option) }, enabled = enabled, modifier = Modifier.fillMaxWidth()) {
                        Text(label)
                    }
                } else {
                    OutlinedButton(onClick = { onOption(option) }, enabled = enabled, modifier = Modifier.fillMaxWidth()) {
                        Text(label)
                    }
                }
            }
            if (card.answerOpen) {
                Text(
                    stringResource(R.string.card_answer_open, card.answerText.orEmpty()),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (card.writeIn) {
                val send = {
                    if (answer.isNotBlank()) {
                        onWriteIn(answer)
                        answer = ""
                    }
                }
                OutlinedTextField(
                    value = answer,
                    onValueChange = { answer = it },
                    label = { Text(stringResource(R.string.card_write_in_label)) },
                    enabled = enabled,
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                    keyboardActions = KeyboardActions(onSend = { send() }),
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    Button(onClick = send, enabled = enabled && answer.isNotBlank()) {
                        Text(stringResource(R.string.card_write_in_send))
                    }
                }
            }
        }
    }
}
