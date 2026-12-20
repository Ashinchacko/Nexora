package io.nexora.mock.updates

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.activity.ComponentActivity
import androidx.activity.compose.LocalActivity
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import io.nexora.mock.R
import io.nexora.mock.auth.Pairing
import io.nexora.mock.design.MetricLabel
import io.nexora.mock.design.MotionIconButton
import io.nexora.mock.design.MotionTextButton
import io.nexora.mock.terminal.SshTerminalModel
import io.nexora.mock.terminal.TerminalKeyboard
import io.nexora.mock.terminal.TerminalStatus
import io.nexora.mock.terminal.TerminalSurface

@Composable
internal fun SystemUpdateTerminal(
    sessionId: String,
    pairing: Pairing,
    allowed: () -> Boolean,
    keyboardVisible: Boolean,
    onDetach: () -> Unit,
    modifier: Modifier = Modifier,
    backup: Boolean = false,
    storageAuthorization: String? = null,
) {
    val activity = LocalActivity.current as ComponentActivity
    val terminal = remember(activity, backup, storageAuthorization != null) {
        val key = when {
            storageAuthorization != null -> "storage-provision-terminal"
            backup -> "system-backup-terminal"
            else -> "system-update-terminal"
        }
        ViewModelProvider(activity)[key, SshTerminalModel::class.java]
    }
    val status by terminal.status.collectAsStateWithLifecycle()
    val buffer by terminal.buffer.collectAsStateWithLifecycle()
    val access by rememberUpdatedState(allowed)
    val view = LocalView.current
    val keyboard = remember(view) { TerminalKeyboard(view) }
    val connected = status == TerminalStatus.Connected
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(terminal, sessionId, pairing, lifecycle, backup, storageAuthorization) {
        if (storageAuthorization != null) {
            terminal.openStorage(sessionId, pairing, storageAuthorization) { access() }
        } else if (backup) lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            terminal.openBackup(sessionId, pairing) { access() }
            try {
                kotlinx.coroutines.awaitCancellation()
            } finally {
                terminal.clear()
            }
        } else terminal.openUpdate(sessionId, pairing) { access() }
    }
    DisposableEffect(terminal, lifecycle, storageAuthorization != null) {
        val observer = LifecycleEventObserver { _, event ->
            if (storageAuthorization != null && event == Lifecycle.Event.ON_STOP) terminal.clear()
        }
        lifecycle.addObserver(observer)
        onDispose {
            lifecycle.removeObserver(observer)
            terminal.clear()
        }
    }

    Column(modifier.fillMaxSize().background(Color.Black)) {
        Row(Modifier.fillMaxWidth().padding(start = 12.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            Column(Modifier.weight(1f)) {
                Text(when {
                    storageAuthorization != null -> "Authorize storage"
                    backup -> "Snapshot operation"
                    else -> "Update session"
                })
                MetricLabel(status.label)
            }
            MotionIconButton(enabled = connected && access(), onClick = {
                if (keyboardVisible) keyboard.hide() else keyboard.show()
            }) {
                Icon(painterResource(R.drawable.ic_terminal_keyboard),
                    if (keyboardVisible) "Hide keyboard" else "Show keyboard")
            }
            MotionTextButton(onClick = onDetach) { Text("Detach") }
        }
        val active = buffer
        if (active != null) {
            TerminalSurface(active, enabled = connected && access(), keyboard = keyboard,
                keyboardVisible = keyboardVisible, onPasteRequest = {}, modifier = Modifier.weight(1f))
        }
        if (!connected && status !in setOf(TerminalStatus.Connecting, TerminalStatus.Verifying, TerminalStatus.Authenticating)) {
            Column(Modifier.padding(12.dp)) {
                MetricLabel(when {
                    storageAuthorization != null -> "Return to Storage to check the server’s recorded result."
                    backup -> "Return to Backup to check the server’s recorded result."
                    else -> "Return to Updates to check the server’s recorded result."
                })
                if (storageAuthorization == null) {
                    MotionTextButton(onClick = terminal::connect, enabled = access()) { Text("Reattach") }
                }
            }
        }
    }
}
