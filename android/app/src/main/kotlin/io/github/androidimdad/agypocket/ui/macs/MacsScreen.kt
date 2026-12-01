package io.github.androidimdad.agypocket.ui.macs

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.androidimdad.agypocket.R
import io.github.androidimdad.agypocket.appGraph
import io.github.androidimdad.agypocket.hub.ForgetResult
import io.github.androidimdad.agypocket.hub.MacView
import io.github.androidimdad.agypocket.net.LinkStatus
import io.github.androidimdad.agypocket.service.AndroidNotifier
import io.github.androidimdad.agypocket.ui.linkStatusText
import io.github.androidimdad.agypocket.ui.offersRepair
import io.github.androidimdad.agypocket.update.SemVer
import io.github.androidimdad.agypocket.update.UpdateResult
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MacsScreen(onPair: () -> Unit, onOpenMac: (String) -> Unit) {
    val context = LocalContext.current
    val graph = context.appGraph
    val macs by graph.hub.macs.collectAsStateWithLifecycle(initialValue = null)
    val scope = rememberCoroutineScope()
    val snackbar = remember { SnackbarHostState() }
    var forgetTarget by remember { mutableStateOf<MacView?>(null) }
    val updates by graph.updates.state.collectAsStateWithLifecycle(initialValue = null)
    var menuOpen by remember { mutableStateOf(false) }
    val openRelease: (String) -> Unit = { url ->
        if (!openReleasePage(context, url)) {
            scope.launch { snackbar.showSnackbar(context.getString(R.string.update_no_browser)) }
        }
    }

    var notificationsAllowed by remember { mutableStateOf(notificationsAllowed(context)) }
    var batteryExempt by remember { mutableStateOf(isBatteryExempt(context)) }
    var askedForNotifications by rememberSaveable { mutableStateOf(false) }
    val notificationLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted -> notificationsAllowed = granted }

    LifecycleResumeEffect(Unit) {
        notificationsAllowed = notificationsAllowed(context)
        batteryExempt = isBatteryExempt(context)
        onPauseOrDispose { }
    }
    LaunchedEffect(Unit) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && !notificationsAllowed && !askedForNotifications) {
            askedForNotifications = true
            notificationLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.macs_title)) },
                actions = {
                    IconButton(onClick = { menuOpen = true }) {
                        Icon(Icons.Filled.MoreVert, contentDescription = stringResource(R.string.more_options))
                    }
                    DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                        val auto = updates?.autoCheck ?: true
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.update_auto_check)) },
                            trailingIcon = { Checkbox(checked = auto, onCheckedChange = null) },
                            onClick = {
                                menuOpen = false
                                scope.launch { graph.updates.setAutoCheck(!auto) }
                            },
                        )
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.update_check_now)) },
                            onClick = {
                                menuOpen = false
                                // An earlier result waits for its button; this check replaces it.
                                snackbar.currentSnackbarData?.dismiss()
                                scope.launch {
                                    val checking = launch {
                                        snackbar.showSnackbar(context.getString(R.string.update_checking))
                                    }
                                    val result = graph.updates.checkNow()
                                    checking.cancel()
                                    // The result stays until the user presses its button.
                                    val report = updateReport(result, graph.version)
                                    val pressed = snackbar.showSnackbar(
                                        message = context.getString(report.text, *report.args.toTypedArray()),
                                        actionLabel = context.getString(report.action),
                                        duration = SnackbarDuration.Indefinite,
                                    )
                                    if (pressed == SnackbarResult.ActionPerformed) report.releaseUrl?.let(openRelease)
                                }
                            },
                        )
                    }
                },
            )
        },
        snackbarHost = { SnackbarHost(snackbar) },
        floatingActionButton = {
            val pairLabel = stringResource(R.string.macs_pair)
            ExtendedFloatingActionButton(
                onClick = onPair,
                icon = { Icon(Icons.Filled.Add, contentDescription = null) },
                text = { Text(pairLabel) },
                // Without this the FAB's clickable node has no label (uiautomator: NAF),
                // so TalkBack could not name it. The description is read instead of the text.
                modifier = Modifier.semantics { contentDescription = pairLabel },
            )
        },
    ) { padding ->
        LazyColumn(
            contentPadding = PaddingValues(
                start = 16.dp,
                end = 16.dp,
                top = padding.calculateTopPadding() + 8.dp,
                bottom = padding.calculateBottomPadding() + 88.dp,
            ),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            updates?.available?.let { release ->
                item(key = "update") {
                    Banner(
                        text = stringResource(R.string.update_banner, release.version.toString(), graph.version.toString()),
                        action = stringResource(R.string.update_banner_action),
                        onAction = { openRelease(release.url) },
                    )
                }
            }
            if (!notificationsAllowed) {
                item(key = "notifications") {
                    Banner(
                        text = stringResource(R.string.banner_notifications),
                        action = stringResource(R.string.banner_notifications_action),
                        onAction = { openNotificationSettings(context) },
                    )
                }
            }
            if (!macs.isNullOrEmpty() && !batteryExempt) {
                item(key = "battery") {
                    Banner(
                        text = stringResource(R.string.banner_battery),
                        action = stringResource(R.string.banner_battery_action),
                        onAction = { requestBatteryExemption(context) },
                    )
                }
            }
            val list = macs
            when {
                list == null -> Unit
                list.isEmpty() -> item(key = "empty") { EmptyMacs() }
                else -> items(list, key = { it.macId }) { mac ->
                    MacCard(mac, onClick = { onOpenMac(mac.macId) }, onForget = { forgetTarget = mac }, onPairAgain = onPair)
                }
            }
        }
    }

    forgetTarget?.let { mac ->
        AlertDialog(
            onDismissRequest = { forgetTarget = null },
            title = { Text(stringResource(R.string.forget_title, mac.name)) },
            text = { Text(stringResource(R.string.forget_text)) },
            confirmButton = {
                TextButton(onClick = {
                    forgetTarget = null
                    scope.launch {
                        val message = when (graph.hub.forget(mac.macId)) {
                            ForgetResult.REMOVED_ON_MAC -> R.string.forget_done_removed
                            ForgetResult.ALREADY_REMOVED -> R.string.forget_done
                            ForgetResult.MAC_NOT_TOLD -> R.string.forget_done_not_told
                        }
                        snackbar.showSnackbar(context.getString(message, mac.name))
                    }
                }) { Text(stringResource(R.string.forget_confirm)) }
            },
            dismissButton = {
                TextButton(onClick = { forgetTarget = null }) { Text(stringResource(R.string.cancel)) }
            },
        )
    }
}

