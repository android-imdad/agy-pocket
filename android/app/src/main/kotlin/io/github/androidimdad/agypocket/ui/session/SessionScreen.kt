package io.github.androidimdad.agypocket.ui.session

import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.androidimdad.agypocket.R
import io.github.androidimdad.agypocket.appGraph
import io.github.androidimdad.agypocket.hub.HubNotice
import io.github.androidimdad.agypocket.net.LinkStatus
import io.github.androidimdad.agypocket.protocol.Card
import io.github.androidimdad.agypocket.protocol.ErrorCodes
import io.github.androidimdad.agypocket.protocol.Input
import io.github.androidimdad.agypocket.protocol.Key
import io.github.androidimdad.agypocket.protocol.Panel
import io.github.androidimdad.agypocket.protocol.SessionState
import io.github.androidimdad.agypocket.ui.linkStatusText
import io.github.androidimdad.agypocket.ui.sessionStateText
import io.github.androidimdad.agypocket.ui.theme.statusColors
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SessionScreen(macId: String, sessionId: String, onBack: () -> Unit) {
    val context = LocalContext.current
    val hub = context.appGraph.hub
    val session by remember(macId, sessionId) { hub.session(macId, sessionId) }.collectAsStateWithLifecycle(initialValue = null)
    val status by remember(macId) { hub.status(macId) }.collectAsStateWithLifecycle(initialValue = LinkStatus.Stopped)
    val ended by remember(macId, sessionId) { hub.ended(macId, sessionId) }.collectAsStateWithLifecycle(initialValue = false)
    val screen by remember(macId, sessionId) { hub.screen(macId, sessionId) }.collectAsStateWithLifecycle()
    val chat by remember(macId, sessionId) { hub.chat(macId, sessionId) }.collectAsStateWithLifecycle()
    // A Mac without panels sends none, and one without the list sends no commands.
    val panel by remember(macId, sessionId) { hub.panel(macId, sessionId) }.collectAsStateWithLifecycle()
    val commands by remember(macId) { hub.commands(macId) }.collectAsStateWithLifecycle(initialValue = emptyList())
    val chatSupport by remember(macId) { hub.chatSupport(macId) }
        .collectAsStateWithLifecycle(initialValue = remember(macId) { hub.chatSupportNow(macId) })
    var chosenView by rememberSaveable { mutableStateOf(SessionView.Mode.CHAT) }
    val layout = SessionView.layout(chatSupport, chosenView)
    val snackbar = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    val connected = status is LinkStatus.Connected
    val canType = connected && session != null

    // The daemon streams `screen` and the chat only to subscribers: subscribe while this screen is visible.
    LifecycleStartEffect(macId, sessionId) {
        hub.subscribe(macId, sessionId)
        onStopOrDispose { hub.unsubscribe(macId, sessionId) }
    }
    // While this screen exists the chat stays, read-only, after the session ends.
    DisposableEffect(macId, sessionId) {
        hub.holdChat(macId, sessionId)
        onDispose { hub.releaseChat(macId, sessionId) }
    }
    LaunchedEffect(macId) {
        hub.notices.collect { notice ->
            if (notice.macId != macId) return@collect
            when (notice) {
                is HubNotice.ServerError -> {
                    val text = when (notice.code) {
                        ErrorCodes.UNKNOWN_SESSION -> context.getString(R.string.session_error_unknown)
                        // A write-in prompt opened on the Mac before this screen showed it.
                        ErrorCodes.CARD_REQUIRED -> context.getString(R.string.session_error_card_required)
                        // An agy panel did not close for the message, which was not typed.
                        ErrorCodes.PANEL_OPEN -> context.getString(R.string.session_error_panel_open)
                        // The panel changed or closed on the Mac before the button's key went in.
                        ErrorCodes.PANEL_STALE -> context.getString(R.string.session_error_panel_stale)
                        else -> context.getString(R.string.session_error_other, notice.message ?: notice.code)
                    }
                    snackbar.showSnackbar(text)
                }
                is HubNotice.AlreadyAnswered -> if (notice.sessionId == sessionId) {
                    snackbar.showSnackbar(context.getString(R.string.session_already_answered))
                }
            }
        }
    }

    fun send(input: Input) {
        scope.launch {
            if (!hub.sendInput(macId, sessionId, input)) {
                snackbar.showSnackbar(context.getString(R.string.session_not_connected))
            }
        }
    }

    // A panel that holds agy's keyboard, in the chat. Close and the page keys go straight to it.
    val panelCard: @Composable (Panel, Modifier) -> Unit = { shown, modifier ->
        PanelCard(
            panel = shown,
            enabled = connected,
            onClose = { send(Input.KeyPress(Key.ESC)) },
            onPageUp = { send(Input.KeyPress(Key.PAGE_UP)) },
            onPageDown = { send(Input.KeyPress(Key.PAGE_DOWN)) },
            // Only an action the Mac listed for this panel, named by its id.
            onAction = { send(it) },
            modifier = modifier,
        )
    }

    // The open card, in either view. Answers name their card, so a late one cannot land on the next card.
    val promptCard: @Composable (Card, Modifier) -> Unit = { card, modifier ->
        PromptCard(
            card = card,
            enabled = connected,
            onOption = { send(Input.Option(it.index, cardId = card.id)) },
            onWriteIn = { send(Input.Text(it, submit = true, cardId = card.id)) },
            modifier = modifier,
        )
    }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.surface,
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text(
                            session?.project?.ifBlank { null } ?: session?.cwd ?: stringResource(R.string.session_title),
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        val current = session
                        val tone = SessionView.tone(current?.state, panelOpen = panel != null)
                        val stateText = when {
                            current != null && tone == SessionView.Tone.PANEL -> stringResource(R.string.state_panel)
                            current != null -> sessionStateText(current.state)
                            ended -> stringResource(R.string.state_ended)
                            connected -> stringResource(R.string.state_not_running)
                            else -> null
                        }
                        if (stateText != null) StatusLine(tone, stateText)
                    }
                },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.back))
                    }
                },
                actions = {
                    if (layout.showsToggle) {
                        ViewSwitch(layout.mode, Modifier.padding(end = 12.dp)) { chosenView = it }
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.surface),
            )
        },
        snackbarHost = { SnackbarHost(snackbar) },
    ) { padding ->
        Column(
            Modifier
                .padding(padding)
                .consumeWindowInsets(padding)
                .imePadding()
                .fillMaxSize(),
        ) {
            val banners = buildList {
                if (!connected) add(linkStatusText(status))
                // Before the first welcome the session list is empty, so "not running" is only
                // meaningful once connected (or once this session's session_ended arrived).
                if (session == null && (ended || connected)) {
                    add(stringResource(if (ended) R.string.session_ended else R.string.session_not_running))
                }
                if (layout.showsUpdateHint) add(stringResource(R.string.chat_update_mac))
            }
            if (banners.isNotEmpty()) InfoBanners(banners)
            val card = session?.card
            val inputControls = PromptLayout.showsInputControls(sessionRunning = session != null, ended = ended, connected = connected)
            when (layout.mode) {
                SessionView.Mode.TERMINAL -> {
                    // The card gets priority over the mirror: up to CARD_SHARE of the height they
                    // share, the mirror takes the rest.
                    BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()) {
                        val cardMax = maxHeight * PromptLayout.CARD_SHARE
                        Column(Modifier.fillMaxSize()) {
                            if (card != null) {
                                promptCard(
                                    card,
                                    Modifier
                                        .heightIn(max = cardMax)
                                        .padding(start = 12.dp, end = 12.dp, top = 8.dp, bottom = 8.dp),
                                )
                            }
                            TerminalView(screen, Modifier.weight(1f).fillMaxWidth())
                        }
                    }
                    if (inputControls) {
                        KeyChips(enabled = canType, onKey = { send(Input.KeyPress(it)) }, modifier = Modifier.padding(top = 4.dp))
                        if (PromptLayout.showsTextRow(card)) {
                            TerminalTextRow(enabled = canType, onSend = { send(Input.Text(it, submit = true)) }, commands = commands)
                        } else {
                            Spacer(Modifier.height(8.dp))
                        }
                    }
                }
                SessionView.Mode.CHAT -> {
                    ChatList(
                        chat = chat,
                        card = card,
                        working = session?.state == SessionState.WORKING,
                        placeholder = stringResource(
                            when {
                                session == null -> R.string.chat_empty
                                !chat.loaded -> R.string.chat_waiting
                                else -> R.string.chat_empty_waiting
                            },
                        ),
                        placeholderDetail = session?.let { sessionStateText(it.state) },
                        cardContent = promptCard,
                        modifier = Modifier.weight(1f).fillMaxWidth(),
                        panel = panel.takeIf { session != null },
                        panelContent = panelCard,
                    )
                    if (inputControls) {
                        ChatComposer(
                            enabled = canType,
                            fieldOpen = PromptLayout.showsTextRow(card),
                            state = session?.state,
                            onSend = { send(Input.Text(it, submit = true)) },
                            onKey = { send(Input.KeyPress(it)) },
                            commands = commands,
                            panelOpen = panel != null && session != null,
                        )
                    }
                }
            }
        }
    }
}

