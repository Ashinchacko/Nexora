package io.nexora.mock.widgets

import io.nexora.mock.apps.data.AppsState
import io.nexora.mock.demo.DemoState
import io.nexora.mock.demo.ServiceStatus
import io.nexora.mock.home.dashboardSpaces
import io.nexora.mock.monitoring.percentOf
import io.nexora.mock.monitoring.window
import io.nexora.mock.projectApps
import io.nexora.mock.raid.data.RaidArrayStatus
import io.nexora.mock.raid.data.RaidDriveHealth
import io.nexora.mock.raid.data.RaidJobKind
import io.nexora.mock.raid.data.RaidState
import io.nexora.mock.raid.ui.owner
import java.time.Duration

internal enum class WidgetKind { ServerStatus, ResourceUsage, StorageRaid, SystemHealth, NetworkUsage }
internal enum class WidgetTheme { Dark, Light, System }
internal enum class WidgetMetric { Cpu, Ram, Network }
internal enum class WidgetServerStatus { Online, Offline, Reconnecting, Shutdown, Unknown, Stale }
internal enum class WidgetHealth { Healthy, Warning, Critical, Unknown }

internal val widgetRefreshIntervals = listOf(15, 30, 60, 120)

internal data class WidgetConfig(
    val storageIds: Set<String> = emptySet(),
    val interfaceId: String? = null,
    val theme: WidgetTheme = WidgetTheme.Dark,
    val metrics: Set<WidgetMetric> = WidgetMetric.entries.toSet(),
    val refreshMinutes: Int = 30
)

internal data class WidgetSnapshot(
    val hostname: String,
    val status: WidgetServerStatus,
    val uptimeSeconds: Long?,
    val updatedAtMillis: Long,
    val cpuPercent: Double?,
    val ramPercent: Double?,
    val interfaces: List<WidgetInterface>,
    val storage: List<WidgetStorage>,
    val runningServices: Int,
    val failedServices: Int,
    val runningContainers: Int,
    val failedContainers: Int,
    val storageHealth: WidgetHealth,
    val samples: List<WidgetSample>,
    val defaultInterfaceId: String?
) {
    fun hasVisibleChange(previous: WidgetSnapshot): Boolean =
        hostname != previous.hostname || status != previous.status ||
            runningServices != previous.runningServices || failedServices != previous.failedServices ||
            runningContainers != previous.runningContainers || failedContainers != previous.failedContainers ||
            storageHealth != previous.storageHealth || defaultInterfaceId != previous.defaultInterfaceId ||
            interfaces.map { it.id to it.name } != previous.interfaces.map { it.id to it.name } ||
            storage.map { it.copy(rebuildPercent = null) } != previous.storage.map { it.copy(rebuildPercent = null) }
}

internal data class WidgetInterface(
    val id: String, val name: String, val downBytesPerSecond: Long?, val upBytesPerSecond: Long?
)

internal data class WidgetStorage(
    val id: String, val name: String, val usedBytes: Long?, val totalBytes: Long?,
    val health: WidgetHealth, val statusLabel: String, val rebuildPercent: Int?
)

internal data class WidgetSample(
    val atMillis: Long, val cpuPercent: Double?, val ramPercent: Double?, val network: Map<String, WidgetRate>
)

internal data class WidgetRate(val downBytesPerSecond: Long?, val upBytesPerSecond: Long?)

