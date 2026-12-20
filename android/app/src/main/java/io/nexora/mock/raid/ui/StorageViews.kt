package io.nexora.mock.raid.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import io.nexora.mock.design.*
import io.nexora.mock.StorageDevice
import io.nexora.mock.StorageRaid
import io.nexora.mock.StorageUiState
import io.nexora.mock.monitoring.stampLabel
import io.nexora.mock.monitoring.percent
import io.nexora.mock.home.DashGlyph
import io.nexora.mock.home.DashIcon
import androidx.compose.ui.res.painterResource
import io.nexora.mock.R

@Composable internal fun StorageCard(onClick: (() -> Unit)? = null, modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    val body: @Composable ColumnScope.() -> Unit = {
        Column(Modifier.padding(horizontal = 13.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(6.dp), content = content)
    }
    if (onClick == null) ShadedCard(modifier.fillMaxWidth(), content = body)
    else ShadedCard(onClick = onClick, modifier = modifier.fillMaxWidth(), content = body)
}
@Composable internal fun Badge(label: String, color: Color = MaterialTheme.colorScheme.primary) {
    Surface(shape = RoundedCornerShape(8.dp), color = color.copy(alpha = .12f)) { Text(label, Modifier.padding(horizontal = 7.dp, vertical = 2.dp), style = MaterialTheme.typography.labelSmall, color = color) }
}
@Composable private fun statusTint(label: String) = when (label) { "Healthy", "Active", "Completed" -> MaterialTheme.colorScheme.primary; "Failed", "Failing", "Faulty", "Missing" -> MaterialTheme.colorScheme.error; "Warning", "Degraded", "Rebuilding", "Resyncing", "Checking", "Unknown" -> attentionColor(); else -> MaterialTheme.colorScheme.onSurfaceVariant }
@Composable internal fun Field(label: String, value: String) { Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) { Text(label, Modifier.weight(1f), color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall); Text(value, modifier = Modifier.weight(1.5f, fill = false), style = MaterialTheme.typography.bodySmall) } }
@Composable private fun StorageIcon() {
    Box(Modifier.size(36.dp).shadedSurface(RoundedCornerShape(10.dp), elevated = true), contentAlignment = Alignment.Center) {
        DashIcon(DashGlyph.Storage, MaterialTheme.colorScheme.onSurface, Modifier.size(21.dp))
    }
}

@Composable private fun StorageMenu(device: StorageDevice, details: (() -> Unit)? = null) {
    var opened by remember(device.id) { mutableStateOf(false) }
    Box {
        MotionIconButton(onClick = { opened = true }) {
            Icon(painterResource(R.drawable.ic_more), "Actions for ${device.displayName}", Modifier.size(20.dp))
        }
        DropdownMenu(opened, { opened = false }, Modifier.heightIn(max = 420.dp)) {
            if (details != null) DropdownMenuItem(text = { Text("Details") }, onClick = { opened = false; details() })
            DropdownMenuItem(text = { Text("Read only · Actions not implemented") }, enabled = false, onClick = {})
            val labels = if (device.raid == null) {
                listOf("SMART short test", "SMART extended test", "Prepare for RAID", "Reset RAID metadata", "Format", "Secure erase", "Safely disconnect")
            } else {
                listOf("Assemble", "Stop", "Mount", "Unmount", "Rebuild", "Resync", "Check", "Add spare", "Replace member", "Delete array")
            }
            labels.forEach { label -> DropdownMenuItem(text = { Text(label) }, enabled = false, onClick = {}) }
        }
    }
}

