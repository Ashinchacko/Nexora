package io.nexora.mock.monitoring

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import io.nexora.mock.CpuUiState
import io.nexora.mock.MemoryUiState
import io.nexora.mock.NetworkUiState
import io.nexora.mock.StorageUiState
import io.nexora.mock.design.*
import java.time.Instant

@Composable
internal fun ResourceScreen(storage: StorageUiState, resource: MonitorResource, range: MonitorRange, network: NetworkUiState,
                           onRange: (MonitorRange) -> Unit, onNic: (String) -> Unit, modifier: Modifier = Modifier,
                           cpu: CpuUiState, memory: MemoryUiState, paging: HistoryPaging, onTemperatureRetry: () -> Unit = {}) {
    val nic = network.selected
    val tint = MaterialTheme.colorScheme.primary
    val secondary = MaterialTheme.colorScheme.tertiary
    val history = rememberMonitorHistory(cpu, memory, network, resource, range, paging.request)
    val lines = history.lines
    val cpuTemperature = cpu.current?.temperatureC
    val thermalPage = resource == MonitorResource.Temperature
    val peak = if (thermalPage) lines.first().points.mapNotNull { it.maximum ?: it.value }.maxOrNull() else null
    val sensors = if (thermalPage) buildList {
        for ((label, reading) in cpu.current?.thermalSensors.orEmpty()) add(label to temperature(reading))
        for (drive in storage.devices) {
            if (drive.raid == null && drive.kind != "Logical") {
                drive.health?.temperatureC?.let { add(drive.model.ifBlank { drive.name } to temperature(it)) }
            }
        }
    } else emptyList()
    Column(modifier.verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)) {
        if (resource == MonitorResource.Network) {
            var open by remember { mutableStateOf(false) }
            Box {
                MotionOutlinedButton(onClick = { open = true }, modifier = Modifier.fillMaxWidth(),
                    enabled = network.interfaces.isNotEmpty()) {
                    val choice = nic?.let { "${it.name} · ${it.kind}" }
                        ?: if (network.interfaces.isEmpty()) network.missingLabel else "Select interface"
                    Text("$choice  ▾")
                }
                DropdownMenu(expanded = open && network.interfaces.isNotEmpty(), onDismissRequest = { open = false }) {
                    network.interfaces.forEach { item ->
                        DropdownMenuItem(text = { Text("${item.name} · ${item.kind}") },
                            onClick = { open = false; onNic(item.name) })
                    }
                }
            }
        }
        HistoryRangePicker(range, onRange)
        val (updated, error, emptyMessage) = when {
            resource.usesCpu -> Triple(cpu.current?.at, cpu.error, cpu.missingLabel)
            resource.usesMemory -> Triple(memory.current?.at, memory.error, memory.missingLabel)
            else -> Triple(network.at.takeIf { nic != null }, network.error, network.missingLabel)
        }
        updated?.let { MetricLabel("${if (error == null) "Updated" else "Last reading"} · ${stampLabel.format(it)}") }
        if (!thermalPage) error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
        val values = when (resource) {
            MonitorResource.Cpu -> listOfNotNull("CPU utilization" to (cpu.current?.usagePercent?.let(::percent) ?: cpu.missingLabel),
                cpuTemperature?.let { cpu.temperatureLabel() to temperature(it) })
            MonitorResource.Ram -> listOf("Used memory" to memory.byteLabel(memory.current?.usedBytes),
                "Capacity" to memory.byteLabel(memory.current?.totalBytes))
            MonitorResource.Swap -> listOf("Used swap" to memory.byteLabel(memory.current?.swapUsedBytes),
                "Capacity" to memory.byteLabel(memory.current?.swapTotalBytes))
            MonitorResource.Temperature -> listOfNotNull(cpuTemperature?.let { cpu.temperatureLabel() to temperature(it) },
                peak?.let { "Window peak" to temperature(it) })
            MonitorResource.Network -> listOf("↓ Download" to network.downloadLabel, "↑ Upload" to network.uploadLabel)
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            values.forEachIndexed { i, (title, value) -> MonitorPanel(Modifier.weight(1f)) {
                val critical = isCriticalTemperature(cpuTemperature) &&
                    ((resource == MonitorResource.Temperature && i == 0) || (resource == MonitorResource.Cpu && i == 1))
                MetricLabel(if (critical) "Critical temperature" else title)
                MotionValue(value, animate = !critical && value != "Unavailable", enter = true) { reading ->
                    Text(reading, color = when {
                        critical -> MaterialTheme.colorScheme.error
                        resource == MonitorResource.Network && i == 1 -> secondary
                        else -> tint
                    }, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
                }
            } }
        }
        InspectHistory(history, paging, Triple(resource, paging.request, network.selectionKey.takeIf { resource == MonitorResource.Network }),
            emptyMessage = emptyMessage, isOffline = error != null)
        when (resource) {
            MonitorResource.Cpu -> CpuDetails(cpu)
            MonitorResource.Network -> InfoList("Interface details", network.interfaceDetails())
            MonitorResource.Ram -> InfoList("Memory breakdown", memory.breakdown())
            MonitorResource.Swap -> InfoList("Swap allocation", memory.swapAllocation())
            MonitorResource.Temperature -> {
                if (sensors.isNotEmpty()) InfoList("Thermal sensors", sensors)
                if (cpuTemperature == null && peak == null && sensors.isEmpty() || error != null || storage.error != null) {
                    MonitorPanel {
                        MetricLabel(when {
                            cpu.loading && storage.loading -> "Checking temperature sensors…"
                            error != null || storage.error != null -> "Some temperature readings could not be refreshed."
                            else -> "The server reported no measurable CPU or drive temperature."
                        })
                        MotionTextButton(onClick = onTemperatureRetry) { Text("Retry") }
                    }
                }
            }
        }
    }
}

