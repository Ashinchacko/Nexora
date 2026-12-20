package io.nexora.mock.raid.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import io.nexora.mock.R
import io.nexora.mock.StorageActivity
import io.nexora.mock.StorageDevice
import io.nexora.mock.StorageFilesystem
import io.nexora.mock.StorageHistory
import io.nexora.mock.StorageMember
import io.nexora.mock.StorageSnapshot
import io.nexora.mock.StorageUiState
import io.nexora.mock.design.*
import io.nexora.mock.home.DashGlyph
import io.nexora.mock.home.DashIcon
import io.nexora.mock.monitoring.MonitorRange
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

@Composable
internal fun StorageCard(onClick: (() -> Unit)? = null, modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    val body: @Composable ColumnScope.() -> Unit = {
        Column(Modifier.padding(horizontal = 13.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(6.dp), content = content)
    }
    if (onClick == null) ShadedCard(modifier.fillMaxWidth(), content = body)
    else ShadedCard(onClick = onClick, modifier = modifier.fillMaxWidth(), content = body)
}

@Composable
internal fun Badge(label: String, color: Color = MaterialTheme.colorScheme.primary) {
    Surface(shape = RoundedCornerShape(8.dp), color = color.copy(alpha = .12f)) {
        Text(label, Modifier.padding(horizontal = 7.dp, vertical = 2.dp), style = MaterialTheme.typography.labelSmall, color = color)
    }
}

@Composable
internal fun Field(label: String, value: String) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(label, Modifier.weight(1f), color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
        Text(value, Modifier.weight(1f), style = MaterialTheme.typography.bodySmall, textAlign = androidx.compose.ui.text.style.TextAlign.End)
    }
}

internal fun storageBytes(value: Long?): String = formatBytes(value)

internal fun storageTypeLabel(device: StorageDevice): String = when (device.kind) {
    "nvme" -> "NVMe SSD"
    "ssd" -> "SSD"
    "hdd" -> "HDD"
    "usb" -> "USB storage"
    "volume" -> "Logical volume"
    "md" -> if (device.level.startsWith("raid")) "RAID ${device.level.removePrefix("raid")}"
        else device.level.ifBlank { "Linux software RAID" }
    else -> "Storage device"
}

internal fun storageStateLabel(value: String): String = value.ifBlank { "Unavailable" }
    .replace('_', ' ').replace('-', ' ').replaceFirstChar { it.titlecase(Locale.ROOT) }

internal fun storageHealthLabel(value: String): String = storageStateLabel(value)

private fun rateLabel(value: Double?): String {
    if (value == null || !value.isFinite() || value < 0) return "Unavailable"
    val units = listOf("B/s", "KiB/s", "MiB/s", "GiB/s")
    var amount = value
    var unit = 0
    while (amount >= 1024 && unit < units.lastIndex) {
        amount /= 1024
        unit++
    }
    return "${formatNumber(amount)} ${units[unit]}"
}

@Composable
private fun statusTint(status: String) = when (status) {
    "healthy", "active" -> MaterialTheme.colorScheme.primary
    "failing", "faulty", "missing", "failed" -> MaterialTheme.colorScheme.error
    "warning", "degraded", "rebuilding", "resyncing", "checking" -> attentionColor()
    else -> MaterialTheme.colorScheme.onSurfaceVariant
}

@Composable
private fun StorageIcon() {
    Box(Modifier.size(36.dp).shadedSurface(RoundedCornerShape(10.dp), elevated = true), contentAlignment = Alignment.Center) {
        DashIcon(DashGlyph.Storage, MaterialTheme.colorScheme.onSurface, Modifier.size(21.dp))
    }
}

