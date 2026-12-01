package io.github.androidimdad.agypocket.ui.session

import android.animation.ValueAnimator
import android.content.ClipData
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.AnimationVector1D
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.BorderStroke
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
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyItemScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Build
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import io.github.androidimdad.agypocket.R
import io.github.androidimdad.agypocket.chat.Chat
import io.github.androidimdad.agypocket.chat.Markdown
import io.github.androidimdad.agypocket.chat.MdBlock
import io.github.androidimdad.agypocket.chat.MdStyle
import io.github.androidimdad.agypocket.chat.MdText
import io.github.androidimdad.agypocket.chat.ParseCache
import io.github.androidimdad.agypocket.protocol.Card
import io.github.androidimdad.agypocket.protocol.ChatMessage
import io.github.androidimdad.agypocket.protocol.Panel
import io.github.androidimdad.agypocket.protocol.ToolStatus
import io.github.androidimdad.agypocket.ui.theme.isDark
import io.github.androidimdad.agypocket.ui.theme.statusColors
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.roundToInt

/** Share of the chat list's height the open card may take; it scrolls inside beyond that. */
private const val CARD_SHARE = 0.85f

/** Length of the chat's small motions: a message arriving, a tool row opening. */
internal const val MOTION_MS = 180

/** How long a code block says "Copied". */
private const val COPIED_MS = 1500L

/**
 * A session's chat: the messages oldest first, a [panel] that holds agy's keyboard (drawn
 * by [panelContent]) and the open [card] (drawn by [cardContent]) as the newest items, and
 * "agy is working" at the end while agy [working] on a turn. While the user is at, or near,
 * the bottom it follows new messages, streaming replies and the card or panel opening or
 * closing; once they scroll up it stays put and offers "Jump to latest". It opens at the
 * bottom.
 */
