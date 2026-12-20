package io.nexora.mock.files.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import io.nexora.mock.design.MotionTextButton
import io.nexora.mock.design.NexoraBottomSheet
import io.nexora.mock.design.NexoraDialog
import io.nexora.mock.design.PrimaryButton
import io.nexora.mock.design.formatBytes
import io.nexora.mock.files.live.FileTarget
import io.nexora.mock.files.live.LiveEntry
import io.nexora.mock.files.live.FilesDataSource
import io.nexora.mock.files.live.LiveFilesFailure
import io.nexora.mock.files.live.LiveLocation
import io.nexora.mock.files.live.RemoteEntryKind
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
@OptIn(ExperimentalMaterial3Api::class)
internal fun LiveInfoDialog(
    client: FilesDataSource,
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
    var measure by remember(target, readable) { mutableStateOf(false) }
    var measured by remember(target, readable) { mutableStateOf<String?>(null) }

    LaunchedEffect(client, target, readable) {
        if (!readable) return@LaunchedEffect
        try {
            val result = client.stat(target)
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

    LaunchedEffect(client, target, readable, measure) {
        if (!readable || !measure) return@LaunchedEffect
        try {
            val result = client.scan(target, query = null, hidden = true)
            measured = if (result.partial) "At least ${formatBytes(result.bytes)} · Partial result" else formatBytes(result.bytes)
        } catch (failure: LiveFilesFailure) {
            measured = fileMessage(failure)
            reportFailure(failure)
        } finally {
            measure = false
        }
    }

    NexoraBottomSheet(onDismissRequest = dismiss) {
        Column(
            Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text("Properties & permissions", style = MaterialTheme.typography.titleLarge)
            val entry = details
            val failure = issue
            when {
                !ready -> Text("Waiting for the server connection…")
                location == null -> Text("This storage location is unavailable.")
                failure != null -> Text(fileMessage(failure))
                entry == null -> Text("Loading properties…")
                else -> {
                    SelectionContainer {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Property("Name", entry.name)
                            Property("Absolute path", location.absolutePath(target))
                            Property("Type", entry.kind.label)
                            if (!entry.directory) {
                                Property("Size", if (entry.sizeKnown) formatBytes(entry.sizeBytes) else "Unavailable")
                            }
                            Property("Modified", entry.modifiedMs.takeIf { it > 0 }?.let(::dateLabel) ?: "Unavailable")
                            Property("Owner UID", entry.ownerUid?.toString() ?: "Unavailable")
                            Property("Group GID", entry.groupGid?.toString() ?: "Unavailable")
                            val symbolic = symbolicLinuxMode(entry.permissions)
                            Property("Octal mode", if (symbolic != null) entry.permissions else "Unavailable", monospace = true)
                            Property("Symbolic mode", symbolic ?: "Unavailable", monospace = true)
                            if (entry.kind == RemoteEntryKind.Link) {
                                Property("Symbolic link destination", entry.linkTarget ?: "Unavailable")
                            }
                        }
                    }
                    if (entry.directory && client.supportsContent && (location.isHome || !location.system)) {
                        measured?.let { Property("Folder contents", it) }
                        MotionTextButton(enabled = !measure, onClick = { measure = true }) {
                            Text(if (measure) "Calculating…" else "Calculate folder size")
                        }
                    }
                    if (location.filesystemReadOnly == true || location.readOnly) {
                        Text(if (location.filesystemReadOnly == true) "Read-only filesystem" else "Read-only in Nexora",
                            style = MaterialTheme.typography.bodySmall)
                    }
                    Text("Access control lists can affect effective permissions.", style = MaterialTheme.typography.bodySmall)
                }
            }
            MotionTextButton(onClick = dismiss) { Text("Close") }
        }
    }
}

@Composable
private fun Property(label: String, value: String, monospace: Boolean = false) {
    Column {
        Text(label, style = MaterialTheme.typography.labelMedium)
        Text(value, style = MaterialTheme.typography.bodyMedium, fontFamily = FontFamily.Monospace.takeIf { monospace })
    }
}

internal fun symbolicLinuxMode(value: String): String? {
    if (value.length !in 1..4 || value.any { it !in '0'..'7' }) return null
    val mode = value.toInt(8)
    return buildString(9) {
        for (group in 2 downTo 0) {
            val permissions = (mode shr (group * 3)) and 7
            append(if (permissions and 4 != 0) 'r' else '-')
            append(if (permissions and 2 != 0) 'w' else '-')
            val execute = permissions and 1 != 0
            val special = mode and (1 shl (group + 9)) != 0
            append(when {
                special && group == 0 -> if (execute) 't' else 'T'
                special -> if (execute) 's' else 'S'
                execute -> 'x'
                else -> '-'
            })
        }
    }
}
