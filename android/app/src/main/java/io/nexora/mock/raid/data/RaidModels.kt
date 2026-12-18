package io.nexora.mock.raid.data

import kotlinx.coroutines.flow.StateFlow

/** Entirely synthetic inventory. IDs/serials are identities; deviceName is a display label, never an I/O path. */
enum class RaidLevel { RAID1, RAID10, RAID0, Unsupported }
enum class RaidFilesystem { Unformatted, EXT4, XFS, ExFAT }
enum class RaidDriveKind { NVMe, SSD, HDD, USB }
enum class RaidDriveHealth { Healthy, Failed, Unknown }
enum class RaidMemberStatus { Active, Failed, Missing, Rebuilding }
enum class RaidArrayStatus { Healthy, Degraded, Failed, Rebuilding, Resyncing, Checking, Stopped, Unsupported }
enum class RaidNodeKind { Drive, Partition, Filesystem, Mount, Service, Array, System, Root, EFI, Boot, Swap, Unknown }

data class RaidDrive(
    val id: String, val serial: String, val deviceName: String, val model: String, val capacityBytes: Long,
    val kind: RaidDriveKind, val health: RaidDriveHealth = RaidDriveHealth.Healthy,
    val connected: Boolean = true, val prepared: Boolean = false,
    val filesystem: RaidFilesystem = RaidFilesystem.Unformatted, val removable: Boolean = false,
    val secureEraseSupported: Boolean = false, val system: Boolean = false,
    val smartSummary: String = "Simulated SMART healthy", val temperatureC: Int? = 32,
)
data class RaidMember(val driveId: String, val slot: Int, val status: RaidMemberStatus = RaidMemberStatus.Active)
data class RaidArray(
    val id: String, val name: String, val level: RaidLevel, val members: List<RaidMember>,
    val componentBytes: Long, val filesystem: RaidFilesystem = RaidFilesystem.Unformatted,
    val spares: List<String> = emptyList(), val assembled: Boolean = true, val mountPath: String? = null,
    val discoveredLevel: String? = null,
) {
    /** Reserved virtual location survives unmount/restart; never an OS path. */
    val volumePath: String get() = if (id == RaidSeed.DATA) "/mnt/data" else "/mnt/$id"
}
/** An edge means this node depends on those IDs. Unknown/missing references fail closed. */
data class RaidDependency(val id: String, val label: String, val kind: RaidNodeKind, val dependsOn: Set<String> = emptySet(), val active: Boolean = true, val resolved: Boolean = true)
enum class RaidJobKind { Rebuild, Resync, Check, SmartShort, SmartLong, SecureErase }
enum class RaidJobStatus { Running, Completed, Failed }
data class RaidJob(
    val id: String, val targetId: String, val kind: RaidJobKind, val totalBytes: Long,
    val completedBytes: Long = 0, val rateBytesPerSecond: Long = 100_000_000,
    val status: RaidJobStatus = RaidJobStatus.Running, val message: String = "Simulation queued",
) {
    val progressPercent: Int get() = if (totalBytes <= 0) 100 else ((completedBytes.toDouble() / totalBytes) * 100).toInt().coerceIn(0, 100)
    val etaSeconds: Long? get() = if (status != RaidJobStatus.Running || rateBytesPerSecond <= 0) null else (totalBytes - completedBytes) / rateBytesPerSecond + if ((totalBytes - completedBytes) % rateBytesPerSecond == 0L) 0 else 1
}
data class RaidLog(val at: Long, val targetId: String, val message: String)
data class RaidState(
    val drives: List<RaidDrive>, val arrays: List<RaidArray>, val dependencies: List<RaidDependency> = emptyList(),
    val jobs: List<RaidJob> = emptyList(), val logs: List<RaidLog> = emptyList(),
    val now: Long = 1_797_000_000_000, val revision: Long = 0, val nextId: Long = 1,
    val persistenceWarning: String? = null,
) {
    fun drive(id: String): RaidDrive? = drives.find { it.id == id }
    fun array(id: String): RaidArray? = arrays.find { it.id == id }
    fun activeJob(id: String): RaidJob? = jobs.find { it.targetId == id && it.status == RaidJobStatus.Running }
    fun viable(array: RaidArray): Boolean = RaidRules.viable(this, array)
    fun status(array: RaidArray): RaidArrayStatus = RaidRules.status(this, array)
    /** Mount remains visible but unavailable when its array loses all viable copies. */
    fun mountedAvailable(array: RaidArray): Boolean = array.mountPath != null && array.assembled && viable(array) && array.filesystem != RaidFilesystem.Unformatted
}

enum class RaidArrayAction { Assemble, Stop, Rebuild, Resync, Check, Delete, Mount, Unmount }
enum class RaidDriveAction { Prepare, ResetMetadata, Format, SecureErase, Disconnect, SmartShort, SmartLong }
sealed interface RaidOperation {
    data class Create(val name: String, val level: RaidLevel, val driveIds: List<String>, val filesystem: RaidFilesystem = RaidFilesystem.Unformatted, val advanced: Boolean = false, val mount: Boolean = false) : RaidOperation
    data class ArrayAction(val arrayId: String, val action: RaidArrayAction) : RaidOperation
    data class Replace(val arrayId: String, val failedDriveId: String, val replacementDriveId: String) : RaidOperation
    data class AddSpare(val arrayId: String, val driveId: String) : RaidOperation
    data class RemoveFailed(val arrayId: String, val driveId: String) : RaidOperation
    data class DriveAction(val driveId: String, val action: RaidDriveAction, val filesystem: RaidFilesystem = RaidFilesystem.Unformatted) : RaidOperation
    /** The repository must be explicitly constructed in development mode. Never a production capability. */
    data class InjectFailure(val driveId: String) : RaidOperation
}
data class RaidCapacity(val usableBytes: Long, val rawBytes: Long, val wastedBytes: Long, val warning: String?)
data class RaidPreview(val allowed: Boolean, val blockers: List<String>, val confirmation: String, val identityToken: String, val capacity: RaidCapacity? = null)
data class RaidRequest(val operation: RaidOperation, val confirmation: String, val identityToken: String)
data class RaidResult(val success: Boolean, val message: String)
fun interface RaidClock { fun nowMillis(): Long }
object FixedRaidClock : RaidClock { override fun nowMillis() = 1_797_000_000_000L }
interface RaidStore { fun load(profileId: String): String?; fun save(profileId: String, value: String) }
interface RaidRepository {
    val state: StateFlow<RaidState>
    fun preview(operation: RaidOperation): RaidPreview
    fun dispatch(request: RaidRequest): RaidResult
    fun advance(seconds: Long = 5): RaidResult
}
/** Useful for tests; app integration should use PreferencesRaidStore. */
class MemoryRaidStore : RaidStore {
    private val values = linkedMapOf<String, String>()
    @Synchronized override fun load(profileId: String) = values[profileId]
    @Synchronized override fun save(profileId: String, value: String) {
        require(profileId.length in 1..256)
        require(profileId in values || values.size < 16) { "Demo profile limit reached" }
        require(value.length <= RaidCodec.MAX_SERIALIZED)
        values[profileId] = value
    }
}