@Composable
internal fun HistoryRangePicker(range: MonitorRange, onRange: (MonitorRange) -> Unit) {
    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(7.dp)) {
        MonitorRange.entries.forEach { period ->
            val interaction = remember { MutableInteractionSource() }
            FilterChip(selected = range == period, onClick = { onRange(period) }, label = { Text(period.label) },
                modifier = Modifier.motionPress(interaction), interactionSource = interaction)
        }
    }
}

@Composable
internal fun HistoryPageButtons(window: HistoryWindow?, paging: HistoryPaging) {
    Row(horizontalArrangement = Arrangement.spacedBy(5.dp)) {
        MotionTextButton(enabled = canPageBack(window), onClick = { window?.let(paging.previous) }) { Text("Previous") }
        MotionTextButton(enabled = paging.request.end != null, onClick = paging.next) { Text("Next") }
    }
}

@Composable
private fun InspectHistory(
    history: MonitorHistory, paging: HistoryPaging, windowKey: Any, emptyMessage: String, isOffline: Boolean,
) {
    val range = paging.request.range
    val lines = history.lines
    val points = remember(lines) {
        lines.flatMap { line -> line.points.filter { it.value != null } }.distinctBy { it.at }.sortedBy { it.at }
    }
    var timestamp by rememberSaveable(windowKey) { mutableStateOf<Long?>(null) }
    val at = timestamp?.let(Instant::ofEpochMilli)?.takeIf { instant -> points.any { it.at == instant } }
    val (min, max) = remember(history) { history.bounds() }
    val window = history.window ?: paging.request.end?.let { it.minusSeconds(range.seconds)..it }
    MonitorPanel {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("History", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold,
                modifier = Modifier.weight(1f))
            MetricLabel("${range.label} · ${history.unit}")
        }
        Row(Modifier.fillMaxWidth().height(150.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Column(Modifier.fillMaxHeight(), verticalArrangement = Arrangement.SpaceBetween, horizontalAlignment = Alignment.End) {
                listOf(max, (min + max) / 2, min).forEach { tick -> MetricLabel(formatNumber(tick)) }
            }
            TelemetryChart(lines, min, max, "${range.label} history",
                Modifier.fillMaxHeight().weight(1f), grid = true, selected = at,
                onInspect = { timestamp = it.toEpochMilli() }, windowKey = windowKey, timeWindow = window,
                animateSamples = false, maximumGapMs = history.maximumGapMs)
        }
        if (window != null) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                MetricLabel(historyLabel(window.start, range))
                MetricLabel(historyLabel(window.endInclusive, range))
            }
        }
        val notice = when {
            isOffline -> if (points.isEmpty()) emptyMessage else null
            history.metadata != null -> historyNotice(history, range)
            points.isEmpty() -> "Loading history…"
            else -> null
        }
        notice?.let { MetricLabel(it) }
        if (lines.size > 1) {
            Row(horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                lines.forEach { line -> Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                    Box(Modifier.size(8.dp).background(line.color, CircleShape))
                    MetricLabel(line.name)
                } }
            }
        }
        if (at != null) {
            MetricLabel(stampLabel.format(at))
            MetricLabel(lines.joinToString(" · ") { line ->
                val value = line.points.firstOrNull { it.at == at }?.value
                val reading = when {
                    value == null -> "Unavailable"
                    history.unit.endsWith("/s") -> formatRate(value, history.unit)
                    else -> "${formatNumber(value)} ${history.unit}"
                }
                "${line.name}: $reading"
            })
        }
        HistoryPageButtons(history.metadata, paging)
    }
}

@Composable private fun CpuDetails(cpu: CpuUiState) {
    cpu.processorDetails().takeIf { it.isNotEmpty() }?.let { InfoList("Processor", it) }
    val threads = cpu.current?.perCpu.orEmpty()
    MonitorPanel {
        SectionTitle("Per-thread utilization")
        if (threads.isEmpty()) MetricLabel(cpu.missingLabel)
        threads.toSortedMap().forEach { (id, value) ->
            key(id) {
                Row(Modifier.fillMaxWidth().semantics(mergeDescendants = true) {}, horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    MetricLabel("CPU $id"); Box(Modifier.weight(1f)) { if (value != null) UsageBar((value / 100).toFloat()) }
                    MetricLabel(percent(value))
                }
            }
        }
    }
}
@Composable internal fun MonitorPanel(modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    ShadedCard(modifier = modifier) {
        Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(7.dp), content = content)
    }
}
@Composable internal fun InfoList(title: String, entries: List<Pair<String, String>>) {
    MonitorPanel {
        SectionTitle(title)
        entries.forEachIndexed { i, (key, value) ->
            if (i > 0) HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = .5f))
            Row(Modifier.fillMaxWidth().semantics(mergeDescendants = true) {}, horizontalArrangement = Arrangement.SpaceBetween) {
                Text(key, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.weight(1f))
                Text(value, style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1.3f), textAlign = androidx.compose.ui.text.style.TextAlign.End)
            }
        }
    }
}
