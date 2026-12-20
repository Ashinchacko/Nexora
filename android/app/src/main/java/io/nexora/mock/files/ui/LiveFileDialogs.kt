package io.nexora.mock.files.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import io.nexora.mock.design.MotionTextButton
import io.nexora.mock.design.NexoraDialog
import io.nexora.mock.design.PrimaryButton
import io.nexora.mock.design.formatBytes
import io.nexora.mock.files.live.FileTarget
import io.nexora.mock.files.live.LiveEntry
import io.nexora.mock.files.live.LiveFilesClient
import io.nexora.mock.files.live.LiveFilesFailure
import io.nexora.mock.files.live.LiveLocation
import io.nexora.mock.files.live.validLiveFileName
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

@Composable
internal fun LiveNameDialog(
    originalName: String?,
    busy: Boolean,
    writable: Boolean,
    error: String?,
    onEdit: () -> Unit,
    dismiss: () -> Unit,
    submit: (String) -> Unit
) {
    var name by rememberSaveable(originalName) { mutableStateOf(originalName.orEmpty()) }
    val valid = validLiveFileName(name)
    val changed = name != originalName
    val message = error ?: when {
        busy -> "Saving…"
        !writable -> "This folder is currently unavailable for changes."
        name.isNotEmpty() && !valid -> "Use a valid file name up to 255 bytes, with no slashes or surrounding spaces."
        else -> null
    }
    NexoraDialog(
        onDismissRequest = { if (!busy) dismiss() },
        title = { Text(if (originalName == null) "Create folder" else "Rename") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it; onEdit() },
                    label = { Text(if (originalName == null) "Folder name" else "Name") },
                    modifier = Modifier.fillMaxWidth(),
                    enabled = !busy && writable,
                    singleLine = true,
                    isError = error != null || (name.isNotEmpty() && !valid),
                    supportingText = message?.let { { Text(it) } }
                )
            }
        },
        dismissButton = { MotionTextButton(onClick = dismiss, enabled = !busy) { Text("Cancel") } },
        confirmButton = {
            PrimaryButton(
                onClick = { submit(name) },
                enabled = valid && changed && !busy && writable
            ) { Text(if (originalName == null) "Create" else "Rename") }
        }
    )
}

@Composable
internal fun LiveInfoDialog(
    client: LiveFilesClient,
    target: FileTarget,
    location: LiveLocation?,
    ready: Boolean,
    dismiss: () -> Unit,
    onFailure: (LiveFilesFailure) -> Unit,
    onLoaded: (LiveEntry) -> Unit
) {
    val reportFailure by rememberUpdatedState(onFailure)
    val reportLoaded by rememberUpdatedState(onLoaded)
    val readable = ready && location != null
    var details by remember(client, target, readable) { mutableStateOf<LiveEntry?>(null) }
    var issue by remember(client, target, readable) { mutableStateOf<LiveFilesFailure?>(null) }
    var recorded by remember(target) { mutableStateOf(false) }

    LaunchedEffect(client, target, readable) {
        if (!readable) return@LaunchedEffect
        try {
            val result = client.info(target)
            currentCoroutineContext().ensureActive()
            details = result
            if (!recorded) {
                recorded = true
                reportLoaded(result)
            }
        } catch (failure: LiveFilesFailure) {
            currentCoroutineContext().ensureActive()
            issue = failure
            reportFailure(failure)
        }
    }

    NexoraDialog(
        onDismissRequest = dismiss,
        title = { Text("Properties & permissions") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                val entry = details
                val failure = issue
                when {
                    !ready -> Text("Waiting for the server connection…")
                    location == null -> Text("This storage location is unavailable.")
                    failure != null -> Text(fileMessage(failure))
                    entry == null -> Text("Loading properties…")
                    else -> {
                        Property("Name", location.nameFor(target))
                        Property("Location", if (target.path.isEmpty()) location.mountPath
                            else "${location.mountPath.trimEnd('/')}/${target.path}")
                        Property("Type", if (entry.directory) "Folder" else "File")
                        if (!entry.directory) Property("Size", formatBytes(entry.sizeBytes))
                        Property("Modified", dateLabel(entry.modifiedMs))
                        Property("Permissions", entry.permissions)
                    }
                }
            }
        },
        confirmButton = { MotionTextButton(onClick = dismiss) { Text("Close") } }
    )
}

@Composable
private fun Property(label: String, value: String) {
    Column {
        Text(label, style = MaterialTheme.typography.labelMedium)
        Text(value, style = MaterialTheme.typography.bodyMedium)
    }
}
