package io.nexora.mock.files.ui

import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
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
import java.util.UUID
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private data class UploadProgress(val name: String, val transferred: Long, val total: Long, val rate: Long)

@Composable
internal fun rememberLiveUpload(
    client: FilesDataSource,
    beginPicker: () -> Boolean,
    endPicker: () -> Boolean,
    report: (String) -> Unit,
    onDone: () -> Unit,
): (FileTarget) -> Unit {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val resolver = context.contentResolver
    val notify by rememberUpdatedState(report)
    val refresh by rememberUpdatedState(onDone)
    val progress = remember(client) { MutableStateFlow<UploadProgress?>(null) }
    val display by progress.collectAsState()
    var pending by remember(client) { mutableStateOf<FileTarget?>(null) }
    var job by remember(client) { mutableStateOf<Job?>(null) }
    var retry by remember(client) { mutableStateOf<Pair<FileTarget, List<Uri>>?>(null) }
    var result by remember(client) { mutableStateOf<String?>(null) }

    fun start(target: FileTarget, uris: List<Uri>) {
        if (job != null || uris.isEmpty()) return
        if (uris.size > 50) {
            notify("Select at most 50 files per upload.")
            return
        }
        val id = UUID.randomUUID().toString()
        val transferName = if (uris.size == 1) "Selected file" else "${uris.size} files"
        client.recordTransfer(LiveFileJob(id, "queued", "upload", null, 0, name = transferName))
        job = scope.launch {
            val failures = mutableListOf<String>()
            val remaining = mutableListOf<Uri>()
            var completed = 0
            var index = 0
            var interrupted = false
            try {
                for ((position, uri) in uris.withIndex()) {
                    index = position
                    ensureActive()
                    var name = "Selected file"
                    var lastUpdate = 0L
                    try {
                        val metadata = withContext(Dispatchers.IO) {
                            resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)
                                ?.use { cursor ->
                                    if (!cursor.moveToFirst() || cursor.isNull(0) || cursor.isNull(1)) null
                                    else cursor.getString(0) to cursor.getLong(1)
                                }
                        } ?: throw IOException("Android could not determine the file name and size.")
                        name = metadata.first
                        if (!validLiveFileName(name) || metadata.second < 0) throw IOException("The file name or size is invalid.")
                        val start = System.nanoTime()
                        progress.value = UploadProgress(name, 0, metadata.second, 0)
                        withContext(Dispatchers.IO) {
                            val input = resolver.openInputStream(uri) ?: throw IOException("Android could not open the selected file.")
                            input.use {
                                client.upload(target, name, it, metadata.second) { sent, total ->
                                    val seconds = (System.nanoTime() - start).coerceAtLeast(1) / 1e9
                                    val now = System.nanoTime()
                                    if (sent == 0L || sent == total || now - lastUpdate > 150_000_000L) {
                                        progress.value = UploadProgress(name, sent, total, (sent / seconds).toLong())
                                        client.recordTransfer(LiveFileJob(id, "running", "upload", null, sent, total, name))
                                        lastUpdate = now
                                    }
                                }
                            }
                        }
                        completed++
                        index = position + 1
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failure: IOException) {
                        failures += "$name · ${failure.message ?: "Upload failed"}"
                        remaining += uri
                        if (failure is LiveFilesFailure && failure.code == "disconnected") {
                            interrupted = true
                            remaining += uris.drop(position + 1)
                            break
                        }
                    } catch (_: SecurityException) {
                        failures += "$name · Android denied access to the selected file."
                    }
                }
                val state = when {
                    failures.isEmpty() -> "succeeded"
                    interrupted -> "paused"
                    else -> "failed"
                }
                client.recordTransfer(LiveFileJob(id, state, "upload", "$completed of ${uris.size} uploaded.", 0, name = transferName))
                if (failures.isEmpty()) notify(if (completed == 1) "Upload completed." else "$completed uploads completed.")
                else {
                    retry = target to remaining.toList()
                    result = listOf("$completed uploaded", *failures.toTypedArray()).joinToString("\n")
                }
            } catch (cancelled: CancellationException) {
                retry = target to (remaining + uris.drop(index)).distinct()
                result = "Upload paused. $completed completed."
                client.recordTransfer(LiveFileJob(id, "paused", "upload", result, 0, name = transferName))
                throw cancelled
            } finally {
                progress.value = null
                job = null
                if (completed > 0) refresh()
            }
        }
    }

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        val target = pending
        pending = null
        if (endPicker() && target != null) start(target, uris)
    }
    display?.let { transfer ->
        NexoraDialog(onDismissRequest = {}, title = { Text("Uploading") }, text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(transfer.name)
                val fraction = if (transfer.total > 0) (transfer.transferred.toDouble() / transfer.total).toFloat().coerceIn(0f, 1f) else null
                if (fraction == null) LinearProgressIndicator(Modifier.fillMaxWidth())
                else LinearProgressIndicator(progress = { fraction }, modifier = Modifier.fillMaxWidth())
                Text("${formatBytes(transfer.transferred)} of ${formatBytes(transfer.total)}")
                if (transfer.rate > 0) Text("${formatBytes(transfer.rate)}/s · ${formatBytes((transfer.total - transfer.transferred).coerceAtLeast(0))} remaining")
            }
        }, confirmButton = { MotionTextButton(onClick = { job?.cancel() }) { Text("Cancel") } })
    }
    result?.let { note ->
        NexoraDialog(onDismissRequest = { result = null }, title = { Text("Upload results") },
            text = { Text(note, Modifier.heightIn(max = 360.dp).verticalScroll(rememberScrollState())) },
            dismissButton = { MotionTextButton(onClick = { result = null; retry = null }) { Text("Close") } },
            confirmButton = {
                MotionTextButton(enabled = retry?.second?.isNotEmpty() == true,
                    onClick = { retry?.let { start(it.first, it.second) }; retry = null; result = null }) { Text("Retry") }
            })
    }
    return { target ->
        if (job == null && pending == null && beginPicker()) {
            pending = target
            try {
                picker.launch(arrayOf("*/*"))
            } catch (_: android.content.ActivityNotFoundException) {
                pending = null
                endPicker()
                notify("No Android document provider is available.")
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun LiveTransferQueue(client: FilesDataSource, ready: Boolean, dismiss: () -> Unit, onUpdate: () -> Unit) {
    var jobs by remember(client) { mutableStateOf<List<LiveFileJob>>(emptyList()) }
    val phoneJobs by client.localTransfers.collectAsStateWithLifecycle()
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
                        current.state in setOf("succeeded", "skipped", "failed")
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
            if (!ready || error != null) Text(error ?: "Waiting for the server connection.")
            else if (!loaded) LinearProgressIndicator(Modifier.fillMaxWidth())
            else if (jobs.isEmpty() && phoneJobs.isEmpty()) Text("No transfers.")
            LazyColumn(Modifier.heightIn(max = 390.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                items(jobs + phoneJobs, key = { it.id }) { item ->
                    Column(Modifier.fillMaxWidth().padding(vertical = 6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        val verb = item.operation.replaceFirstChar(Char::uppercaseChar)
                        val state = when (item.state) {
                            "succeeded" -> "Completed"
                            "running" -> "Active"
                            else -> item.state.replaceFirstChar(Char::uppercaseChar)
                        }
                        Text("$verb · $state", style = MaterialTheme.typography.titleSmall)
                        item.name?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                        item.message?.takeIf { it.isNotBlank() }?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                        item.total?.takeIf { it > 0 }?.let { total ->
                            val progress = (item.bytes.toDouble() / total).toFloat().coerceIn(0f, 1f)
                            LinearProgressIndicator(progress = { progress }, modifier = Modifier.fillMaxWidth())
                            Text("${formatBytes(item.bytes)} of ${formatBytes(total)}")
                        }
                        HorizontalDivider()
                    }
                }
            }
            MotionTextButton(onClick = dismiss) { Text("Close") }
        }
    }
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