@Composable
fun ChatList(
    chat: Chat,
    card: Card?,
    working: Boolean,
    placeholder: String,
    placeholderDetail: String?,
    cardContent: @Composable (Card, Modifier) -> Unit,
    modifier: Modifier = Modifier,
    panel: Panel? = null,
    panelContent: @Composable (Panel, Modifier) -> Unit = { _, _ -> },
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

    // The list's rows: the "earlier messages are gone" line, the messages, a panel, the card,
    // and "agy is working" while agy works on a turn and nothing waits for the user.
    val showsWorking = working && card == null && panel == null && chat.messages.isNotEmpty()
    val kinds = remember(chat.messages, chat.trimmed, panel != null, card != null, showsWorking) {
        buildList {
            if (chat.trimmed) add(ChatLayout.Kind.NOTICE)
            chat.messages.mapTo(this, ChatLayout::kindOf)
            if (panel != null) add(ChatLayout.Kind.PANEL)
            if (card != null) add(ChatLayout.Kind.CARD)
            if (showsWorking) add(ChatLayout.Kind.WORKING)
        }
    }
    val placements = remember(kinds) { ChatLayout.place(kinds) }
    fun placement(index: Int) = placements.getOrElse(index) { ChatLayout.Placement(0, showsAgy = false) }
    val first = if (chat.trimmed) 1 else 0
    val arrivals = remember { Arrivals(chat.messages.lastOrNull()?.id ?: Long.MIN_VALUE) }

    val listState = rememberLazyListState(initialFirstVisibleItemIndex = (kinds.size - 1).coerceAtLeast(0))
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
                contentPadding = PaddingValues(
                    start = ChatLayout.GUTTER_DP.dp,
                    end = ChatLayout.GUTTER_DP.dp,
                    top = 16.dp,
                    bottom = 20.dp,
                ),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                if (chat.trimmed) {
                    item(key = "history-trimmed", contentType = "banner") {
                        ChatRow(placement(0)) { Pill(stringResource(R.string.chat_history_trimmed), Icons.Outlined.Info) }
                    }
                }
                itemsIndexed(chat.messages, key = { _, m -> m.id }, contentType = { _, m -> m::class }) { i, message ->
                    val slide = rememberSlideIn(message.id, arrivals)
                    val place = placement(first + i)
                    ChatRow(place, Modifier.graphicsLayer { translationY = slide.value }) {
                        MessageItem(
                            message,
                            replies,
                            showsAgy = place.showsAgy,
                            expanded = message.id in expandedTools.value,
                            onToggleTool = toggleTool,
                        )
                    }
                }
                if (panel != null) {
                    item(key = "panel", contentType = "panel") {
                        ChatRow(placement(first + chat.messages.size)) { panelContent(panel, Modifier.heightIn(max = cardMax)) }
                    }
                }
                if (card != null) {
                    val at = first + chat.messages.size + (if (panel != null) 1 else 0)
                    item(key = "card", contentType = "card") {
                        ChatRow(placement(at)) { cardContent(card, Modifier.heightIn(max = cardMax)) }
                    }
                }
                if (showsWorking) {
                    item(key = "working", contentType = "working") {
                        ChatRow(placement(kinds.lastIndex)) { WorkingIndicator() }
                    }
                }
            }
        }
        // The list scrolls under a short fade above the composer.
        val surface = MaterialTheme.colorScheme.surface
        Box(
            Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .height(16.dp)
                .background(Brush.verticalGradient(listOf(surface.copy(alpha = 0f), surface))),
        )
        if (chat.messages.isEmpty() && card == null && panel == null) {
            EmptyChat(placeholder, placeholderDetail, Modifier.align(Alignment.Center))
        }
        AnimatedVisibility(
            visible = !follow.value,
            enter = fadeIn(tween(MOTION_MS)) + scaleIn(tween(MOTION_MS), initialScale = 0.8f),
            exit = fadeOut(tween(MOTION_MS)) + scaleOut(tween(MOTION_MS), targetScale = 0.8f),
            modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 12.dp),
        ) {
            JumpToLatest(
                onClick = {
                    follow.value = true
                    scope.launch { listState.scrollToEnd(animate = true) }
                },
            )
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

/**
 * One row of the list: at most [ChatLayout.MAX_WIDTH_DP] wide, with its gap above. It fades
 * in when it is added and out when it goes; a streaming reply growing does not animate.
 */
@Composable
private fun LazyItemScope.ChatRow(
    placement: ChatLayout.Placement,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    Box(
        Modifier
            .animateItem(fadeInSpec = tween(MOTION_MS), placementSpec = null, fadeOutSpec = tween(MOTION_MS))
            .then(modifier)
            .widthIn(max = ChatLayout.MAX_WIDTH_DP.dp)
            .fillMaxWidth()
            .padding(top = placement.gapDp.dp),
    ) { content() }
}

/** The newest message id the list has shown: a row with a higher id arrived while it was open. */
private class Arrivals(var newestShown: Long)

/**
 * The vertical offset of a message row: a message that arrived while the chat was open
 * starts a little low and slides up as it fades in; every other row starts in place. With
 * animations off the slide is skipped.
 */
@Composable
private fun rememberSlideIn(id: Long, arrivals: Arrivals): Animatable<Float, AnimationVector1D> {
    val distance = with(LocalDensity.current) { 12.dp.toPx() }
    val offset = remember(id) { Animatable(if (id > arrivals.newestShown) distance else 0f) }
    SideEffect { if (id > arrivals.newestShown) arrivals.newestShown = id }
    LaunchedEffect(offset) { offset.animateTo(0f, tween(MOTION_MS, easing = FastOutSlowInEasing)) }
    return offset
}

/** Whether the system runs animations: false when the animator duration scale is 0. */
@Composable
internal fun animationsEnabled(): Boolean = remember { ValueAnimator.areAnimatorsEnabled() }

// ---------------------------------------------------------------------------
// Messages
// ---------------------------------------------------------------------------

@Immutable
private data class ChatStyles(val bold: SpanStyle, val code: SpanStyle)

/** Marks inline code in a reply's text; [ReplyText] draws its background. */
private const val CODE_TAG = "code"

@Composable
private fun rememberChatStyles(): ChatStyles = remember {
    ChatStyles(
        bold = SpanStyle(fontWeight = FontWeight.SemiBold),
        code = SpanStyle(fontFamily = FontFamily.Monospace, fontSize = 0.92.em),
    )
}

/** agy's reply text: 16 sp on 26 sp lines, roomier than bodyLarge for long answers. */
@Composable
private fun replyStyle(): TextStyle =
    MaterialTheme.typography.bodyLarge.copy(fontSize = 16.sp, lineHeight = 26.sp, letterSpacing = 0.15.sp)

/** Code blocks and tool output. */
private val CodeStyle = TextStyle(fontFamily = FontFamily.Monospace, fontSize = 14.sp, lineHeight = 20.sp)

/** A reply block, ready to draw. */
private sealed interface ReplyBlock {
    data class Paragraph(val text: AnnotatedString) : ReplyBlock

    /** A list item: [marker] is the number with its dot for an [ordered] item, empty otherwise. */
    data class Item(val depth: Int, val ordered: Boolean, val marker: String, val text: AnnotatedString) : ReplyBlock

    data class Code(val text: String) : ReplyBlock
}

private fun render(blocks: List<MdBlock>, styles: ChatStyles): List<ReplyBlock> = blocks.map { block ->
    when (block) {
        is MdBlock.Paragraph -> ReplyBlock.Paragraph(block.content.annotated(styles))
        is MdBlock.ListItem -> ReplyBlock.Item(
            depth = block.depth,
            ordered = block.ordered,
            marker = if (block.ordered) block.marker else "",
            text = block.content.annotated(styles),
        )
        is MdBlock.CodeBlock -> ReplyBlock.Code(block.lines.joinToString("\n"))
    }
}

private fun MdText.annotated(styles: ChatStyles): AnnotatedString {
    if (spans.isEmpty()) return AnnotatedString(text)
    return buildAnnotatedString {
        append(text)
        for (span in spans) {
            if (span.style == MdStyle.BOLD) {
                addStyle(styles.bold, span.start, span.end)
            } else {
                addStyle(styles.code, span.start, span.end)
                addStringAnnotation(CODE_TAG, "", span.start, span.end)
            }
        }
    }
}

@Composable
private fun MessageItem(
    message: ChatMessage,
    replies: ParseCache<List<ReplyBlock>>,
    showsAgy: Boolean,
    expanded: Boolean,
    onToggleTool: (Long) -> Unit,
) {
    Column(
        Modifier.fillMaxWidth(),
        horizontalAlignment = if (message is ChatMessage.User) Alignment.End else Alignment.Start,
    ) {
        if (showsAgy) AgyName()
        if (message.trimmed) TrimmedMark()
        when (message) {
            is ChatMessage.User -> UserBubble(message.text)
            is ChatMessage.Agent -> AgentReply(replies.get(message.id, message.text))
            is ChatMessage.Tool -> ToolRow(message, expanded, onToggle = { onToggleTool(message.id) })
            is ChatMessage.Notice -> Pill(message.text)
            is ChatMessage.Gap -> Pill(stringResource(R.string.chat_gap), Icons.Outlined.Info)
            is ChatMessage.Divider -> ClearedDivider()
            is ChatMessage.Unknown -> Unit
        }
    }
}

/** agy's name over the first of its rows in a turn: a small mark and "agy". */
@Composable
private fun AgyName() {
    val scheme = MaterialTheme.colorScheme
    Row(
        Modifier.padding(bottom = 10.dp).semantics(mergeDescendants = true) { heading() },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(22.dp).background(scheme.primaryContainer, CircleShape), contentAlignment = Alignment.Center) {
            Icon(ChatGlyphs.Agy, contentDescription = null, modifier = Modifier.size(12.dp), tint = scheme.onPrimaryContainer)
        }
        Spacer(Modifier.width(8.dp))
        Text(stringResource(R.string.chat_agy), style = MaterialTheme.typography.labelLarge, color = scheme.onSurfaceVariant)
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

/** The user's prompt: on the right, at most 85% of the width, on a soft tinted surface. */
@Composable
private fun UserBubble(text: String) {
    val scheme = MaterialTheme.colorScheme
    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.CenterEnd) {
        Surface(
            color = if (scheme.isDark) scheme.surfaceContainerHighest else scheme.surfaceContainerHigh,
            contentColor = scheme.onSurface,
            shape = RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp, bottomEnd = 6.dp, bottomStart = 20.dp),
            modifier = Modifier.maxWidthFraction(0.85f),
        ) {
            SelectionContainer {
                Text(text, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp))
            }
        }
    }
}

