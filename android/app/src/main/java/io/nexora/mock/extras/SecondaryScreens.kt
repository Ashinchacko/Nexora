@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class, androidx.compose.material3.ExperimentalMaterial3Api::class)
package io.nexora.mock.extras

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.nexora.mock.demo.*
import io.nexora.mock.CpuReading
import io.nexora.mock.MemoryReading
import io.nexora.mock.StorageUiState
import io.nexora.mock.design.formatBytes
import io.nexora.mock.design.NexoraBottomSheet
import io.nexora.mock.design.NexoraDialog
import io.nexora.mock.design.MotionTextButton
import io.nexora.mock.design.MotionOutlinedButton
import io.nexora.mock.design.NexoraMotion
import io.nexora.mock.design.NexoraSearchBar
import io.nexora.mock.design.PrimaryButton
import io.nexora.mock.design.ShadedCard
import io.nexora.mock.home.DashGlyph
import io.nexora.mock.home.DashIcon
import java.time.Instant
import java.util.Locale

private fun bytes(value: Long?): String = value?.let { if (it < 1048576) "$it B" else String.format(Locale.ROOT, "%.1f MiB", it / 1048576.0) } ?: "Unavailable"
private fun number(value: Double?): String = value?.let { String.format(Locale.ROOT, "%.2f", it) } ?: "Unavailable"
@Composable private fun Header(title: String, detail: String) {
    Text(title, style = MaterialTheme.typography.titleLarge)
    Text(detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
}
@Composable private fun Notice(message: String) { if (message.isNotBlank()) ShadedCard(Modifier.fillMaxWidth()) { Text(message, Modifier.fillMaxWidth().padding(10.dp), style = MaterialTheme.typography.bodySmall) } }
@Composable private fun Chips(values: List<String>, selected: String, onSelect: (String) -> Unit) {
    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) { values.forEach { value -> FilterChip(selected == value, { onSelect(value) }, label = { Text(value) }) } }
}
@Composable private fun InfoCard(title: String, modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    ShadedCard(modifier.fillMaxWidth()) { Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) { Text(title, style = MaterialTheme.typography.titleSmall); content() } }
}
@Composable private fun Confirm(title: String, detail: String, onDismiss: () -> Unit, onConfirm: () -> Unit) {
    NexoraDialog(onDismissRequest = onDismiss, title = { Text(title) }, text = { Text("$detail\n\nOffline simulation only. No real host operation will occur.") }, confirmButton = { MotionTextButton(onClick = onConfirm) { Text("Confirm simulation") } }, dismissButton = { MotionTextButton(onClick = onDismiss) { Text("Cancel") } })
}

