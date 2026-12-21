package io.nexora.mock.home

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import io.nexora.mock.CpuUiState
import io.nexora.mock.MemoryUiState
import io.nexora.mock.NetworkUiState
import io.nexora.mock.StorageUiState
import io.nexora.mock.R
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import io.nexora.mock.demo.*
import io.nexora.mock.design.*
import io.nexora.mock.monitoring.*
import io.nexora.mock.auth.PairedConnection
import kotlinx.coroutines.delay
import io.nexora.mock.raid.ui.displayName
import io.nexora.mock.raid.ui.statusLabel
import io.nexora.mock.raid.ui.identifier
import io.nexora.mock.updates.SystemUpdatesState
import io.nexora.mock.updates.homeNotice

internal enum class HomeAction { Services, Certificates, Apps, Logs, Terminal, Files, Power, Storage, Backup, Updates, FailedServices, Host }

@Composable
internal fun HomeScreen(state: DemoState, connection: PairedConnection, network: NetworkUiState, storageId: String,
                       onStorageId: (String) -> Unit, onResource: (MonitorResource) -> Unit,
                       onAction: (HomeAction) -> Unit, modifier: Modifier = Modifier, raid: StorageUiState, inspectStorage: (String) -> Unit,
                       cpu: CpuUiState, memory: MemoryUiState, systemUpdates: SystemUpdatesState = SystemUpdatesState(),
                       backupAlert: String? = null) {
    val spaces = remember(raid.devices) { liveSpaces(raid.devices) }
    val space = liveSelection(spaces, storageId)
    BoxWithConstraints(modifier, contentAlignment = Alignment.TopCenter) {
        val single = maxWidth < 300.dp || LocalDensity.current.fontScale > 1.6f
        Column(Modifier.widthIn(max = 760.dp).fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 14.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            HostCard(connection, cpu, onClick = { onAction(HomeAction.Host) })
            Row(Modifier.fillMaxWidth().padding(top = 5.dp), verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.weight(1f)) { SectionTitle("Resources") }; MetricLabel("15 min trend")
            }
            if ((cpu.current != null && cpu.error != null) || (memory.current != null && memory.error != null) ||
                (network.at != null && network.error?.startsWith("Network refresh") == true) ||
                (raid.at != null && raid.error != null)) {
                MetricLabel("Some readings are stale")
            }
            // Storage is a physical allocation, not a time-series estimate.
            listOf(MonitorResource.Cpu, MonitorResource.Ram, MonitorResource.Network, null, MonitorResource.Swap, MonitorResource.Temperature)
                .chunked(if (single) 1 else 2).forEach { pair ->
                    Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        pair.forEach { resource ->
                            val cell = Modifier.weight(1f).fillMaxHeight()
                            if (resource != null) ResourceTile(cpu, memory, resource, network, cell) { onResource(resource) }
                            else if (space != null) StorageTile(space, spaces, cell, onStorageId, { inspectStorage(space.id) })
                            else Tile(cell, { onAction(HomeAction.Storage) }) { MetricLabel("Storage")
                                Text(when { raid.loading -> "Loading…"; raid.error != null -> "Unavailable"; else -> "No volumes" }) }
                        }
                    }
                }
            SectionTitle("Quick actions")
            val columns = if (single || LocalDensity.current.fontScale > 1.15f) 2 else 4
            ActionGrid(
                listOf(HomeAction.Terminal to DashGlyph.Terminal, HomeAction.Services to DashGlyph.Services,
                    HomeAction.Apps to DashGlyph.Apps, HomeAction.Files to DashGlyph.Files),
                columns, onAction,
            )
            SectionTitle("Needs attention")
            val storageAlerts = raid.devices.filter {
                it.statusLabel.lowercase() in setOf("degraded", "failed", "failing", "rebuilding", "critical", "inactive", "warning") ||
                    !it.health?.warning.isNullOrBlank()
            }
            storageAlerts.forEach { device ->
                val reason = device.health?.warning?.takeIf { it.isNotBlank() }
                    ?: device.raid?.progressPercent?.let { "${device.raid.syncAction} · ${percent(it)}" }
                    ?: device.identifier
                AlertRow("${device.displayName} · ${device.statusLabel}", reason, DashGlyph.Storage,
                    attentionColor(device.statusLabel in setOf("Failed", "Failing", "Critical"))) { inspectStorage(device.id) }
            }
            val failed = state.services.count { it.status == ServiceStatus.Failed }
            if (failed > 0) AlertRow(if (failed == 1) state.services.first { it.status == ServiceStatus.Failed }.id + " failed" else "$failed failed services", "Inspect services and logs", DashGlyph.Alert, attentionColor(true)) { onAction(HomeAction.FailedServices) }
            if (backupAlert != null) AlertRow("System Backup", backupAlert, DashGlyph.Storage, attentionColor()) { onAction(HomeAction.Backup) }
            val updateNotice = systemUpdates.homeNotice()
            updateNotice?.let { (title, detail) ->
                AlertRow(title, detail, DashGlyph.Shield, MaterialTheme.colorScheme.primary) { onAction(HomeAction.Updates) }
            }
            if (state.powerState == "Off") AlertRow("Host offline", "Open simulated power controls", DashGlyph.Power, attentionColor()) { onAction(HomeAction.Power) }
            if (storageAlerts.isEmpty() && failed == 0 && backupAlert == null && updateNotice == null && state.powerState != "Off") MetricLabel("No active alerts")
            SectionTitle("Server tools")
            ActionGrid(
                listOf(HomeAction.Certificates to DashGlyph.Certificates, HomeAction.Logs to DashGlyph.Logs,
                    HomeAction.Storage to DashGlyph.Storage, HomeAction.Power to DashGlyph.Power),
                columns, onAction,
            )
        }
    }
}

