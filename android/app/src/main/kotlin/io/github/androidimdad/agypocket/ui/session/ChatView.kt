package io.github.androidimdad.agypocket.ui.session

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.androidimdad.agypocket.R
import io.github.androidimdad.agypocket.chat.Chat
import io.github.androidimdad.agypocket.chat.Markdown
import io.github.androidimdad.agypocket.chat.MdBlock
import io.github.androidimdad.agypocket.chat.MdStyle
import io.github.androidimdad.agypocket.chat.MdText
import io.github.androidimdad.agypocket.chat.ParseCache
import io.github.androidimdad.agypocket.protocol.Card
import io.github.androidimdad.agypocket.protocol.ChatMessage
import io.github.androidimdad.agypocket.protocol.ToolStatus
import kotlinx.coroutines.launch

/** Share of the chat list's height the open card may take; it scrolls inside beyond that. */
private const val CARD_SHARE = 0.85f

/**
 * A session's chat: the messages oldest first, and the open [card] (drawn by [cardContent])
 * as the newest item. While the user is at, or near, the bottom it follows new messages,
 * streaming replies and the card opening or closing; once they scroll up it stays put and
 * offers "Jump to latest". It opens at the bottom.
 */
@Composable
fun ChatList(
    chat: Chat,
    card: Card?,
    placeholder: String,
    placeholderDetail: String?,
    cardContent: @Composable (Card, Modifier) -> Unit,
    modifier: Modifier = Modifier,
) {
    val styles = rememberChatStyles()
    // Parsed replies per (id, text): a streaming update re-parses only the message it changed.
    val replies = remember(styles) { ParseCache { text -> render(Markdown.parse(text), styles) } }
    LaunchedEffect(chat.messages, replies) { replies.retain(chat.messages.mapTo(HashSet()) { it.id }) }

    // Which tool rows are open, by message id. Kept here rather than in each item: a lazy
    // list saves the state of on-screen items only, so a row scrolled off would close on
    // rotation.
    val expandedTools = rememberSaveable(saver = ExpandedToolsSaver) { mutableStateOf(emptySet<Long>()) }
    val toggleTool: (Long) -> Unit = { id ->
        expandedTools.value = if (id in expandedTools.value) expandedTools.value - id else expandedTools.value + id
    }

    val itemCount = (if (chat.trimmed) 1 else 0) + chat.messages.size + (if (card != null) 1 else 0)
    val listState = rememberLazyListState(initialFirstVisibleItemIndex = (itemCount - 1).coerceAtLeast(0))
    val follow = rememberSaveable { mutableStateOf(true) }
    val thresholdPx = with(LocalDensity.current) { ChatScroll.NEAR_BOTTOM_DP.dp.roundToPx() }
    val scope = rememberCoroutineScope()

    // Only the user's own scrolling (drags, flings) passes through here, never ours: it
    // decides whether the list follows the newest message.
    val userScroll = remember(listState, thresholdPx) {
        object : NestedScrollConnection {
            override fun onPostScroll(consumed: Offset, available: Offset, source: NestedScrollSource): Offset {
                follow.value = ChatScroll.isNearBottom(listState.geometry(), thresholdPx)
                return Offset.Zero
            }
        }
    }
    // New messages, a reply growing, the card opening or closing, the keyboard taking room:
    // all change the list's layout. While following, keep the end in view.
    LaunchedEffect(listState) {
        snapshotFlow { listState.geometry() }.collect { geometry ->
            if (follow.value && !listState.isScrollInProgress && ChatScroll.distanceToBottom(geometry) > 0) {
                listState.scrollToEnd()
            }
        }
    }

    Box(modifier) {
        BoxWithConstraints(Modifier.fillMaxSize()) {
            val cardMax = maxHeight * CARD_SHARE
            LazyColumn(
                state = listState,
                modifier = Modifier.fillMaxSize().nestedScroll(userScroll),
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                if (chat.trimmed) {
                    item(key = "history-trimmed", contentType = "banner") { HistoryTrimmed() }
                }
                items(chat.messages, key = { it.id }, contentType = { it::class }) { message ->
                    MessageItem(message, replies, expanded = message.id in expandedTools.value, onToggleTool = toggleTool)
                }
                if (card != null) {
                    item(key = "card", contentType = "card") { cardContent(card, Modifier.heightIn(max = cardMax)) }
                }
            }
        }
        if (chat.messages.isEmpty() && card == null) {
            Column(
                Modifier.align(Alignment.Center).padding(24.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text(placeholder, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (placeholderDetail != null) {
                    Text(placeholderDetail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
        if (!follow.value) {
            FilledTonalButton(
                onClick = {
                    follow.value = true
                    scope.launch { listState.scrollToEnd(animate = true) }
                },
                modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 12.dp),
            ) {
                Icon(Icons.Filled.KeyboardArrowDown, contentDescription = null)
                Text(stringResource(R.string.chat_jump_latest))
            }
        }
    }
}

/** Saves the open tool rows' ids as a LongArray, which a Bundle holds. */
private val ExpandedToolsSaver = Saver<MutableState<Set<Long>>, LongArray>(
    save = { it.value.toLongArray() },
    restore = { mutableStateOf(it.toSet()) },
)

private fun LazyListState.geometry(): ChatScroll.Geometry {
    val info = layoutInfo
    val last = info.visibleItemsInfo.lastOrNull()
    return ChatScroll.Geometry(
        totalItems = info.totalItemsCount,
        lastVisibleIndex = last?.index ?: -1,
        lastVisibleEnd = last?.let { it.offset + it.size } ?: 0,
        contentEnd = info.viewportEndOffset - info.afterContentPadding,
    )
}

/** Scrolls so the end of the last item shows, even when it is taller than the list. */
private suspend fun LazyListState.scrollToEnd(animate: Boolean = false) {
    val total = layoutInfo.totalItemsCount
    if (total == 0) return
    if (animate) animateScrollToItem(total - 1) else scrollToItem(total - 1)
    val rest = ChatScroll.distanceToBottom(geometry())
    if (rest in 1 until Int.MAX_VALUE) scrollBy(rest.toFloat())
}

// ---------------------------------------------------------------------------
// Messages
// ---------------------------------------------------------------------------

@Immutable
private data class ChatStyles(val bold: SpanStyle, val code: SpanStyle)

@Composable
private fun rememberChatStyles(): ChatStyles {
    val codeBackground = MaterialTheme.colorScheme.surfaceVariant
    return remember(codeBackground) {
        ChatStyles(
            bold = SpanStyle(fontWeight = FontWeight.Bold),
            code = SpanStyle(fontFamily = FontFamily.Monospace, background = codeBackground),
        )
    }
}

/** A reply block, ready to draw. */
private sealed interface ReplyBlock {
    data class Paragraph(val text: AnnotatedString) : ReplyBlock

    data class Item(val depth: Int, val marker: String, val text: AnnotatedString) : ReplyBlock

    data class Code(val text: String) : ReplyBlock
}

private val Bullets = listOf("•", "◦", "▪")

private fun render(blocks: List<MdBlock>, styles: ChatStyles): List<ReplyBlock> = blocks.map { block ->
    when (block) {
        is MdBlock.Paragraph -> ReplyBlock.Paragraph(block.content.annotated(styles))
        is MdBlock.ListItem -> ReplyBlock.Item(
            depth = block.depth,
            marker = if (block.ordered) block.marker else Bullets[block.depth.coerceAtMost(Bullets.lastIndex)],
            text = block.content.annotated(styles),
        )
        is MdBlock.CodeBlock -> ReplyBlock.Code(block.lines.joinToString("\n"))
    }
}

private fun MdText.annotated(styles: ChatStyles): AnnotatedString {
    if (spans.isEmpty()) return AnnotatedString(text)
    return buildAnnotatedString {
        append(text)
        for (span in spans) addStyle(if (span.style == MdStyle.BOLD) styles.bold else styles.code, span.start, span.end)
    }
}

@Composable
private fun MessageItem(
    message: ChatMessage,
    replies: ParseCache<List<ReplyBlock>>,
    expanded: Boolean,
    onToggleTool: (Long) -> Unit,
) {
    Column(
        Modifier.fillMaxWidth(),
        horizontalAlignment = if (message is ChatMessage.User) Alignment.End else Alignment.Start,
    ) {
        if (message.trimmed) TrimmedMark()
        when (message) {
            is ChatMessage.User -> UserBubble(message.text)
            is ChatMessage.Agent -> AgentReply(replies.get(message.id, message.text))
            is ChatMessage.Tool -> ToolRow(message, expanded, onToggle = { onToggleTool(message.id) })
            is ChatMessage.Notice -> NoticeLine(message.text)
            is ChatMessage.Gap -> MutedLine(stringResource(R.string.chat_gap))
            is ChatMessage.Divider -> ClearedDivider()
            is ChatMessage.Unknown -> Unit
        }
    }
}

/** The leading "…" of a message whose start the Mac no longer keeps. */
@Composable
private fun TrimmedMark() {
    val description = stringResource(R.string.chat_message_trimmed_description)
    Text(
        "…",
        style = MaterialTheme.typography.bodyLarge,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.clearAndSetSemantics { contentDescription = description },
    )
}

@Composable
private fun UserBubble(text: String) {
    Box(Modifier.fillMaxWidth().padding(start = 40.dp), contentAlignment = Alignment.CenterEnd) {
        Surface(
            color = MaterialTheme.colorScheme.secondaryContainer,
            contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
            shape = RoundedCornerShape(topStart = 18.dp, topEnd = 18.dp, bottomEnd = 4.dp, bottomStart = 18.dp),
        ) {
            SelectionContainer {
                Text(text, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp))
            }
        }
    }
}

/** agy's reply: full width, no bubble, selectable so it can be copied. */
@Composable
private fun AgentReply(blocks: List<ReplyBlock>) {
    SelectionContainer {
        Column(Modifier.fillMaxWidth()) {
            blocks.forEachIndexed { i, block ->
                if (i > 0) {
                    val tight = block is ReplyBlock.Item && blocks[i - 1] is ReplyBlock.Item
                    Spacer(Modifier.height(if (tight) 4.dp else 10.dp))
                }
                when (block) {
                    is ReplyBlock.Paragraph -> Text(block.text, style = MaterialTheme.typography.bodyLarge)
                    is ReplyBlock.Item -> Row(Modifier.fillMaxWidth().padding(start = 18.dp * block.depth)) {
                        Text(
                            block.marker,
                            style = MaterialTheme.typography.bodyLarge,
                            modifier = Modifier.widthIn(min = 16.dp).padding(end = 6.dp),
                        )
                        Text(block.text, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
                    }
                    is ReplyBlock.Code -> CodeBox(block.text, MaterialTheme.typography.bodyMedium)
                }
            }
        }
    }
}

/** Monospace text on surfaceVariant that scrolls sideways instead of wrapping. */
@Composable
private fun CodeBox(text: String, style: TextStyle, modifier: Modifier = Modifier) {
    Surface(
        color = MaterialTheme.colorScheme.surfaceVariant,
        contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
        shape = RoundedCornerShape(8.dp),
        modifier = modifier.fillMaxWidth(),
    ) {
        Text(
            text,
            style = style,
            fontFamily = FontFamily.Monospace,
            softWrap = false,
            modifier = Modifier.horizontalScroll(rememberScrollState()).padding(12.dp),
        )
    }
}

@Immutable
private data class ToolColors(val running: Color, val waiting: Color, val done: Color, val cancelled: Color, val failed: Color)

@Composable
private fun toolColors(): ToolColors {
    val scheme = MaterialTheme.colorScheme
    val dark = scheme.surface.luminance() < 0.5f
    return ToolColors(
        running = scheme.onSurfaceVariant,
        waiting = if (dark) Color(0xFFFFC046) else Color(0xFFB26A00),
        done = if (dark) Color(0xFF81C995) else Color(0xFF2E7D32),
        cancelled = scheme.outline,
        failed = scheme.error,
    )
}

private fun toolStatusText(status: ToolStatus): Int = when (status) {
    ToolStatus.RUNNING -> R.string.tool_status_running
    ToolStatus.WAITING -> R.string.tool_status_waiting
    ToolStatus.DONE -> R.string.tool_status_done
    ToolStatus.CANCELLED -> R.string.tool_status_cancelled
    ToolStatus.FAILED -> R.string.tool_status_failed
}

/** agy's dot: hollow while running, amber waiting, green done, grey cancelled, red failed. */
@Composable
private fun StatusDot(status: ToolStatus) {
    val colors = toolColors()
    val dot = Modifier.size(10.dp)
    when (status) {
        ToolStatus.RUNNING -> Box(dot.border(1.5.dp, colors.running, CircleShape))
        ToolStatus.WAITING -> Box(dot.background(colors.waiting, CircleShape))
        ToolStatus.DONE -> Box(dot.background(colors.done, CircleShape))
        ToolStatus.CANCELLED -> Box(dot.background(colors.cancelled, CircleShape))
        ToolStatus.FAILED -> Box(dot.background(colors.failed, CircleShape))
    }
}

/**
 * A tool call as one compact row: its dot, the name in bold and the arguments on one line.
 * A tap shows the output agy drew under it, or says there is none to show.
 */
@Composable
private fun ToolRow(tool: ChatMessage.Tool, expanded: Boolean, onToggle: () -> Unit) {
    val scheme = MaterialTheme.colorScheme
    val description = stringResource(R.string.tool_description, tool.name, tool.args, stringResource(toolStatusText(tool.status)))
    val state = stringResource(if (expanded) R.string.tool_expanded else R.string.tool_collapsed)
    val action = stringResource(if (expanded) R.string.tool_hide_output else R.string.tool_show_output)
    Column(Modifier.fillMaxWidth()) {
        Row(
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(8.dp))
                .clickable(onClickLabel = action, role = Role.Button, onClick = onToggle)
                .clearAndSetSemantics {
                    contentDescription = description
                    stateDescription = state
                    role = Role.Button
                    onClick(label = action) {
                        onToggle()
                        true
                    }
                }
                .heightIn(min = 40.dp)
                .padding(horizontal = 4.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            StatusDot(tool.status)
            Spacer(Modifier.width(10.dp))
            Text(
                tool.name,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.widthIn(max = 160.dp),
            )
            Text(
                tool.args,
                style = MaterialTheme.typography.bodyMedium,
                color = scheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f).padding(start = 6.dp),
            )
            Icon(
                if (expanded) Icons.Filled.KeyboardArrowUp else Icons.Filled.KeyboardArrowDown,
                contentDescription = null,
                tint = scheme.onSurfaceVariant,
            )
        }
        if (expanded) {
            if (tool.output.isEmpty()) {
                Text(
                    stringResource(R.string.tool_no_output),
                    style = MaterialTheme.typography.bodySmall,
                    color = scheme.onSurfaceVariant,
                    modifier = Modifier.padding(start = 24.dp, top = 2.dp, bottom = 4.dp),
                )
            } else {
                SelectionContainer {
                    CodeBox(
                        tool.output.joinToString("\n"),
                        MaterialTheme.typography.bodySmall,
                        Modifier.padding(start = 24.dp, top = 4.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun NoticeLine(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        textAlign = TextAlign.Center,
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
    )
}

@Composable
private fun MutedLine(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.labelMedium,
        fontStyle = FontStyle.Italic,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        textAlign = TextAlign.Center,
        modifier = Modifier.fillMaxWidth(),
    )
}

@Composable
private fun ClearedDivider() {
    Row(Modifier.fillMaxWidth().semantics(mergeDescendants = true) {}, verticalAlignment = Alignment.CenterVertically) {
        HorizontalDivider(Modifier.weight(1f))
        Text(
            stringResource(R.string.chat_cleared),
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 12.dp),
        )
        HorizontalDivider(Modifier.weight(1f))
    }
}

@Composable
private fun HistoryTrimmed() {
    Surface(color = MaterialTheme.colorScheme.surfaceVariant, shape = RoundedCornerShape(8.dp), modifier = Modifier.fillMaxWidth()) {
        Text(
            stringResource(R.string.chat_history_trimmed),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
        )
    }
}
