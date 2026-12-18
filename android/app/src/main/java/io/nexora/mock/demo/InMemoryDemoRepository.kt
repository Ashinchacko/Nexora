package io.nexora.mock.demo

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** No Android, filesystem, network, shell, privilege, or device dependencies. */
class InMemoryDemoRepository(clock: DemoClock = FixedDemoClock, private val seed: Long = 5600L) : DemoRepository {
    private val origin = clock.now()
    private val mutable = MutableStateFlow(demoSeed(origin, seed))
    override val state: StateFlow<DemoState> = mutable.asStateFlow()

    /** Optional lifecycle-owned ticker. Caller cancels its scope/job; no hidden global coroutine. */
    fun startTicker(scope: CoroutineScope, intervalMillis: Long = 5000): Job {
        require(intervalMillis >= 1000)
        return scope.launch { while (isActive) { delay(intervalMillis); advance((intervalMillis / 1000).coerceAtLeast(1)) } }
    }

    @Synchronized override fun advance(seconds: Long) {
        require(seconds in 1..86400) { "Advance between one second and one day per call" }
        val old = mutable.value
        val now = old.now.plusSeconds(seconds)
        val newSamples = buildList {
            var at = old.now.plusSeconds(minOf(5, seconds))
            while (at < now) { add(metric(at, seed, origin)); at = at.plusSeconds(5) }
            add(metric(now, seed, origin))
        }.map { if (old.powerState == "Off") it.copy(cpuPercent = null, memoryUsedBytes = null, temperatureC = null, swapUsedBytes = null, perCorePercent = List(12) { null }, network = it.network.mapValues { Rate(null, null) }, diskIo = it.diskIo.mapValues { Rate(null, null) }, memoryCacheBytes = null, memoryBuffersBytes = null, memoryFreeBytes = null, cpuFrequencyMhz = null, loadAverage = null) else it }
        val cutoff = now.minusSeconds(86400)
        mutable.value = old.copy(now = now, history = (old.history + newSamples).filter { it.at >= cutoff }.takeLast(MAX_HISTORY),
            interfaces = old.interfaces.map { nic ->
                val rate = newSamples.last().network[nic.id]
                nic.copy(receivedBytes = nic.receivedBytes + (rate?.readBytesPerSecond ?: 0) * seconds, sentBytes = nic.sentBytes + (rate?.writeBytesPerSecond ?: 0) * seconds)
            }, generation = old.generation + 1)
    }

    private fun result(success: Boolean, message: String) = OperationResult(success, message)
    private fun journal(state: DemoState, unit: String?, message: String, priority: String = "Info"): DemoState = state.copy(
        journal = (state.journal + JournalEntry((state.journal.lastOrNull()?.id ?: 0) + 1, state.now, unit, priority, message)).takeLast(MAX_JOURNAL), generation = state.generation + 1)

    private fun replaceService(state: DemoState, service: DemoService): DemoState {
        val withoutProcess = state.processes.filterNot { it.serviceId == service.id }
        return state.copy(services = state.services.map { if (it.id == service.id) service else it }, processes = if (service.status == ServiceStatus.Running && service.pid != null) withoutProcess + DemoProcess(service.pid, service.id.removeSuffix(".service"), service.user, service.cpuPercent, service.memoryBytes, service.id) else withoutProcess)
    }

