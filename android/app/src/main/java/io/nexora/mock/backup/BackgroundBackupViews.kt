package io.nexora.mock.backup

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import io.nexora.mock.design.MetricLabel
import io.nexora.mock.design.MotionOutlinedButton
import io.nexora.mock.design.MotionTextButton
import io.nexora.mock.design.NexoraDialog
import io.nexora.mock.design.SectionTitle

@Composable
internal fun BackupAdministratorDialog(account: String?, result: (CharArray?) -> Unit, purpose: String = "backup") {
    var password by remember { mutableStateOf("") }
    var finished by remember { mutableStateOf(false) }
    val callback by rememberUpdatedState(result)
    DisposableEffect(Unit) {
        onDispose {
            password = ""
            if (!finished) callback(null)
        }
    }
    fun complete(value: CharArray?) {
        finished = true
        password = ""
        callback(value)
    }
    NexoraDialog(
        onDismissRequest = { complete(null) },
        title = { Text("Administrator password") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                account?.let { MetricLabel("Authorize the $purpose for $it.") }
                OutlinedTextField(password, { value ->
                    if (value.length <= 256 && value.none { it == '\n' || it == '\r' || it == '\u0000' }) password = value
                }, label = { Text("Linux sudo password") }, singleLine = true,
                    modifier = Modifier.fillMaxWidth(), visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false))
            }
        },
        confirmButton = {
            MotionTextButton(onClick = { complete(password.toCharArray()) }, enabled = password.isNotEmpty()) {
                Text("Authorize")
            }
        },
        dismissButton = { MotionTextButton(onClick = { complete(null) }) { Text("Cancel") } },
        properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn),
    )
}

@Composable
internal fun BackgroundBackupProgress(state: BackupUi, waiting: Boolean = false) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        val status = if (waiting) "Waiting for connection" else state.backgroundStatus
        status?.let { MetricLabel(it) }
        state.backgroundJob?.let { job ->
            if (status != job.label) MetricLabel("Last server status · ${job.label}")
            job.detail?.let { MetricLabel(it) }
        }
        state.backgroundNotice?.let { MetricLabel(it) }
    }
}

@Composable
internal fun BackupReconnectScreen(state: BackupUi, onReconnect: () -> Unit, onBack: () -> Unit) {
    Column(Modifier.fillMaxWidth().padding(22.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        SectionTitle("Backup")
        BackgroundBackupProgress(state, waiting = true)
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            MotionOutlinedButton(onClick = onReconnect) { Text("Reconnect") }
            MotionTextButton(onClick = onBack) { Text("Connection details") }
        }
    }
}
