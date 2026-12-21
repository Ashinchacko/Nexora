package io.nexora.mock.terminal

import android.content.ClipboardManager
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.nexora.mock.R
import io.nexora.mock.auth.PairedConnection
import io.nexora.mock.auth.AuthResult
import io.nexora.mock.auth.SshTarget
import io.nexora.mock.auth.ui.SshKeySetup
import io.nexora.mock.design.MetricLabel
import io.nexora.mock.design.MotionIconButton
import io.nexora.mock.design.MotionTextButton
import io.nexora.mock.design.NexoraDialog
import kotlinx.coroutines.launch

@Composable
internal fun SshTerminalScreen(
    terminal: SshTerminalModel,
    connection: PairedConnection,
    sessionId: String,
    allowed: () -> Boolean,
    saveSshTarget: suspend (SshTarget) -> AuthResult,
    keyboardVisible: Boolean,
    modifier: Modifier = Modifier,
) {
    val pairing = connection.pairing
    val target = pairing.ssh
    val terminalStatus by terminal.status.collectAsStateWithLifecycle()
    val buffer by terminal.buffer.collectAsStateWithLifecycle()
    val enabled = terminalStatus == TerminalStatus.Connected
    val connecting = terminalStatus in setOf(TerminalStatus.Connecting, TerminalStatus.Verifying, TerminalStatus.Authenticating)
    val context = LocalContext.current
    val hostView = LocalView.current
    val keyboard = remember(hostView) { TerminalKeyboard(hostView) }
    var menu by remember { mutableStateOf(false) }
    var showKey by remember { mutableStateOf(false) }
    var showSettings by remember { mutableStateOf(false) }
    var paste by remember { mutableStateOf<TerminalPaste?>(null) }
    var clipboardFeedback by remember { mutableStateOf<String?>(null) }
    val access by rememberUpdatedState(allowed)

    LaunchedEffect(terminal, sessionId, pairing) { terminal.open(sessionId, pairing) { access() } }

    fun connect() {
        terminal.open(sessionId, pairing) { access() }
        terminal.connect()
    }

    fun requestPaste() {
        if (!enabled || !access()) return
        val clipboard = context.getSystemService(ClipboardManager::class.java)
        val value = clipboard.primaryClip?.let { if (it.itemCount == 1) it.getItemAt(0).text?.toString() else null }
        when (val proposed = prepareTerminalPaste(value)) {
            TerminalPaste.Empty -> clipboardFeedback = "Clipboard has no text."
            TerminalPaste.TooLong -> clipboardFeedback = "Clipboard text exceeds the paste limit."
            TerminalPaste.Unsafe, is TerminalPaste.Review -> paste = proposed
            is TerminalPaste.Ready -> {
                clipboardFeedback = if (buffer?.paste(proposed.text) == true) null else "Clipboard text could not be pasted."
            }
        }
    }

    Column(modifier.fillMaxSize().background(Color.Black)) {
        Row(Modifier.fillMaxWidth().padding(start = 12.dp, end = 2.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("Terminal", style = MaterialTheme.typography.titleSmall)
                val host = connection.server?.hostname ?: connection.server?.name ?: pairing.ip
                val status = if (target == null) "Not configured" else terminalStatus.label
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                    Box(Modifier.size(6.dp).background(
                        if (enabled) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.outline,
                        CircleShape,
                    ).semantics { contentDescription = status })
                    Text(if (target == null) host else "${target.username}@$host",
                        Modifier.weight(1f, fill = false), style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    if (!enabled) MetricLabel(status)
                }
            }
            MotionIconButton(enabled = enabled && buffer != null && access(),
                onClick = { if (keyboardVisible) keyboard.hide() else keyboard.show() }) {
                Icon(painterResource(R.drawable.ic_terminal_keyboard),
                    if (keyboardVisible) "Hide keyboard" else "Show keyboard", Modifier.size(21.dp))
            }
            Box {
                MotionIconButton(onClick = { menu = true }) {
                    Icon(painterResource(R.drawable.ic_more), "Terminal options", Modifier.size(21.dp))
                }
                DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                    fun run(action: () -> Unit) { menu = false; action() }
                    if (target != null) {
                        DropdownMenuItem(text = { Text(if (enabled || connecting) "Disconnect" else "Connect") },
                            onClick = { run { if (enabled || connecting) terminal.disconnect() else connect() } })
                        DropdownMenuItem(text = { Text("Reconnect") }, onClick = { run { terminal.disconnect(); connect() } })
                    }
                    DropdownMenuItem(text = { Text("Clear scrollback") }, enabled = buffer != null,
                        onClick = { run { buffer?.clearScrollback() } })
                    DropdownMenuItem(text = { Text("Paste") }, enabled = enabled, onClick = { run(::requestPaste) })
                    DropdownMenuItem(text = { Text("SSH connection settings") }, onClick = { run { showSettings = true } })
                    DropdownMenuItem(text = { Text("View device public key") }, onClick = { run { showKey = true } })
                }
            }
        }
        val message = when {
            target == null -> "Configure SSH on the server, then scan its trusted pairing QR code."
            terminalStatus == TerminalStatus.HostKey -> "The SSH host key does not match pairing. Verify the key at the server console before pairing again."
            terminalStatus == TerminalStatus.Unauthorized -> "Authorize this phone with sudo nexora-setup ssh-add-key on the server."
            terminalStatus == TerminalStatus.NoKey -> "Generate a device key in SSH key setup and authorize its public key on the server."
            terminalStatus == TerminalStatus.NoVpn -> "Reconnect this phone to NetBird, then reconnect the terminal."
            terminalStatus == TerminalStatus.Unavailable -> "Check OpenSSH and the NetBird administrator policy on the server."
            else -> null
        }
        (clipboardFeedback ?: message)?.let { Text(it, Modifier.padding(horizontal = 14.dp, vertical = 5.dp),
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
        buffer?.let { screen ->
            key(screen) {
                TerminalSurface(screen, enabled = enabled && access(), keyboard = keyboard,
                    keyboardVisible = keyboardVisible, onPasteRequest = ::requestPaste,
                    modifier = Modifier.weight(1f).fillMaxWidth())
            }
        }
    }
    if (showKey) NexoraDialog(
        onDismissRequest = { showKey = false },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                SshKeySetup(onContinue = { showKey = false }, onDelete = terminal::clear, continueLabel = "Done")
            }
        },
        confirmButton = {},
    )
    if (showSettings) SshSettings(pairing.ip, target, onDismiss = { showSettings = false }, save = {
        terminal.clear()
        saveSshTarget(it)
    })
    paste?.let { pending ->
        NexoraDialog(
            onDismissRequest = { paste = null },
            title = { Text(if (pending is TerminalPaste.Review) "Review multiline paste" else "Clipboard contains control characters") },
            text = {
                Text(if (pending is TerminalPaste.Review)
                    "Line breaks and tabs will be replaced with spaces so you can review the input before pressing Enter."
                else "Remove the control characters before trying to paste again.")
            },
            dismissButton = {
                if (pending is TerminalPaste.Review) MotionTextButton(onClick = { paste = null }) { Text("Cancel") }
            },
            confirmButton = {
                MotionTextButton(onClick = {
                    paste = null
                    if (pending is TerminalPaste.Review && enabled && access()) {
                        clipboardFeedback = if (buffer?.paste(pending.text) == true) null else "Clipboard text could not be pasted."
                    }
                }) { Text(if (pending is TerminalPaste.Review) "Paste as one line" else "OK") }
            },
        )
    }
}

