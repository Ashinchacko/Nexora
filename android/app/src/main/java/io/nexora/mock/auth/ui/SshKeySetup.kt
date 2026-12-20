package io.nexora.mock.auth.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import io.nexora.mock.design.MotionOutlinedButton
import io.nexora.mock.design.MotionTextButton
import io.nexora.mock.design.NexoraDialog
import io.nexora.mock.design.PrimaryButton
import io.nexora.mock.ssh.SshKeyStore
import io.nexora.mock.ssh.SshPublicKey
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun SshKeySetup(onContinue: () -> Unit, onDelete: () -> Unit = {}, continueLabel: String = "Continue to server pairing") {
    val context = LocalContext.current
    val store = remember(context.applicationContext) { SshKeyStore(context.applicationContext) }
    val scope = rememberCoroutineScope()
    var publicKey by remember { mutableStateOf<SshPublicKey?>(null) }
    var busy by remember { mutableStateOf(true) }
    var error by remember { mutableStateOf<String?>(null) }
    var confirmDelete by remember { mutableStateOf(false) }

    suspend fun load(operation: () -> SshPublicKey?) {
        busy = true
        error = null
        try {
            publicKey = withContext(Dispatchers.IO) { operation() }
        } catch (failure: CancellationException) {
            throw failure
        } catch (_: Exception) {
            error = "The device could not read or update its SSH key."
        } finally {
            busy = false
        }
    }
    LaunchedEffect(store) { load(store::publicKey) }

    Text("SSH key setup", style = MaterialTheme.typography.headlineSmall)
    Text("Ed25519 · Device key", color = MaterialTheme.colorScheme.onSurfaceVariant)
    val key = publicKey
    if (key != null) {
        SelectionContainer {
            Column {
                Text(key.text, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
                Text(key.fingerprint, style = MaterialTheme.typography.bodySmall)
            }
        }
        MotionOutlinedButton(onClick = {
            context.getSystemService(ClipboardManager::class.java)
                .setPrimaryClip(ClipData.newPlainText("Nexora SSH public key", key.text))
        }, enabled = !busy, modifier = Modifier.fillMaxWidth()) { Text("Copy public key") }
        MotionOutlinedButton(onClick = {
            val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, key.text)
            context.startActivity(Intent.createChooser(send, "Share public key"))
        }, enabled = !busy, modifier = Modifier.fillMaxWidth()) { Text("Share public key") }
    } else {
        MotionOutlinedButton(onClick = { scope.launch { load(store::generate) } }, enabled = !busy,
            modifier = Modifier.fillMaxWidth()) { Text("Generate SSH key") }
    }
    Text("Paste the public key into the Nexora installer or run sudo nexora-setup ssh-add-key on the server.",
        style = MaterialTheme.typography.bodySmall)
    if (error != null) Text(requireNotNull(error), color = MaterialTheme.colorScheme.error)
    PrimaryButton(onClick = onContinue, enabled = !busy, modifier = Modifier.fillMaxWidth()) { Text(continueLabel) }
    if (key != null || error != null) {
        MotionTextButton(onClick = { confirmDelete = true }, enabled = !busy) { Text("Delete device key") }
    }
    if (confirmDelete) NexoraDialog(
        onDismissRequest = { confirmDelete = false },
        title = { Text("Delete this device’s SSH key?") },
        text = { Text("This closes the terminal and removes the private key from this phone. To revoke server access, remove the public-key fingerprint with sudo nexora-setup ssh-remove-key.") },
        dismissButton = { MotionTextButton(onClick = { confirmDelete = false }) { Text("Cancel") } },
        confirmButton = {
            MotionTextButton(onClick = {
                confirmDelete = false
                onDelete()
                scope.launch { load { store.delete(); null } }
            }) { Text("Delete key") }
        },
    )
}
