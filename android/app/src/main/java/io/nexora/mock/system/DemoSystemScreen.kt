package io.nexora.mock.system

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import io.nexora.mock.R
import io.nexora.mock.demo.*
import io.nexora.mock.design.*
import io.nexora.mock.home.DashGlyph
import io.nexora.mock.home.DashIcon
import io.nexora.mock.home.Space
import io.nexora.mock.home.storageSpaces
import io.nexora.mock.home.selectedStorageSpace
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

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

/** Offline systemd inspector. All edits and actions mutate only the supplied demo repository. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun DemoServicesScreen(repository: DemoRepository, modifier: Modifier = Modifier, selected: String? = null, initialStatus: ServiceStatus? = null, onInspect: (String) -> Unit) {
    val state by repository.state.collectAsStateWithLifecycle()
    var query by rememberSaveable { mutableStateOf("") }
    var filter by rememberSaveable(initialStatus) { mutableStateOf(initialStatus) }
    var sort by rememberSaveable { mutableStateOf("Name") }
    var menu by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf("") }
    val service = state.services.find { it.id == selected }
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    fun simulate(operation: () -> OperationResult) {
        if (busy) return
        busy = true
        message = "Simulating operation…"
        scope.launch {
            try {
                message = withContext(Dispatchers.Default) { operation().message }
            } finally { busy = false }
        }
    }
    Column(modifier) {
        if (busy) { LinearProgressIndicator(Modifier.fillMaxWidth()); Text("Simulating…", Modifier.padding(horizontal = 16.dp), style = MaterialTheme.typography.labelMedium) }
        if (service != null) {
            DemoServiceLogs(service, state)
        } else {
            val filtered = remember(state.services, filter, query, sort) {
                val matches = state.services.filter {
                    (filter == null || it.status == filter) && "${it.id} ${it.description}".contains(query, true)
                }
                when (sort) {
                    "Status" -> matches.sortedBy { it.status.name }
                    "Memory" -> matches.sortedByDescending { it.memoryBytes ?: -1 }
                    else -> matches.sortedBy { it.id }
                }
            }
            LazyColumn(contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                item { Text("Services", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.SemiBold) }
                item {
                    val statuses = listOf(null, ServiceStatus.Running, ServiceStatus.Failed, ServiceStatus.Stopped)
                    NexoraSegments(statuses.map { it?.name ?: "All" }, statuses.indexOf(filter), { filter = statuses[it] })
                }
                item { NexoraSearchBar(query, { query = it }, prompt = "Search services") }
                item { Box { MotionOutlinedButton(onClick = { menu = true }) { Text("Sort: $sort ▾") }; DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) { listOf("Name", "Status", "Memory").forEach { option -> DropdownMenuItem(text = { Text(option) }, onClick = { sort = option; menu = false }) } } } }
                item { Text("${filtered.size} shown", style = MaterialTheme.typography.labelMedium) }
                if (filtered.isEmpty()) item { Text("No matching services") }
                items(filtered, key = { it.id }) { s ->
                    var actionsOpen by remember(s.id) { mutableStateOf(false) }
                    ShadedCard(Modifier.animateItem(placementSpec = NexoraMotion.placement).fillMaxWidth()) {
                        Row(
                            Modifier.padding(start = 10.dp, top = 8.dp, end = 2.dp, bottom = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(9.dp),
                        ) {
                            Box(Modifier.size(36.dp).shadedSurface(RoundedCornerShape(10.dp), elevated = true), contentAlignment = Alignment.Center) {
                                DashIcon(DashGlyph.Services, MaterialTheme.colorScheme.onSurface, Modifier.size(20.dp))
                            }
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text(s.id, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                                MetricLabel(if (s.enabled) "Enabled at startup" else "Disabled at startup")
                                Text(statusText(s.status), color = statusColor(s.status), style = MaterialTheme.typography.labelMedium)
                            }
                            Box {
                                MotionIconButton(
                                    onClick = { actionsOpen = true },
                                ) {
                                    Icon(painterResource(R.drawable.ic_more), "Actions for ${s.id}", Modifier.size(18.dp).graphicsLayer { rotationZ = 90f })
                                }
                                DropdownMenu(expanded = actionsOpen, onDismissRequest = { actionsOpen = false }) {
                                    val actions = buildList {
                                        if (busy || state.powerState != "Running") return@buildList
                                        if (s.status == ServiceStatus.Running) {
                                            add(ServiceAction.Stop)
                                            if (!s.masked) add(ServiceAction.Restart)
                                        } else if (!s.masked) add(ServiceAction.Start)
                                        if (s.enabled) add(ServiceAction.Disable)
                                        else if (!s.masked) add(ServiceAction.Enable)
                                    }
                                    actions.forEach { action ->
                                        val label = when (action) {
                                            ServiceAction.Enable -> "Enable at startup"
                                            ServiceAction.Disable -> "Disable at startup"
                                            else -> action.name
                                        }
                                        DropdownMenuItem(text = { Text(label) }, onClick = {
                                            simulate { repository.serviceAction(s.id, action) }
                                            actionsOpen = false
                                        })
                                    }
                                    DropdownMenuItem(text = { Text("View logs") }, onClick = {
                                        actionsOpen = false
                                        onInspect(s.id)
                                    })
                                }
                            }
                        }
                    }
                }
                if (message.isNotEmpty()) item { Text(message, color = MaterialTheme.colorScheme.primary) }
            }
        }
    }
}
private fun statusText(status: ServiceStatus) = when (status) { ServiceStatus.Running -> "● Running"; ServiceStatus.Stopped -> "○ Stopped"; ServiceStatus.Failed -> "! Failed" }
@Composable private fun statusColor(status: ServiceStatus) = when (status) { ServiceStatus.Running -> MaterialTheme.colorScheme.primary; ServiceStatus.Failed -> MaterialTheme.colorScheme.error; ServiceStatus.Stopped -> MaterialTheme.colorScheme.onSurfaceVariant }

@Composable
private fun DemoServiceLogs(service: DemoService, state: DemoState) {
    var query by rememberSaveable(service.id) { mutableStateOf("") }
    val logs = remember(state.journal, service.id, query) {
        state.logs(service.id).filter { it.message.contains(query, ignoreCase = true) }
    }
    Column(Modifier.padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(service.id, style = MaterialTheme.typography.titleLarge)
        NexoraSearchBar(query, { query = it }, prompt = "Search logs")
        LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (logs.isEmpty()) item { Text("No matching logs") }
            items(logs, key = { it.id }) { entry ->
                ShadedCard(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                        MetricLabel(entry.at.toString() + " - " + entry.priority)
                        Text(entry.message, style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
        }
    }
}
