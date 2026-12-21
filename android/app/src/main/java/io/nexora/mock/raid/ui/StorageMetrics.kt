package io.nexora.mock.raid.ui

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import io.nexora.mock.StorageDevice
import io.nexora.mock.StorageSample
import io.nexora.mock.StorageUiState
import io.nexora.mock.monitoring.clockLabel
import io.nexora.mock.monitoring.formatRate
import androidx.compose.ui.unit.dp
import io.nexora.mock.demo.*
import io.nexora.mock.design.*
import io.nexora.mock.home.Space
import io.nexora.mock.home.storageSpaces
import io.nexora.mock.raid.data.*

internal fun bytes(n: Long?): String {
    if (n == null) return "—"
    val units = listOf("B", "kB", "MB", "GB", "TB", "PB", "EB"); var size = n.toDouble(); var i = 0
    while (size >= 1000 && i < units.lastIndex) { size /= 1000; i++ }
    return "${formatNumber(size)} ${units[i]}"
}
internal fun RaidState.owner(id: String) = arrays.firstOrNull { a -> id in a.spares || a.members.any { it.driveId == id && it.status != RaidMemberStatus.Missing } }
internal fun RaidState.role(d: RaidDrive): String {
    val a = owner(d.id)
    return when { d.system -> "System"; a != null -> "${if (d.id in a.spares) "Spare" else "Member"} · ${a.name}"; !d.connected -> "Disconnected"; d.prepared -> "Prepared"; d.filesystem != RaidFilesystem.Unformatted -> d.filesystem.name; d.health != RaidDriveHealth.Healthy -> "Detached"; else -> "Available" }
}
internal fun RaidLevel.label() = when (this) { RaidLevel.RAID1 -> "RAID 1"; RaidLevel.RAID10 -> "RAID 10"; RaidLevel.RAID0 -> "RAID 0"; RaidLevel.Unsupported -> "Unsupported" }
internal fun RaidArray.usable(): Long? = runCatching { RaidRules.capacity(level, members.map { componentBytes }).usableBytes }.getOrNull()

/** Snapshot usage is filesystem space, not mirror overhead or capacity outside partitions. */
internal fun raidDriveSpace(host: DemoState, s: RaidState, d: RaidDrive): Space {
    val description = "/dev/${d.deviceName} · ${d.kind}"
    if (d.id == RaidSeed.SYSTEM) {
        val root = storageSpaces(host).find { it.id == d.deviceName }
        if (root != null) return root.copy(id = d.id, name = d.model, detail = description, total = d.capacityBytes,
            unallocated = (d.capacityBytes - (root.total - root.unallocated)).coerceAtLeast(0))
    }
    val allocation = s.owner(d.id)?.componentBytes ?: if (d.filesystem == RaidFilesystem.Unformatted) 0 else d.capacityBytes
    return Space(d.id, d.model, description, d.capacityBytes, null, null, (d.capacityBytes - allocation).coerceAtLeast(0), false, false)
}
internal fun raidArraySpace(a: RaidArray): Space? {
    val usable = a.usable() ?: return null
    // A deterministic logical filesystem reading on the original volume only, never summed across mirror members.
    val used = if (a.id == RaidSeed.DATA && a.filesystem == RaidFilesystem.EXT4 && usable == 4 * RaidSeed.TB) 2_400_000_000_000L else null
    return Space(a.id, a.name, a.level.label(), usable, used, used?.let { usable - it }, 0, used != null, used != null)
}

// Live monitoring uses server identities. The helpers above are for saved preview widgets and tests only.
internal val StorageDevice.isBtrfsPool: Boolean get() = name.startsWith("btrfs-")
internal val StorageDevice.identifier: String get() = if (isBtrfsPool) name else "/dev/$name"

internal val StorageDevice.displayName: String
    get() = filesystems.singleOrNull { it.mounts.isNotEmpty() }?.label
        ?.takeIf { it.isNotBlank() } ?: model.ifBlank { name }

internal fun String.storageLabel() = ifBlank { "Unavailable" }.replace('_', ' ').replaceFirstChar { it.uppercase() }

internal val StorageDevice.statusLabel: String
    get() = raid?.health?.storageLabel() ?: when (health?.reason) {
        "sleeping" -> "Sleeping"
        "unsupported" -> "SMART unsupported"
        "permission_denied" -> "SMART access denied"
        "collection_failed" -> "SMART refresh failed"
        else -> health?.status.orEmpty().storageLabel()
    }

internal fun StorageDevice.members(devices: List<StorageDevice>): List<StorageDevice> {
    val byId = devices.associateBy { it.id }
    return raid?.members.orEmpty().mapNotNull { member ->
        if (member.state.equals("missing", true)) return@mapNotNull null
        val drive = byId[member.deviceId] ?: return@mapNotNull null
        val ioId = member.ioId.ifBlank { member.deviceId }
        if (ioId == drive.id) drive
        else drive.copy(id = ioId, name = member.name, read = null, write = null)
    }.distinctBy { it.id }
}

