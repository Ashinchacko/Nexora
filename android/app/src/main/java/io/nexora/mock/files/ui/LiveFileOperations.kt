package io.nexora.mock.files.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import io.nexora.mock.design.MotionTextButton
import io.nexora.mock.design.NexoraBottomSheet
import io.nexora.mock.design.NexoraDialog
import io.nexora.mock.design.PrimaryButton
import io.nexora.mock.design.formatBytes
import io.nexora.mock.files.live.*
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.security.MessageDigest
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

@Composable
internal fun rememberLiveUpload(
    client: FilesDataSource,
    beginPicker: () -> Boolean,
    endPicker: () -> Boolean,
    report: (String) -> Unit,
    onDone: () -> Unit,
): (FileTarget) -> Unit {
    val scope = rememberCoroutineScope()
    val queue = client.phoneTransfers
    val notify by rememberUpdatedState(report)
    val refresh by rememberUpdatedState(onDone)
    var pending by remember(client) { mutableStateOf<TransferEndpoint?>(null) }
    var preparing by remember(client) { mutableStateOf(false) }

    if (queue != null) {
        val issue by queue.issue.collectAsStateWithLifecycle()
        LaunchedEffect(issue) { issue?.let(notify) }
        val uploads by queue.jobs.collectAsStateWithLifecycle()
        val completed = uploads.firstOrNull { it.operation == "upload" && it.state == "succeeded" }?.id
        LaunchedEffect(completed) { if (completed != null) refresh() }
    }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        val target = pending
        pending = null
        if (endPicker() && target != null && uris.isNotEmpty()) {
            if (uris.size > 50) notify("Select at most 50 files per upload.")
            else {
                queue?.uploads(target, uris)
                notify("Check Transfers for upload progress.")
            }
        }
    }
    return { target ->
        if (queue == null || !client.supportsManagement) notify("Enable the current Nexora Files helper for resumable uploads.")
        else if (pending == null && !preparing) {
            preparing = true
            scope.launch {
                try {
                    val endpoint = client.transferEndpoint(target)
                    if (!beginPicker()) return@launch
                    pending = endpoint
                    picker.launch(arrayOf("*/*"))
                } catch (_: android.content.ActivityNotFoundException) {
                    pending = null
                    endPicker()
                    notify("No Android document provider is available.")
                } catch (failure: LiveFilesFailure) {
                    notify(fileMessage(failure))
                } finally {
                    preparing = false
                }
            }
        }
    }
}