@Composable
private fun SshSettings(ip: String, existing: SshTarget?, onDismiss: () -> Unit, save: suspend (SshTarget) -> AuthResult) {
    val scope = rememberCoroutineScope()
    var username by remember { mutableStateOf(existing?.username.orEmpty()) }
    var port by remember { mutableStateOf((existing?.port ?: 22).toString()) }
    var fingerprint by remember { mutableStateOf(existing?.hostKeyFingerprint.orEmpty()) }
    var confirmed by remember { mutableStateOf(false) }
    var saving by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val target = remember(username, port, fingerprint) {
        runCatching { SshTarget(port.toInt(), username.trim(), "ssh-ed25519", fingerprint.trim()) }.getOrNull()
    }

    NexoraDialog(
        onDismissRequest = { if (!saving) onDismiss() },
        title = { Text("SSH connection settings") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(7.dp)) {
                Text("Paired NetBird address · $ip")
                OutlinedTextField(username, { username = it.take(32); confirmed = false }, singleLine = true,
                    label = { Text("Linux username") }, enabled = !saving)
                OutlinedTextField(port, { port = it.filter(Char::isDigit).take(5); confirmed = false }, singleLine = true,
                    label = { Text("SSH port") }, enabled = !saving)
                OutlinedTextField(fingerprint, { fingerprint = it.take(64); confirmed = false }, singleLine = true,
                    label = { Text("Ed25519 host fingerprint") }, enabled = !saving)
                Text("Get the host fingerprint from the trusted server console or nexora-setup. If a host key changed unexpectedly, verify the reason before saving.",
                    style = MaterialTheme.typography.bodySmall)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(confirmed, { confirmed = it }, enabled = !saving)
                    Text("I verified this fingerprint on the server.")
                }
                error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            }
        },
        dismissButton = { MotionTextButton(onClick = onDismiss, enabled = !saving) { Text("Cancel") } },
        confirmButton = {
            MotionTextButton(enabled = !saving && confirmed && target != null, onClick = {
                val selected = target ?: return@MotionTextButton
                saving = true
                scope.launch {
                    try {
                        val result = save(selected)
                        if (result.success) onDismiss() else error = result.message
                    } finally { saving = false }
                }
            }) { Text("Save SSH settings") }
        },
    )
}
