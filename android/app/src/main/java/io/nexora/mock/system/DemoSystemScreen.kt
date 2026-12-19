package io.nexora.mock.system

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.nexora.mock.demo.*
import io.nexora.mock.design.*
import io.nexora.mock.home.Space
import io.nexora.mock.home.storageSpaces
import io.nexora.mock.home.selectedStorageSpace
import java.util.Locale

private fun bytes(value: Long?): String = formatBytes(value)
private fun rate(value: Long?): String = value?.let { String.format(Locale.US, "%.1f KiB/s", it / 1024.0) } ?: "Unavailable"

/** Offline physical-drive inspector. No host storage is accessed. */
@Composable
internal fun DemoStorageScreen(repository: DemoRepository, modifier: Modifier = Modifier, selected: String? = null, onInspect: (String) -> Unit) {
    val state by repository.state.collectAsStateWithLifecycle()
    val spaces = remember(state.drives, state.partitions, state.filesystems) { storageSpaces(state) }
    val space = selected?.let { selectedStorageSpace(state, spaces, it) }
    val drive = space?.let { current -> state.drives.find { it.id == current.id } }
    var message by remember { mutableStateOf("") }
    var confirm by remember { mutableStateOf<Pair<String, StorageAction>?>(null) }
    LazyColumn(modifier, contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        if (drive != null && space != null) {
            item { Text(drive.model, style = MaterialTheme.typography.headlineSmall); Text("${space.detail} · ${bytes(space.total)}"); Text("${drive.health} · ${drive.temperatureC?.let { "$it °C" } ?: "Temperature unavailable"}") }
            item { ShadedCard(Modifier.fillMaxWidth()) { Column(Modifier.padding(12.dp)) { Text("Usage", style = MaterialTheme.typography.titleMedium); DriveCapacity(space) } } }
            item {
                val mounted = state.mounts.any { mount -> state.filesystem(mount)?.let { state.drive(it)?.id } == drive.id }
                val online = state.powerState == "Running"
                Row { MotionTextButton(enabled = online, onClick = { message = repository.storageAction(drive.id, StorageAction.CheckHealth).message }) { Text("Check health") }
                    MotionTextButton(enabled = online && (drive.standby || !mounted), onClick = { confirm = drive.id to if (drive.standby) StorageAction.Wake else StorageAction.Standby }) { Text(if (drive.standby) "Wake" else "Standby") } }
                if (!online) MetricLabel("Host offline") else if (mounted && !drive.standby) MetricLabel("Standby unavailable while filesystems are mounted")
            }
            item {
                val samples = state.history.takeLast(240)
                val read = samples.map { TelemetryPoint(it.at, it.diskIo[drive.id]?.readBytesPerSecond?.toDouble()) }
                val write = samples.map { TelemetryPoint(it.at, it.diskIo[drive.id]?.writeBytesPerSecond?.toDouble()) }
                val max = (read + write).mapNotNull { it.value }.maxOrNull()?.coerceAtLeast(1.0) ?: 1.0
                Text("Disk I/O · read / write", style = MaterialTheme.typography.titleMedium)
                Text("${rate(state.current.diskIo[drive.id]?.readBytesPerSecond)} / ${rate(state.current.diskIo[drive.id]?.writeBytesPerSecond)}")
                TelemetryChart(listOf(TelemetryLine("Read", MaterialTheme.colorScheme.primary, read), TelemetryLine("Write", MaterialTheme.colorScheme.tertiary, write)), 0.0, max, "Disk I/O history", Modifier.fillMaxWidth().height(120.dp), grid = true)
            }
            item { ShadedCard(Modifier.fillMaxWidth()) { Column(Modifier.padding(12.dp)) { Text("Details", style = MaterialTheme.typography.titleMedium); Text("Model: ${drive.model}"); Text("Device: /dev/${drive.id}"); Text("Type: ${drive.kind}"); Text("Serial: ${drive.serial}"); Text("Health: ${drive.health}"); Text("Temperature: ${drive.temperatureC?.let { "$it °C" } ?: "Unavailable"}"); Text(if (drive.standby) "Standby" else "Awake") } } }
        } else {
            item { Text("Storage", style = MaterialTheme.typography.headlineSmall) }
            item { Text("Physical drives (${spaces.size})", style = MaterialTheme.typography.titleMedium) }
            items(spaces, key = { it.id }) { item ->
                val disk = state.drives.first { it.id == item.id }
                ShadedCard(onClick = { onInspect(item.id) }, modifier = Modifier.animateItem(placementSpec = NexoraMotion.placement).fillMaxWidth()) {
                    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                        Row { Text(item.name, Modifier.weight(1f), style = MaterialTheme.typography.titleSmall); Text("›") }
                        MetricLabel("${item.detail} · ${bytes(item.total)}")
                        MetricLabel("${disk.health} · ${disk.temperatureC?.let { "$it °C" } ?: "Temperature unavailable"}")
                        DriveCapacity(item)
                    }
                }
            }
            if (spaces.isEmpty()) item { Text("No physical drives") }
        }
        if (message.isNotEmpty()) item { Text(message) }
    }
    confirm?.let { (id, action) -> NexoraDialog(onDismissRequest = { confirm = null }, title = { Text("Simulate $action?") }, text = { Text("This changes demo state only; no real disk operation occurs.") }, confirmButton = { MotionTextButton(onClick = { message = repository.storageAction(id, action, true).message; confirm = null }) { Text("Confirm simulation") } }, dismissButton = { MotionTextButton(onClick = { confirm = null }) { Text("Cancel") } }) }
}
@Composable private fun DriveCapacity(space: Space) {
    val usedLabel = if (space.usedComplete) "Used" else "Known used"
    val availableLabel = if (space.availableComplete) "available" else "known available"
    Text("$usedLabel ${bytes(space.used)} · $availableLabel ${bytes(space.available)}", style = MaterialTheme.typography.bodySmall)
    MetricLabel("Unallocated ${bytes(space.unallocated)} · Unmeasured / reserved ${bytes(space.unmeasured)}")
    if (space.used != null && space.total > 0) {
        val description = "$usedLabel ${bytes(space.used)} of ${bytes(space.total)}"
        MotionProgress(progress = (space.used.toFloat() / space.total).coerceIn(0f, 1f), modifier = Modifier.fillMaxWidth().semantics { contentDescription = description })
    } else MetricLabel("Usage unavailable")
}