/** Limits the width to [fraction] of the width available. */
private fun Modifier.maxWidthFraction(fraction: Float): Modifier = layout { measurable, constraints ->
    val max = (constraints.maxWidth * fraction).roundToInt().coerceAtLeast(0)
    val placeable = measurable.measure(constraints.copy(minWidth = 0, maxWidth = max))
    layout(placeable.width, placeable.height) { placeable.place(0, 0) }
}

/** agy's reply: full width, no bubble, selectable so it can be copied. */
@Composable
private fun AgentReply(blocks: List<ReplyBlock>) {
    val style = replyStyle()
    SelectionContainer {
        Column(Modifier.fillMaxWidth()) {
            blocks.forEachIndexed { i, block ->
                if (i > 0) {
                    val listRun = block is ReplyBlock.Item && blocks[i - 1] is ReplyBlock.Item
                    Spacer(Modifier.height(if (listRun) 8.dp else 14.dp))
                }
                when (block) {
                    is ReplyBlock.Paragraph -> ReplyText(block.text, style)
                    is ReplyBlock.Item -> ListItemRow(block, style)
                    is ReplyBlock.Code -> CodeBlock(block.text, stringResource(R.string.code_label))
                }
            }
        }
    }
}

/**
 * Reply text in [style]. Its inline code sits on a rounded tinted background drawn behind
 * the text, a little shorter than the line, rather than a span background the height of
 * the whole line.
 */
