package io.nexora.mock.files.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.provider.DocumentsContract
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import io.nexora.mock.design.MotionTextButton
import io.nexora.mock.design.NexoraDialog
import io.nexora.mock.design.formatBytes
import io.nexora.mock.files.live.*
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.channels.Channels
import java.util.Locale
import java.util.UUID
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow

private const val TEXT_LIMIT = 256L * 1024
private const val IMAGE_LIMIT = 12L * 1024 * 1024
private const val DOWNLOAD_LIMIT = 512L * 1024 * 1024
private const val MAX_BATCH = 50
private val textExtensions = setOf("txt", "log", "json", "yaml", "yml", "toml", "ini", "sh", "bash", "conf",
    "cfg", "service", "md", "csv", "xml", "properties", "env")
private val imageExtensions = setOf("png", "jpg", "jpeg", "webp", "bmp", "gif")

private fun extension(name: String) = name.substringAfterLast('.', "").lowercase(Locale.ROOT)
internal fun supportedTextPreview(name: String) = extension(name) in textExtensions
internal fun supportedPreview(name: String) = extension(name) in textExtensions || extension(name) in imageExtensions

@Composable
internal fun LivePreview(client: FilesDataSource, target: FileTarget, entry: LiveEntry,
    onOpened: () -> Unit, dismiss: () -> Unit) {
    var text by remember { mutableStateOf<String?>(null) }
    var image by remember { mutableStateOf<Bitmap?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    val isImage = extension(entry.name) in imageExtensions
    val opened by rememberUpdatedState(onOpened)
    LaunchedEffect(client, target, entry) {
        try {
            val output = ByteArrayOutputStream()
            client.copyTo(target, entry, output, if (isImage) IMAGE_LIMIT else TEXT_LIMIT) { _, _ -> }
            val data = output.toByteArray()
            withContext(Dispatchers.Default) {
                try {
                    if (isImage) {
                        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                        BitmapFactory.decodeByteArray(data, 0, data.size, bounds)
                        if (bounds.outWidth <= 0 || bounds.outHeight <= 0 ||
                            bounds.outWidth.toLong() * bounds.outHeight > 40_000_000L) {
                            throw IOException("Unsupported image")
                        }
                        var sample = 1
                        while (maxOf(bounds.outWidth, bounds.outHeight) / sample > 2048) sample *= 2
                        val decoded = BitmapFactory.decodeByteArray(data, 0, data.size,
                            BitmapFactory.Options().apply { inSampleSize = sample }) ?: throw IOException("Unsupported image")
                        withContext(Dispatchers.Main) { image = decoded }
                    } else {
                        val decoded = Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(data)).toString()
                        if (decoded.any { it.isISOControl() && it !in "\n\r\t" }) throw IOException("Binary data")
                        withContext(Dispatchers.Main) { text = decoded }
                    }
                } finally {
                    data.fill(0)
                }
            }
            opened()
        } catch (failure: LiveFilesFailure) {
            error = fileMessage(failure)
        } catch (_: IOException) {
            error = "This file could not be displayed as an image or UTF-8 text."
        }
    }
    NexoraDialog(onDismissRequest = dismiss, title = { Text(entry.name) },
        text = {
            Column(Modifier.heightIn(max = 480.dp).verticalScroll(rememberScrollState())) {
                when {
                    error != null -> Text(requireNotNull(error))
                    image != null -> Image(requireNotNull(image).asImageBitmap(), entry.name, Modifier.fillMaxWidth())
                    text != null -> SelectionContainer {
                        Text(text.orEmpty().ifEmpty { "Empty file" }, fontFamily = FontFamily.Monospace)
                    }
                    else -> LinearProgressIndicator(Modifier.fillMaxWidth())
                }
            }
        }, confirmButton = { MotionTextButton(onClick = dismiss) { Text("Close") } })
}

internal data class LiveDownload(val target: FileTarget, val entry: LiveEntry) {
    val outputName: String get() = if (entry.directory) entry.name + ".zip" else entry.name
}
private data class DownloadProgress(val name: String, val index: Int, val count: Int,
    val transferred: Long = 0, val total: Long = 0, val rate: Long = 0, val saving: Boolean = false)

