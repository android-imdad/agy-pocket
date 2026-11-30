package io.github.androidimdad.agypocket.ui.session

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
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
import io.github.androidimdad.agypocket.ui.linkStatusText
import io.github.androidimdad.agypocket.ui.sessionStateText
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
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text(
                            session?.project?.ifBlank { null } ?: session?.cwd ?: stringResource(R.string.session_title),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        session?.let {
                            Text(sessionStateText(it.state), style = MaterialTheme.typography.bodySmall)
                        }
                    }
                },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.back))
                    }
                },
                actions = {
                    if (layout.showsToggle) {
                        ViewToggle(layout.mode) { chosenView = it }
                    }
                },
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
            if (!connected) InfoBar(linkStatusText(status))
            // Before the first welcome the session list is empty, so "not running" is only
            // meaningful once connected (or once this session's session_ended arrived).
            if (session == null && (ended || connected)) {
                InfoBar(stringResource(if (ended) R.string.session_ended else R.string.session_not_running))
            }
            if (layout.showsUpdateHint) InfoBar(stringResource(R.string.chat_update_mac))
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
                                promptCard(card, Modifier.heightIn(max = cardMax).padding(horizontal = 8.dp, vertical = 4.dp))
                            }
                            TerminalView(screen, Modifier.weight(1f).fillMaxWidth())
                        }
                    }
                    if (inputControls) {
                        KeysBar(enabled = canType, onKey = { send(Input.KeyPress(it)) })
                        if (PromptLayout.showsTextRow(card)) {
                            TextInputRow(enabled = canType, onSend = { send(Input.Text(it, submit = true)) })
                        }
                    }
                }
                SessionView.Mode.CHAT -> {
                    ChatList(
                        chat = chat,
                        card = card,
                        placeholder = stringResource(if (chat.loaded || session == null) R.string.chat_empty else R.string.chat_waiting),
                        placeholderDetail = session?.let { sessionStateText(it.state) },
                        cardContent = promptCard,
                        modifier = Modifier.weight(1f).fillMaxWidth(),
                    )
                    if (inputControls) {
                        ReplyBar(
                            enabled = canType,
                            showsField = PromptLayout.showsTextRow(card),
                            showsStop = SessionView.showsStop(session?.state),
                            onSend = { send(Input.Text(it, submit = true)) },
                            onKey = { send(Input.KeyPress(it)) },
                        )
                    }
                }
            }
        }
    }
}

/** The top bar's switch between the chat and the terminal mirror. */
@Composable
private fun ViewToggle(mode: SessionView.Mode, onPick: (SessionView.Mode) -> Unit) {
    val toTerminal = mode == SessionView.Mode.CHAT
    val description = stringResource(if (toTerminal) R.string.view_terminal_description else R.string.view_chat_description)
    TextButton(
        onClick = { onPick(if (toTerminal) SessionView.Mode.TERMINAL else SessionView.Mode.CHAT) },
        modifier = Modifier.semantics { contentDescription = description },
    ) {
        Text(stringResource(if (toTerminal) R.string.view_terminal else R.string.view_chat))
    }
}

@Composable
private fun InfoBar(text: String) {
    Surface(color = MaterialTheme.colorScheme.secondaryContainer, modifier = Modifier.fillMaxWidth()) {
        Text(text, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp))
    }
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

@Composable
private fun KeysBar(enabled: Boolean, onKey: (Key) -> Unit) {
    Row(
        Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 8.dp, vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        KeyButtons.forEach { button ->
            val description = stringResource(button.description)
            FilledTonalButton(
                onClick = { onKey(button.key) },
                enabled = enabled,
                modifier = Modifier.semantics { contentDescription = description },
            ) { Text(stringResource(button.label)) }
        }
    }
}

@Composable
private fun TextInputRow(enabled: Boolean, onSend: (String) -> Unit) {
    var text by rememberSaveable { mutableStateOf("") }
    val submit = {
        if (text.isNotEmpty()) {
            onSend(text)
            text = ""
        }
    }
    Row(
        Modifier.fillMaxWidth().padding(start = 8.dp, end = 4.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        OutlinedTextField(
            value = text,
            onValueChange = { text = it },
            placeholder = { Text(stringResource(R.string.session_input_hint)) },
            enabled = enabled,
            singleLine = true,
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
            keyboardActions = KeyboardActions(onSend = { submit() }),
            modifier = Modifier.weight(1f),
        )
        IconButton(onClick = submit, enabled = enabled && text.isNotEmpty()) {
            Icon(Icons.AutoMirrored.Filled.Send, contentDescription = stringResource(R.string.session_send))
        }
    }
}

/**
 * The chat's reply box: a field that grows to about five lines, Send, and a button that
 * shows the keys bar above it. While agy works, Stop sends Esc. [showsField] follows
 * [PromptLayout.showsTextRow]: a card with options takes its answer on the card itself.
 */
@Composable
private fun ReplyBar(
    enabled: Boolean,
    showsField: Boolean,
    showsStop: Boolean,
    onSend: (String) -> Unit,
    onKey: (Key) -> Unit,
) {
    var keysOpen by rememberSaveable { mutableStateOf(false) }
    var text by rememberSaveable { mutableStateOf("") }
    val submit = {
        if (text.isNotBlank()) {
            onSend(text)
            text = ""
        }
    }
    Column(Modifier.fillMaxWidth()) {
        if (keysOpen) KeysBar(enabled = enabled, onKey = onKey)
        Row(
            Modifier.fillMaxWidth().padding(start = 4.dp, end = 4.dp, top = 4.dp, bottom = 8.dp),
            verticalAlignment = Alignment.Bottom,
        ) {
            IconButton(onClick = { keysOpen = !keysOpen }) {
                Icon(
                    if (keysOpen) Icons.Filled.Close else Icons.Filled.Add,
                    contentDescription = stringResource(if (keysOpen) R.string.chat_keys_hide else R.string.chat_keys_show),
                )
            }
            if (showsField) {
                OutlinedTextField(
                    value = text,
                    onValueChange = { text = it },
                    placeholder = { Text(stringResource(R.string.chat_reply_hint)) },
                    enabled = enabled,
                    minLines = 1,
                    maxLines = 5,
                    shape = RoundedCornerShape(24.dp),
                    modifier = Modifier.weight(1f),
                )
            } else {
                Spacer(Modifier.weight(1f))
            }
            if (showsStop) {
                val description = stringResource(R.string.chat_stop_description)
                FilledTonalIconButton(
                    onClick = { onKey(Key.ESC) },
                    enabled = enabled,
                    modifier = Modifier.padding(start = 4.dp).semantics { contentDescription = description },
                ) {
                    // A stop square: material-icons-core has no stop icon.
                    Box(Modifier.size(12.dp).background(LocalContentColor.current, RoundedCornerShape(2.dp)))
                }
            }
            if (showsField) {
                IconButton(onClick = submit, enabled = enabled && text.isNotBlank()) {
                    Icon(Icons.AutoMirrored.Filled.Send, contentDescription = stringResource(R.string.session_send))
                }
            }
        }
    }
}