@Composable
private fun ReplyText(text: AnnotatedString, style: TextStyle, modifier: Modifier = Modifier) {
    val scheme = MaterialTheme.colorScheme
    val ranges = remember(text) { text.getStringAnnotations(CODE_TAG, 0, text.length).map { it.start until it.end } }
    if (ranges.isEmpty()) {
        Text(text, style = style, color = scheme.onSurface, modifier = modifier)
        return
    }
    val background = if (scheme.isDark) scheme.surfaceContainerHighest else scheme.surfaceContainerHigh
    var layout by remember { mutableStateOf<TextLayoutResult?>(null) }
    Text(
        text,
        style = style,
        color = scheme.onSurface,
        onTextLayout = { layout = it },
        modifier = modifier.drawBehind {
            val result = layout?.takeIf { it.layoutInput.text == text } ?: return@drawBehind
            val inset = 3.sp.toPx()
            val pad = 2.dp.toPx()
            val radius = CornerRadius(4.dp.toPx())
            for (range in ranges) {
                for (line in result.getLineForOffset(range.first)..result.getLineForOffset(range.last)) {
                    val lineEnd = result.getLineEnd(line, visibleEnd = true)
                    val start = maxOf(range.first, result.getLineStart(line))
                    val end = minOf(range.last + 1, lineEnd)
                    if (end <= start) continue
                    val a = result.getHorizontalPosition(start, usePrimaryDirection = true)
                    val b = if (end >= lineEnd) result.getLineRight(line) else result.getHorizontalPosition(end, usePrimaryDirection = true)
                    val top = result.getLineTop(line) + inset
                    val bottom = result.getLineBottom(line) - inset
                    drawRoundRect(
                        background,
                        topLeft = Offset(minOf(a, b) - pad, top),
                        size = Size(abs(b - a) + 2 * pad, bottom - top),
                        cornerRadius = radius,
                    )
                }
            }
        },
    )
}