    @Synchronized override fun serviceAction(id: String, action: ServiceAction): OperationResult {
        val old = mutable.value
        val service = old.services.find { it.id == id } ?: return result(false, "Unknown demo service")
        if (old.powerState == "Off") return result(false, "Demo host is off")
        if (service.masked && action in listOf(ServiceAction.Start, ServiceAction.Restart, ServiceAction.Reload, ServiceAction.Enable)) return result(false, "Unmask this service first")
        if (action == ServiceAction.Reload && (!service.canReload || service.status != ServiceStatus.Running)) return result(false, "Reload is not available")
        if (action == ServiceAction.ResetFailed && service.status != ServiceStatus.Failed) return result(false, "Service is not failed")
        if (action == ServiceAction.Start && service.status == ServiceStatus.Running) return result(false, "Service already running")
        if (action == ServiceAction.Stop && service.status == ServiceStatus.Stopped) return result(false, "Service already stopped")
        val changed = when (action) {
            ServiceAction.Start, ServiceAction.Restart -> service.copy(status = ServiceStatus.Running, pid = 400 + old.services.indexOf(service), memoryBytes = 24 * 1048576L, cpuPercent = 0.0, since = old.now, lastExitCode = 0, restartCount = service.restartCount + if (action == ServiceAction.Restart) 1 else 0)
            ServiceAction.Stop -> service.copy(status = ServiceStatus.Stopped, pid = null, memoryBytes = 0, cpuPercent = 0.0, since = old.now)
            ServiceAction.Reload -> service
            ServiceAction.Enable -> service.copy(enabled = true)
            ServiceAction.Disable -> service.copy(enabled = false)
            ServiceAction.ResetFailed -> service.copy(status = ServiceStatus.Stopped, lastExitCode = 0, since = old.now, pid = null, memoryBytes = 0, cpuPercent = 0.0)
            ServiceAction.Mask -> service.copy(masked = true)
            ServiceAction.Unmask -> service.copy(masked = false)
        }
        mutable.value = journal(replaceService(old, changed), id, "Simulated ${action.name.lowercase()} completed")
        return result(true, "${action.name} simulated")
    }

    @Synchronized override fun saveUnit(id: String, text: String): OperationResult {
        val old = mutable.value
        val service = old.services.find { it.id == id } ?: return result(false, "Unknown demo service")
        if (text.length > 65536 || text.indexOf('\u0000') >= 0) return result(false, "Unit must be text of at most 64 KiB")
        val sections = text.lineSequence().map { it.trim() }.filter { it.startsWith("[") }.toList()
        if ("[Unit]" !in sections || "[Service]" !in sections || !text.lineSequence().any { it.trim().startsWith("ExecStart=") && it.substringAfter('=').isNotBlank() }) return result(false, "Require [Unit], [Service], and non-empty ExecStart=")
        var section = ""
        for (line in text.lineSequence().map { it.trim() }) {
            if (line.isBlank() || line.startsWith('#') || line.startsWith(';')) continue
            if (line.startsWith('[') && line.endsWith(']')) { section = line; continue }
            if (section.isEmpty() || !line.contains('=') || line.substringBefore('=').isBlank()) return result(false, "Invalid unit directive")
        }
        mutable.value = journal(replaceService(old, service.copy(unit = text)), id, "Demo unit saved and simulated daemon reload completed; nothing executed")
        return result(true, "Saved in memory only")
    }

    @Synchronized override fun stopProcess(pid: Int): OperationResult {
        val old = mutable.value
        val process = old.processes.find { it.pid == pid && it.running } ?: return result(false, "Process is not running")
        if (old.powerState == "Off") return result(false, "Demo host is off")
        if (process.serviceId != null) return serviceAction(process.serviceId, ServiceAction.Stop)
        mutable.value = journal(old.copy(processes = old.processes.map { if (it.pid == pid) it.copy(running = false, cpuPercent = 0.0, memoryBytes = 0) else it }), null, "Demo process $pid stopped")
        return result(true, "Process stop simulated")
    }

    @Synchronized override fun containerAction(id: String, action: ContainerAction): OperationResult {
        val old = mutable.value
        val container = old.containers.find { it.id == id } ?: return result(false, "Unknown demo container")
        if (old.powerState == "Off") return result(false, "Demo host is off")
        val applicable = when (action) {
            ContainerAction.Start -> container.status == "Stopped"
            ContainerAction.Stop -> container.status != "Stopped"
            ContainerAction.Restart -> container.status != "Stopped"
            ContainerAction.Pause -> container.status == "Running"
            ContainerAction.Resume -> container.status == "Paused"
        }
        if (!applicable) return result(false, "Action not applicable to ${container.status.lowercase()} container")
        val status = when (action) { ContainerAction.Stop -> "Stopped"; ContainerAction.Pause -> "Paused"; else -> "Running" }
        val changed = container.copy(status = status, cpuPercent = 0.0, memoryBytes = if (status == "Stopped") 0 else 64 * 1048576L, restartCount = container.restartCount + if (action == ContainerAction.Restart) 1 else 0)
        mutable.value = journal(old.copy(containers = old.containers.map { if (it.id == id) changed else it }), "docker.service", "Demo container ${container.name}: ${action.name}")
        return result(true, "Container ${action.name.lowercase()} simulated")
    }

