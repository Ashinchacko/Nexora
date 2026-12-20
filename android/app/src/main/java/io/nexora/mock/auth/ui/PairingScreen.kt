package io.nexora.mock.auth.ui

import androidx.activity.compose.BackHandler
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
import io.nexora.mock.auth.AuthResult
import io.nexora.mock.auth.Pairing
import io.nexora.mock.design.MotionDestination
import io.nexora.mock.design.MotionOutlinedButton
import io.nexora.mock.design.MotionTextButton
import io.nexora.mock.design.PrimaryButton
import kotlinx.coroutines.launch

private enum class PairingPage { Connect, Scanner, Manual, SshKey }

@Composable
internal fun PairingScreen(
    saved: Pairing?,
    initialError: String?,
    verify: suspend (Pairing) -> AuthResult,
    onBack: (() -> Unit)?,
) {
    val scope = rememberCoroutineScope()
    var page by rememberSaveable { mutableStateOf(PairingPage.Connect) }
    var address by rememberSaveable(saved) { mutableStateOf(saved?.address.orEmpty()) }
    var fingerprint by rememberSaveable(saved) { mutableStateOf(saved?.fingerprint.orEmpty()) }
    var error by rememberSaveable(initialError) { mutableStateOf(initialError) }
    var busy by remember { mutableStateOf(false) }
    var scanned by remember { mutableStateOf<Pairing?>(null) }

    fun connect(candidate: Pairing) {
        if (busy) return
        busy = true
        error = null
        scope.launch {
            try {
                val result = verify(candidate)
                if (!result.success) error = result.message
            } finally {
                busy = false
            }
        }
    }

    fun back() {
        if (busy) return
        if (page == PairingPage.Connect) onBack?.invoke()
        else page = PairingPage.Connect
    }

    BackHandler(enabled = busy || page != PairingPage.Connect || onBack != null, onBack = ::back)
    MotionDestination(page, direction = if (page == PairingPage.Connect) -1 else 1, modifier = Modifier.fillMaxSize()) {
        Box(Modifier.fillMaxSize()) {
            AuthBackdrop(Modifier.matchParentSize())
            Column(
                Modifier.align(Alignment.Center).widthIn(max = 420.dp).fillMaxWidth()
                    .safeDrawingPadding().imePadding().verticalScroll(rememberScrollState()).padding(22.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                when (page) {
                    PairingPage.Connect -> {
                        Column(
                            Modifier.fillMaxWidth().padding(bottom = 12.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                        ) {
                            NexoraBrandLogo(Modifier.size(SignInLogoSize))
                            Spacer(Modifier.height(SignInWordmarkGap))
                            NexoraWordmark(Modifier.size(SignInWordmarkWidth, SignInWordmarkHeight))
                        }
                        Text("Connect Server", style = MaterialTheme.typography.headlineSmall)
                        Text("Connect this phone to NetBird, then scan your installer QR code.",
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                        PairingFeedback(error, busy)
                        if (scanned != null && error != null) {
                            PrimaryButton(onClick = { scanned?.let(::connect) }, modifier = Modifier.fillMaxWidth()) {
                                Text("Retry verification")
                            }
                        }
                        PrimaryButton(onClick = { error = null; page = PairingPage.Scanner },
                            enabled = !busy, modifier = Modifier.fillMaxWidth()) {
                            Text("Scan QR code")
                        }
                        MotionOutlinedButton(onClick = { error = null; page = PairingPage.Manual },
                            modifier = Modifier.fillMaxWidth(), enabled = !busy) {
                            Text("Enter details manually")
                        }
                        MotionTextButton(onClick = { page = PairingPage.SshKey }, enabled = !busy) {
                            Text("SSH key setup")
                        }
                        if (onBack != null) MotionTextButton(onClick = ::back, enabled = !busy) { Text("Back") }
                    }
                    PairingPage.SshKey -> SshKeySetup(onContinue = ::back)
                    PairingPage.Scanner -> PairingQrScanner(
                        onPairing = { candidate ->
                            address = candidate.address
                            fingerprint = candidate.fingerprint
                            scanned = candidate
                            page = PairingPage.Connect
                            connect(candidate)
                        },
                        onManual = { page = PairingPage.Manual },
                        onBack = ::back,
                    )
                    PairingPage.Manual -> {
                        Text("Enter server details", style = MaterialTheme.typography.headlineSmall)
                        OutlinedTextField(address, { address = it.take(100); error = null }, Modifier.fillMaxWidth(),
                            label = { Text("Server HTTPS address") }, singleLine = true, enabled = !busy,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri))
                        OutlinedTextField(fingerprint, { fingerprint = it.take(128); error = null }, Modifier.fillMaxWidth(),
                            label = { Text("CA fingerprint") }, enabled = !busy, maxLines = 3,
                            keyboardOptions = KeyboardOptions(autoCorrectEnabled = false))
                        PairingFeedback(error, busy)
                        PrimaryButton(onClick = {
                            val candidate = runCatching { Pairing.manual(address, fingerprint) }.getOrElse {
                                error = it.message
                                return@PrimaryButton
                            }
                            connect(candidate)
                        }, modifier = Modifier.fillMaxWidth(),
                            enabled = !busy && address.isNotBlank() && fingerprint.isNotBlank()) {
                            Text("Verify and pair")
                        }
                        MotionTextButton(onClick = ::back, enabled = !busy) { Text("Back") }
                    }
                }
            }
        }
    }
}

@Composable
private fun PairingFeedback(error: String?, busy: Boolean) {
    val message = if (busy) "Verifying server…" else error
    if (message != null) {
        Text(message, Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            style = MaterialTheme.typography.bodySmall,
            color = if (busy) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.error)
    }
}