/** Indent of each nesting level of a list. */
private val NestedIndent = 20.dp

/**
 * A list item, its marker centred on the first line of the text: a drawn bullet, or the
 * number right-aligned in a 24 dp column with tabular figures.
 */
@Composable
private fun ListItemRow(item: ReplyBlock.Item, style: TextStyle) {
    val scheme = MaterialTheme.colorScheme
    val firstLine = with(LocalDensity.current) { style.lineHeight.toDp() }
    Row(Modifier.fillMaxWidth().padding(start = NestedIndent * item.depth)) {
        if (item.ordered) {
            Box(Modifier.widthIn(min = 24.dp).height(firstLine), contentAlignment = Alignment.CenterEnd) {
                Text(
                    item.marker,
                    style = style.copy(fontFeatureSettings = "tnum"),
                    color = scheme.onSurfaceVariant,
                    maxLines = 1,
                    softWrap = false,
                )
            }
            Spacer(Modifier.width(6.dp))
        } else {
            Box(Modifier.width(18.dp).height(firstLine), contentAlignment = Alignment.Center) {
                Bullet(item.depth, scheme.onSurfaceVariant)
            }
            Spacer(Modifier.width(4.dp))
        }
        ReplyText(item.text, style, Modifier.weight(1f))
    }
}

/** A 6 dp dot at the top level, a ring one level in, a small square below that. */
@Composable
private fun Bullet(depth: Int, color: Color) {
    when (depth) {
        0 -> Box(Modifier.size(6.dp).background(color, CircleShape))
        1 -> Box(Modifier.size(6.dp).border(1.2.dp, color, CircleShape))
        else -> Box(Modifier.size(5.dp).background(color, RoundedCornerShape(1.dp)))
    }
}

/**
 * A code block, or a tool's output: a header with its [label] and a Copy button, then the
 * text in monospace, scrolling sideways instead of wrapping.
 */
@Composable
private fun CodeBlock(text: String, label: String, modifier: Modifier = Modifier) {
    val scheme = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(12.dp)
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    var copied by remember { mutableStateOf(false) }
    LaunchedEffect(copied) {
        if (copied) {
            delay(COPIED_MS)
            copied = false
        }
    }
    Box(modifier.fillMaxWidth()) {
        Column(
            Modifier
                .fillMaxWidth()
                .clip(shape)
                .background(scheme.surfaceContainer)
                .border(1.dp, scheme.outlineVariant, shape),
        ) {
            Row(
                Modifier.fillMaxWidth().height(36.dp).padding(start = 14.dp, end = 48.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    label,
                    style = MaterialTheme.typography.labelMedium,
                    color = scheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f),
                )
                if (copied) {
                    Text(
                        stringResource(R.string.code_copied),
                        style = MaterialTheme.typography.labelMedium,
                        color = scheme.primary,
                        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                    )
                }
            }
            HorizontalDivider(color = scheme.outlineVariant.copy(alpha = 0.6f))
            Text(
                text,
                style = CodeStyle,
                color = scheme.onSurface,
                softWrap = false,
                modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(14.dp),
            )
        }
        // 48 dp to touch, centred on the 36 dp header: it reaches 6 dp above the block.
        CopyButton(
            copied = copied,
            onClick = {
                scope.launch { clipboard.setClipEntry(ClipEntry(ClipData.newPlainText(label, text))) }
                copied = true
            },
            modifier = Modifier.align(Alignment.TopEnd).offset(y = (-6).dp),
        )
    }
}