@Composable
private fun ActionGrid(actions: List<Pair<HomeAction, DashGlyph>>, columns: Int, onAction: (HomeAction) -> Unit) {
    actions.chunked(columns).forEach { group ->
        Row(horizontalArrangement = Arrangement.spacedBy(7.dp)) {
            group.forEach { (action, glyph) ->
                val emphasized = action == HomeAction.Terminal
                val shape = NexoraShape.Small
                val fill = if (emphasized) actionBrush() else surfaceBrush()
                val tint = if (emphasized) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurface
                val interaction = remember { MutableInteractionSource() }
                Surface(
                    onClick = { onAction(action) }, modifier = Modifier.weight(1f).motionPress(interaction),
                    interactionSource = interaction,
                    shape = shape, color = Color.Transparent, contentColor = tint,
                ) {
                    Column(
                        Modifier.fillMaxWidth().background(fill).padding(vertical = 9.dp, horizontal = 2.dp),
                        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(5.dp),
                    ) {
                        DashIcon(glyph, tint, Modifier.size(21.dp))
                        Text(action.name, style = MaterialTheme.typography.labelMedium)
                    }
                }
            }
        }
    }
}

@Composable private fun HostCard(connection: PairedConnection, cpu: CpuUiState, onClick: () -> Unit) {
    // The parent auth gate removes Home on lost connectivity or sign-out.
    val server = connection.server
    val elapsed by produceState(0L, server?.observedNanos) {
        val start = server?.observedNanos ?: return@produceState
        while (true) {
            value = (System.nanoTime() - start).coerceAtLeast(0) / 1_000_000_000
            delay(1_000)
        }
    }
    val online = server != null && elapsed < 20
    val uptime = server?.uptimeSeconds?.takeIf { online }?.let { formatUptime(it + elapsed) } ?: "Unavailable"
    val statusColor = if (online) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant
    ShadedCard(onClick = onClick, modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Box(Modifier.size(40.dp).shadedSurface(NexoraShape.Small, elevated = true), contentAlignment = Alignment.Center) {
                    DashIcon(DashGlyph.Host, MaterialTheme.colorScheme.primary, Modifier.size(28.dp))
                }
                Column(Modifier.weight(1f)) {
                    Text(server?.hostname ?: "Unavailable", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                    MetricLabel("${server?.platform ?: "Unavailable"} · ${connection.pairing.ip}")
                }
                Column(horizontalAlignment = Alignment.End) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        Box(Modifier.size(6.dp).background(statusColor, CircleShape)); Text(if (online) "Online" else "Connecting", color = statusColor, style = MaterialTheme.typography.labelMedium)
                    }
                }
            }
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = .6f))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Column(Modifier.weight(1f)) { MetricLabel("Uptime"); Text(uptime, style = MaterialTheme.typography.labelLarge) }
                Column(Modifier.weight(1.35f)) { MetricLabel("Processor"); Text(cpu.current?.model ?: cpu.missingLabel, style = MaterialTheme.typography.labelLarge) }
            }
        }
    }
}