@Composable
private fun MacCard(mac: MacView, onClick: () -> Unit, onForget: () -> Unit, onPairAgain: () -> Unit) {
    Card(onClick = onClick, modifier = Modifier.fillMaxWidth()) {
        Row(Modifier.padding(start = 16.dp, top = 12.dp, bottom = 12.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            StatusDot(mac.status)
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(mac.name, style = MaterialTheme.typography.titleMedium)
                Text(
                    linkStatusText(mac.status),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (mac.status is LinkStatus.Connected) {
                    val sessions = pluralStringResource(R.plurals.mac_sessions, mac.sessionCount, mac.sessionCount)
                    val text = if (mac.openCardCount > 0) {
                        stringResource(
                            R.string.mac_sessions_waiting,
                            sessions,
                            pluralStringResource(R.plurals.mac_waiting, mac.openCardCount, mac.openCardCount),
                        )
                    } else {
                        sessions
                    }
                    Text(text, style = MaterialTheme.typography.bodySmall)
                }
                if (offersRepair(mac.status)) {
                    TextButton(onClick = onPairAgain) { Text(stringResource(R.string.mac_pair_again)) }
                }
            }
            IconButton(onClick = onForget) {
                Icon(Icons.Filled.Delete, contentDescription = stringResource(R.string.forget_action, mac.name))
            }
        }
    }
}

@Composable
private fun StatusDot(status: LinkStatus) {
    val color = when (status) {
        is LinkStatus.Connected -> Color(0xFF2E7D32)
        is LinkStatus.Connecting -> Color(0xFFF9A825)
        is LinkStatus.Blocked -> MaterialTheme.colorScheme.error
        else -> MaterialTheme.colorScheme.outline
    }
    Surface(shape = CircleShape, color = color, modifier = Modifier.size(12.dp)) { }
}

@Composable
private fun EmptyMacs() {
    Box(Modifier.fillMaxWidth().padding(vertical = 48.dp), contentAlignment = Alignment.Center) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text(stringResource(R.string.macs_empty_title), style = MaterialTheme.typography.titleMedium)
            Spacer(Modifier.size(8.dp))
            Text(
                stringResource(R.string.macs_empty_text),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun Banner(text: String, action: String, onAction: () -> Unit) {
    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(start = 16.dp, end = 8.dp, top = 12.dp, bottom = 4.dp)) {
            Text(text, style = MaterialTheme.typography.bodyMedium)
            TextButton(onClick = onAction, modifier = Modifier.align(Alignment.End)) { Text(action) }
        }
    }
}

private fun notificationsAllowed(context: Context): Boolean =
    Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
        ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) ==
        PackageManager.PERMISSION_GRANTED

private fun isBatteryExempt(context: Context): Boolean =
    context.getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(context.packageName)

private fun openNotificationSettings(context: Context) {
    val intent = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
        .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
    try {
        context.startActivity(intent)
    } catch (e: ActivityNotFoundException) {
        context.startActivity(
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null)),
        )
    }
}

// The app must hold a live LAN socket to the Mac to deliver prompts in real time; there is
// no push service (FCM is banned by design), which is the case the exemption exists for.
private fun requestBatteryExemption(context: Context) {
    val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.fromParts("package", context.packageName, null))
    try {
        context.startActivity(intent)
    } catch (e: ActivityNotFoundException) {
        context.startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
    }
}

/**
 * What "Check for updates now" shows: the [text] with its [args], a button labelled
 * [action], and the release page the button opens, if it opens one.
 */
internal data class UpdateReport(
    @param:StringRes val text: Int,
    val args: List<String>,
    @param:StringRes val action: Int,
    val releaseUrl: String? = null,
)

internal fun updateReport(result: UpdateResult, current: SemVer): UpdateReport = when (result) {
    is UpdateResult.UpToDate -> if (result.latest < current) {
        UpdateReport(
            R.string.update_ahead_of_latest,
            listOf(current.toString(), result.latest.toString()),
            R.string.update_ok,
        )
    } else {
        UpdateReport(R.string.update_is_latest, listOf(current.toString()), R.string.update_ok)
    }
    is UpdateResult.Available -> UpdateReport(
        R.string.update_banner,
        listOf(result.release.version.toString(), current.toString()),
        R.string.update_banner_action,
        result.release.url,
    )
    UpdateResult.NoRelease -> UpdateReport(R.string.update_no_release, emptyList(), R.string.update_ok)
    is UpdateResult.Failed -> UpdateReport(R.string.update_failed, emptyList(), R.string.update_ok)
}

/** Opens an agy-pocket release page in the browser. False if nothing can open it. */
private fun openReleasePage(context: Context, url: String): Boolean {
    val intent = AndroidNotifier.releasePageIntent(url) ?: return false
    return try {
        context.startActivity(intent)
        true
    } catch (e: ActivityNotFoundException) {
        false
    }
}
