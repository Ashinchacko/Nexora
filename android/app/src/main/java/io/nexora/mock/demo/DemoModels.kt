package io.nexora.mock.demo

import java.time.Instant
import kotlinx.coroutines.flow.StateFlow

const val GIB: Long = 1_073_741_824L
fun interface DemoClock { fun now(): Instant }
object FixedDemoClock : DemoClock { override fun now(): Instant = Instant.parse("2026-12-08T14:50:00Z") }

data class Host(val name: String = "arch-home", val os: String = "Arch Linux", val kernel: String = "6.12.61-1-lts", val cpu: String = "AMD Ryzen 5 5600G", val cores: Int = 6, val threads: Int = 12, val ramBytes: Long = 16 * GIB, val swapBytes: Long = 8 * GIB, val bootedAt: Instant)
data class Rate(val readBytesPerSecond: Long?, val writeBytesPerSecond: Long?)
/** Null means missing telemetry, never zero. All samples include twelve logical cores. */
/** Linux-style exponentially smoothed runnable/uninterruptible task counts, not CPU percent. */
data class LoadAverage(val oneMinute: Double, val fiveMinutes: Double, val fifteenMinutes: Double)
data class MetricSample(val at: Instant, val cpuPercent: Double?, val memoryUsedBytes: Long?, val temperatureC: Double?, val swapUsedBytes: Long?, val perCorePercent: List<Double?>, val network: Map<String, Rate>, val diskIo: Map<String, Rate>, val memoryCacheBytes: Long? = null, val memoryBuffersBytes: Long? = null, val memoryFreeBytes: Long? = null, val cpuFrequencyMhz: Double? = null, val loadAverage: LoadAverage? = null)
data class NetworkInterface(val id: String, val name: String, val kind: String, val address: String?, val speedMbps: Int?, val up: Boolean, val receivedBytes: Long = 0, val sentBytes: Long = 0)
data class Drive(val id: String, val model: String, val kind: String, val capacityBytes: Long, val temperatureC: Double?, val health: String, val serial: String = "DEMO", val standby: Boolean = false)
data class Partition(val id: String, val driveId: String, val sizeBytes: Long, val label: String)
data class Filesystem(val id: String, val partitionId: String?, val type: String, val totalBytes: Long, val usedBytes: Long?, val availableBytes: Long?)
data class Mount(val path: String, val filesystemId: String, val device: String, val options: String = "rw,relatime")
enum class ServiceStatus { Running, Stopped, Failed }
enum class ServiceAction { Start, Stop, Restart, Reload, Enable, Disable, ResetFailed, Mask, Unmask }
data class DemoService(val id: String, val description: String, val status: ServiceStatus, val enabled: Boolean, val masked: Boolean = false, val canReload: Boolean = false, val pid: Int? = null, val memoryBytes: Long? = null, val cpuPercent: Double? = null, val since: Instant, val restartCount: Int = 0, val user: String = "root", val fragmentPath: String = "/usr/lib/systemd/system/$id", val dependencies: List<String> = listOf("network.target"), val unit: String, val lastExitCode: Int? = 0)
data class JournalEntry(val id: Long, val at: Instant, val unitId: String?, val priority: String, val message: String)
data class DemoProcess(val pid: Int, val name: String, val user: String, val cpuPercent: Double?, val memoryBytes: Long?, val serviceId: String? = null, val running: Boolean = true)
enum class ContainerAction { Start, Stop, Restart, Pause, Resume }
data class DemoContainer(val id: String, val name: String, val image: String, val status: String, val ports: String, val memoryBytes: Long?, val cpuPercent: Double?, val restartCount: Int = 0)
data class DemoFile(val path: String, val directory: Boolean, val sizeBytes: Long?, val modifiedAt: Instant, val mode: String, val owner: String, val preview: String? = null)
data class Hardware(val category: String, val name: String, val detail: String)
data class Updates(val available: Int?, val security: Int?, val packages: List<String>, val checkedAt: Instant)
data class BackupHealth(val status: String, val lastAttempt: Instant, val lastSuccess: Instant?, val sizeBytes: Long?, val destination: String, val message: String)
enum class PowerAction { Reboot, Shutdown, Wake }
enum class StorageAction { CheckHealth, Standby, Wake }
data class OperationResult(val success: Boolean, val message: String)
data class DemoState(val now: Instant, val host: Host, val history: List<MetricSample>, val interfaces: List<NetworkInterface>, val drives: List<Drive>, val partitions: List<Partition>, val filesystems: List<Filesystem>, val mounts: List<Mount>, val services: List<DemoService>, val journal: List<JournalEntry>, val processes: List<DemoProcess>, val containers: List<DemoContainer>, val files: List<DemoFile>, val hardware: List<Hardware>, val updates: Updates, val backup: BackupHealth, val powerState: String = "Running", val generation: Long = 0) {
    val current: MetricSample get() = history.last()
    fun logs(unitId: String): List<JournalEntry> = journal.filter { it.unitId == unitId }
    fun filesystem(mount: Mount): Filesystem? = filesystems.find { it.id == mount.filesystemId }
    fun drive(filesystem: Filesystem): Drive? = partitions.find { it.id == filesystem.partitionId }?.let { partition -> drives.find { it.id == partition.driveId } }
}
/** One instance shared by all screens; operations only modify this in-memory state. */
interface DemoRepository {
    val state: StateFlow<DemoState>
    fun advance(seconds: Long = 5)
    fun serviceAction(id: String, action: ServiceAction): OperationResult
    fun saveUnit(id: String, text: String): OperationResult
    fun stopProcess(pid: Int): OperationResult
    fun containerAction(id: String, action: ContainerAction): OperationResult
    fun power(action: PowerAction, confirmed: Boolean = false): OperationResult
    fun storageAction(driveId: String, action: StorageAction, confirmed: Boolean = false): OperationResult
    fun applyUpdates(): OperationResult
    fun runBackup(): OperationResult
}
