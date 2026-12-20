package io.nexora.mock.system

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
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
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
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
            ServiceDetail(service, state, repository, message, { message = it }, busy, ::simulate)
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
                    ShadedCard(onClick = { onInspect(s.id) }, modifier = Modifier.animateItem(placementSpec = NexoraMotion.placement).fillMaxWidth()) {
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
                                Text(s.description, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                Text(statusText(s.status), color = statusColor(s.status), style = MaterialTheme.typography.labelMedium)
                            }
                            Box {
                                MotionIconButton(
                                    enabled = !busy && state.powerState == "Running" && (!s.masked || s.status != ServiceStatus.Stopped),
                                    onClick = { actionsOpen = true },
                                ) {
                                    Icon(painterResource(R.drawable.ic_more), "Actions for ${s.id}", Modifier.size(18.dp).graphicsLayer { rotationZ = 90f })
                                }
                                DropdownMenu(expanded = actionsOpen, onDismissRequest = { actionsOpen = false }) {
                                    val actions = buildList {
                                        if (s.status == ServiceStatus.Running) {
                                            add(ServiceAction.Stop)
                                            if (!s.masked) add(ServiceAction.Restart)
                                        } else if (!s.masked) add(ServiceAction.Start)
                                        if (s.status == ServiceStatus.Failed) add(ServiceAction.ResetFailed)
                                    }
                                    actions.forEach { action ->
                                        DropdownMenuItem(text = { Text(action.name) }, onClick = {
                                            simulate { repository.serviceAction(s.id, action) }
                                            actionsOpen = false
                                        })
                                    }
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

@OptIn(ExperimentalLayoutApi::class)
@Composable private fun ServiceDetail(service: DemoService, state: DemoState, repository: DemoRepository, message: String, report: (String) -> Unit, busy: Boolean, simulate: (() -> OperationResult) -> Unit) {
    var tab by rememberSaveable(service.id) { mutableIntStateOf(0) }
    var unit by remember(service.id) { mutableStateOf(service.unit) }
    var logQuery by rememberSaveable(service.id) { mutableStateOf("") }
    var priority by rememberSaveable(service.id) { mutableStateOf("All") }
    var auto by rememberSaveable(service.id) { mutableStateOf(true) }
    val clipboard = LocalClipboardManager.current
    val serviceLogs = remember(state.journal, service.id) { state.logs(service.id) }
    val priorities = remember(serviceLogs) { listOf("All") + serviceLogs.map { it.priority }.distinct() }
    val logs = remember(serviceLogs, logQuery, priority) {
        serviceLogs.filter { it.message.contains(logQuery, true) && (priority == "All" || it.priority == priority) }
    }
    val listState = rememberLazyListState()
    val overviewState = rememberLazyListState()
    val configurationState = rememberLazyListState()
    val dependenciesState = rememberLazyListState()
    LaunchedEffect(logs.size, auto, tab) { if (auto && tab == 1 && logs.isNotEmpty()) listState.animateScrollToItem(logs.size - 1) }
    Column {
        Text(service.id, style = MaterialTheme.typography.titleLarge, modifier = Modifier.padding(horizontal = 16.dp)); Text(statusText(service.status), color = statusColor(service.status), modifier = Modifier.padding(horizontal = 16.dp))
        var tabDirection by remember(service.id) { mutableIntStateOf(1) }
        ScrollableTabRow(selectedTabIndex = tab, edgePadding = 0.dp) {
            listOf("Overview", "Logs", "Configuration", "Dependencies").forEachIndexed { i, title ->
                Tab(tab == i, { tabDirection = i.compareTo(tab); tab = i }, text = { Text(title) })
            }
        }
        MotionDestination(tab, direction = tabDirection, modifier = Modifier.weight(1f)) {
            Column {
                if (tab == 1) {
                    NexoraSearchBar(logQuery, { logQuery = it }, Modifier.padding(horizontal = 12.dp), prompt = "Search journal")
                    FlowRow(Modifier.padding(horizontal = 12.dp), horizontalArrangement = Arrangement.spacedBy(4.dp)) { priorities.forEach { p -> FilterChip(priority == p, { priority = p }, label = { Text(p) }) }; FilterChip(auto, { auto = !auto }, label = { Text("Auto-scroll") }); MotionTextButton(onClick = { clipboard.setText(AnnotatedString(logs.joinToString("\n") { "${it.at} ${it.priority} ${it.message}" })); report("Copied filtered simulated journal") }) { Text("Copy") } }
                    if (message.isNotEmpty()) Text(message, Modifier.padding(horizontal = 16.dp))
                    LazyColumn(state = listState, contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (logs.isEmpty()) item { Text("No matching journal entries") }
                        items(logs, key = { it.id }) { entry ->
                            ShadedCard(Modifier.animateItem(placementSpec = NexoraMotion.placement).fillMaxWidth()) {
                                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                                    MetricLabel("${entry.at} · ${entry.priority}")
                                    Text(entry.message, style = MaterialTheme.typography.bodySmall)
                                }
                            }
                        }
                    }
                } else LazyColumn(
                    state = when (tab) {
                        0 -> overviewState
                        2 -> configurationState
                        else -> dependenciesState
                    },
                    contentPadding = PaddingValues(16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (message.isNotEmpty()) item { Text(message, color = MaterialTheme.colorScheme.primary) }
                    when (tab) {
                        0 -> {
                            item {
                                ShadedCard(Modifier.fillMaxWidth()) {
                                    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                                        Text(service.description, style = MaterialTheme.typography.titleSmall)
                                        MetricLabel("${if (service.enabled) "Enabled" else "Disabled"} · ${if (service.masked) "Masked" else "Unmasked"} · PID ${service.pid ?: "—"}")
                                        MetricLabel("Memory ${bytes(service.memoryBytes)} · CPU ${service.cpuPercent?.let { "$it%" } ?: "Unavailable"}")
                                        MetricLabel("Since ${service.since} · restarts ${service.restartCount} · exit ${service.lastExitCode ?: "Unavailable"}")
                                    }
                                }
                            }
                            item { FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) { val actions = buildList { if (service.status == ServiceStatus.Running) { add(ServiceAction.Stop); if (!service.masked) { add(ServiceAction.Restart); if (service.canReload) add(ServiceAction.Reload) } } else if (!service.masked) add(ServiceAction.Start); if (service.status == ServiceStatus.Failed) add(ServiceAction.ResetFailed); if (service.enabled) add(ServiceAction.Disable) else if (!service.masked) add(ServiceAction.Enable); add(if (service.masked) ServiceAction.Unmask else ServiceAction.Mask) }; actions.forEach { action -> MotionOutlinedButton(onClick = { simulate { repository.serviceAction(service.id, action) } }, enabled = !busy && state.powerState == "Running") { Text(action.name) } } } }
                        }
                        2 -> { item { Text("Editable mock unit · never executed"); Text(service.fragmentPath); OutlinedTextField(unit, { unit = it }, modifier = Modifier.fillMaxWidth().heightIn(min = 220.dp), label = { Text("Unit text") }); PrimaryButton(onClick = { val text = unit; simulate { repository.saveUnit(service.id, text) } }, enabled = !busy && unit != service.unit) { Text("Validate and save") } } }
                        else -> { item { Text("Dependencies", style = MaterialTheme.typography.titleMedium) }; items(service.dependencies) { Text("↳ $it") }; if (service.dependencies.isEmpty()) item { Text("No dependencies recorded") } }
                    }
                }
            }
        }
    }
}
