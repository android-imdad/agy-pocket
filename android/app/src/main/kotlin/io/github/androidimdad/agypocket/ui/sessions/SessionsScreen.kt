package io.github.androidimdad.agypocket.ui.sessions

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.Badge
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.androidimdad.agypocket.R
import io.github.androidimdad.agypocket.appGraph
import io.github.androidimdad.agypocket.net.LinkStatus
import io.github.androidimdad.agypocket.protocol.Session
import io.github.androidimdad.agypocket.ui.linkStatusText
import io.github.androidimdad.agypocket.ui.sessionStateText
import io.github.androidimdad.agypocket.ui.startTimeText
import kotlinx.coroutines.flow.map

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SessionsScreen(macId: String, onBack: () -> Unit, onOpenSession: (String) -> Unit) {
    val hub = LocalContext.current.appGraph.hub
    val sessions by remember(macId) { hub.sessions(macId) }.collectAsStateWithLifecycle(initialValue = emptyList())
    val status by remember(macId) { hub.status(macId) }.collectAsStateWithLifecycle(initialValue = LinkStatus.Stopped)
    val macName by remember(macId) { hub.macs.map { all -> all.firstOrNull { it.macId == macId }?.name.orEmpty() } }
        .collectAsStateWithLifecycle(initialValue = "")

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text(macName, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(
                            linkStatusText(status),
                            style = MaterialTheme.typography.bodySmall,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.back))
                    }
                },
            )
        },
    ) { padding ->
        if (sessions.isEmpty()) {
            Box(Modifier.padding(padding).fillMaxWidth().padding(32.dp), contentAlignment = Alignment.Center) {
                Text(
                    stringResource(
                        if (status is LinkStatus.Connected) R.string.sessions_empty else R.string.sessions_empty_offline,
                    ),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        } else {
            LazyColumn(contentPadding = PaddingValues(top = padding.calculateTopPadding(), bottom = padding.calculateBottomPadding())) {
                items(sessions, key = { it.id }) { session ->
                    SessionRow(session, onClick = { onOpenSession(session.id) })
                    HorizontalDivider()
                }
            }
        }
    }
}

@Composable
private fun SessionRow(session: Session, onClick: () -> Unit) {
    ListItem(
        headlineContent = { Text(session.project.ifBlank { session.cwd }, maxLines = 1, overflow = TextOverflow.Ellipsis) },
        supportingContent = {
            Text(
                stringResource(R.string.session_row_detail, sessionStateText(session.state), startTimeText(session.startedAt)),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        },
        overlineContent = { Text(session.cwd, maxLines = 1, overflow = TextOverflow.Ellipsis) },
        trailingContent = {
            if (session.card != null) Badge { Text(stringResource(R.string.session_needs_input)) }
        },
        modifier = Modifier.clickable(onClick = onClick),
    )
}