@Composable
internal fun rememberLiveDownload(
    client: FilesDataSource, ready: Boolean, report: (String) -> Unit,
    beginPicker: () -> Boolean, endPicker: () -> Boolean,
): (List<LiveDownload>) -> Unit {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val latestReady by rememberUpdatedState(ready)
    val notify by rememberUpdatedState(report)
    var queued by remember(client) { mutableStateOf<List<LiveDownload>>(emptyList()) }
    var job by remember(client) { mutableStateOf<Job?>(null) }
    var failures by remember(client) { mutableStateOf<List<String>>(emptyList()) }
    var retryItems by remember(client) { mutableStateOf<List<LiveDownload>>(emptyList()) }
    val progress = remember(client) { MutableStateFlow<DownloadProgress?>(null) }
    val displayed by progress.collectAsState()

    fun begin(destination: Uri?, folder: Boolean) {
        val items = queued
        queued = emptyList()
        val allowed = endPicker()
        if (destination == null || items.isEmpty() || !allowed) return
        val id = UUID.randomUUID().toString()
        val transferName = if (items.size == 1) items.single().entry.name else "${items.size} items"
        client.recordTransfer(LiveFileJob(id, "queued", "download", null, 0, name = transferName))
        job = scope.launch {
            val errors = mutableListOf<String>()
            val failed = mutableListOf<LiveDownload>()
            var interrupted = false
            try {
                for ((index, item) in items.withIndex()) {
                    ensureActive()
                    val started = System.nanoTime()
                    var lastShown = 0L
                    val base = DownloadProgress(item.entry.name, index + 1, items.size)
                    progress.value = base
                    try {
                        saveDownload(context, client, item, destination, folder, saving = {
                            progress.value = (progress.value ?: base).copy(saving = true)
                        }) { transferred, total ->
                            val now = System.nanoTime()
                            val elapsed = (now - started).coerceAtLeast(1) / 1_000_000_000.0
                            if (transferred == 0L || transferred == total || now - lastShown > 150_000_000L) {
                                progress.value = base.copy(transferred = transferred, total = total,
                                    rate = (transferred / elapsed).toLong())
                                client.recordTransfer(LiveFileJob(id, "running", "download", null, transferred, total, item.entry.name))
                                lastShown = now
                            }
                        }
                    } catch (failure: CancellationException) {
                        throw failure
                    } catch (failure: Exception) {
                        val message = if (failure is LiveFilesFailure) fileMessage(failure)
                            else "Could not save to the selected Android destination."
                        errors += "${item.entry.name} · $message"
                        failed += item
                        if (failure is LiveFilesFailure && failure.code == "disconnected") {
                            interrupted = true
                            val pending = items.drop(index + 1)
                            failed += pending
                            errors += pending.map { "${it.entry.name} · Download did not start." }
                            break
                        }
                    }
                }
                failures = errors
                retryItems = failed
                val state = when {
                    errors.isEmpty() -> "succeeded"
                    interrupted -> "paused"
                    else -> "failed"
                }
                client.recordTransfer(LiveFileJob(id, state, "download", "${items.size - failed.size} of ${items.size} saved.",
                    0, name = transferName))
                if (errors.isEmpty()) notify(if (items.size == 1) "Download saved." else "${items.size} downloads saved.")
            } catch (cancelled: CancellationException) {
                client.recordTransfer(LiveFileJob(id, "paused", "download", "Download interrupted.", 0, name = transferName))
                throw cancelled
            } finally {
                progress.value = null
                job = null
            }
        }
    }

    val one = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) {
        begin(it, folder = false)
    }
    val many = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) {
        begin(it, folder = true)
    }
    fun chooseDestination(items: List<LiveDownload>) {
        if (!latestReady || !client.supportsContent || job != null || queued.isNotEmpty() || items.isEmpty()) return
        if (items.size > MAX_BATCH) {
            notify("Choose up to $MAX_BATCH files per download.")
            return
        }
        if (!beginPicker()) return
        queued = items
        try {
            if (items.size == 1) one.launch(items.single().outputName) else many.launch(null)
        } catch (_: android.content.ActivityNotFoundException) {
            queued = emptyList()
            endPicker()
            notify("No Android document provider is available.")
        }
    }
    val pending = displayed
    if (pending != null) NexoraDialog(
        onDismissRequest = {},
        title = { Text(if (pending.saving) "Saving on Android" else "Downloading") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("${pending.index} of ${pending.count} · ${pending.name}")
                if (pending.total > 0 && !pending.saving) {
                    val fraction = (pending.transferred.toDouble() / pending.total).toFloat()
                    LinearProgressIndicator(progress = { fraction }, modifier = Modifier.fillMaxWidth())
                    Text("${(100 * fraction).toInt()}% · ${formatBytes(pending.transferred)} of ${formatBytes(pending.total)}")
                    if (pending.rate > 0) {
                        val remaining = (pending.total - pending.transferred).coerceAtLeast(0)
                        Text("${formatBytes(pending.rate)}/s · ${formatBytes(remaining)} remaining · ${remaining / pending.rate}s estimated")
                    }
                } else LinearProgressIndicator(Modifier.fillMaxWidth())
            }
        },
        confirmButton = { MotionTextButton(onClick = { job?.cancel() }) { Text("Cancel") } },
    )
    if (failures.isNotEmpty()) NexoraDialog(
        onDismissRequest = { failures = emptyList() },
        title = { Text("Download results") },
        text = {
            Column(Modifier.heightIn(max = 400.dp).verticalScroll(rememberScrollState())) {
                failures.forEach { Text(it) }
            }
        },
        dismissButton = { MotionTextButton(onClick = { failures = emptyList(); retryItems = emptyList() }) { Text("Close") } },
        confirmButton = {
            MotionTextButton(enabled = latestReady && retryItems.isNotEmpty(), onClick = {
                chooseDestination(retryItems)
                failures = emptyList()
                retryItems = emptyList()
            }) { Text("Retry") }
        },
    )
    return ::chooseDestination
}

