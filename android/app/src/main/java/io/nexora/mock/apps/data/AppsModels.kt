package io.nexora.mock.apps.data

import io.nexora.mock.files.data.FileVolume
import kotlinx.coroutines.flow.StateFlow

enum class AppMode { Podman, Native }
enum class AppStatus { Installing, Running, Stopped, Paused, Failed }
enum class ResourceKind { Container, Pod, Image, Volume, Network }
enum class ResourceAction { Start, Stop, Restart, Pause, Resume, Remove }
enum class InstallStage { Validating, PreparingStorage, PullingImages, PreparingNativeService, CreatingResources, Starting, HealthCheck, Completed, Failed, Cancelled }

enum class AppCategory(val label: String) {
    PhotosMedia("Photos & Media"),
    FileSyncCloud("File Sync & Cloud"),
    Productivity("Productivity"),
    SmartHome("Smart Home"),
    Security("Security"),
    Monitoring("Monitoring"),
    DeveloperTools("Developer Tools"),
    Utilities("Utilities");

    companion object {
        fun fromLabel(v: String): AppCategory? = entries.firstOrNull { it.label == v }
    }
}

enum class AppKind { ServerApp, AndroidApp, WebShortcut, Podman }

/** Marketplace lifecycle used by the store's install, open and update controls. */
enum class StoreState { Available, Preparing, Downloading, Installing, FinishingSetup, Installed, UpdateAvailable, Updating, Failed }

enum class StoreStage {
    Preparing, Downloading, Installing, FinishingSetup, Installed;

    companion object {
        val activeOrder = listOf(Preparing, Downloading, Installing, FinishingSetup)
    }
}

enum class ManageAction { Open, Info, Update, Restart, Remove }

data class AppShortcut(val id: String, val name: String, val url: String, val pinned: Boolean = false, val iconKey: String? = null)
data class ManagedApp(
    val id: String,
    val catalogId: String,
    val name: String,
    val mode: AppMode,
    val version: String,
    val port: Int,
    val volumeId: String,
    val storagePath: String,
    val status: AppStatus = AppStatus.Installing,
    val pinned: Boolean = false,
    val cpuPercent: Double = 0.0,
    val memoryBytes: Long = 0,
    val environment: Map<String, String> = emptyMap(),
    val availableVersion: String? = null,
    val kind: AppKind = AppKind.ServerApp,
    val iconKey: String? = null,
    val progress: Int = 0,
    val localMetadata: LocalAppMetadata? = null
)
data class AppResource(val id: String, val appId: String, val name: String, val kind: ResourceKind, val status: AppStatus = AppStatus.Stopped, val dependencies: List<String> = emptyList(), val image: String? = null, val sizeBytes: Long = 0)
data class AppJob(val id: String, val appId: String, val stage: InstallStage = InstallStage.Validating, val elapsedSeconds: Long = 0, val error: String? = null) {
    val progressPercent get() = when(stage) { InstallStage.Completed -> 100; InstallStage.Failed, InstallStage.Cancelled -> ((elapsedSeconds.coerceAtMost(29) * 100) / 30).toInt(); else -> ((elapsedSeconds * 100) / 30).toInt().coerceIn(0, 99) }
    val active get() = stage !in setOf(InstallStage.Completed, InstallStage.Failed, InstallStage.Cancelled)
}
data class AppLog(val at: Long, val appId: String, val message: String)
data class AppsState(val shortcuts: List<AppShortcut> = emptyList(), val apps: List<ManagedApp> = emptyList(), val resources: List<AppResource> = emptyList(), val jobs: List<AppJob> = emptyList(), val logs: List<AppLog> = emptyList(), val order: List<String> = emptyList(), val now: Long = 1797000000000, val nextId: Long = 1, val revision: Long = 0, val persistenceWarning: String? = null) {
    fun app(id: String) = apps.find { it.id == id }
    fun resources(id: String) = resources.filter { it.appId == id }
}
data class InstallRequest(val catalogId: String, val mode: AppMode, val volumeId: String, val storagePath: String, val port: Int, val version: String, val name: String = "")
data class AppsResult(val success: Boolean, val message: String, val id: String? = null)
interface AppsStore { fun load(profileId: String): String?; fun save(profileId: String, value: String) }
class MemoryAppsStore : AppsStore {
    private val values = mutableMapOf<String, String>()
    @Synchronized override fun load(profileId: String) = values[profileId]
    @Synchronized override fun save(profileId: String, value: String) { require(value.length <= AppsCodec.MAX_SIZE); values[profileId] = value }
}
interface AppsRepository {
    val state: StateFlow<AppsState>
    fun install(request: InstallRequest): AppsResult
    fun validate(request: InstallRequest): List<String>
    fun advance(seconds: Long = 1): AppsResult
    fun appAction(id: String, action: ResourceAction, confirmation: String = ""): AppsResult
    fun resourceAction(id: String, action: ResourceAction, confirmation: String = ""): AppsResult
    fun saveShortcut(name: String, url: String, id: String? = null): AppsResult
    fun removeShortcut(id: String, confirmation: String): AppsResult
    fun togglePin(id: String): AppsResult
    fun reorder(ids: List<String>): AppsResult
    fun cancelJob(id: String): AppsResult
    fun retryJob(id: String): AppsResult
}
/** No network checks: only explicit UI launch of a stored http(s) URL is permitted. */
fun validWebUrl(value: String): Boolean = runCatching {
    val u = java.net.URI(value)
    value.length <= 2048 && value.none { it.code < 32 || it.isWhitespace() || it == '\\' } &&
        u.scheme in listOf("http", "https") && !u.host.isNullOrBlank() && u.userInfo == null &&
        (u.port == -1 || u.port in 1..65535) && !u.rawAuthority.endsWith(":")
}.getOrDefault(false)
/** Owner-provided mount projection; app data never adopts arbitrary absolute paths. */
fun eligibleStorage(volumes: List<FileVolume>) = volumes.filter { it.available }