@Composable
internal fun RaidStorageScreen(
    storage: StorageUiState,
    modifier: Modifier = Modifier,
    selectedId: String? = null,
    onInspect: (String) -> Unit,
    onBack: () -> Unit,
    history: StorageHistory?,
    events: StorageActivity?,
    onPerformanceDevice: (String?) -> Unit,
    range: MonitorRange = MonitorRange.FifteenMinutes,
) {
    val snapshot = (storage as? StorageUiState.Ready)?.snapshot
    val selected = selectedId?.let { snapshot?.device(it) }
    val array = selected?.takeIf { it.kind == "md" }
    val latestPerformanceCallback by rememberUpdatedState(onPerformanceDevice)
    LaunchedEffect(selected?.id, array?.id) {
        if (array == null) latestPerformanceCallback(selected?.id)
    }

    Column(modifier.fillMaxSize()) {
        when {
            storage == StorageUiState.Loading -> {
                LinearProgressIndicator(Modifier.fillMaxWidth())
                Text("Loading storage…", Modifier.padding(16.dp))
            }
            storage is StorageUiState.Unavailable -> {
                Text(storage.message, Modifier.padding(16.dp), color = MaterialTheme.colorScheme.error)
            }
            snapshot == null -> Text("Storage is unavailable", Modifier.padding(16.dp))
            array != null -> ArrayDetail(snapshot, array, history, events, range, onInspect, onPerformanceDevice)
            selected != null -> DriveDetail(selected, snapshot, history, events, range)
            selectedId != null -> StorageCard(modifier = Modifier.padding(12.dp)) {
                Text("Storage item is no longer connected.")
                MotionTextButton(onClick = onBack) { Text("Back to storage") }
            }
            else -> StorageOverview(snapshot, onInspect)
        }
    }
}

@Composable
private fun StorageOverview(snapshot: StorageSnapshot, inspect: (String) -> Unit) {
    var tab by rememberSaveable { mutableIntStateOf(0) }
    val physical = snapshot.devices.filter { it.kind != "volume" }
    val logical = snapshot.devices.filter { it.kind == "volume" }
    Column(Modifier.fillMaxSize()) {
        NexoraSegments(listOf("Physical Drives", "RAID Arrays"), tab, { tab = it },
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp))
        MotionDestination(tab, direction = if (tab == 0) -1 else 1, modifier = Modifier.weight(1f)) {
            LazyColumn(contentPadding = PaddingValues(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (tab == 0) {
                    if (physical.isEmpty()) item { MetricLabel("No physical drives found") }
                    items(physical, key = { it.id }) { drive ->
                        DeviceCard(drive, Modifier.animateItem(placementSpec = NexoraMotion.placement)) { inspect(drive.id) }
                    }
                    if (logical.isNotEmpty()) item { SectionTitle("Logical volumes") }
                    items(logical, key = { it.id }) { volume ->
                        DeviceCard(volume, Modifier.animateItem(placementSpec = NexoraMotion.placement)) { inspect(volume.id) }
                    }
                } else {
                    item { ArrayStats(snapshot.arrays) }
                    item {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text("RAID Arrays", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                            PrimaryButton(onClick = {}, enabled = false) { Text("+ Create RAID") }
                        }
                        MetricLabel("Read-only monitoring. RAID creation is unavailable.")
                    }
                    items(snapshot.arrays, key = { it.id }) { array ->
                        DeviceCard(array, Modifier.animateItem(placementSpec = NexoraMotion.placement)) { inspect(array.id) }
                    }
                    if (snapshot.arrays.isEmpty()) item { MetricLabel("No RAID arrays") }
                }
            }
        }
    }
}

@Composable
private fun ArrayStats(arrays: List<StorageDevice>) {
    val counts = listOf(
        "Arrays" to arrays.size,
        "Healthy" to arrays.count { it.health == "healthy" },
        "Degraded" to arrays.count {
            it.state == "degraded" || (it.failedMembers ?: 0) > 0 ||
                (it.health == "warning" && it.activeMembers != null && it.configuredMembers != null &&
                    it.activeMembers < it.configuredMembers)
        },
        "Syncing" to arrays.count { it.syncAction in setOf("recover", "rebuild", "resync", "reshape") },
    )
    Row(horizontalArrangement = Arrangement.spacedBy(5.dp)) {
        counts.forEach { (label, count) ->
            ShadedCard(Modifier.weight(1f), shape = RoundedCornerShape(10.dp)) {
                Column(Modifier.fillMaxWidth().padding(vertical = 7.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(count.toString(), style = MaterialTheme.typography.titleLarge)
                    Text(label, style = MaterialTheme.typography.labelSmall)
                }
            }
        }
    }
}

@Composable
private fun DeviceCard(device: StorageDevice, modifier: Modifier = Modifier, inspect: (() -> Unit)? = null) = StorageCard(inspect, modifier) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        StorageIcon()
        Spacer(Modifier.width(10.dp))
        Column(Modifier.weight(1f)) {
            Text(device.name, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
            MetricLabel(listOf(device.path.ifBlank { device.device }, storageTypeLabel(device)).joinToString(" · "))
        }
        ReadOnlyActions(device, inspect)
    }
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
        if (device.system) Badge("System")
        Badge(storageHealthLabel(device.health), statusTint(device.health))
        Spacer(Modifier.weight(1f))
        if (device.kind != "md") MetricLabel(device.temperatureC?.let { "${formatNumber(it)} °C" } ?: "Unavailable")
    }
    Capacity(device)
}

