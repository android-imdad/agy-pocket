package io.github.androidimdad.agypocket.ui.session

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.List
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.androidimdad.agypocket.R
import io.github.androidimdad.agypocket.protocol.Input
import io.github.androidimdad.agypocket.protocol.Panel

private val CardShape = RoundedCornerShape(16.dp)

/** The panel's rows: agy's text, bars of block characters included, in monospace. */
private val RowStyle = TextStyle(fontFamily = FontFamily.Monospace, fontSize = 12.sp, lineHeight = 16.sp)

/**
 * A panel that holds agy's keyboard (`/usage`, the `/model` picker, the `/artifact` review),
 * shown like the prompt card: its title, its rows in monospace, agy's key hint, and Close,
 * which sends Esc. Rows longer than the card's width wrap, and bars are drawn shorter so
 * their number stays on their row ([PanelLayout.fitBar]). The rows scroll inside the card
 * while the hint and the buttons stay in view. A panel that scrolls on the Mac gets Page up
 * and Page down, and says which lines it shows; the keys bar's arrows move it a line at a
 * time.
 *
 * The panel's own keys (the review's Approve and Reject) are buttons, in agy's order,
 * wrapping onto more lines on a narrow phone, with Close last under agy's name for Esc
 * ("Done", "Go Back"). A button sends the action's input ([PanelLayout.actionInputs]).
 */
@Composable
fun PanelCard(
    panel: Panel,
    enabled: Boolean,
    onClose: () -> Unit,
    onPageUp: () -> Unit,
    onPageDown: () -> Unit,
    onAction: (Input) -> Unit,
    modifier: Modifier = Modifier,
) {
    val scheme = MaterialTheme.colorScheme
    val closeLabel = PanelLayout.closeLabel(panel, stringResource(R.string.panel_close))
    val actions = remember(panel) { PanelLayout.actionInputs(panel) }
    Surface(
        shape = CardShape,
        color = scheme.surfaceContainerLow,
        contentColor = scheme.onSurface,
        border = BorderStroke(1.dp, scheme.primary.copy(alpha = 0.4f)),
        modifier = modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(14.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Box(
                    Modifier.size(28.dp).background(scheme.primaryContainer, RoundedCornerShape(8.dp)),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(Icons.AutoMirrored.Filled.List, contentDescription = null, tint = scheme.onPrimaryContainer, modifier = Modifier.size(16.dp))
                }
                Spacer(Modifier.width(10.dp))
                Text(
                    panel.title.ifBlank { stringResource(R.string.panel_untitled) },
                    style = MaterialTheme.typography.labelLarge,
                    color = scheme.primary,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
            }
            // The rows and agy's key hint scroll; the title and the buttons stay in view.
            Spacer(Modifier.height(10.dp))
            BoxWithConstraints(Modifier.weight(1f, fill = false).fillMaxWidth()) {
                // Columns of monospace that fit: a bar row is shortened to that.
                val measurer = rememberTextMeasurer()
                val (cell, block) = remember(measurer) {
                    val width = { s: String -> measurer.measure(s.repeat(20), RowStyle).size.width / 20f }
                    width("0") to width("█")
                }
                // Half a cell to spare, so rounding never wraps a bar row.
                val columns = constraints.maxWidth / cell - 0.5f
                val text = remember(panel.rows, columns, block, cell) {
                    panel.rows.joinToString("\n") { PanelLayout.fitBar(it, columns, block / cell) }
                }
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    if (text.isNotEmpty()) {
                        SelectionContainer { Text(text, style = RowStyle, color = scheme.onSurface) }
                    }
                    if (panel.hint.isNotBlank()) {
                        if (text.isNotEmpty()) Spacer(Modifier.height(10.dp))
                        Text(
                            panel.hint,
                            style = MaterialTheme.typography.labelSmall,
                            color = scheme.onSurfaceVariant,
                        )
                    }
                }
            }
            Spacer(Modifier.height(10.dp))
            val scroll = panel.scroll
            // Without actions, Close shares the row with the scroll controls.
            if (scroll != null || actions.isEmpty()) {
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    if (scroll != null) {
                        Text(
                            stringResource(R.string.panel_lines, scroll.first, scroll.last, scroll.total),
                            style = MaterialTheme.typography.labelMedium,
                            color = scheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        IconButton(onClick = onPageUp, enabled = enabled && scroll.first > 1) {
                            Icon(Icons.Filled.KeyboardArrowUp, contentDescription = stringResource(R.string.panel_page_up))
                        }
                        IconButton(onClick = onPageDown, enabled = enabled && scroll.last < scroll.total) {
                            Icon(Icons.Filled.KeyboardArrowDown, contentDescription = stringResource(R.string.panel_page_down))
                        }
                    } else {
                        Spacer(Modifier.weight(1f))
                    }
                    if (actions.isEmpty()) {
                        FilledTonalButton(onClick = onClose, enabled = enabled) { Text(closeLabel) }
                    }
                }
            }
            if (actions.isNotEmpty()) {
                FlowRow(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    actions.forEach { (label, input) ->
                        OutlinedButton(onClick = { onAction(input) }, enabled = enabled) { Text(label) }
                    }
                    FilledTonalButton(onClick = onClose, enabled = enabled) { Text(closeLabel) }
                }
            }
        }
    }
}