@Composable private fun Stats(arrays: List<StorageDevice>) {
    val counts = listOf(
        "Arrays" to arrays.size,
        "Healthy" to arrays.count { it.statusLabel == "Healthy" },
        "Degraded" to arrays.count { it.statusLabel == "Degraded" },
        "Inactive" to arrays.count { it.statusLabel == "Inactive" },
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

@Composable private fun Capacity(device: StorageDevice, detail: Boolean = false) {
    val total = device.fsTotal
    val used = device.fsUsed
    if (detail || device.raid != null) {
        val label = when {
            device.raid != null -> "Usable RAID capacity"
            device.kind.equals("Logical", true) -> "Logical capacity"
            else -> "Raw capacity"
        }
        Field(label, formatBytes(device.capacityBytes))
    }
    if (total != null && total > 0 && used != null) {
        Field("Filesystem used", "${formatBytes(used)} / ${formatBytes(total)}")
        UsageBar((used.toDouble() / total).toFloat().coerceIn(0f, 1f))
    } else Field("Filesystem used", "Unavailable")
    Field("Filesystem available", formatBytes(device.fsAvailable))
    if (detail && device.raid == null) {
        Field("Unallocated", formatBytes(device.unallocatedBytes))
        FilesystemDetails(device)
    }
}

@Composable private fun FilesystemDetails(device: StorageDevice) {
    device.filesystems.forEach { fs ->
        HorizontalDivider()
        Field("Filesystem", fs.type.ifBlank { "Unavailable" })
        if (fs.label.isNotBlank()) Field("Label", fs.label)
        if (fs.profile.isNotBlank()) Field("Profile", fs.profile)
        Field("Mount", fs.mounts.joinToString("\n").ifBlank { "Unmounted" })
        if (device.filesystems.size > 1) {
            Field("Used / total", "${formatBytes(fs.usedBytes)} / ${formatBytes(fs.totalBytes)}")
            Field("Available", formatBytes(fs.availableBytes))
        }
    }
    if (device.filesystems.isEmpty()) Field("Filesystem", "Unavailable")
}

@Composable internal fun RaidStorageScreen(
    storage: StorageUiState, modifier: Modifier, selectedId: String?,
    onInspect: (String) -> Unit, onPerformance: (String?) -> Unit,
) {
    var tab by rememberSaveable { mutableIntStateOf(0) }
    val selected = storage.devices.find { it.id == selectedId }
    val array = selected?.raid
    Column(modifier.fillMaxSize()) {
        if (storage.error != null && storage.at != null) {
            Text("Last reading · ${io.nexora.mock.monitoring.stampLabel.format(storage.at)}",
                Modifier.padding(horizontal = 16.dp, vertical = 4.dp), style = MaterialTheme.typography.bodySmall)
        }
        when {
            storage.loading && storage.devices.isEmpty() -> LinearProgressIndicator(Modifier.fillMaxWidth())
            storage.error != null && storage.devices.isEmpty() -> Text(storage.error, Modifier.padding(16.dp))
            selected != null && array != null -> ArrayDetail(storage, selected, array, onInspect, onPerformance)
            selected != null -> DriveDetail(storage, selected, onPerformance)
            selectedId != null -> Text("Storage item unavailable", Modifier.padding(16.dp))
            else -> {
                NexoraSegments(
                    listOf("Physical Drives", "RAID Arrays"), tab, { tab = it },
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                )
                val (arrays, drives) = storage.devices.partition { it.raid != null }
                MotionDestination(tab, direction = if (tab == 0) -1 else 1, modifier = Modifier.weight(1f)) {
                    LazyColumn(contentPadding = PaddingValues(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (tab == 0) {
                            items(drives, key = { "drive-${it.id}" }) { d ->
                                DriveCard(d, { onInspect(d.id) }, Modifier.animateItem(placementSpec = NexoraMotion.placement))
                            }
                            if (drives.isEmpty()) item { MetricLabel("No storage devices") }
                        } else {
                            item { Stats(arrays) }
                            item {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text("RAID Arrays", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                                    PrimaryButton(onClick = {}, enabled = false) { Text("+ Create RAID") }
                                }
                                MetricLabel("Read only · RAID management not implemented")
                            }
                            items(arrays, key = { "array-${it.id}" }) { a ->
                                val arrayInfo = requireNotNull(a.raid)
                                StorageCard(onClick = { onInspect(a.id) }, modifier = Modifier.animateItem(placementSpec = NexoraMotion.placement)) {
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        StorageIcon()
                                        Spacer(Modifier.width(10.dp))
                                        Column(Modifier.weight(1f)) {
                                            Text(a.displayName, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                                            MetricLabel("${arrayInfo.level.storageLabel()} · ${arrayInfo.configured ?: "—"} drives")
                                        }
                                        Badge(a.statusLabel, statusTint(a.statusLabel))
                                        StorageMenu(a) { onInspect(a.id) }
                                    }
                                    Capacity(a)
                                    SyncProgress(arrayInfo)
                                }
                            }
                            if (arrays.isEmpty()) item { MetricLabel("No RAID arrays") }
                        }
                    }
                }
            }
        }
    }
}

@Composable private fun DriveCard(device: StorageDevice, click: (() -> Unit)? = null, modifier: Modifier = Modifier) =
    StorageCard(click, modifier) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            StorageIcon()
            Spacer(Modifier.width(10.dp))
            Column(Modifier.weight(1f)) {
                Text(device.displayName, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                MetricLabel("${device.identifier} · ${formatBytes(device.capacityBytes)}")
            }
            StorageMenu(device, click)
        }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
            Badge(device.kind.storageLabel())
            Badge(device.statusLabel, statusTint(device.statusLabel))
            Spacer(Modifier.weight(1f))
            MetricLabel(device.health?.temperatureC?.let { "${formatNumber(it)} °C" } ?: "— °C")
        }
        Capacity(device)
    }

@Composable private fun DriveDetail(storage: StorageUiState, d: StorageDevice, onPerformance: (String?) -> Unit) {
    val owners = storage.devices.filter { owner ->
        d.id in owner.childIds || owner.raid?.members.orEmpty().any { it.deviceId == d.id }
    }
    ObservePerformance(d.id.takeUnless { d.isBtrfsPool }, onPerformance)
    LazyColumn(contentPadding = PaddingValues(12.dp), verticalArrangement = Arrangement.spacedBy(9.dp)) {
        item { DriveCard(d) }
        item {
            StorageCard {
                SectionTitle("Drive information")
                Field("Identifier", d.id)
                if (d.displayName != d.model && d.model.isNotBlank()) Field("Model", d.model)
                Field("Manufacturer", d.vendor.ifBlank { "Unavailable" })
                Field("Serial", d.serial.ifBlank { "Unavailable" })
                Field("Type", d.kind.storageLabel())
                Field("Transport", d.transport.ifBlank { "Unavailable" })
                if (d.system) Field("Role", "System")
                if (d.removable) Field("Removable", "Yes")
                if (owners.isNotEmpty()) Field("Membership", owners.joinToString("\n") { it.displayName })
                if (d.childIds.isNotEmpty()) Field("Backing devices", d.childIds.joinToString("\n") { id ->
                    storage.devices.find { it.id == id }?.identifier ?: id
                })
                Field("SMART", d.statusLabel)
                d.health?.powerOnHours?.let { Field("Power-on hours", it.toString()) }
                d.health?.wearPercent?.let { Field("Wear", percent(it)) }
                d.health?.warning?.takeIf { it.isNotBlank() }?.let { Field("Warning", it) }
            }
        }
        item { StorageCard { SectionTitle("Capacity"); Capacity(d, true) } }
        if (!d.isBtrfsPool) item { IoHistory(storage, d) }
        item { Logs(storage, d) }
    }
}

@Composable private fun SyncProgress(array: StorageRaid) {
    if (array.syncAction.isBlank() || array.syncAction in listOf("idle", "none")) return
    Field(array.syncAction.storageLabel(), percent(array.progressPercent))
    array.progressPercent?.let { UsageBar((it / 100.0).toFloat().coerceIn(0f, 1f)) }
}

@Composable private fun ArrayDetail(
    storage: StorageUiState, device: StorageDevice, array: StorageRaid, inspect: (String) -> Unit,
    onPerformance: (String?) -> Unit,
) {
    var section by rememberSaveable(device.id) { mutableIntStateOf(0) }
    var direction by remember(device.id) { mutableIntStateOf(1) }
    var preferred by rememberSaveable(device.id) { mutableStateOf<String?>(null) }
    val members = device.members(storage.devices)
    val selected = if (preferred == null) members.firstOrNull() else members.find { it.id == preferred }
    ObservePerformance(selected?.id.takeIf { section == 2 }, onPerformance)
    Column(Modifier.padding(horizontal = 12.dp)) {
        Row(Modifier.padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                SectionTitle(device.displayName)
                MetricLabel("${array.level.storageLabel()} · ${array.uuid.ifBlank { device.id }}")
            }
            Badge(device.statusLabel, statusTint(device.statusLabel))
            StorageMenu(device)
        }
        NexoraSegments(listOf("Overview", "Drives", "Performance", "Logs"), section, {
            direction = it.compareTo(section)
            section = it
        })
        MotionDestination(section, direction = direction, modifier = Modifier.weight(1f)) {
            LazyColumn(contentPadding = PaddingValues(vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(9.dp)) {
                when (section) {
                    0 -> {
                        item { StorageCard { SectionTitle("Capacity"); Capacity(device, true) } }
                        item {
                            StorageCard {
                                Field("Members", "${array.active ?: "—"} / ${array.configured ?: "—"} active")
                                if (!device.isBtrfsPool) Field("Spares", array.spares?.toString() ?: "Unavailable")
                                Field("Failed or missing", array.failed?.toString() ?: "Unavailable")
                                Field("State", array.state.storageLabel())
                                Field("Device", device.identifier)
                                FilesystemDetails(device)
                                SyncProgress(array)
                                if (array.level.equals("raid0", true)) MetricLabel("No redundancy · no rebuild")
                            }
                        }
                    }
                    1 -> {
                        if (array.members.isEmpty()) item { MetricLabel("Member information unavailable") }
                        items(array.members.sortedBy { it.slot ?: Int.MAX_VALUE },
                            key = { "member-${it.slot}-${it.deviceId}-${it.name}" }) { member ->
                            val drive = storage.devices.find { it.id == member.deviceId && !member.state.equals("missing", true) }
                            StorageCard(onClick = drive?.let { { inspect(it.id) } },
                                modifier = Modifier.animateItem(placementSpec = NexoraMotion.placement)) {
                                val slot = if (device.isBtrfsPool) "Member" else member.slot?.let { "Slot $it" } ?: if (member.state.equals("spare", true)) "Spare" else "Slot unknown"
                                Field(slot, drive?.displayName ?: member.name.ifBlank { "Unavailable" })
                                val path = member.name.takeIf { it.isNotBlank() }?.let { "/dev/$it" } ?: drive?.identifier
                                MetricLabel(listOfNotNull(path, drive?.serial?.ifBlank { drive.id } ?: member.deviceId.ifBlank { null },
                                    formatBytes(member.capacityBytes)).joinToString(" · "))
                                Badge(member.state.storageLabel(), statusTint(member.state.storageLabel()))
                            }
                        }
                    }
                    2 -> item { IoHistory(storage, selected, members) { preferred = it } }
                    3 -> item { Logs(storage, device) }
                }
            }
        }
    }
}

@Composable private fun Logs(storage: StorageUiState, device: StorageDevice) = StorageCard {
    SectionTitle("Activity")
    val logs = storage.activityFor(device)
    if (logs.isEmpty()) MetricLabel("No activity yet")
    else logs.forEach { MetricLabel("${stampLabel.format(it.at)}  ${it.message}") }
    MetricLabel("Activity recorded since monitoring started")
}