/** The session's state under its name: a status dot and the state in words. */
@Composable
private fun StatusLine(tone: SessionView.Tone, text: String) {
    val scheme = MaterialTheme.colorScheme
    val color = when (tone) {
        SessionView.Tone.WORKING -> scheme.primary
        SessionView.Tone.NEEDS_INPUT -> statusColors().waiting
        SessionView.Tone.PANEL -> scheme.tertiary
        SessionView.Tone.READY -> statusColors().done
        SessionView.Tone.QUIET -> scheme.outline
    }
    Row(verticalAlignment = Alignment.CenterVertically) {
        StatusDot(color, pulsing = tone == SessionView.Tone.WORKING)
        Spacer(Modifier.width(6.dp))
        Text(
            text,
            style = MaterialTheme.typography.labelMedium,
            color = scheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/** An 8 dp dot; while agy works it gently pulses, unless animations are off. */
@Composable
private fun StatusDot(color: Color, pulsing: Boolean) {
    val alpha = if (pulsing && animationsEnabled()) {
        rememberInfiniteTransition(label = "status").animateFloat(
            initialValue = 1f,
            targetValue = 0.35f,
            animationSpec = infiniteRepeatable(tween(900, easing = FastOutSlowInEasing), RepeatMode.Reverse),
            label = "alpha",
        )
    } else {
        null
    }
    Box(
        Modifier
            .size(8.dp)
            .graphicsLayer { this.alpha = alpha?.value ?: 1f }
            .background(color, CircleShape),
    )
}

/**
 * The top bar's switch between the chat and the terminal mirror: a compact segmented
 * control, 32 dp tall. The segments are plain selectable surfaces in Material's segmented
 * row rather than SegmentedButtons, which keep 26 dp free for a check icon even when it is
 * hidden; at 360 dp and a large font that squeezed the session's state to "Need…". Each
 * segment keeps the old toggle's TalkBack name.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ViewSwitch(mode: SessionView.Mode, modifier: Modifier = Modifier, onPick: (SessionView.Mode) -> Unit) {
    val scheme = MaterialTheme.colorScheme
    val segments = listOf(
        Triple(SessionView.Mode.CHAT, R.string.view_chat, R.string.view_chat_description),
        Triple(SessionView.Mode.TERMINAL, R.string.view_terminal, R.string.view_terminal_description),
    )
    SingleChoiceSegmentedButtonRow(modifier.height(32.dp)) {
        segments.forEachIndexed { index, (segment, label, description) ->
            val selected = mode == segment
            val text = stringResource(description)
            Surface(
                selected = selected,
                onClick = { onPick(segment) },
                shape = SegmentedButtonDefaults.itemShape(index, segments.size),
                color = if (selected) scheme.surfaceContainerHighest else Color.Transparent,
                contentColor = if (selected) scheme.onSurface else scheme.onSurfaceVariant,
                border = BorderStroke(1.dp, scheme.outlineVariant),
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight()
                    .semantics {
                        role = Role.RadioButton
                        contentDescription = text
                    },
            ) {
                Box(Modifier.padding(horizontal = 12.dp), contentAlignment = Alignment.Center) {
                    Text(stringResource(label), style = MaterialTheme.typography.labelMedium, maxLines = 1)
                }
            }
        }
    }
}

/** Not connected, ended, or an old Mac: rounded banners inside the content, not full-bleed strips. */
@Composable
private fun InfoBanners(texts: List<String>) {
    val scheme = MaterialTheme.colorScheme
    Column(
        Modifier.fillMaxWidth().padding(start = 12.dp, end = 12.dp, top = 12.dp, bottom = 4.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        texts.forEach { text ->
            Row(
                Modifier
                    .widthIn(max = ChatLayout.MAX_WIDTH_DP.dp)
                    .fillMaxWidth()
                    .background(scheme.secondaryContainer, RoundedCornerShape(12.dp))
                    .semantics(mergeDescendants = true) {}
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(Icons.Outlined.Info, contentDescription = null, tint = scheme.onSecondaryContainer, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(10.dp))
                Text(text, style = MaterialTheme.typography.bodyMedium, color = scheme.onSecondaryContainer)
            }
        }
    }
}