    @Synchronized override fun power(action: PowerAction, confirmed: Boolean): OperationResult {
        if (!confirmed) return result(false, "Explicit confirmation required; demo only")
        val old = mutable.value
        if (action == PowerAction.Wake && old.powerState != "Off") return result(false, "Demo host is already running")
        if (action != PowerAction.Wake && old.powerState == "Off") return result(false, "Demo host is off")
        var changed = old.copy(powerState = if (action == PowerAction.Shutdown) "Off" else "Running", host = if (action == PowerAction.Shutdown) old.host else old.host.copy(bootedAt = old.now))
        old.services.forEach { service ->
            val running = action != PowerAction.Shutdown && service.enabled && !service.masked
            changed = replaceService(changed, service.copy(status = if (running) ServiceStatus.Running else ServiceStatus.Stopped, pid = if (running) 400 + old.services.indexOf(service) else null, memoryBytes = if (running) 24 * 1048576L else 0, cpuPercent = 0.0, since = old.now))
        }
        changed = changed.copy(processes = changed.processes.filter { it.serviceId != null }, containers = changed.containers.map { it.copy(status = "Stopped", memoryBytes = 0, cpuPercent = 0.0) })
        mutable.value = journal(changed, null, "Simulated ${action.name.lowercase()}; no device operation performed")
        return result(true, "${action.name} simulated only")
    }

    @Synchronized override fun storageAction(driveId: String, action: StorageAction, confirmed: Boolean): OperationResult {
        val old = mutable.value
        val drive = old.drives.find { it.id == driveId } ?: return result(false, "Unknown demo drive")
        if (old.powerState == "Off") return result(false, "Demo host is off")
        if (action != StorageAction.CheckHealth && !confirmed) return result(false, "Explicit confirmation required")
        if (action == StorageAction.Standby && old.mounts.any { mount -> old.filesystem(mount)?.let { old.drive(it)?.id } == driveId }) return result(false, "Drive has mounted filesystems; standby blocked")
        val changed = when (action) { StorageAction.CheckHealth -> drive; StorageAction.Standby -> drive.copy(standby = true); StorageAction.Wake -> drive.copy(standby = false) }
        mutable.value = journal(old.copy(drives = old.drives.map { if (it.id == driveId) changed else it }), null, "Demo storage ${action.name}: $driveId (${drive.health})")
        return result(true, "Storage ${action.name.lowercase()} simulated; no media modified")
    }

    @Synchronized override fun applyUpdates(): OperationResult {
        val old = mutable.value
        if (old.powerState == "Off") return result(false, "Demo host is off")
        if (old.updates.available == null) return result(false, "Update availability unknown")
        if (old.updates.available == 0) return result(false, "No demo updates available")
        mutable.value = journal(old.copy(updates = Updates(0, 0, emptyList(), old.now)), null, "Demo updates applied in memory only")
        return result(true, "Updates simulated")
    }

    @Synchronized override fun runBackup(): OperationResult {
        val old = mutable.value
        if (old.powerState == "Off") return result(false, "Demo host is off")
        val serviceResult = serviceAction("backup.service", ServiceAction.Start)
        if (!serviceResult.success) return serviceResult
        val started = mutable.value
        val backupService = started.services.first { it.id == "backup.service" }
        mutable.value = journal(replaceService(started.copy(backup = old.backup.copy(status = "Healthy", lastAttempt = old.now, lastSuccess = old.now, message = "Simulated backup completed; no files copied")), backupService.copy(status = ServiceStatus.Stopped, pid = null, cpuPercent = 0.0, memoryBytes = 0)), "backup.service", "Simulated backup completed successfully")
        return result(true, "Backup simulated")
    }

    companion object { const val MAX_HISTORY = 17281; const val MAX_JOURNAL = 500 }
}