@Composable
private fun CopyButton(copied: Boolean, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val scheme = MaterialTheme.colorScheme
    val description = stringResource(R.string.code_copy)
    Box(
        modifier
            .size(48.dp)
            .clickable(interactionSource = null, indication = ripple(bounded = false, radius = 18.dp), role = Role.Button, onClick = onClick)
            .semantics { contentDescription = description },
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            if (copied) Icons.Filled.Check else ChatGlyphs.Copy,
            contentDescription = null,
            modifier = Modifier.size(18.dp),
            tint = if (copied) scheme.primary else scheme.onSurfaceVariant,
        )
    }
}

private fun toolStatusText(status: ToolStatus): Int = when (status) {
    ToolStatus.RUNNING -> R.string.tool_status_running
    ToolStatus.WAITING -> R.string.tool_status_waiting
    ToolStatus.DONE -> R.string.tool_status_done
    ToolStatus.CANCELLED -> R.string.tool_status_cancelled
    ToolStatus.FAILED -> R.string.tool_status_failed
}

/** agy's dot colour for a tool row's status: primary running, amber waiting, green done, grey cancelled, red failed. */
@Composable
private fun toolTint(status: ToolStatus): Color {
    val scheme = MaterialTheme.colorScheme
    val colors = statusColors()
    return when (status) {
        ToolStatus.RUNNING -> scheme.primary
        ToolStatus.WAITING -> colors.waiting
        ToolStatus.DONE -> colors.done
        ToolStatus.CANCELLED -> scheme.outline
        ToolStatus.FAILED -> scheme.error
    }
}

/**
 * A tool call as a compact card: a tile with the tool's glyph tinted by its status, the
 * name and the status, and the arguments on one line. A tap shows the output agy drew under
 * it, or says there is none to show.
 */
