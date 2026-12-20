package io.nexora.mock.files.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import io.nexora.mock.design.ShadedCard
import io.nexora.mock.design.formatBytes
import io.nexora.mock.files.live.FileTarget
import io.nexora.mock.files.live.LiveCatalog
import io.nexora.mock.files.live.LiveDrive
import io.nexora.mock.files.live.LiveFilesFailure

internal enum class FilesOverview(val title: String) {
    System("System /"), Home("Home ~"),
}

@Composable
internal fun OverviewCard(title: String, detail: String, icon: Mark, open: () -> Unit) {
    ShadedCard(onClick = open, modifier = Modifier.fillMaxWidth()) {
        Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            FileIconBadge(icon)
            Column(Modifier.weight(1f)) {
                Text(title, style = MaterialTheme.typography.titleSmall)
                OverviewDetail(detail)
            }
            Glyph(Mark.Next, Modifier.size(16.dp))
        }
    }
}

@Composable
internal fun StorageOverview(
    section: FilesOverview,
    catalog: LiveCatalog?,
    issue: LiveFilesFailure?,
    refresh: () -> Unit,
    showHome: () -> Unit,
    open: (FileTarget) -> Unit,
) {
    if (issue != null || catalog == null) {
        LiveFilesStatus(issue?.let(::fileMessage) ?: "Finding server storage…", refresh.takeIf { issue != null })
        return
    }
    val system = section == FilesOverview.System
    val mounts = catalog.storageOverview?.mounts.orEmpty().filter { system || it.path == "/home" }
    val locations = if (system) catalog.locations else catalog.locations.filter {
        it.system && it.readOnly && it.mountPath.startsWith("/home/")
    }
    val drives = catalog.storageOverview?.drives.orEmpty()

    LazyColumn(contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (mounts.isNotEmpty()) item(key = "mount-heading") { SectionLabel("Mount points") }
        items(mounts, key = { "mount:${it.path}" }) { mount ->
            ShadedCard(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(12.dp)) {
                    Text(mount.path, style = MaterialTheme.typography.titleSmall)
                    val capacity = mount.totalBytes?.let { "${mount.usedBytes?.let(::formatBytes) ?: "—"} used / ${formatBytes(it)} total" }
                    OverviewDetail(listOfNotNull(mount.fsType, capacity).joinToString(" · "))
                }
            }
        }
        if (system) item(key = "home-link") {
            OverviewCard(FilesOverview.Home.title, "Shared home folders", Mark.Folder, showHome)
        }

        item(key = "locations-heading") { SectionLabel(if (system) "Browsable locations" else "Shared home folders") }
        if (locations.isEmpty()) item(key = "locations-empty") {
            EmptyNote(if (system) "No storage locations are available." else "No home folders are shared with Nexora.")
        }
        items(locations, key = { "scope:${it.id}" }) { location ->
            LocationCard(location) { open(FileTarget(location.id)) }
        }

        if (system) {
            item(key = "drive-heading") { SectionLabel("Drives and partitions") }
            if (drives.isEmpty()) item(key = "drives-empty") { EmptyNote("Drive inventory is unavailable.") }
            items(drives, key = { "drive:${it.name}" }) { drive -> DriveCard(drive) }
        }
    }
}

@Composable
private fun DriveCard(drive: LiveDrive) {
    ShadedCard(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
            Text(listOf(drive.name, drive.model).filter(String::isNotBlank).distinct().joinToString(" · "),
                style = MaterialTheme.typography.titleSmall)
            val details = listOfNotNull(drive.sizeBytes?.let(::formatBytes)) + drive.mounts
            if (details.isNotEmpty()) OverviewDetail(details.joinToString(" · "))
            drive.partitions.forEach { partition ->
                val mountPoints = partition.mounts.joinToString(", ").ifEmpty { "No direct mount" }
                OverviewDetail("${partition.name} · $mountPoints")
            }
        }
    }
}

@Composable
private fun OverviewDetail(text: String) {
    Text(text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
}
