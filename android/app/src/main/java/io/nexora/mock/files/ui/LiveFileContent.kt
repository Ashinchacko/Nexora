package io.nexora.mock.files.ui

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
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
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import io.nexora.mock.design.MotionTextButton
import io.nexora.mock.design.NexoraDialog
import io.nexora.mock.files.live.*
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.util.Locale
import kotlinx.coroutines.*

private const val TEXT_LIMIT = 256L * 1024
private const val IMAGE_LIMIT = 12L * 1024 * 1024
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
@Composable
internal fun rememberLiveDownload(
    client: FilesDataSource, ready: Boolean, report: (String) -> Unit,
    beginPicker: () -> Boolean, endPicker: () -> Boolean,
): (List<LiveDownload>) -> Unit {
    val scope = rememberCoroutineScope()
    val latestReady by rememberUpdatedState(ready)
    val notify by rememberUpdatedState(report)
    var pending by remember(client) { mutableStateOf<List<Pair<TransferEndpoint, LiveEntry>>>(emptyList()) }
    var preparing by remember(client) { mutableStateOf(false) }

    fun selected(uri: Uri?, tree: Boolean) {
        val files = pending
        pending = emptyList()
        if (!endPicker() || uri == null || files.isEmpty()) return
        client.phoneTransfers?.downloads(files, uri, tree)
        notify("Check Transfers for download progress.")
    }

    val one = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) {
        selected(it, tree = false)
    }
    val many = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) {
        selected(it, tree = true)
    }
    fun choose(items: List<LiveDownload>) {
        if (!latestReady || preparing || pending.isNotEmpty() || items.isEmpty()) return
        if (client.phoneTransfers == null || !client.supportsManagement) {
            notify("Enable the current Nexora Files helper for verified, resumable downloads.")
            return
        }
        if (items.size > MAX_BATCH) {
            notify("Choose up to $MAX_BATCH files per download.")
            return
        }
        preparing = true
        scope.launch {
            try {
                val targets = items.map { client.transferEndpoint(it.target, it.entry) to it.entry }
                if (!latestReady || !beginPicker()) return@launch
                pending = targets
                if (items.size == 1) one.launch(items.single().outputName) else many.launch(null)
            } catch (_: android.content.ActivityNotFoundException) {
                pending = emptyList()
                endPicker()
                notify("No Android document provider is available.")
            } catch (failure: LiveFilesFailure) {
                notify(fileMessage(failure))
            } finally {
                preparing = false
            }
        }
    }
    return ::choose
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
