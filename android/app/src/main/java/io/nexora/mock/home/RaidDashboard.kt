package io.nexora.mock.home

import io.nexora.mock.StorageDevice
import io.nexora.mock.demo.DemoState
import io.nexora.mock.raid.data.*
import io.nexora.mock.raid.ui.*

internal fun dashboardSpaces(host: DemoState, s: RaidState): List<Space> = s.arrays.map { a ->
    val status = s.status(a).name
    raidArraySpace(a)?.copy(detail = "${a.level.label()} · $status") ?: Space(a.id, a.name, "${a.discoveredLevel ?: "Unknown level"} · capacity unknown", 0, null, null, 0, false, false)
} + s.drives.filter { it.connected && s.owner(it.id) == null }.map { d -> raidDriveSpace(host, s, d).copy(detail = "${d.deviceName} · ${d.health}") }

internal fun dashboardSelection(host: DemoState, s: RaidState, spaces: List<Space>, saved: String): Space? {
    spaces.find { it.id == saved }?.let { return it }
    val partition = host.filesystems.find { it.id == saved }?.partitionId
    val deviceName = host.partitions.find { it.id == partition }?.driveId ?: saved
    val d = s.drive(saved) ?: s.drives.find { it.deviceName == deviceName }
    val mapped = d?.let { s.owner(it.id)?.id ?: it.id }
    return spaces.find { it.id == mapped } ?: spaces.firstOrNull()
}

/** Never infer filesystem usage from raw disk size, partition tables or another member. */
internal fun liveSpaces(devices: List<StorageDevice>): List<Space> = devices.map { device ->
    val status = device.statusLabel
    val detail = listOfNotNull(device.filesystems.singleOrNull()?.mounts?.firstOrNull()?.takeIf { device.isBtrfsPool } ?: device.identifier, device.raid?.level?.ifBlank { null } ?: device.kind.ifBlank { null },
        "System".takeIf { device.system }, status).joinToString(" · ")
    val total = device.fsTotal
    val used = device.fsUsed?.takeIf { total != null && it in 0L..total }
    val available = device.fsAvailable?.takeIf { total != null && used != null && it in 0L..(total - used) }
    Space(device.id, device.displayName, detail, total ?: 0L, used, available, 0L,
        used != null, available != null, device)
}

internal fun liveSelection(spaces: List<Space>, saved: String): Space? =
    spaces.find { it.id == saved } ?: spaces.find { it.device?.system == true } ?: spaces.firstOrNull()