@Composable
private fun ReadOnlyActions(device: StorageDevice, details: (() -> Unit)? = null) {
    var opened by remember(device.id) { mutableStateOf(false) }
    val actions = when (device.kind) {
        "md" -> listOf("Assemble", "Stop", "Rebuild", "Resync", "Check", "Replace member", "Delete", "Mount", "Unmount")
        "volume" -> listOf("Mount", "Unmount", "Format")
        else -> listOf("Prepare", "Reset metadata", "Format", "Secure erase", "SMART short test", "SMART long test")
    }
    Box {
        MotionIconButton(onClick = { opened = true }) {
            Icon(painterResource(R.drawable.ic_more), "Actions for ${device.name}", Modifier.size(20.dp))
        }
        DropdownMenu(opened, { opened = false }, Modifier.heightIn(max = 420.dp)) {
            if (details != null) DropdownMenuItem(text = { Text("Details") }, onClick = { opened = false; details() })
            DropdownMenuItem(text = { Text("Monitoring only") }, onClick = {}, enabled = false)
            actions.forEach { label -> DropdownMenuItem(text = { Text(label) }, onClick = {}, enabled = false) }
        }
    }
}

@Composable
private fun Capacity(device: StorageDevice) {
    val total = device.filesystemTotalBytes?.takeIf { it > 0 }
    val used = device.usedBytes
    Field(if (device.kind == "md") "Usable RAID capacity" else "Device capacity", storageBytes(device.capacityBytes))
    Field("Filesystem used", if (used != null && total != null) "${storageBytes(used)} / ${storageBytes(total)}" else "Unavailable")
    if (used != null && total != null) UsageBar((used.toDouble() / total).toFloat())
    Field("Filesystem available", storageBytes(device.availableBytes))
}

@Composable
private fun Filesystems(device: StorageDevice) {
    if (device.filesystems.isEmpty()) {
        MetricLabel("No measured filesystems")
        return
    }
    device.filesystems.forEachIndexed { index, filesystem ->
        if (index != 0) HorizontalDivider()
        FilesystemFields(filesystem)
    }
}

@Composable
private fun FilesystemFields(filesystem: StorageFilesystem) {
    Field("Filesystem", filesystem.type.ifBlank { "Unavailable" })
    Field("Mounts", filesystem.mountPoints.takeIf { it.isNotEmpty() }?.joinToString("\n") ?: "Unmounted")
    if (filesystem.profiles.isNotEmpty()) Field("Btrfs profiles", filesystem.profiles.joinToString("\n"))
    Field("Filesystem capacity", storageBytes(filesystem.totalBytes))
    Field("Used", storageBytes(filesystem.usedBytes))
    Field("Available", storageBytes(filesystem.availableBytes))
}

