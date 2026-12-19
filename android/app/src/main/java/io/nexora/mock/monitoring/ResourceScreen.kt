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
import io.nexora.mock.demo.*
import io.nexora.mock.design.*
import java.time.Instant

@Composable
internal fun ResourceScreen(state: DemoState, resource: MonitorResource, range: MonitorRange, nicId: String,
                           onRange: (MonitorRange) -> Unit, onNic: (String) -> Unit, modifier: Modifier = Modifier,
                           cpu: CpuUiState) {
    val nic = state.interfaces.find { it.id == nicId } ?: state.interfaces.firstOrNull()
    val tint = MaterialTheme.colorScheme.primary
    val secondary = MaterialTheme.colorScheme.tertiary
    val lines = rememberTelemetryLines(state, cpu, resource, range, nic?.id.orEmpty())
    val packageTemp = cpu.current?.temperatureC
    val live = state.current
    Column(modifier.verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)) {
        if (resource == MonitorResource.Network && nic != null) {
            var open by remember { mutableStateOf(false) }
            Box {
                MotionOutlinedButton(onClick = { open = true }, modifier = Modifier.fillMaxWidth()) { Text("${nic.name} · ${nic.kind}  ▾") }
                DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
                    state.interfaces.forEach { item -> DropdownMenuItem(text = { Text("${item.name} · ${item.kind}") }, onClick = { onNic(item.id); open = false }) }
                }
            }
        }
        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(7.dp)) {
            MonitorRange.entries.forEach { period ->
                val interaction = remember { MutableInteractionSource() }
                FilterChip(selected = range == period, onClick = { onRange(period) }, label = { Text(period.label) },
                    modifier = Modifier.motionPress(interaction), interactionSource = interaction)
            }
        }
        if (resource.usesCpu) {
            cpu.current?.let { MetricLabel("Updated · ${stampLabel.format(it.at)}") }
            cpu.error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
        }
        val values = when (resource) {
            MonitorResource.Cpu -> listOf("CPU utilization" to (cpu.current?.usagePercent?.let(::percent) ?: cpu.missingLabel),
                "Package temp" to (packageTemp?.let(::temperature) ?: cpu.missingLabel))
            MonitorResource.Ram -> listOf("Used memory" to formatBytes(live.memoryUsedBytes), "Capacity" to formatBytes(state.host.ramBytes))
            MonitorResource.Swap -> listOf("Used swap" to formatBytes(live.swapUsedBytes), "Capacity" to formatBytes(state.host.swapBytes))
            MonitorResource.Temperature -> listOf("CPU package" to (packageTemp?.let(::temperature) ?: cpu.missingLabel),
                "Window peak" to (lines.first().points.mapNotNull { it.value }.maxOrNull()?.let(::temperature) ?: cpu.missingLabel))
            MonitorResource.Network -> listOf("↓ Download" to rate(live.network[nic?.id]?.readBytesPerSecond), "↑ Upload" to rate(live.network[nic?.id]?.writeBytesPerSecond))
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            values.forEachIndexed { i, (title, value) -> MonitorPanel(Modifier.weight(1f)) {
                val critical = isCriticalTemperature(packageTemp) &&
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
        val max = when (resource) {
            MonitorResource.Cpu -> 100.0
            MonitorResource.Ram -> state.host.ramBytes / GIB.toDouble()
            MonitorResource.Swap -> state.host.swapBytes / GIB.toDouble()
            else -> niceCeiling(lines.maxOfOrNull { line -> line.points.maxOfOrNull { it.value ?: 0.0 } ?: 0.0 } ?: 0.0)
        }
        InspectHistory(lines, range, resource.unit, max, Triple(resource, range, nic?.id.takeIf { resource == MonitorResource.Network }),
            timeWindow = if (resource.usesCpu) cpu.window(range) else null,
            emptyMessage = if (resource.usesCpu) cpu.missingLabel else "No samples in this window")
        when (resource) {
            MonitorResource.Cpu -> CpuDetails(cpu)
            MonitorResource.Network -> if (nic != null) InfoList("Interface details", listOf(
                "Link" to (if (state.powerState == "Off") "Host offline" else if (nic.up) "Up" else "Down"), "Interface" to nic.name, "Type" to nic.kind,
                "IP address" to (nic.address ?: "Unavailable"), "Link speed" to (nic.speedMbps?.let { "$it Mb/s" } ?: "Unavailable"),
                "Total download" to formatBytes(nic.receivedBytes), "Total upload" to formatBytes(nic.sentBytes)))
            MonitorResource.Ram -> InfoList("Memory breakdown", listOf("Installed" to formatBytes(state.host.ramBytes),
                "Applications / kernel" to formatBytes(live.memoryUsedBytes), "Free" to formatBytes(live.memoryFreeBytes),
                "Page cache" to formatBytes(live.memoryCacheBytes), "Buffers" to formatBytes(live.memoryBuffersBytes), "Swap used" to formatBytes(live.swapUsedBytes), "Swap capacity" to formatBytes(state.host.swapBytes)))
            MonitorResource.Swap -> InfoList("Swap allocation", listOf("Used" to formatBytes(live.swapUsedBytes),
                "Remaining" to formatBytes(live.swapUsedBytes?.let { state.host.swapBytes - it }), "Utilization" to percent(percentOf(live.swapUsedBytes, state.host.swapBytes))))
            MonitorResource.Temperature -> InfoList("Thermal sensors", listOf("CPU package" to (packageTemp?.let(::temperature) ?: cpu.missingLabel)) +
                state.drives.map { "${it.model} · Preview" to temperature(it.temperatureC) })
        }
    }
}

@Composable
private fun InspectHistory(lines: List<TelemetryLine>, range: MonitorRange, unit: String, max: Double, windowKey: Any,
                           timeWindow: ClosedRange<Instant>?, emptyMessage: String) {
    val points = lines.firstOrNull()?.points.orEmpty()
    if (points.isEmpty()) {
        MonitorPanel { SectionTitle("History"); MetricLabel(emptyMessage) }
        return
    }
    var timestamp by rememberSaveable(windowKey) { mutableStateOf<Long?>(null) }
    val inspecting = timestamp?.takeIf { it in points.first().at.toEpochMilli()..points.last().at.toEpochMilli() }
    val index = inspecting?.let { nearestAtMillis(points, it) } ?: points.lastIndex
    val at = points[index].at
    fun summary(i: Int) = lines.joinToString(" · ") { line -> "${line.name}: ${line.points[i].value?.let { "${formatNumber(it)} $unit" } ?: "Unavailable"}" }
    MonitorPanel {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("History", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f)); MetricLabel("${range.label} · $unit")
        }
        Row(Modifier.fillMaxWidth().height(150.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Column(Modifier.fillMaxHeight(), verticalArrangement = Arrangement.SpaceBetween, horizontalAlignment = Alignment.End) {
                listOf(max, max / 2, 0.0).forEach { tick ->
                    MotionValue(formatNumber(tick)) { MetricLabel(it) }
                }
            }
            TelemetryChart(lines, 0.0, max, "${range.label} history. Latest: ${summary(points.lastIndex)}. Use previous and next sample buttons to inspect.",
                Modifier.fillMaxHeight().weight(1f), grid = true, selected = if (inspecting != null) at else null,
                onInspect = { timestamp = it.toEpochMilli() }, windowKey = windowKey, timeWindow = timeWindow)
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            MetricLabel(clockLabel.format(timeWindow?.start ?: points.first().at))
            MetricLabel(clockLabel.format(timeWindow?.endInclusive ?: points.last().at))
        }
        Row(horizontalArrangement = Arrangement.spacedBy(14.dp)) {
            lines.forEach { line -> Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                Box(Modifier.size(8.dp).background(line.color, CircleShape)); MetricLabel(line.name)
            } }
        }
        HorizontalDivider()
        Text(if (inspecting == null) "Latest · ${stampLabel.format(at)}" else "Sample · ${stampLabel.format(at)}", style = MaterialTheme.typography.labelLarge)
        MetricLabel(summary(index))
        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(5.dp)) {
            MotionTextButton(onClick = { timestamp = points[index - 1].at.toEpochMilli() }, enabled = index > 0) { Text("Previous") }
            MotionTextButton(onClick = { timestamp = points[index + 1].at.toEpochMilli() }, enabled = index < points.lastIndex) { Text("Next") }
            if (inspecting != null) MotionTextButton(onClick = { timestamp = null }) { Text("Latest") }
        }
    }
}

@Composable private fun CpuDetails(cpu: CpuUiState) {
    InfoList("Processor", cpu.processorDetails())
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