@Composable
internal fun rememberLiveFolderUpload(
    client: FilesDataSource,
    beginPicker: () -> Boolean,
    endPicker: () -> Boolean,
    report: (String) -> Unit,
    onDone: () -> Unit,
): (FileTarget) -> Unit {
    val resolver = LocalContext.current.contentResolver
    val scope = rememberCoroutineScope()
    val notify by rememberUpdatedState(report)
    val refresh by rememberUpdatedState(onDone)
    var pending by remember(client) { mutableStateOf<Pair<FileTarget, TransferEndpoint>?>(null) }
    var busy by remember(client) { mutableStateOf(false) }
    val queue = client.phoneTransfers
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { tree ->
        val selected = pending
        pending = null
        if (endPicker() && tree != null && selected != null && queue != null) {
            busy = true
            scope.launch {
                var created = false
                try {
                    val plan = scanUploadFolder(resolver, tree)
                    val target = client.transferEndpoint(selected.first)
                    if (target != selected.second) throw LiveFilesFailure("file_changed", "The destination changed. Choose it again.")
                    val path = SftpPathPolicy.resolve(target.path, plan.name)
                    (plan.directories.asSequence() + plan.files.asSequence().map(FolderUploadFile::parts)).forEach { parts ->
                        SftpPathPolicy.resolve(path, parts.joinToString("/"))
                    }
                    val rootEntry = client.mkdir(selected.first, plan.name)
                    created = true
                    val root = FileTarget(selected.first.locationId, rootEntry.path)
                    val endpoint = client.transferEndpoint(root)
                    if (endpoint.mountId != target.mountId) transferChanged()
                    val folders = mutableMapOf(emptyList<String>() to (root to endpoint))
                    suspend fun verify(relative: List<String>): Pair<FileTarget, TransferEndpoint> {
                        val (folder, original) = folders.getValue(relative)
                        val current = client.transferEndpoint(folder)
                        if (current.mountId != target.mountId ||
                            folderInodeKey(current.identity) != folderInodeKey(original.identity)) transferChanged()
                        return folder to current
                    }
                    for (parts in plan.directories) {
                        val (parent, _) = verify(parts.dropLast(1))
                        val entry = client.mkdir(parent, parts.last())
                        val child = FileTarget(root.locationId, entry.path)
                        folders[parts] = child to client.transferEndpoint(child)
                    }
                    if (plan.files.isEmpty()) notify("Folder created.")
                    else {
                        val parents = plan.files.map { it.parts.dropLast(1) }.distinct().associateWith { verify(it).second }
                        queue.folderUploads(parents, tree, plan.files)
                        notify("Check Transfers for the folder's files.")
                    }
                } catch (failure: LiveFilesFailure) {
                    notify(if (created) "${fileMessage(failure)} Some folders may already exist." else fileMessage(failure))
                } catch (_: SecurityException) {
                    notify("Android denied access to the selected folder.")
                } catch (_: IllegalArgumentException) {
                    notify("Android could not read the selected folder.")
                } finally {
                    if (created) refresh()
                    busy = false
                }
            }
        }
    }
    return { target ->
        if (!busy && pending == null && queue != null && client.supportsManagement) {
            busy = true
            scope.launch {
                try {
                    val endpoint = client.transferEndpoint(target)
                    if (!beginPicker()) return@launch
                    pending = target to endpoint
                    picker.launch(null)
                } catch (_: android.content.ActivityNotFoundException) {
                    pending = null
                    endPicker()
                    notify("No Android document provider is available.")
                } catch (failure: LiveFilesFailure) {
                    notify(fileMessage(failure))
                } finally {
                    busy = false
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun LiveTransferQueue(client: FilesDataSource, ready: Boolean, dismiss: () -> Unit, onUpdate: () -> Unit) {
    var jobs by remember(client) { mutableStateOf<List<LiveFileJob>>(emptyList()) }
    val phoneJobs by client.localTransfers.collectAsStateWithLifecycle()
    val queue = client.phoneTransfers
    val phone = queue?.items?.collectAsStateWithLifecycle()?.value.orEmpty().associateBy { it.id }
    val issue = queue?.issue?.collectAsStateWithLifecycle()?.value
    var confirm by remember(client) { mutableStateOf<Pair<PhoneTransfer, TransferAction>?>(null) }
    var error by remember(client) { mutableStateOf<String?>(null) }
    var loaded by remember(client) { mutableStateOf(false) }
    val refresh by rememberUpdatedState(onUpdate)
    LaunchedEffect(client, ready) {
        if (!ready) return@LaunchedEffect
        while (true) {
            try {
                val fresh = client.jobs()
                if (loaded && fresh.any { current ->
                    val previous = jobs.firstOrNull { it.id == current.id }
                    previous != null && previous.state != current.state &&
                        current.state in setOf("succeeded", "skipped", "failed", "cancelled", "interrupted")
                }) refresh()
                jobs = fresh
                loaded = true
                error = null
            } catch (failure: LiveFilesFailure) {
                error = fileMessage(failure)
            }
            delay(2_000)
        }
    }
    NexoraBottomSheet(onDismissRequest = dismiss) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
            Text("Transfers", style = MaterialTheme.typography.titleLarge)
            issue?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            if (!ready || error != null) Text(error ?: "Waiting for the server connection.")
            else if (!loaded) LinearProgressIndicator(Modifier.fillMaxWidth())
            else if (jobs.isEmpty() && phoneJobs.isEmpty()) Text("No transfers.")
            LazyColumn(Modifier.heightIn(max = 390.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                items((phoneJobs + jobs.filterNot { it.id in phone }).distinctBy { it.id }, key = { it.id }) { item ->
                    Column(Modifier.fillMaxWidth().padding(vertical = 6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        val verb = when (item.operation) {
                            "size" -> "Folder size"
                            "chown" -> if (item.administrator) "Change ownership" else "Change group"
                            "chmod" -> "Change permissions"
                            "acl" -> "Change access control"
                            "mkdir" -> "Create folder"
                            "create" -> "Create file"
                            "grant_root" -> "Grant access to mount root"
                            "zip" -> "Create ZIP"
                            "extract" -> "Extract ZIP"
                            else -> item.operation.replaceFirstChar(Char::uppercaseChar)
                        }
                        val state = when (item.state) {
                            "succeeded" -> "Completed"
                            "running" -> if (item.id in phone) "Active" else "Running on server"
                            "blocked" -> "Authentication required"
                            "waiting" -> "Waiting for connection"
                            "unconfirmed" -> "Acceptance unconfirmed"
                            else -> item.state.replaceFirstChar(Char::uppercaseChar)
                        }
                        Text("$verb · $state", style = MaterialTheme.typography.titleSmall)
                        if (item.administrator) Text("Administrator", style = MaterialTheme.typography.labelMedium)
                        item.name?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                        item.message?.takeIf { it.isNotBlank() }?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                        if (item.operation == "size" && item.state == "succeeded") {
                            Text(formatBytes(item.total ?: item.bytes))
                        } else if (item.total == null && item.bytes > 0) {
                            Text(formatBytes(item.bytes))
                        } else item.total?.takeIf { it > 0 }?.let { total ->
                            val progress = (item.bytes.toDouble() / total).toFloat().coerceIn(0f, 1f)
                            LinearProgressIndicator(progress = { progress }, modifier = Modifier.fillMaxWidth())
                            Text("${formatBytes(item.bytes)} of ${formatBytes(total)}")
                        }
                        val local = phone[item.id]
                        if (local != null && queue != null) {
                            TransferDetails(local) { action ->
                                if (action == TransferAction.Cancel || action == TransferAction.Restart) {
                                    confirm = local to action
                                } else queue.change(local.id, action)
                            }
                        } else {
                            listOfNotNull(item.source, item.destination).takeIf { it.isNotEmpty() }?.let { paths ->
                                Text(paths.joinToString(" → "), style = MaterialTheme.typography.bodySmall)
                            }
                            item.updatedAt?.let { UpdatedTime(it) }
                        }
                        HorizontalDivider()
                    }
                }
            }
            MotionTextButton(onClick = dismiss) { Text("Close") }
        }
    }
    confirm?.let { (transfer, action) ->
        val restart = action == TransferAction.Restart
        NexoraDialog(onDismissRequest = { confirm = null },
            title = { Text(if (restart) "Restart transfer?" else "Cancel transfer?") },
            text = { Text(if (restart) "Discard partial work for ${transfer.name} and start again from zero?"
                else "Cancel ${transfer.name} and discard its partial transfer? Completed files will be kept.") },
            dismissButton = { MotionTextButton(onClick = { confirm = null }) { Text("Go back") } },
            confirmButton = { MotionTextButton(onClick = { queue?.change(transfer.id, action); confirm = null }) {
                Text(if (restart) "Restart" else "Cancel transfer")
            } })
    }
}

@Composable
private fun TransferDetails(item: PhoneTransfer, act: (TransferAction) -> Unit) {
    val style = MaterialTheme.typography.bodySmall
    Text(if (item.upload) "Android → ${item.remote.path}" else "${item.remote.path} → Android", style = style)
    val started = remember(item.id, item.state) { item.updated to item.offset }
    val elapsed = item.updated - started.first
    val delta = item.offset - started.second
    if (item.state == "running" && !item.publishing && elapsed > 0 && delta > 0) {
        val rate = (delta * 1000 / elapsed).coerceAtLeast(1)
        val remaining = (item.size - item.offset) / rate
        Text("${formatBytes(rate)}/s · ${remaining / 60}m ${remaining % 60}s estimated", style = style)
    }
    UpdatedTime(item.updated)
    if (item.actions.isNotEmpty()) {
        FlowRow(Modifier.fillMaxWidth()) {
            item.actions.forEach { action ->
                MotionTextButton(onClick = { act(action) }) { Text(action.name) }
            }
        }
    }
}

@Composable
private fun UpdatedTime(value: Long) {
    val time = java.text.DateFormat.getDateTimeInstance(java.text.DateFormat.SHORT, java.text.DateFormat.MEDIUM)
    Text("Updated ${time.format(java.util.Date(value))}", style = MaterialTheme.typography.bodySmall)
}

private const val EDIT_LIMIT = 256L * 1024

@Composable
internal fun LiveTextEditor(client: FilesDataSource, file: LiveDownload, dismiss: () -> Unit, onSaved: () -> Unit) {
    var original by remember(file) { mutableStateOf<String?>(null) }
    var hash by remember(file) { mutableStateOf<String?>(null) }
    var text by remember(file) { mutableStateOf(TextFieldValue()) }
    var error by remember(file) { mutableStateOf<String?>(null) }
    var busy by remember(file) { mutableStateOf(false) }
    var discard by remember(file) { mutableStateOf(false) }
    var undo by remember(file) { mutableStateOf(emptyList<TextFieldValue>()) }
    var redo by remember(file) { mutableStateOf(emptyList<TextFieldValue>()) }
    var find by remember(file) { mutableStateOf("") }
    val scope = rememberCoroutineScope()
    LaunchedEffect(client, file) {
        try {
            val buffer = ByteArrayOutputStream()
            client.copyTo(file.target, file.entry, buffer, EDIT_LIMIT) { _, _ -> }
            val bytes = buffer.toByteArray()
            try {
                val loaded = Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString()
                if (loaded.any { it.isISOControl() && it !in "\n\r\t" }) throw IOException("This file contains binary data.")
                hash = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it.toInt() and 255) }
                original = loaded
                text = TextFieldValue(loaded)
            } finally {
                bytes.fill(0)
            }
        } catch (failure: IOException) {
            error = failure.message ?: "This file is not editable UTF-8 text."
        }
    }
    val edited = original != null && original != text.text
    fun close() { if (!busy) { if (edited) discard = true else dismiss() } }
    val font = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace)
    NexoraDialog(onDismissRequest = ::close, title = { Text(file.entry.name) }, text = {
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            if (original == null && error == null) LinearProgressIndicator(Modifier.fillMaxWidth())
            if (original != null) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    MotionTextButton(enabled = !busy && undo.isNotEmpty(), onClick = {
                        redo = (redo + text).takeLast(20); text = undo.last(); undo = undo.dropLast(1)
                    }) { Text("Undo") }
                    MotionTextButton(enabled = !busy && redo.isNotEmpty(), onClick = {
                        undo = (undo + text).takeLast(20); text = redo.last(); redo = redo.dropLast(1)
                    }) { Text("Redo") }
                }
                Row {
                    OutlinedTextField(find, { find = it }, label = { Text("Find") },
                        singleLine = true, modifier = Modifier.weight(1f))
                    MotionTextButton(enabled = find.isNotEmpty(), onClick = {
                        val start = text.text.indexOf(find, text.selection.end, ignoreCase = true)
                            .takeIf { it >= 0 } ?: text.text.indexOf(find, ignoreCase = true)
                        if (start >= 0) { text = text.copy(selection = TextRange(start, start + find.length)); error = null }
                        else error = "No match."
                    }) { Text("Next") }
                }
                Box(Modifier.heightIn(min = 100.dp, max = 355.dp).verticalScroll(rememberScrollState())) {
                    BasicTextField(text, { updated ->
                        if (updated.text != text.text && updated.text.toByteArray().size <= EDIT_LIMIT) {
                            undo = (undo + text).takeLast(20)
                            redo = emptyList()
                            error = null
                            text = updated
                        } else if (updated.text == text.text) text = updated
                        else error = "Text files are limited to ${formatBytes(EDIT_LIMIT)}."
                    }, enabled = !busy, textStyle = font.copy(color = MaterialTheme.colorScheme.onSurface),
                        cursorBrush = SolidColor(MaterialTheme.colorScheme.primary), modifier = Modifier.fillMaxWidth(),
                        decorationBox = { inner ->
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                val lines = remember(text.text) { 1 + text.text.count { it == '\n' } }
                                Text((1..lines).joinToString("\n"), style = font, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                Box(Modifier.weight(1f)) { inner() }
                            }
                        })
                }
            }
        }
    }, dismissButton = { MotionTextButton(enabled = !busy, onClick = ::close) { Text("Cancel") } },
        confirmButton = { PrimaryButton(enabled = !busy && edited && hash != null, onClick = {
            busy = true
            scope.launch {
                try {
                    client.saveText(file.target, file.entry, text.text.toByteArray(Charsets.UTF_8), originalSha256 = hash)
                    onSaved()
                } catch (failure: LiveFilesFailure) {
                    error = fileMessage(failure)
                } finally { busy = false }
            }
        }) { Text(if (busy) "Saving…" else "Save") } })
    if (discard) NexoraDialog(onDismissRequest = { discard = false }, title = { Text("Discard unsaved changes?") },
        dismissButton = { MotionTextButton(onClick = { discard = false }) { Text("Keep editing") } },
        confirmButton = { MotionTextButton(onClick = dismiss) { Text("Discard") } })
}