/** Count each verified underlying physical disk once, even if several member slots are partitions on it. */
internal fun StorageDevice.rawMemberCapacity(devices: List<StorageDevice>): Long? {
    val array = raid ?: return null
    val members = array.members.filterNot { it.state.equals("spare", true) }
    if (members.isEmpty() || (array.configured?.let { members.size < it } == true) ||
        (array.failed ?: 0) > 0 || members.any { it.deviceId.isBlank() || it.state.equals("missing", true) }) {
        return null
    }
    val byId = devices.associateBy(StorageDevice::id)
    var total = 0L
    for (id in members.map { it.deviceId }.distinct()) {
        val drive = byId[id]?.takeIf {
            it.raid == null && !it.isBtrfsPool && !it.kind.equals("Logical", true)
        } ?: return null
        val bytes = drive.capacityBytes?.takeIf { it > 0 } ?: return null
        if (bytes > Long.MAX_VALUE - total) return null
        total += bytes
    }
    return total
}

internal fun StorageUiState.activityFor(device: StorageDevice) =
    events.filter { event -> event.deviceId == device.id || device.raid?.members.orEmpty().any {
        it.deviceId.isNotBlank() && event.deviceId == it.deviceId
    } }.sortedByDescending { it.at }

internal fun StorageUiState.historyFor(deviceId: String?): List<StorageSample> =
    if (deviceId != null && deviceId == historyId) history else emptyList()

internal fun ioRate(rate: Double?): String {
    if (rate == null) return "Unavailable"
    val units = listOf("B/s", "KiB/s", "MiB/s", "GiB/s")
    var value: Double = rate
    var index = 0
    while (value >= 1024.0 && index < units.lastIndex) {
        value /= 1024.0
        index++
    }
    return formatRate(value, units[index])
}

@Composable internal fun ObservePerformance(deviceId: String?, onPerformance: (String?) -> Unit) {
    val update by rememberUpdatedState(onPerformance)
    LaunchedEffect(deviceId) { update(deviceId) }
    DisposableEffect(Unit) { onDispose { update(null) } }
}

@Composable internal fun IoHistory(
    storage: StorageUiState, device: StorageDevice?, members: List<StorageDevice>? = null,
    onSelect: (String) -> Unit = {},
) {
    val samples = storage.historyFor(device?.id)
    StorageCard {
        SectionTitle("Disk I/O")
        if (members != null) {
            var open by remember { mutableStateOf(false) }
            Box {
                MotionTextButton(onClick = { open = true }, enabled = members.isNotEmpty()) {
                    Text(device?.let { "Member · ${it.model.ifBlank { it.displayName }} ▾" } ?: "Select member ▾")
                }
                DropdownMenu(open && members.isNotEmpty(), { open = false }, Modifier.heightIn(max = 320.dp)) {
                    members.forEach { member ->
                        DropdownMenuItem(text = { Text(member.model.ifBlank { member.displayName }) },
                            onClick = { open = false; onSelect(member.id) })
                    }
                }
            }
        }
        // Partition members have a separate I/O identity and no inventory row.
        val memberSample = samples.lastOrNull()?.takeIf { members != null && storage.devices.none { it.id == device?.id } }
        val readLabel = "Read ${ioRate(device?.read ?: memberSample?.read)}"
        val writeLabel = "Write ${ioRate(device?.write ?: memberSample?.write)}"
        Row(horizontalArrangement = Arrangement.spacedBy(14.dp)) {
            Text(readLabel, Modifier.weight(1f), color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.labelMedium)
            Text(writeLabel, Modifier.weight(1f), color = MaterialTheme.colorScheme.tertiary, style = MaterialTheme.typography.labelMedium)
        }
        if (samples.none { it.read != null || it.write != null }) {
            MetricLabel(storage.error ?: "No I/O samples")
        } else {
            val read = remember(samples) { samples.map { TelemetryPoint(it.at, it.read) } }
            val write = remember(samples) { samples.map { TelemetryPoint(it.at, it.write) } }
            val max = samples.maxOf { maxOf(it.read ?: 0.0, it.write ?: 0.0) }.coerceAtLeast(1.0)
            TelemetryChart(listOf(TelemetryLine("Read", MaterialTheme.colorScheme.primary, read),
                TelemetryLine("Write", MaterialTheme.colorScheme.tertiary, write)), 0.0, max,
                "I/O for ${device?.name}. $readLabel. $writeLabel.", Modifier.fillMaxWidth().height(112.dp),
                grid = true, windowKey = device?.id, animateSamples = false)
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                MetricLabel(clockLabel.format(samples.first().at))
                MetricLabel(clockLabel.format(samples.last().at))
            }
        }
    }
}