@Composable
private fun DriveDetail(
    device: StorageDevice, snapshot: StorageSnapshot, history: StorageHistory?,
    events: StorageActivity?, range: MonitorRange,
) {
    LazyColumn(contentPadding = PaddingValues(12.dp), verticalArrangement = Arrangement.spacedBy(9.dp)) {
        item { DeviceCard(device) }
        item {
            StorageCard {
                SectionTitle("Drive information")
                Field("Identifier", device.identifier.ifBlank { "Unavailable" })
                if (device.vendor.isNotBlank()) Field("Manufacturer", device.vendor)
                if (device.model.isNotBlank()) Field("Model", device.model)
                Field("Type", storageTypeLabel(device))
                Field("Transport", device.transport.ifBlank { "Unavailable" })
                if (device.removable) Field("Removable", "Yes")
                Field("RAID membership", device.raidIds.map { snapshot.device(it)?.name ?: it }.joinToString().ifBlank { "None" })
                Field("Health", storageHealthLabel(device.health))
                device.powerOnHours?.let { Field("Power-on hours", it.toString()) }
                device.wearPercent?.let { Field("Wear used", "${formatNumber(it)}%") }
                device.criticalWarning?.let { Field("Critical warning", if (it == 0) "None reported" else "0x${it.toString(16)}") }
            }
        }
        item {
            StorageCard {
                SectionTitle("Capacity")
                Field("Unallocated", storageBytes(device.unallocatedBytes))
                Filesystems(device)
            }
        }
        item { LiveIoCard(device, history, range, label = "Disk I/O") }
        item { ActivityCard(events) }
    }
}

@Composable
private fun ArrayDetail(
    snapshot: StorageSnapshot, array: StorageDevice, history: StorageHistory?, events: StorageActivity?,
    range: MonitorRange, inspect: (String) -> Unit, onPerformanceDevice: (String?) -> Unit,
) {
    var section by rememberSaveable(array.id) { mutableIntStateOf(0) }
    var direction by remember(array.id) { mutableIntStateOf(1) }
    val members = array.members.asSequence().filter { it.state !in setOf("missing", "faulty") }
        .mapNotNull { it.deviceId?.let(snapshot::device) }.distinctBy { it.id }.toList()
    val options = members + array
    var preferred by rememberSaveable(array.id) { mutableStateOf<String?>(null) }
    val performanceDevice = options.find { it.id == preferred } ?: options.first()
    val latestPerformanceCallback by rememberUpdatedState(onPerformanceDevice)
    LaunchedEffect(section, performanceDevice.id) {
        latestPerformanceCallback(performanceDevice.id.takeIf { section == 2 })
    }
    Column(Modifier.fillMaxSize().padding(horizontal = 12.dp)) {
        Row(Modifier.padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                SectionTitle(array.name)
                MetricLabel(listOf(storageTypeLabel(array), array.path, array.identifier).filter(String::isNotBlank).joinToString(" · "))
            }
            Badge(storageHealthLabel(array.health), statusTint(array.health))
            ReadOnlyActions(array)
        }
        NexoraSegments(listOf("Overview", "Drives", "Performance", "Logs"), section, {
            direction = it.compareTo(section)
            section = it
        })
        MotionDestination(section, direction = direction, modifier = Modifier.weight(1f)) {
            LazyColumn(contentPadding = PaddingValues(vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(9.dp)) {
                when (section) {
                    0 -> {
                        item {
                            StorageCard {
                                SectionTitle("Capacity")
                                Capacity(array)
                            }
                        }
                        item {
                            StorageCard {
                                Field("Array state", storageStateLabel(array.state))
                                val active = array.activeMembers
                                val configured = array.configuredMembers
                                Field("Members", if (active == null || configured == null) "Unavailable" else "$active / $configured active")
                                Field("Failed members", array.failedMembers?.toString() ?: "Unavailable")
                                Field("Spares", array.spareMembers?.toString() ?: "Unavailable")
                                if (array.syncAction.isNotBlank() && array.syncAction != "idle") {
                                    Field("Operation", storageStateLabel(array.syncAction))
                                }
                                array.syncProgressPercent?.let {
                                    Field("Progress", "${formatNumber(it)}%")
                                    UsageBar((it / 100).toFloat())
                                }
                                HorizontalDivider()
                                Filesystems(array)
                            }
                        }
                    }
                    1 -> {
                        if (array.members.isEmpty()) item { MetricLabel("No member details available") }
                        itemsIndexed(array.members.sortedBy { it.slot ?: Int.MAX_VALUE },
                            key = { index, member -> "${member.slot}:${member.path}:$index" }) { _, member ->
                            val drive = member.deviceId?.let(snapshot::device)
                            MemberCard(member, drive, Modifier.animateItem(placementSpec = NexoraMotion.placement),
                                drive?.let { { inspect(it.id) } })
                        }
                    }
                    2 -> item {
                        val isArray = performanceDevice.id == array.id
                        LiveIoCard(performanceDevice, history, range, label = "Member I/O") {
                            var menu by remember { mutableStateOf(false) }
                            Box {
                                MotionTextButton(onClick = { menu = true }) {
                                    Text("${performanceDevice.name} ▾")
                                }
                                DropdownMenu(menu, { menu = false }) {
                                    options.forEach { device ->
                                        DropdownMenuItem(
                                            text = { Text(if (device.id == array.id) "${array.name} · array I/O" else "${device.name} · ${device.path}") },
                                            onClick = { preferred = device.id; menu = false },
                                        )
                                    }
                                }
                            }
                            MetricLabel(if (isArray) "Array I/O" else "Whole-drive I/O · ${performanceDevice.path}")
                        }
                    }
                    3 -> item { ActivityCard(events) }
                }
            }
        }
    }
}