internal fun projectWidgetSnapshot(
    demo: DemoState, raid: RaidState, apps: AppsState, selectedInterface: String?, capturedAt: Long
): WidgetSnapshot {
    val projected = projectApps(demo, apps)
    val status = when (demo.powerState) {
        "Running" -> WidgetServerStatus.Online
        "Off", "Shutdown" -> WidgetServerStatus.Shutdown
        "Offline", "Unreachable" -> WidgetServerStatus.Offline
        "Restarting", "Reconnecting" -> WidgetServerStatus.Reconnecting
        else -> WidgetServerStatus.Unknown
    }
    val online = status == WidgetServerStatus.Online
    val spaces = dashboardSpaces(demo, raid)
    val storage = spaces.map { space ->
        val array = raid.array(space.id)
        if (array != null) {
            val state = raid.status(array)
            val health = when (state) {
                RaidArrayStatus.Healthy -> WidgetHealth.Healthy
                RaidArrayStatus.Failed -> WidgetHealth.Critical
                RaidArrayStatus.Unsupported -> WidgetHealth.Unknown
                else -> WidgetHealth.Warning
            }
            val rebuild = raid.activeJob(array.id)?.takeIf { it.kind == RaidJobKind.Rebuild }?.progressPercent
            WidgetStorage(array.id, space.name, space.used.takeIf { raid.mountedAvailable(array) },
                space.total.takeIf { it > 0 }, health, state.name, rebuild)
        } else {
            val drive = checkNotNull(raid.drive(space.id))
            val health = when (drive.health) {
                RaidDriveHealth.Healthy -> WidgetHealth.Healthy
                RaidDriveHealth.Failed -> WidgetHealth.Critical
                RaidDriveHealth.Unknown -> WidgetHealth.Unknown
            }
            WidgetStorage(drive.id, if (drive.system) "System SSD" else space.name,
                space.used.takeIf { space.usedComplete && health != WidgetHealth.Critical },
                space.total.takeIf { it > 0 }, health, drive.health.name, null)
        }
    } + raid.drives.filter { !it.connected && raid.owner(it.id) == null }.map { drive ->
        WidgetStorage(drive.id, drive.model, null, drive.capacityBytes.takeIf { it > 0 },
            WidgetHealth.Critical, "Disconnected", null)
    }
    val overallStorage = when {
        raid.persistenceWarning != null -> WidgetHealth.Unknown
        raid.drives.any { it.health == RaidDriveHealth.Failed } || storage.any { it.health == WidgetHealth.Critical } -> WidgetHealth.Critical
        storage.any { it.health == WidgetHealth.Warning } -> WidgetHealth.Warning
        storage.isEmpty() || storage.any { it.health == WidgetHealth.Unknown } -> WidgetHealth.Unknown
        else -> WidgetHealth.Healthy
    }
    val samples = demo.history.window(demo.current.at, 900)
    // Keep the newest sample, decimating the original timestamped series for binder and disk size.
    val stride = ((samples.size - 1) / 47).coerceAtLeast(1)
    val graph = samples.asReversed().filterIndexed { index, _ -> index % stride == 0 }.take(48).asReversed()
    return WidgetSnapshot(
        demo.host.name, status, Duration.between(demo.host.bootedAt, demo.now).seconds.coerceAtLeast(0).takeIf { online },
        capturedAt, demo.current.cpuPercent.takeIf { online },
        percentOf(demo.current.memoryUsedBytes, demo.host.ramBytes).takeIf { online },
        demo.interfaces.map { nic ->
            val rate = demo.current.network[nic.id].takeIf { online && nic.up }
            WidgetInterface(nic.id, nic.name, rate?.readBytesPerSecond, rate?.writeBytesPerSecond)
        },
        storage, projected.services.count { it.status == ServiceStatus.Running },
        projected.services.count { it.status == ServiceStatus.Failed },
        projected.containers.count { it.status.equals("Running", ignoreCase = true) },
        projected.containers.count { it.status.equals("Failed", ignoreCase = true) },
        overallStorage,
        graph.map { sample ->
            WidgetSample(sample.at.toEpochMilli(), sample.cpuPercent, percentOf(sample.memoryUsedBytes, demo.host.ramBytes),
                sample.network.mapValues { (_, rate) -> WidgetRate(rate.readBytesPerSecond, rate.writeBytesPerSecond) })
        },
        selectedInterface?.takeIf { id -> demo.interfaces.any { it.id == id } } ?: demo.interfaces.firstOrNull()?.id
    )
}
