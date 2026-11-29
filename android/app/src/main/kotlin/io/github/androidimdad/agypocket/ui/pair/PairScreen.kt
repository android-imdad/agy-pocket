package io.github.androidimdad.agypocket.ui.pair

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import io.github.androidimdad.agypocket.R
import io.github.androidimdad.agypocket.appGraph
import io.github.androidimdad.agypocket.protocol.ErrorCodes
import io.github.androidimdad.agypocket.protocol.PairingUriError
import io.github.androidimdad.agypocket.service.ConnectionService
import io.github.androidimdad.agypocket.ui.linkProblemText

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PairScreen(onBack: () -> Unit, onPaired: () -> Unit) {
    val context = LocalContext.current
    val graph = context.appGraph
    val viewModel: PairViewModel = viewModel { PairViewModel(graph) }
    val state by viewModel.state.collectAsStateWithLifecycle()

    var cameraGranted by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED,
        )
    }
    var askedForCamera by rememberSaveable { mutableStateOf(false) }
    val cameraLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        cameraGranted = it
    }
    LaunchedEffect(Unit) {
        if (!cameraGranted && !askedForCamera) {
            askedForCamera = true
            cameraLauncher.launch(Manifest.permission.CAMERA)
        }
    }
    LaunchedEffect(state) {
        if (state is PairViewModel.State.Paired) {
            ConnectionService.start(context)
            onPaired()
        }
    }

    var pasted by rememberSaveable { mutableStateOf("") }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.pair_title)) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.back))
                    }
                },
            )
        },
    ) { padding ->
        Column(
            modifier = Modifier
                .padding(padding)
                .fillMaxSize()
                .imePadding()
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Text(stringResource(R.string.pair_instructions), style = MaterialTheme.typography.bodyMedium)

            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .aspectRatio(1f)
                    .clip(RoundedCornerShape(16.dp)),
                contentAlignment = Alignment.Center,
            ) {
                if (cameraGranted) {
                    QrScanner(onDecoded = viewModel::onScanned, modifier = Modifier.fillMaxSize())
                } else {
                    Card(modifier = Modifier.fillMaxSize()) {
                        Column(
                            Modifier.fillMaxSize().padding(24.dp),
                            verticalArrangement = Arrangement.Center,
                            horizontalAlignment = Alignment.CenterHorizontally,
                        ) {
                            Text(stringResource(R.string.pair_camera_needed), style = MaterialTheme.typography.bodyMedium)
                            OutlinedButton(
                                onClick = { cameraLauncher.launch(Manifest.permission.CAMERA) },
                                modifier = Modifier.padding(top = 12.dp),
                            ) { Text(stringResource(R.string.pair_camera_allow)) }
                        }
                    }
                }
            }

            PairStatus(state, onRetry = viewModel::retry)

            OutlinedTextField(
                value = pasted,
                onValueChange = { pasted = it },
                label = { Text(stringResource(R.string.pair_paste_label)) },
                placeholder = { Text("agypocket://pair?v=1&…") },
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                minLines = 2,
                modifier = Modifier.fillMaxWidth(),
            )
            Button(
                onClick = { viewModel.onPasted(pasted) },
                enabled = pasted.isNotBlank() && state !is PairViewModel.State.Connecting,
                modifier = Modifier.align(Alignment.End),
            ) { Text(stringResource(R.string.pair_paste_button)) }
        }
    }
}

@Composable
private fun PairStatus(state: PairViewModel.State, onRetry: () -> Unit) {
    when (state) {
        PairViewModel.State.Idle -> Unit
        is PairViewModel.State.Connecting -> Row(verticalAlignment = Alignment.CenterVertically) {
            CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
            Text(
                stringResource(R.string.pair_connecting, state.macName, state.addr.toString()),
                modifier = Modifier.padding(start = 12.dp),
            )
        }
        is PairViewModel.State.Paired -> Text(stringResource(R.string.pair_done, state.macName))
        is PairViewModel.State.InvalidCode -> ErrorCard(invalidCodeText(state.error, state.detail), onRetry = null)
        is PairViewModel.State.Rejected -> ErrorCard(rejectedText(state.code, state.message), onRetry = null)
        is PairViewModel.State.Unreachable -> {
            val lines = state.failures.map { "${it.addr}: ${linkProblemText(it.problem)}" }
            ErrorCard(
                (listOf(stringResource(R.string.pair_unreachable)) + lines).joinToString("\n"),
                onRetry = onRetry,
            )
        }
    }
}

@Composable
private fun ErrorCard(text: String, onRetry: (() -> Unit)?) {
    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(16.dp)) {
            Text(text, color = MaterialTheme.colorScheme.onErrorContainer)
            if (onRetry != null) {
                OutlinedButton(onClick = onRetry, modifier = Modifier.padding(top = 8.dp)) {
                    Text(stringResource(R.string.pair_retry))
                }
            }
        }
    }
}

@Composable
private fun invalidCodeText(error: PairingUriError, detail: String): String = when (error) {
    PairingUriError.NOT_A_PAIRING_URI -> stringResource(R.string.pair_invalid_not_pairing)
    PairingUriError.MISSING_PARAM -> stringResource(R.string.pair_invalid_missing, detail)
    PairingUriError.BAD_VERSION -> stringResource(R.string.pair_invalid_version)
    PairingUriError.BAD_NAME -> stringResource(R.string.pair_invalid_name)
    PairingUriError.BAD_ADDRESS -> stringResource(R.string.pair_invalid_address, detail)
    PairingUriError.BAD_PIN -> stringResource(R.string.pair_invalid_pin)
    PairingUriError.BAD_TOKEN -> stringResource(R.string.pair_invalid_token)
}

@Composable
private fun rejectedText(code: String, message: String?): String = when (code) {
    ErrorCodes.TOKEN_USED -> stringResource(R.string.pair_rejected_used)
    ErrorCodes.TOKEN_EXPIRED -> stringResource(R.string.pair_rejected_expired)
    ErrorCodes.BAD_TOKEN -> stringResource(R.string.pair_rejected_bad_token)
    ErrorCodes.RATE_LIMITED -> stringResource(R.string.pair_rejected_rate_limited)
    ErrorCodes.VERSION -> stringResource(R.string.blocked_version)
    else -> stringResource(R.string.pair_rejected_other, message ?: code)
}