@Composable
private fun MemberCard(member: StorageMember, drive: StorageDevice?, modifier: Modifier, inspect: (() -> Unit)?) =
    StorageCard(inspect, modifier) {
        val slot = member.slot?.let { "Slot $it" } ?: if (member.state == "spare") "Spare" else "Slot unavailable"
        Field(slot, member.model.ifBlank { drive?.model?.takeIf(String::isNotBlank) ?: member.device.ifBlank { "Unavailable" } })
        val description = listOfNotNull(
            member.path.ifBlank { member.device }.takeIf(String::isNotBlank),
            drive?.identifier?.takeIf(String::isNotBlank),
            storageBytes(member.capacityBytes ?: drive?.capacityBytes),
        )
        MetricLabel(description.joinToString(" · "))
        Badge(storageStateLabel(member.state), statusTint(member.state))
    }

@Composable
private fun LiveIoCard(
    device: StorageDevice, history: StorageHistory?, range: MonitorRange, label: String,
    selector: @Composable () -> Unit = {},
) = StorageCard {
    SectionTitle(label)
    selector()
    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Text("Read ${rateLabel(device.readBytesPerSecond)}", Modifier.weight(1f),
            color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.labelMedium)
        Text("Write ${rateLabel(device.writeBytesPerSecond)}", Modifier.weight(1f),
            color = MaterialTheme.colorScheme.tertiary, style = MaterialTheme.typography.labelMedium)
    }
    val series = history?.takeIf { it.id == device.id }
    val samples = series?.samples.orEmpty()
    val read = remember(samples) { samples.map { TelemetryPoint(Instant.ofEpochMilli(it.timestampMs), it.readBytesPerSecond) } }
    val write = remember(samples) { samples.map { TelemetryPoint(Instant.ofEpochMilli(it.timestampMs), it.writeBytesPerSecond) } }
    val maximum = (read + write).mapNotNull { it.value }.maxOrNull()
    if (maximum == null || series == null) MetricLabel("No I/O samples available") else {
        val end = Instant.ofEpochMilli(series.timestampMs)
        TelemetryChart(listOf(
            TelemetryLine("Read", MaterialTheme.colorScheme.primary, read),
            TelemetryLine("Write", MaterialTheme.colorScheme.tertiary, write),
        ), 0.0, maximum.coerceAtLeast(1.0), "Read and write rates for ${device.name}, ${range.label}",
            Modifier.fillMaxWidth().height(112.dp), grid = true, windowKey = device.id to range,
            timeWindow = end.minusSeconds(range.seconds)..end)
    }
}

@Composable
private fun ActivityCard(activity: StorageActivity?) = StorageCard {
    SectionTitle("Activity")
    if (activity == null) MetricLabel("Activity unavailable") else {
        val time = DateTimeFormatter.ofPattern("MMM d, HH:mm:ss").withZone(ZoneId.systemDefault())
        if (activity.monitoringSinceMs > 0) {
            MetricLabel("Monitoring began ${time.format(Instant.ofEpochMilli(activity.monitoringSinceMs))}")
        }
        if (activity.events.isEmpty()) MetricLabel("No activity yet") else {
            activity.events.sortedByDescending { it.timestampMs }.forEach { event ->
                Field(time.format(Instant.ofEpochMilli(event.timestampMs)), event.message)
            }
        }
    }
}