private suspend fun saveDownload(
    context: Context, client: FilesDataSource, item: LiveDownload, destination: Uri, folder: Boolean,
    saving: () -> Unit, progress: (Long, Long) -> Unit,
) = withContext(Dispatchers.IO) {
    val resolver = context.contentResolver
    var document: Uri? = if (folder) null else destination
    var complete = false
    var staging: File? = null
    try {
        val temporary = File.createTempFile("nexora-download-", ".part", context.cacheDir)
        staging = temporary
        RandomAccessFile(temporary, "rw").use { file ->
            if (!temporary.delete()) throw IOException("Could not make the staging file anonymous")
            staging = null
            val channel = file.channel
            val staged = Channels.newOutputStream(channel)
            if (item.entry.directory) client.exportTo(item.target, item.entry, staged, DOWNLOAD_LIMIT, progress)
            else client.copyTo(item.target, item.entry, staged, DOWNLOAD_LIMIT, progress)
            ensureActive()
            saving()
            if (folder) {
                val parent = DocumentsContract.buildDocumentUriUsingTree(destination, DocumentsContract.getTreeDocumentId(destination))
                document = DocumentsContract.createDocument(resolver, parent,
                    if (item.entry.directory) "application/zip" else "application/octet-stream", item.outputName)
                    ?: throw IOException("Document provider did not create a file")
            }
            val output = resolver.openOutputStream(checkNotNull(document), "w")
                ?: throw IOException("Document provider could not open the file")
            channel.position(0)
            val input = Channels.newInputStream(channel)
            output.use { stream ->
                val buffer = ByteArray(64 * 1024)
                try {
                    while (true) {
                        ensureActive()
                        val count = input.read(buffer)
                        if (count < 0) break
                        stream.write(buffer, 0, count)
                    }
                } finally {
                    buffer.fill(0)
                }
            }
        }
        complete = true
    } finally {
        staging?.delete()
        if (!complete) document?.let { runCatching { DocumentsContract.deleteDocument(resolver, it) } }
    }
}

internal class LiveThumbnails {
    private val cache = object : android.util.LruCache<String, Bitmap>(3 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.allocationByteCount
    }

    suspend fun get(client: FilesDataSource, target: FileTarget, entry: LiveEntry): Bitmap? {
        val limit = 160L * 1024
        if (entry.kind != RemoteEntryKind.File || !entry.sizeKnown || entry.sizeBytes !in 1..limit ||
            extension(entry.name) !in setOf("jpg", "jpeg", "png", "webp")) return null
        val key = "${target.locationId}/${target.path}|${entry.sizeBytes}|${entry.modifiedMs}"
        cache.get(key)?.let { return it }
        // Let transient grid items leave composition before acquiring the shared SSH connection.
        delay(120)
        val output = ByteArrayOutputStream(entry.sizeBytes.toInt())
        return try {
            client.copyTo(target, entry, output, limit) { _, _ -> }
            val bytes = output.toByteArray()
            try {
                withContext(Dispatchers.Default) {
                    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
                    if (bounds.outWidth <= 0 || bounds.outHeight <= 0 ||
                        bounds.outWidth.toLong() * bounds.outHeight > 16_000_000L) return@withContext null
                    var sample = 1
                    while (maxOf(bounds.outWidth, bounds.outHeight) / sample > 192) sample *= 2
                    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply {
                        inSampleSize = sample
                    })?.also { cache.put(key, it) }
                }
            } finally {
                bytes.fill(0)
            }
        } catch (_: IOException) {
            null
        }
    }
}
