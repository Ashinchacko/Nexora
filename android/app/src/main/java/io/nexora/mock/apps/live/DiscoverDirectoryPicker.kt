package io.nexora.mock.apps.live

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import io.nexora.mock.design.MotionTextButton
import io.nexora.mock.design.NexoraDialog
import io.nexora.mock.files.live.FileOrder
import io.nexora.mock.files.live.FileTarget
import io.nexora.mock.files.live.FilesDataSource
import io.nexora.mock.files.live.LiveEntry
import io.nexora.mock.files.live.LiveLocation
import io.nexora.mock.files.live.RemoteEntryKind
import io.nexora.mock.files.live.SftpPathPolicy
import kotlinx.coroutines.CancellationException

/** Directory-only, using the same authorized path policy and connection as Files. */
@Composable
internal fun DiscoverDirectoryPicker(
    source: FilesDataSource?,
    mount: DiscoverMount,
    initial: String,
    unlock: (() -> Unit)?,
    dismiss: () -> Unit,
    choose: (String) -> Unit,
) {
    var path by rememberSaveable(mount.id) { mutableStateOf(initial.ifEmpty { mount.path }) }
    var entries by remember { mutableStateOf<List<LiveEntry>>(emptyList()) }
    var loadedPath by remember { mutableStateOf<String?>(null) }
    var location by remember(source) { mutableStateOf<LiveLocation?>(null) }
    var message by remember { mutableStateOf<String?>(null) }
    var reload by remember { mutableIntStateOf(0) }
    LaunchedEffect(source, mount.id, path, reload) {
        loadedPath = null
        message = null
        if (source == null) return@LaunchedEffect
        try {
            val current = path
            val selected = location ?: (source.cachedLocations() ?: source.locations()).locations
                .filter { SftpPathPolicy.beneath(mount.path, it.mountPath) }
                .maxByOrNull { it.mountPath.length }
            if (selected == null || !validDiscoverFolder(mount.path, current) || !SftpPathPolicy.allowed(current)) {
                message = "Files cannot browse this storage location."
                return@LaunchedEffect
            }
            location = selected
            val relative = current.removePrefix(selected.mountPath.trimEnd('/')).trimStart('/')
            val page = source.list(FileTarget(selected.id, relative), FileOrder.Name, descending = false, hidden = false)
            entries = page.entries.filter { it.kind == RemoteEntryKind.Directory }
            loadedPath = current
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            message = "Could not read this folder. Check the server connection and folder permissions."
        }
    }
    NexoraDialog(
        onDismissRequest = dismiss,
        title = { Text("Choose a folder") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(7.dp)) {
                DiscoverSecondary(path)
                when {
                    source == null -> {
                        DiscoverSecondary("Unlock Files to browse server folders.")
                        if (unlock != null) MotionTextButton(unlock) { Text("Unlock Files") }
                    }
                    else -> {
                        if (path != mount.path) MotionTextButton({
                            val up = path.substringBeforeLast('/').ifEmpty { "/" }
                            if (validDiscoverFolder(mount.path, up)) path = up
                        }) { Text("Parent folder") }
                        if (message != null) {
                            Text(message.orEmpty(), color = MaterialTheme.colorScheme.error)
                            MotionTextButton({ reload++ }) { Text("Retry") }
                        } else if (loadedPath != path) DiscoverSecondary("Reading folders…")
                        else LazyColumn(Modifier.fillMaxWidth().heightIn(max = 260.dp)) {
                            if (entries.isEmpty()) item { DiscoverSecondary("No folders here.") }
                            items(entries, key = LiveEntry::path) { entry ->
                                MotionTextButton({
                                    val child = path.trimEnd('/') + "/" + entry.name
                                    if (validDiscoverFolder(mount.path, child) && SftpPathPolicy.allowed(child)) path = child
                                }, modifier = Modifier.fillMaxWidth()) {
                                    Text(entry.name)
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            MotionTextButton({ choose(path) }, enabled = source != null && loadedPath == path) {
                Text("Choose this folder")
            }
        },
        dismissButton = { MotionTextButton(dismiss) { Text("Cancel") } },
    )
}