@Composable fun DemoProcessesScreen(repository: DemoRepository, modifier: Modifier = Modifier) {
    val state by repository.state.collectAsStateWithLifecycle()
    var query by rememberSaveable { mutableStateOf("") }
    var sort by rememberSaveable { mutableStateOf("CPU") }
    var pending by remember { mutableStateOf<DemoProcess?>(null) }
    var message by rememberSaveable { mutableStateOf("") }
    val rows = remember(state.processes, query, sort) {
        val matching = state.processes.filter { process ->
            process.running && (process.name.contains(query, true) ||
                process.user.contains(query, true) || process.pid.toString().contains(query))
        }
        when (sort) {
            "Memory" -> matching.sortedByDescending { it.memoryBytes ?: -1 }
            "PID" -> matching.sortedBy { it.pid }
            "Name" -> matching.sortedBy { it.name }
            else -> matching.sortedByDescending { it.cpuPercent ?: -1.0 }
        }
    }
    LazyColumn(modifier.fillMaxSize(), contentPadding = PaddingValues(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        item { Header("Processes", "${rows.size} matching · shared demo runtime") }
        item { NexoraSearchBar(query, { query = it }, prompt = "Search name, user or PID") }
        item { Chips(listOf("CPU", "Memory", "PID", "Name"), sort) { sort = it } }
        item { Notice(message) }
        if (rows.isEmpty()) item { Text("No matching running demo processes") }
        items(rows, key = { it.pid }) { process -> InfoCard("${process.name} · PID ${process.pid}", Modifier.animateItem(
            fadeInSpec = NexoraMotion.spec(NexoraMotion.Fast), placementSpec = NexoraMotion.placement,
            fadeOutSpec = NexoraMotion.spec(NexoraMotion.Fast),
        )) {
            Text("${process.user} · CPU ${number(process.cpuPercent)}% · ${bytes(process.memoryBytes)}", style = MaterialTheme.typography.bodySmall)
            process.serviceId?.let { Text(it, style = MaterialTheme.typography.labelSmall) }
            MotionTextButton(onClick = { pending = process }, enabled = state.powerState == "Running") { Text("Stop demo process") }
        } }
    }
    pending?.let { process -> Confirm("Stop ${process.name}?", "PID ${process.pid}${process.serviceId?.let { " belongs to $it; that service will also stop." } ?: " will stop in the demo."}", { pending = null }) { message = repository.stopProcess(process.pid).message; pending = null } }
}

@Composable internal fun DemoHardwareScreen(repository: DemoRepository, modifier: Modifier, cpu: CpuReading?, memory: MemoryReading?, storage: StorageUiState) {
    val state by repository.state.collectAsStateWithLifecycle()
    LazyColumn(modifier.fillMaxSize(), contentPadding = PaddingValues(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        item { Header("Hardware", "CPU, memory and storage live · Other items in preview") }
        item {
            InfoCard("CPU") {
                Text(cpu?.model ?: "Unavailable")
                Text("${cpu?.cores ?: "Unavailable"} cores / ${cpu?.threads ?: "Unavailable"} threads", style = MaterialTheme.typography.bodySmall)
            }
        }
        items(state.hardware, key = { it.category }) { item -> InfoCard(item.category) { Text(item.name); Text(item.detail, style = MaterialTheme.typography.bodySmall) } }
        item {
            InfoCard("CPU telemetry") {
                Text("Current frequency: " + (cpu?.frequencyMhz?.let { "${number(it)} MHz" } ?: "Unavailable"))
                Text("Temperature: " + (cpu?.temperatureC?.let { "${number(it)} °C" } ?: "Unavailable"))
                Text("Runnable load average · 1 / 5 / 15 min", style = MaterialTheme.typography.labelMedium)
                Text(cpu?.loadAverage?.joinToString(" / ") { number(it) } ?: "Unavailable")
                Text("Task counts, not CPU utilization", style = MaterialTheme.typography.bodySmall)
            }
        }
        item {
            InfoCard("Memory components") {
                Text("Applications/kernel: ${formatBytes(memory?.applicationsKernelBytes)}")
                Text("Cache: ${formatBytes(memory?.pageCacheBytes)} · buffers: ${formatBytes(memory?.buffersBytes)}")
                Text("Free: ${formatBytes(memory?.freeBytes)}")
                Text("Total: ${formatBytes(memory?.totalBytes)} · swap: ${formatBytes(memory?.swapTotalBytes)}", style = MaterialTheme.typography.bodySmall)
            }
        }
        items(storage.devices, key = { it.id }) { drive ->
            InfoCard("${drive.name} · ${drive.kind}") {
                Text(drive.model.ifBlank { drive.name })
                Text("${formatBytes(drive.capacityBytes)} · ${drive.raid?.health ?: drive.health?.status ?: "Unavailable"}",
                    style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}

@Composable fun DemoJournalScreen(repository: DemoRepository, modifier: Modifier = Modifier) {
    val state by repository.state.collectAsStateWithLifecycle()
    var query by rememberSaveable { mutableStateOf("") }
    var unit by rememberSaveable { mutableStateOf("All services") }
    var severity by rememberSaveable { mutableStateOf("All") }
    var since by rememberSaveable { mutableStateOf("") }
    var until by rememberSaveable { mutableStateOf("") }
    var live by rememberSaveable { mutableStateOf(true) }
    var frozen by remember { mutableStateOf(state.journal) }
    var menu by remember { mutableStateOf(false) }
    val from = since.takeIf { it.isNotBlank() }?.let { runCatching { Instant.parse(it.trim()) }.getOrNull() }
    val to = until.takeIf { it.isNotBlank() }?.let { runCatching { Instant.parse(it.trim()) }.getOrNull() }
    val invalid = (since.isNotBlank() && from == null) || (until.isNotBlank() && to == null) || (from != null && to != null && from > to)
    val entries = (if (live) state.journal else frozen).filter { entry ->
        (unit == "All services" || (unit == "Host" && entry.unitId == null) || entry.unitId == unit) &&
            (severity == "All" || entry.priority == severity) &&
            (from == null || entry.at >= from) && (to == null || entry.at <= to) &&
            (entry.message.contains(query, true) || entry.unitId.orEmpty().contains(query, true))
    }.asReversed()
    val scroll = rememberLazyListState()
    LaunchedEffect(entries.firstOrNull()?.id, live) { if (live && entries.isNotEmpty()) scroll.animateScrollToItem(0) }
    Column(modifier.fillMaxSize().padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Header("Journal", "${entries.size} matching · timestamps in UTC")
        NexoraSearchBar(query, { query = it }, prompt = "Search shared journal")
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Box { MotionTextButton(onClick = { menu = true }) { Text(unit) }; DropdownMenu(menu, { menu = false }, Modifier.heightIn(max = 280.dp)) { (listOf("All services", "Host") + state.services.map { it.id }).forEach { name -> DropdownMenuItem(text = { Text(name) }, onClick = { unit = name; menu = false }) } } }
            Row { Text("Live", Modifier.padding(top = 12.dp)); Switch(live, { if (!it) frozen = state.journal; live = it }) }
        }
        Chips(listOf("All", "Info", "Warning", "Error"), severity) { severity = it }
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            OutlinedTextField(since, { since = it }, label = { Text("From UTC ISO timestamp") }, singleLine = true, isError = invalid, modifier = Modifier.weight(1f))
            OutlinedTextField(until, { until = it }, label = { Text("To UTC ISO timestamp") }, singleLine = true, isError = invalid, modifier = Modifier.weight(1f))
        }
        if (invalid) Text("Use UTC ISO timestamps, e.g. 2026-12-08T14:00:00Z; From must not exceed To.", color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
        LazyColumn(Modifier.weight(1f), state = scroll, verticalArrangement = Arrangement.spacedBy(6.dp)) {
            if (entries.isEmpty()) item { Text("No matching journal entries") }
            items(entries, key = { it.id }) { entry -> InfoCard("${entry.priority} · ${entry.unitId ?: "Host"}",
                Modifier.animateItem(fadeInSpec = NexoraMotion.spec(NexoraMotion.Fast), placementSpec = NexoraMotion.placement,
                    fadeOutSpec = NexoraMotion.spec(NexoraMotion.Fast))) { Text(entry.at.toString(), style = MaterialTheme.typography.labelSmall); SelectionContainer { Text(entry.message, style = MaterialTheme.typography.bodySmall) } } }
        }
    }
}

private fun applicable(container: DemoContainer): List<ContainerAction> = when (container.status) {
    "Stopped" -> listOf(ContainerAction.Start)
    "Paused" -> listOf(ContainerAction.Resume, ContainerAction.Stop, ContainerAction.Restart)
    else -> listOf(ContainerAction.Stop, ContainerAction.Restart, ContainerAction.Pause)
}
@Composable fun DemoAppsScreen(repository: DemoRepository, modifier: Modifier = Modifier) {
    val state by repository.state.collectAsStateWithLifecycle()
    var query by rememberSaveable { mutableStateOf("") }
    var message by rememberSaveable { mutableStateOf("") }
    var stopping by remember { mutableStateOf<DemoContainer?>(null) }
    val containers = state.containers.filter { it.name.contains(query, true) || it.image.contains(query, true) }
    LazyColumn(modifier.fillMaxSize(), contentPadding = PaddingValues(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        item { Header("Apps", "Local demo containers · shared lifecycle") }
        item { OutlinedTextField(query, { query = it }, label = { Text("Search apps or images") }, singleLine = true, modifier = Modifier.fillMaxWidth()) }
        item { Notice(message) }
        if (containers.isEmpty()) item { Text("No matching demo apps") }
        items(containers, key = { it.id }) { container -> InfoCard(container.name) {
            Text("${container.image} · ${container.status}")
            Text("Ports: ${container.ports}\nCPU ${number(container.cpuPercent)}% · ${bytes(container.memoryBytes)} · ${container.restartCount} restarts", style = MaterialTheme.typography.bodySmall)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) { applicable(container).forEach { action -> MotionOutlinedButton(onClick = { if (action == ContainerAction.Stop) stopping = container else message = repository.containerAction(container.id, action).message }, enabled = state.powerState == "Running") { Text(action.name) } } }
        } }
    }
    stopping?.let { container -> Confirm("Stop ${container.name}?", "This changes only its simulated runtime.", { stopping = null }) { message = repository.containerAction(container.id, ContainerAction.Stop).message; stopping = null } }
}

@Composable fun DemoTerminalScreen(repository: DemoRepository, modifier: Modifier = Modifier) {
    var input by rememberSaveable { mutableStateOf("") }
    var transcript by rememberSaveable { mutableStateOf("Nexora local demo terminal\nNo shell, process execution, SSH or network access. Type help.\n") }
    val scroll = rememberScrollState()
    var followOutput by remember { mutableStateOf(false) }
    LaunchedEffect(transcript, followOutput) {
        if (followOutput) {
            withFrameNanos { }
            scroll.animateScrollTo(scroll.maxValue)
            followOutput = false
        }
    }
    Column(modifier.fillMaxSize().padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("Terminal", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.SemiBold)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            MotionOutlinedButton(onClick = { input = "help" }) { Text("Help") }
            MotionOutlinedButton(onClick = { input = "status" }) { Text("Status") }
            MotionTextButton(onClick = { transcript = "Demo transcript cleared.\n" }) { Text("Clear") }
        }
        ShadedCard(Modifier.weight(1f).fillMaxWidth()) {
            SelectionContainer(Modifier.fillMaxSize().verticalScroll(scroll)) {
                Text(transcript, Modifier.padding(12.dp), fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall)
            }
        }
        OutlinedTextField(
            input, { if (it.length <= 256) input = it },
            label = { Text("Demo verb") },
            leadingIcon = { DashIcon(DashGlyph.Terminal, MaterialTheme.colorScheme.onSurfaceVariant, Modifier.size(20.dp)) },
            textStyle = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace),
            shape = RoundedCornerShape(12.dp), singleLine = true, modifier = Modifier.fillMaxWidth(),
        )
        PrimaryButton(
            onClick = {
                val verb = parseDemoVerb(input)
                val response = verb?.let { runDemoVerb(repository, it) } ?: "Unsupported demo verb. Type help; shell syntax is never executed."
                transcript = (transcript + "\n> $input\n$response\n").takeLast(24000)
                input = ""
                followOutput = true
            },
            enabled = input.isNotBlank(), modifier = Modifier.fillMaxWidth(),
        ) { Text("Run locally in demo") }
    }
}

@Composable fun DemoFilesScreen(repository: DemoRepository, modifier: Modifier = Modifier) {
    val state by repository.state.collectAsStateWithLifecycle()
    var path by rememberSaveable { mutableStateOf("/") }
    var query by rememberSaveable { mutableStateOf("") }
    var selected by remember { mutableStateOf<DemoFile?>(null) }
    androidx.activity.compose.BackHandler(enabled = selected != null || path != "/") {
        if (selected != null) selected = null else { path = path.substringBeforeLast('/').ifEmpty { "/" }; query = "" }
    }
    val entries = demoChildren(state.files, path).filter { it.path.substringAfterLast('/').contains(query, true) }
    LazyColumn(modifier.fillMaxSize(), contentPadding = PaddingValues(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        item { Header("Files", "Bundled mock browser · read-only · no host filesystem") }
        item { Text(path, fontFamily = FontFamily.Monospace); Row { MotionTextButton(onClick = { path = "/"; selected = null; query = "" }, enabled = path != "/") { Text("Root") }; MotionTextButton(onClick = { path = path.substringBeforeLast('/').ifEmpty { "/" }; selected = null; query = "" }, enabled = path != "/") { Text("Parent") } } }
        item { OutlinedTextField(query, { query = it }, label = { Text("Filter this folder") }, singleLine = true, modifier = Modifier.fillMaxWidth()) }
        if (entries.isEmpty()) item { Text("No matching demo entries in this folder") }
        items(entries, key = { it.path }) { entry -> ShadedCard(onClick = { if (entry.directory) { path = entry.path; selected = null; query = "" } else selected = entry.file }, modifier = Modifier.fillMaxWidth()) { Column(Modifier.padding(12.dp)) { Text("${if (entry.directory) "Folder" else "File"} · ${entry.path.substringAfterLast('/')}", style = MaterialTheme.typography.titleSmall); entry.file?.let { Text("${it.owner} · ${it.mode} · ${if (it.directory) "Directory" else bytes(it.sizeBytes)}", style = MaterialTheme.typography.bodySmall) } } } }
        selected?.let { file -> item { InfoCard(file.path) { Text("Modified ${file.modifiedAt}", style = MaterialTheme.typography.labelSmall); SelectionContainer { Text(file.preview ?: "Binary metadata only · ${bytes(file.sizeBytes)}", fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall) }; MotionTextButton(onClick = { selected = null }) { Text("Close preview") } } } }
    }
}

@Composable fun DemoPowerSheet(repository: DemoRepository, onDismiss: () -> Unit, modifier: Modifier = Modifier) {
    val state by repository.state.collectAsStateWithLifecycle()
    var pending by remember { mutableStateOf<PowerAction?>(null) }
    var message by rememberSaveable { mutableStateOf("") }
    NexoraBottomSheet(onDismissRequest = onDismiss, modifier = modifier) {
        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Header("Demo power", "${state.host.name} · ${state.powerState} · simulation only")
            Text("These actions change only shared in-memory demo state. They cannot affect this device or any server.", style = MaterialTheme.typography.bodySmall)
            Notice(message)
            val actions = if (state.powerState == "Off") listOf(PowerAction.Wake) else listOf(PowerAction.Reboot, PowerAction.Shutdown)
            actions.forEach { action -> MotionOutlinedButton(onClick = { pending = action }, modifier = Modifier.fillMaxWidth()) { Text("Simulate ${action.name.lowercase()}") } }
            MotionTextButton(onClick = onDismiss, modifier = Modifier.fillMaxWidth()) { Text("Close") }
            Spacer(Modifier.height(16.dp))
        }
    }
    pending?.let { action -> Confirm("Simulate ${action.name.lowercase()}?", "Demo services and processes will transition together.", { pending = null }) { message = repository.power(action, confirmed = true).message; pending = null } }
}
