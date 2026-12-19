package io.nexora.mock.auth.ui

import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import io.nexora.mock.auth.AuthResult
import io.nexora.mock.auth.Pairing
import io.nexora.mock.design.MotionTextButton
import io.nexora.mock.design.NexoraDialog
import io.nexora.mock.design.PrimaryButton
import kotlinx.coroutines.launch

@Composable
internal fun PairingScreen(
    saved: Pairing?,
    initialError: String?,
    verify: suspend (Pairing) -> AuthResult,
    forget: suspend () -> AuthResult,
    onPaired: () -> Unit,
    onBack: (() -> Unit)?,
) {
    val scope = rememberCoroutineScope()
    var address by rememberSaveable { mutableStateOf(saved?.address.orEmpty()) }
    var fingerprint by rememberSaveable { mutableStateOf(saved?.fingerprint.orEmpty()) }
    var error by rememberSaveable { mutableStateOf(initialError) }
    var busy by remember { mutableStateOf(false) }
    var removing by rememberSaveable { mutableStateOf(false) }
    val scanner = rememberLauncherForActivityResult(ScanContract()) { result ->
        val contents = result.contents ?: return@rememberLauncherForActivityResult
        runCatching { Pairing.qr(contents) }.onSuccess {
            address = it.address
            fingerprint = it.fingerprint
            error = null
        }.onFailure { error = it.message }
    }
    BackHandler(enabled = busy || onBack != null) { if (!busy) onBack?.invoke() }
    Box(Modifier.fillMaxSize()) {
        AuthBackdrop(Modifier.matchParentSize())
        Column(
            Modifier.align(Alignment.Center).widthIn(max = 420.dp).fillMaxWidth()
                .safeDrawingPadding().imePadding().verticalScroll(rememberScrollState()).padding(22.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(if (saved == null) "Pair a Nexora server" else "Manage pairing",
                style = MaterialTheme.typography.headlineSmall)
            Text("Connect NetBird, then scan the QR code from your server’s installer or enter the displayed values.",
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            MotionTextButton(onClick = {
                scanner.launch(ScanOptions().setDesiredBarcodeFormats(ScanOptions.QR_CODE)
                    .setPrompt("Scan the Nexora server QR code").setBeepEnabled(false))
            }, enabled = !busy) { Text("Scan pairing QR code") }
            OutlinedTextField(address, { address = it.take(100); error = null }, Modifier.fillMaxWidth(),
                label = { Text("Server HTTPS address") }, singleLine = true, enabled = !busy,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri))
            OutlinedTextField(fingerprint, { fingerprint = it.take(128); error = null }, Modifier.fillMaxWidth(),
                label = { Text("CA fingerprint") }, enabled = !busy, maxLines = 3)
            error?.let {
                Text(it, Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
            }
            PrimaryButton(onClick = {
                val candidate = runCatching { Pairing.manual(address, fingerprint) }.getOrElse {
                    error = it.message
                    return@PrimaryButton
                }
                busy = true
                error = null
                scope.launch {
                    try {
                        val result = verify(candidate)
                        if (result.success) onPaired() else error = result.message
                    } finally {
                        busy = false
                    }
                }
            }, modifier = Modifier.fillMaxWidth(), enabled = !busy && address.isNotBlank() && fingerprint.isNotBlank()) {
                Text(if (busy) "Verifying…" else "Verify and pair")
            }
            if (saved != null) {
                MotionTextButton(onClick = { removing = true }, enabled = !busy) { Text("Remove pairing") }
            }
            if (onBack != null) MotionTextButton(onClick = onBack, enabled = !busy) { Text("Back") }
        }
    }
    if (removing) NexoraDialog(
        onDismissRequest = { removing = false },
        title = { Text("Remove this server pairing?") },
        text = { Text("Pair again using the installer’s QR code. If the server is offline, its current session expires automatically.") },
        dismissButton = { MotionTextButton(onClick = { removing = false }) { Text("Cancel") } },
        confirmButton = {
            MotionTextButton(onClick = {
                removing = false
                busy = true
                scope.launch {
                    try {
                        val result = forget()
                        if (result.success) {
                            address = ""
                            fingerprint = ""
                            error = null
                        } else error = result.message
                    } finally {
                        busy = false
                    }
                }
            }) { Text("Remove pairing") }
        },
    )
}