@Composable private fun ResourceTile(cpu: CpuUiState, memory: MemoryUiState, resource: MonitorResource, network: NetworkUiState, modifier: Modifier, onClick: () -> Unit) {
    val range = MonitorRange.FifteenMinutes
    val history = rememberMonitorHistory(cpu, memory, network, resource, range)
    val lines = history.lines
    val bounds = remember(history) {
        history.maximum?.let { return@remember 0.0 to it }
        val values = lines.flatMap { line -> line.points.mapNotNull { it.value } }
        val lo = values.minOrNull() ?: 0.0; val hi = values.maxOrNull() ?: 1.0
        val pad = ((hi - lo) * .12).coerceAtLeast(.02)
        (lo - pad).coerceAtLeast(0.0) to (hi + pad)
    }
    val reading = cpu.current
    val updated = when {
        resource.usesCpu -> reading?.at
        resource.usesMemory -> memory.current?.at
        else -> network.at.takeIf { network.selected != null }
    }
    val (value, label) = when (resource) {
        MonitorResource.Cpu -> (reading?.usagePercent?.let(::percent) ?: cpu.missingLabel) to
            if (reading == null) "CPU utilization" else "${cpu.topology(compact = true)} · ${temperature(reading.temperatureC)}"
        MonitorResource.Ram, MonitorResource.Swap -> {
            val used = if (resource == MonitorResource.Ram) memory.current?.usedBytes else memory.current?.swapUsedBytes
            memory.usageLabel(resource) to if (memory.current == null) "Used / capacity"
                else "${memory.byteLabel(used)} / ${memory.byteLabel(memory.capacity(resource))}"
        }
        MonitorResource.Network -> "↓ ${network.downloadLabel}" to
            ("↑ ${network.uploadLabel}" + (network.selected?.let { " · ${it.name}" } ?: ""))
        MonitorResource.Temperature -> (reading?.temperatureC?.let(::temperature) ?: cpu.missingLabel) to
            if (isCriticalTemperature(reading?.temperatureC)) "Critical temperature" else "CPU package"
    }
    Tile(modifier, onClick) {
        MetricLabel(if (updated != null) "${resource.title} · ${clockLabel.format(updated)}" else resource.title)
        val critical = resource == MonitorResource.Temperature && isCriticalTemperature(reading?.temperatureC)
        MotionValue(value, animate = !critical && !value.contains("Unavailable"), enter = true) { reading ->
            Text(
                reading, style = if (resource == MonitorResource.Network) MaterialTheme.typography.titleMedium else MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.SemiBold,
                color = if (critical) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface,
            )
        }
        val chart = Modifier.fillMaxWidth().height(24.dp)
        if (lines.first().points.isEmpty()) Spacer(chart)
        else TelemetryChart(lines, bounds.first, bounds.second, "${resource.title}, last 15 minutes. Current $value.",
            chart, windowKey = if (resource == MonitorResource.Network) network.selectionKey else resource,
            timeWindow = history.window, animateSamples = false)
        if (critical) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                DashIcon(DashGlyph.Alert, MaterialTheme.colorScheme.error, Modifier.size(14.dp))
                Text(label, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
            }
        } else if (resource == MonitorResource.Network) {
            MotionValue(label, animate = !label.contains("Unavailable")) { MetricLabel(it) }
        } else MetricLabel(label)
    }
}
@Composable private fun StorageTile(space: Space, spaces: List<Space>, modifier: Modifier, onSelection: (String) -> Unit, onOpen: () -> Unit) {
    val interaction = remember { MutableInteractionSource() }
    val haptic = rememberNexoraHaptics()
    val select: (String) -> Unit = { id ->
        if (id != space.id) {
            onSelection(id)
            haptic(HapticFeedbackType.SegmentTick)
        }
    }
    ShadedCard(modifier = modifier, shape = NexoraShape.Small) {
        Column(Modifier.padding(horizontal = 11.dp, vertical = 9.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            MotionValue(if (space.device?.raid != null) "Storage · RAID" else "Storage", duration = NexoraMotion.Smooth) { MetricLabel(it) }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Box(
                    Modifier.size(44.dp).motionPress(interaction, enabled = spaces.size > 1)
                        .clickable(interactionSource = interaction, indication = ripple(), enabled = spaces.size > 1,
                            role = Role.Button, onClickLabel = "Next storage item") {
                        val index = spaces.indexOfFirst { it.id == space.id }
                        select(spaces[(index + 1) % spaces.size].id)
                    }, contentAlignment = Alignment.Center,
                ) {
                    SpaceDonut(space, Modifier.size(32.dp))
                }
                MotionValue(if (space.usedComplete) percent(percentOf(space.used, space.total)) else "Unavailable", duration = NexoraMotion.Smooth) {
                    Text(it, style = if (space.usedComplete) MaterialTheme.typography.titleLarge else MaterialTheme.typography.bodySmall, fontWeight = FontWeight.SemiBold)
                }
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                StorageSelector(spaces, space, select, Modifier.weight(1f))
                MotionIconButton(onClick = onOpen) {
                    Icon(painterResource(R.drawable.ic_storage_details), "Storage details", Modifier.size(20.dp))
                }
            }
            val capacity = if (space.usedComplete) "${formatBytes(space.used)} / ${formatBytes(space.total)}"
                else space.device?.capacityBytes?.let { "${formatBytes(it)} capacity" }
            MotionValue(space.detail to capacity, duration = NexoraMotion.Smooth) { (detail, reading) ->
                Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    MetricLabel(detail)
                    if (reading != null) MetricLabel(reading)
                }
            }
        }
    }
}
@Composable private fun Tile(modifier: Modifier, onClick: () -> Unit, content: @Composable ColumnScope.() -> Unit) {
    ShadedCard(onClick = onClick, modifier = modifier, shape = NexoraShape.Small) {
        Column(Modifier.padding(horizontal = 11.dp, vertical = 9.dp), verticalArrangement = Arrangement.spacedBy(3.dp), content = content)
    }
}
@Composable private fun AlertRow(title: String, detail: String, glyph: DashGlyph, tint: Color, click: () -> Unit) {
    ShadedCard(onClick = click, shape = NexoraShape.Small) {
        Row(Modifier.fillMaxWidth().padding(11.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            DashIcon(glyph, tint, Modifier.size(22.dp)); Column(Modifier.weight(1f)) {
                Text(title, style = MaterialTheme.typography.labelLarge); MetricLabel(detail)
            }; DashIcon(DashGlyph.Arrow, tint, Modifier.size(15.dp))
        }
    }
}

internal fun formatUptime(seconds: Long): String = when {
    seconds >= 86400 -> "${seconds / 86400}d ${seconds / 3600 % 24}h"
    seconds >= 3600 -> "${seconds / 3600}h ${seconds / 60 % 60}m"
    else -> "${seconds / 60}m ${seconds % 60}s"
}
