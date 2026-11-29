package io.github.androidimdad.agypocket.ui.session

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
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
    val snackbar = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    val connected = status is LinkStatus.Connected
    val canType = connected && session != null

    // The daemon streams `screen` only to subscribers: subscribe while this screen is visible.
    LifecycleStartEffect(macId, sessionId) {
        hub.subscribe(macId, sessionId)
        onStopOrDispose { hub.unsubscribe(macId, sessionId) }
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
            val card = session?.card
            // The card gets priority over the mirror: up to CARD_SHARE of the height they
            // share, the mirror takes the rest.
            BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()) {
                val cardMax = maxHeight * PromptLayout.CARD_SHARE
                Column(Modifier.fillMaxSize()) {
                    if (card != null) {
                        PromptCard(
                            card = card,
                            enabled = connected,
                            // Answers name their card, so a late one cannot land on the next card.
                            onOption = { send(Input.Option(it.index, cardId = card.id)) },
                            onWriteIn = { send(Input.Text(it, submit = true, cardId = card.id)) },
                            modifier = Modifier.heightIn(max = cardMax).padding(horizontal = 8.dp, vertical = 4.dp),
                        )
                    }
                    TerminalView(screen, Modifier.weight(1f).fillMaxWidth())
                }
            }
            if (PromptLayout.showsInputControls(sessionRunning = session != null, ended = ended, connected = connected)) {
                KeysBar(enabled = canType, onKey = { send(Input.KeyPress(it)) })
                if (PromptLayout.showsTextRow(card)) {
                    TextInputRow(enabled = canType, onSend = { send(Input.Text(it, submit = true)) })
                }
            }
        }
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
