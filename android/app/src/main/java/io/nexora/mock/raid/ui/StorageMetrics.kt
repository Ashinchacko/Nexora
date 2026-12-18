package io.nexora.mock.raid.ui

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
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

@Composable internal fun IoHistory(host: DemoState, devices: List<String>, memberView: Boolean = false) {
    val samples = remember(host.history) { host.history.takeLast(240) }
    val measured = devices.filter { id -> samples.any { it.diskIo[id]?.let { r -> r.readBytesPerSecond != null || r.writeBytesPerSecond != null } == true } }
    var preferred by remember(devices) { mutableStateOf(measured.firstOrNull() ?: devices.firstOrNull()) }
    val device = preferred
    StorageCard {
        SectionTitle(if (memberView) "Member I/O" else "Disk I/O")
        if (memberView && devices.isNotEmpty()) {
            var open by remember { mutableStateOf(false) }
            Box { MotionTextButton(onClick = { open = true }) { Text("/dev/$device ▾") }; DropdownMenu(open, { open = false }) { devices.forEach { id -> DropdownMenuItem(text = { Text("/dev/$id") }, onClick = { preferred = id; open = false }) } } }
        }
        if (device !in measured) MetricLabel("No I/O samples") else {
            val read = remember(samples, device) { samples.map { TelemetryPoint(it.at, it.diskIo[device]?.readBytesPerSecond?.toDouble()) } }
            val write = remember(samples, device) { samples.map { TelemetryPoint(it.at, it.diskIo[device]?.writeBytesPerSecond?.toDouble()) } }
            val max = (read + write).mapNotNull { it.value }.maxOrNull()?.coerceAtLeast(1.0) ?: 1.0
            val recent = host.current.diskIo[device]; Row(horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                Text("Read ${recent?.readBytesPerSecond?.let { bytes(it) + "/s" } ?: "—"}", color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.labelMedium)
                Text("Write ${recent?.writeBytesPerSecond?.let { bytes(it) + "/s" } ?: "—"}", color = MaterialTheme.colorScheme.tertiary, style = MaterialTheme.typography.labelMedium)
            }
            TelemetryChart(listOf(TelemetryLine("Read", MaterialTheme.colorScheme.primary, read), TelemetryLine("Write", MaterialTheme.colorScheme.tertiary, write)), 0.0, max, "Read and write rates for $device", Modifier.fillMaxWidth().height(112.dp), grid = true, windowKey = device)
        }
    }
}
