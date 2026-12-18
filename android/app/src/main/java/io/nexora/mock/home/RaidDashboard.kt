package io.nexora.mock.home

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
