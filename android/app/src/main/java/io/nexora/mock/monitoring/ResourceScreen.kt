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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import io.nexora.mock.demo.*
import io.nexora.mock.design.*
import java.time.Instant

@Composable
internal fun ResourceScreen(state: DemoState, resource: MonitorResource, range: MonitorRange, nicId: String,
                           onRange: (MonitorRange) -> Unit, onNic: (String) -> Unit, modifier: Modifier = Modifier) {
    val samples = remember(state.history, range) { state.history.window(state.now, range.seconds) }
    val nic = state.interfaces.find { it.id == nicId } ?: state.interfaces.firstOrNull()
    val tint = MaterialTheme.colorScheme.primary
    val secondary = MaterialTheme.colorScheme.tertiary
    val lines = remember(resource, samples, nic?.id, tint, secondary) { telemetryLines(samples, resource, nic?.id.orEmpty(), tint, secondary) }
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
        val values = when (resource) {
            MonitorResource.Cpu -> listOf("CPU utilization" to percent(live.cpuPercent), "Package temp" to temperature(live.temperatureC))
            MonitorResource.Ram -> listOf("Used memory" to formatBytes(live.memoryUsedBytes), "Capacity" to formatBytes(state.host.ramBytes))
            MonitorResource.Swap -> listOf("Used swap" to formatBytes(live.swapUsedBytes), "Capacity" to formatBytes(state.host.swapBytes))
            MonitorResource.Temperature -> listOf("CPU package" to temperature(live.temperatureC), "Window peak" to temperature(samples.mapNotNull { it.temperatureC }.maxOrNull()))
            MonitorResource.Network -> listOf("↓ Download" to rate(live.network[nic?.id]?.readBytesPerSecond), "↑ Upload" to rate(live.network[nic?.id]?.writeBytesPerSecond))
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            values.forEachIndexed { i, (title, value) -> MonitorPanel(Modifier.weight(1f)) {
                val critical = resource == MonitorResource.Temperature && i == 0 && isCriticalTemperature(live.temperatureC)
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
        InspectHistory(lines, range, resource.unit, max, Triple(resource, range, nic?.id))
        when (resource) {
            MonitorResource.Cpu -> CpuDetails(state)
            MonitorResource.Network -> if (nic != null) InfoList("Interface details", listOf(
                "Link" to (if (state.powerState == "Off") "Host offline" else if (nic.up) "Up" else "Down"), "Interface" to nic.name, "Type" to nic.kind,
                "IP address" to (nic.address ?: "Unavailable"), "Link speed" to (nic.speedMbps?.let { "$it Mb/s" } ?: "Unavailable"),
                "Total download" to formatBytes(nic.receivedBytes), "Total upload" to formatBytes(nic.sentBytes)))
            MonitorResource.Ram -> InfoList("Memory breakdown", listOf("Installed" to formatBytes(state.host.ramBytes),
                "Applications / kernel" to formatBytes(live.memoryUsedBytes), "Free" to formatBytes(live.memoryFreeBytes),
                "Page cache" to formatBytes(live.memoryCacheBytes), "Buffers" to formatBytes(live.memoryBuffersBytes), "Swap used" to formatBytes(live.swapUsedBytes), "Swap capacity" to formatBytes(state.host.swapBytes)))
            MonitorResource.Swap -> InfoList("Swap allocation", listOf("Used" to formatBytes(live.swapUsedBytes),
                "Remaining" to formatBytes(live.swapUsedBytes?.let { state.host.swapBytes - it }), "Utilization" to percent(percentOf(live.swapUsedBytes, state.host.swapBytes))))
            MonitorResource.Temperature -> InfoList("Thermal sensors", listOf("CPU package" to temperature(live.temperatureC)) + state.drives.map { it.model to temperature(it.temperatureC) })
        }
    }
}

@Composable
private fun InspectHistory(lines: List<TelemetryLine>, range: MonitorRange, unit: String, max: Double, windowKey: Any) {
    val points = lines.firstOrNull()?.points.orEmpty()
    if (points.isEmpty()) { MetricLabel("No samples in this window"); return }
    var timestamp by rememberSaveable(windowKey) { mutableStateOf<Long?>(null) }
    val inspecting = timestamp?.takeIf { it in points.first().at.epochSecond..points.last().at.epochSecond }
    val index = inspecting?.let { nearestAt(points, it) } ?: points.lastIndex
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
                onInspect = { timestamp = it.epochSecond }, windowKey = windowKey)
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) { MetricLabel(clockLabel.format(points.first().at)); MetricLabel(clockLabel.format(points.last().at)) }
        Row(horizontalArrangement = Arrangement.spacedBy(14.dp)) {
            lines.forEach { line -> Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                Box(Modifier.size(8.dp).background(line.color, CircleShape)); MetricLabel(line.name)
            } }
        }
        HorizontalDivider()
        Text(if (inspecting == null) "Latest · ${stampLabel.format(at)}" else "Sample · ${stampLabel.format(at)}", style = MaterialTheme.typography.labelLarge)
        MetricLabel(summary(index))
        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(5.dp)) {
            MotionTextButton(onClick = { timestamp = points[index - 1].at.epochSecond }, enabled = index > 0) { Text("Previous") }
            MotionTextButton(onClick = { timestamp = points[index + 1].at.epochSecond }, enabled = index < points.lastIndex) { Text("Next") }
            if (inspecting != null) MotionTextButton(onClick = { timestamp = null }) { Text("Latest") }
        }
    }
}

@Composable private fun CpuDetails(state: DemoState) {
    InfoList("Processor", listOf("Model" to state.host.cpu, "Topology" to "${state.host.cores} cores / ${state.host.threads} threads",
        "Inventory clock" to (state.hardware.firstOrNull { it.category == "CPU" }?.detail?.substringAfterLast("·")?.trim() ?: "Unavailable"),
        "Current frequency" to (state.current.cpuFrequencyMhz?.let { "${formatNumber(it)} MHz" } ?: "Unavailable"),
        "Load average (1 / 5 / 15 min)" to (state.current.loadAverage?.let { listOf(it.oneMinute, it.fiveMinutes, it.fifteenMinutes).joinToString(" / ", postfix = " tasks") { n -> "%.2f".format(java.util.Locale.ROOT, n) } } ?: "Unavailable")))
    MonitorPanel {
        SectionTitle("Per-thread utilization")
        state.current.perCorePercent.forEachIndexed { index, value ->
            Row(Modifier.fillMaxWidth().semantics(mergeDescendants = true) {}, horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                MetricLabel("CPU ${index}"); Box(Modifier.weight(1f)) { if (value != null) UsageBar((value / 100).toFloat()) }
                MetricLabel(percent(value))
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