@Composable
private fun ToolRow(tool: ChatMessage.Tool, expanded: Boolean, onToggle: () -> Unit) {
    val scheme = MaterialTheme.colorScheme
    val tint = toolTint(tool.status)
    val description = stringResource(R.string.tool_description, tool.name, tool.args, stringResource(toolStatusText(tool.status)))
    val state = stringResource(if (expanded) R.string.tool_expanded else R.string.tool_collapsed)
    val action = stringResource(if (expanded) R.string.tool_hide_output else R.string.tool_show_output)
    val chevron by animateFloatAsState(if (expanded) 180f else 0f, tween(MOTION_MS), label = "chevron")
    val shape = RoundedCornerShape(12.dp)
    Column(
        Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(scheme.surfaceContainerLow)
            .border(1.dp, scheme.outlineVariant, shape),
    ) {
        Row(
            Modifier
                .fillMaxWidth()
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
                .heightIn(min = 48.dp)
                .padding(start = 10.dp, end = 8.dp, top = 9.dp, bottom = 9.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            val type = ChatLayout.toolType(tool.name)
            ToolTile(type, tint)
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        tool.name,
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.SemiBold,
                        color = scheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    Spacer(Modifier.width(8.dp))
                    ToolStatusLabel(tool.status, tint)
                }
                if (tool.args.isNotBlank()) {
                    Spacer(Modifier.height(2.dp))
                    // The question tool's argument is the question itself: plain text, not code.
                    Text(
                        tool.args,
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = if (type == ChatLayout.ToolType.QUESTION) null else FontFamily.Monospace,
                        color = scheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            Spacer(Modifier.width(4.dp))
            Icon(
                Icons.Filled.KeyboardArrowDown,
                contentDescription = null,
                tint = scheme.onSurfaceVariant,
                modifier = Modifier.size(20.dp).rotate(chevron),
            )
        }
        AnimatedVisibility(
            visible = expanded,
            enter = expandVertically(tween(MOTION_MS)) + fadeIn(tween(MOTION_MS)),
            exit = shrinkVertically(tween(MOTION_MS)) + fadeOut(tween(MOTION_MS)),
        ) {
            // The top padding leaves room for the Copy button's touch area, which reaches
            // 6 dp above the output block.
            Box(Modifier.fillMaxWidth().padding(start = 10.dp, end = 10.dp, top = 6.dp, bottom = 10.dp)) {
                if (tool.output.isEmpty()) {
                    Text(
                        stringResource(R.string.tool_no_output),
                        style = MaterialTheme.typography.bodySmall,
                        color = scheme.onSurfaceVariant,
                        modifier = Modifier.padding(start = 40.dp),
                    )
                } else {
                    SelectionContainer {
                        CodeBlock(tool.output.joinToString("\n"), stringResource(R.string.code_output_label))
                    }
                }
            }
        }
    }
}

/** The tool's glyph on a 28 dp tile tinted by its status. */
@Composable
private fun ToolTile(type: ChatLayout.ToolType, tint: Color) {
    val alpha = if (MaterialTheme.colorScheme.isDark) 0.2f else 0.13f
    Box(
        Modifier.size(28.dp).background(tint.copy(alpha = alpha), RoundedCornerShape(8.dp)),
        contentAlignment = Alignment.Center,
    ) {
        val icon = when (type) {
            ChatLayout.ToolType.COMMAND -> ChatGlyphs.Terminal
            ChatLayout.ToolType.FILE_EDIT -> Icons.Filled.Edit
            ChatLayout.ToolType.FILE -> ChatGlyphs.Document
            ChatLayout.ToolType.QUESTION -> ChatGlyphs.Question
            ChatLayout.ToolType.OTHER -> Icons.Filled.Build
        }
        Icon(icon, contentDescription = null, tint = tint, modifier = Modifier.size(16.dp))
    }
}

/** The status at the right of a tool row's name. */
@Composable
private fun ToolStatusLabel(status: ToolStatus, tint: Color) {
    val scheme = MaterialTheme.colorScheme
    val style = MaterialTheme.typography.labelMedium
    Row(verticalAlignment = Alignment.CenterVertically) {
        when (status) {
            ToolStatus.RUNNING -> {
                if (animationsEnabled()) {
                    CircularProgressIndicator(Modifier.size(10.dp), color = tint, strokeWidth = 1.5.dp)
                } else {
                    Box(Modifier.size(10.dp).border(1.5.dp, tint, CircleShape))
                }
                Spacer(Modifier.width(5.dp))
                Text(stringResource(R.string.tool_status_running), style = style, color = tint, maxLines = 1)
            }
            ToolStatus.WAITING -> Text(stringResource(R.string.tool_status_waiting_short), style = style, color = tint, maxLines = 1)
            ToolStatus.DONE -> {
                Icon(Icons.Filled.Check, contentDescription = null, tint = scheme.onSurfaceVariant, modifier = Modifier.size(14.dp))
                Spacer(Modifier.width(3.dp))
                Text(stringResource(R.string.tool_status_done), style = style, color = scheme.onSurfaceVariant, maxLines = 1)
            }
            ToolStatus.CANCELLED -> Text(stringResource(R.string.tool_status_cancelled), style = style, color = scheme.outline, maxLines = 1)
            ToolStatus.FAILED -> Text(stringResource(R.string.tool_status_failed), style = style, color = scheme.error, maxLines = 1)
        }
    }
}

/** A centred pill for notices, gaps and the "earlier messages are gone" line. */
@Composable
private fun Pill(text: String, icon: ImageVector? = null) {
    val scheme = MaterialTheme.colorScheme
    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
        Row(
            Modifier
                .semantics(mergeDescendants = true) {}
                .clip(RoundedCornerShape(12.dp))
                .background(scheme.surfaceContainer)
                .padding(horizontal = 12.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (icon != null) {
                Icon(icon, contentDescription = null, tint = scheme.onSurfaceVariant, modifier = Modifier.size(14.dp))
                Spacer(Modifier.width(6.dp))
            }
            Text(text, style = MaterialTheme.typography.labelMedium, color = scheme.onSurfaceVariant, textAlign = TextAlign.Center)
        }
    }
}

@Composable
private fun ClearedDivider() {
    val line = MaterialTheme.colorScheme.outlineVariant
    Row(Modifier.fillMaxWidth().semantics(mergeDescendants = true) {}, verticalAlignment = Alignment.CenterVertically) {
        HorizontalDivider(Modifier.weight(1f), color = line)
        Text(
            stringResource(R.string.chat_cleared),
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 12.dp),
        )
        HorizontalDivider(Modifier.weight(1f), color = line)
    }
}

/** "agy is working" with three softly pulsing dots; the dots hold still with animations off. */
@Composable
private fun WorkingIndicator() {
    Row(
        Modifier.semantics(mergeDescendants = true) {}.heightIn(min = 24.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        PulsingDots()
        Spacer(Modifier.width(10.dp))
        Text(
            stringResource(R.string.chat_working),
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun PulsingDots() {
    val color = MaterialTheme.colorScheme.primary
    val phase = if (animationsEnabled()) {
        rememberInfiniteTransition(label = "working").animateFloat(
            initialValue = 0f,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(tween(1400, easing = LinearEasing)),
            label = "phase",
        )
    } else {
        null
    }
    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        repeat(3) { i ->
            Box(
                Modifier
                    .size(6.dp)
                    .graphicsLayer { alpha = phase?.let { dotAlpha(it.value, i) } ?: 0.6f }
                    .background(color, CircleShape),
            )
        }
    }
}

/** Dot [index]'s alpha at [phase] (0 to 1): each dot brightens and fades in turn. */
private fun dotAlpha(phase: Float, index: Int): Float {
    val t = (phase - index * 0.2f + 1f) % 1f
    return 0.25f + 0.75f * (0.5f - 0.5f * cos(2f * PI.toFloat() * t))
}

/** The empty chat: agy's mark, what it waits for, and the session's state. */
@Composable
private fun EmptyChat(title: String, detail: String?, modifier: Modifier = Modifier) {
    val scheme = MaterialTheme.colorScheme
    Column(modifier.padding(32.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Box(Modifier.size(48.dp).background(scheme.primaryContainer, CircleShape), contentAlignment = Alignment.Center) {
            Icon(ChatGlyphs.Agy, contentDescription = null, tint = scheme.onPrimaryContainer, modifier = Modifier.size(24.dp))
        }
        Spacer(Modifier.height(16.dp))
        Text(title, style = MaterialTheme.typography.titleSmall, color = scheme.onSurface, textAlign = TextAlign.Center)
        if (detail != null) {
            Spacer(Modifier.height(4.dp))
            Text(detail, style = MaterialTheme.typography.bodyMedium, color = scheme.onSurfaceVariant, textAlign = TextAlign.Center)
        }
    }
}

/** A round "Jump to latest" button with a down arrow; TalkBack reads its name. */
@Composable
private fun JumpToLatest(onClick: () -> Unit) {
    val scheme = MaterialTheme.colorScheme
    val description = stringResource(R.string.chat_jump_latest)
    Surface(
        onClick = onClick,
        shape = CircleShape,
        color = scheme.surfaceContainerHigh,
        contentColor = scheme.onSurface,
        shadowElevation = 3.dp,
        border = BorderStroke(1.dp, scheme.outlineVariant.copy(alpha = 0.5f)),
        modifier = Modifier.size(40.dp).semantics { contentDescription = description },
    ) {
        Box(contentAlignment = Alignment.Center) {
            Icon(Icons.Filled.KeyboardArrowDown, contentDescription = null)
        }
    }
}
