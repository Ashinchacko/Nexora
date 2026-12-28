package io.nexora.mock.apps.live

import java.net.URI
import java.time.ZoneId
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject

internal enum class DiscoverState(val label: String) {
    Idle("Available"),
    Queued("Queued"),
    Running("In progress"),
    Cancelling("Cancelling installation"),
    Cancelled("Installation cancelled"),
    CleanupFailed("Cleanup needs attention"),
    Failed("Failed"),
    AccessRequired("Running locally"),
    Ready("Running"),
    Stopped("Stopped"),
    Deleted("Removed"),
    Purged("Deleted"),
    Unmanaged("Configuration required"),
    Unknown("Status unavailable");

    val installing: Boolean get() = this == Queued || this == Running || this == Cancelling
    val installable: Boolean get() = this == Idle || this == Purged || this == Cancelled

    companion object {
        fun decode(value: String): DiscoverState = when (value) {
            "idle" -> Idle
            "queued" -> Queued
            "running" -> Running
            "cancelling" -> Cancelling
            "cancelled" -> Cancelled
            "cleanup_failed" -> CleanupFailed
            "failed" -> Failed
            "access_required" -> AccessRequired
            "ready" -> Ready
            "stopped" -> Stopped
            "deleted" -> Deleted
            "purged" -> Purged
            "unmanaged" -> Unmanaged
            else -> Unknown
        }
    }
}

internal data class DiscoverMount(
    val id: String,
    val path: String,
    val name: String,
    val filesystem: String,
    val availableBytes: Long?,
    val database: Boolean,
    val raid: String,
    val deviceGroup: String,
    val installPath: String? = null,
    val ssd: Boolean? = null,
    val needsStorageAccess: Boolean = false,
)

internal enum class DiscoverOperation(val action: String, val label: String) {
    Start("start", "Start"),
    Restart("restart", "Restart"),
    Stop("stop", "Stop"),
    Delete("delete", "Remove app"),
    Purge("delete-data", "Delete app and data");

    fun applicable(snapshot: DiscoverSnapshot): Boolean = when (this) {
        Start -> snapshot.state in setOf(DiscoverState.Stopped, DiscoverState.Deleted)
        Restart, Stop -> snapshot.state in setOf(DiscoverState.Ready, DiscoverState.AccessRequired)
        Delete -> snapshot.canDelete && snapshot.state in setOf(DiscoverState.Ready, DiscoverState.AccessRequired, DiscoverState.Stopped)
        Purge -> snapshot.canPurge && snapshot.state in setOf(DiscoverState.Ready, DiscoverState.AccessRequired,
            DiscoverState.Stopped, DiscoverState.Deleted)
    }
}

internal enum class DiscoverActivity(val token: String, val title: String) {
    Install("install", "Installing"),
    Start("start", "Starting"),
    Stop("stop", "Stopping"),
    Restart("restart", "Restarting"),
    Update("update", "Updating"),
    Remove("remove", "Removing"),
    Restore("restore", "Restoring"),
    Delete("delete", "Deleting"),
    Verify("verify", "Checking access");

    companion object {
        fun from(token: String) = entries.firstOrNull { it.token == token }
    }
}

internal data class DiscoverLog(val stage: String, val message: String, val updatedAt: Long?)

internal data class DiscoverCheck(val name: String, val ok: Boolean, val message: String, val required: Boolean)

internal data class DiscoverSnapshot(
    val ok: Boolean,
    val state: DiscoverState,
    val jobId: String,
    val stage: String,
    val message: String,
    val version: String,
    val url: String?,
    val checks: List<DiscoverCheck>,
    val mounts: List<DiscoverMount>,
    val defaultTimezone: String,
    val mlSupported: Boolean?,
    val manualUpdate: Boolean,
    val log: List<DiscoverLog>,
    val port: Int?,
    val installPath: String?,
    val operation: DiscoverActivity? = null,
    val catalogVersion: String? = null,
    val startBlocked: String? = null,
    val canDelete: Boolean = false,
    val canPurge: Boolean = false,
    val canCancel: Boolean = false,
    val operationId: String? = null,
    val progress: Int? = null,
    val downloadedBytes: Long? = null,
    val totalBytes: Long? = null,
    val diagnostics: List<String> = emptyList(),
    val operationCancelled: Boolean = false,
) {
    val lifecycleLabel: String get() {
        if (!state.installing || state == DiscoverState.Cancelling) return state.label
        return operation?.title ?: when (stage) {
            "directories", "release", "credentials", "validate", "pull" -> "Installing"
            "stop" -> "Stopping"
            "start" -> "Starting"
            "restart" -> "Restarting"
            "delete" -> "Deleting"
            else -> state.label
        }
    }

    companion object {
        fun decode(value: JSONObject): DiscoverSnapshot {
            val state = DiscoverState.decode(value.optString("state"))
            val ok = value.optBoolean("ok", false)
            val progress = value.optJSONObject("progress")
            val total = progress?.optLong("totalBytes", -1)?.takeIf { it > 0 }
            val downloaded = progress?.optLong("downloadedBytes", -1)
                ?.takeIf { total != null && it in 0..total }
            val diagnostics = value.optJSONArray("diagnostics")
            return DiscoverSnapshot(
                ok,
                state,
                value.optString("jobId").take(100),
                value.optString("stage").take(100),
                value.optString("message").take(400),
                value.optString("version").take(40),
                value.optString("url").takeIf { ok && state == DiscoverState.Ready && safeDiscoverUrl(it) },
                value.optJSONArray("checks").objects(40).mapNotNull { check ->
                    val name = check.optString("name").trim().take(100).ifEmpty { return@mapNotNull null }
                    DiscoverCheck(name, check.optBoolean("ok"), check.optString("message").take(300),
                        check.optBoolean("required", true))
                },
                value.optJSONArray("mounts").objects(128).mapNotNull { mount ->
                    val id = mount.optString("id").take(128).ifEmpty { return@mapNotNull null }
                    val path = mount.optString("path")
                    if (!absoluteDiscoverPath(path)) return@mapNotNull null
                    DiscoverMount(id, path, mount.optString("name").take(120).ifEmpty { path },
                        mount.optString("filesystem").take(32),
                        mount.optLong("availableBytes", -1).takeIf { it >= 0 },
                        mount.optBoolean("database"), mount.optString("raid").take(32),
                        mount.optString("deviceGroup").take(128),
                        mount.optString("installPath").takeIf(::absoluteDiscoverPath),
                        mount.opt("ssd") as? Boolean, mount.optBoolean("needsStorageAccess"))
                }.distinctBy(DiscoverMount::id),
                value.optString("defaultTimezone").takeIf { it in ZoneId.getAvailableZoneIds() } ?: "Etc/UTC",
                if (value.has("mlSupported") && !value.isNull("mlSupported")) value.optBoolean("mlSupported") else null,
                value.optBoolean("manualUpdate"),
                value.optJSONArray("logs").objects(40).map { log ->
                    DiscoverLog(log.optString("stage").take(80), log.optString("message").take(300),
                        log.optLong("updatedAt", 0).takeIf { it in 1..253_402_300_799 })
                }.filter { it.stage.isNotBlank() || it.message.isNotBlank() },
                value.optJSONObject("config")?.optInt("port")?.takeIf { it in 1024..65535 },
                value.optString("installPath").takeIf(::absoluteDiscoverPath)
                    ?: value.optJSONObject("config")?.optString("installPath")?.takeIf(::absoluteDiscoverPath),
                DiscoverActivity.from(value.optString("operation")),
                value.optString("catalogVersion").takeIf { stableImmichVersion.matches(it) },
                value.optString("startBlocked").trim().take(240).takeIf(String::isNotEmpty),
                value.optBoolean("canDelete"),
                value.optBoolean("canPurge"),
                value.optBoolean("canCancel"),
                value.optString("operationId").takeIf(cancelJobId::matches),
                progress?.optInt("percent", -1)?.takeIf { it in 0..100 }?.let {
                    if (ok && state in setOf(DiscoverState.Ready, DiscoverState.AccessRequired)) it else it.coerceAtMost(99)
                },
                downloaded,
                total?.takeIf { downloaded != null },
                List(minOf(diagnostics?.length() ?: 0, 8)) { diagnostics?.optString(it).orEmpty().take(400) }
                    .filter(String::isNotBlank),
                value.optBoolean("operationCancelled"),
            )
        }
    }
}

internal data class ImmichSetup(val drive: String) {
    fun encode(action: String): JSONObject {
        require(action == "preflight" || action == "install")
        require(drive.matches(driveId))
        return JSONObject().put("action", action).put("drive", drive)
    }

    fun validFor(mounts: List<DiscoverMount>): Boolean =
        drive.matches(driveId) && mounts.any { it.id == drive && it.database }

    private companion object { val driveId = Regex("[0-9a-f]{64}") }
}

/** One repository per verified account and pairing. Mutations are never replayed automatically. */
internal class DiscoverRepository(
    val storageAccount: String? = null,
    private val authorizeStorage: (suspend (String, suspend () -> CharArray?) -> Unit)? = null,
    private val request: suspend (JSONObject) -> JSONObject,
) {
    private val lock = Mutex()
    @Volatile private var cached: DiscoverSnapshot? = null
    @Volatile private var cancellationAwaitingStatus: String? = null

    fun cached(): DiscoverSnapshot? = cached

    fun pendingCancellation(): String? = cancellationAwaitingStatus

    suspend fun status(): DiscoverSnapshot = lock.withLock {
        val result = DiscoverSnapshot.decode(request(JSONObject().put("action", "status")))
        if (result.ok && result.state != DiscoverState.Unknown) {
            cached = result
            cancellationAwaitingStatus = null
        }
        result
    }

    suspend fun cancel(snapshot: DiscoverSnapshot): DiscoverSnapshot = lock.withLock {
        require(snapshot.ok && snapshot.canCancel && cancelJobId.matches(snapshot.jobId))
        cancellationAwaitingStatus = snapshot.jobId
        val response = DiscoverSnapshot.decode(request(JSONObject()
            .put("action", "cancel").put("jobId", snapshot.jobId).put("operationId", snapshot.operationId)))
        if (response.ok) {
            require(response.jobId == snapshot.jobId && response.state in setOf(
                DiscoverState.Cancelling, DiscoverState.Cancelled, DiscoverState.CleanupFailed))
            cached = response
        }
        cancellationAwaitingStatus = null
        response
    }

    suspend fun prepareStorage(setup: ImmichSetup, onPassword: suspend () -> CharArray?) {
        val mounts = cached?.mounts.orEmpty()
        require(setup.validFor(mounts) && mounts.any { it.id == setup.drive && it.needsStorageAccess })
        val authorize = requireNotNull(authorizeStorage) { "Storage authorization is unavailable. Reconnect and retry." }
        authorize(setup.drive, onPassword)
    }

    suspend fun preflight(setup: ImmichSetup): DiscoverSnapshot = exchange(setup.encode("preflight"), cache = false)

    suspend fun install(setup: ImmichSetup): DiscoverSnapshot = exchange(setup.encode("install"), cache = true)

    suspend fun retry(jobId: String): DiscoverSnapshot {
        require(jobId.isNotBlank())
        return exchange(JSONObject().put("action", "retry").put("jobId", jobId), cache = true)
    }

    suspend fun operate(operation: DiscoverOperation, snapshot: DiscoverSnapshot, confirmation: String? = null): DiscoverSnapshot {
        require(snapshot.ok && snapshot.jobId.isNotBlank() && operation.applicable(snapshot))
        val payload = JSONObject().put("action", operation.action).put("jobId", snapshot.jobId)
        if (operation == DiscoverOperation.Purge) {
            require(confirmation == "DELETE IMMICH")
            payload.put("confirmation", confirmation)
        }
        return exchange(payload, cache = true)
    }

    suspend fun release(refresh: Boolean): DiscoverRelease = lock.withLock {
        DiscoverRelease.decode(request(JSONObject().put("action", "release").put("refresh", refresh)))
    }

    suspend fun update(snapshot: DiscoverSnapshot, release: DiscoverRelease): DiscoverSnapshot {
        val version = requireNotNull(release.version)
        require(snapshot.ok && snapshot.jobId.isNotBlank() &&
            snapshot.state in setOf(DiscoverState.Ready, DiscoverState.AccessRequired) && release.state == "available")
        return exchange(JSONObject().put("action", "update").put("jobId", snapshot.jobId)
            .put("version", version).put("reviewed", true), cache = true)
    }

    private suspend fun exchange(payload: JSONObject, cache: Boolean): DiscoverSnapshot = lock.withLock {
        val response = DiscoverSnapshot.decode(request(payload))
        if (cache && response.ok && response.state != DiscoverState.Unknown) cached = response
        response
    }
}

internal data class DiscoverRelease(val state: String, val version: String?, val url: String?,
    val notes: String, val message: String?, val checkedAt: Long?, val installedVersion: String? = null) {
    companion object {
        fun decode(value: JSONObject): DiscoverRelease {
            val state = value.optString("state")
            val version = value.optString("version").takeIf(stableImmichVersion::matches)
            val url = version?.let(::immichReleaseUrl)?.takeIf { it == value.optString("url") }
            val message = value.optString("message").take(400).takeIf(String::isNotBlank)
            if (!value.optBoolean("ok")) {
                val detail = if (message == "Unknown action or deployment.")
                    "This server has an older Discover helper. Run Nexora Update or Repair on the server."
                else message ?: "The server did not complete the update check."
                return DiscoverRelease("unavailable", null, null, "", detail, null)
            }
            if (state !in setOf("available", "blocked", "current", "not_installed", "unavailable") ||
                state in setOf("available", "blocked", "current") && url == null) {
                return DiscoverRelease("unavailable", null, null, "", "The app update check is unavailable.", null)
            }
            return DiscoverRelease(state, version, url, value.optString("notes").take(12000),
                message,
                value.optLong("checkedAt", 0L).takeIf { it in 1..253_402_300_799 },
                value.optString("installedVersion").takeIf(stableImmichVersion::matches))
        }
    }
}

private val cancelJobId = Regex("[a-f0-9]{32}")

private val stableImmichVersion = Regex("v[0-9]{1,6}\\.[0-9]{1,6}\\.[0-9]{1,6}")

internal fun immichReleaseUrl(version: String): String? =
    version.takeIf(stableImmichVersion::matches)?.let { "https://github.com/immich-app/immich/releases/tag/$it" }

internal fun newerImmichCatalogVersion(installed: String, candidate: String?): String? {
    if (!stableImmichVersion.matches(installed) || candidate == null || !stableImmichVersion.matches(candidate)) return null
    val currentParts = installed.removePrefix("v").split('.')
    val candidateParts = candidate.removePrefix("v").split('.')
    val change = currentParts.indices.firstOrNull { currentParts[it].toInt() != candidateParts[it].toInt() }
        ?: return null
    return candidate.takeIf { candidateParts[change].toInt() > currentParts[change].toInt() }
}

internal fun safeDiscoverUrl(value: String): Boolean = value.length <= 2_048 && runCatching {
    val url = URI(value)
    url.scheme.equals("https", ignoreCase = true) && url.host != null && url.userInfo == null &&
        url.fragment == null && url.rawQuery == null && (url.port == -1 || url.port in 1..65535)
}.getOrDefault(false)

internal fun managedDiscoverUrl(
    report: JSONObject, pairedAddress: String, upstreamPort: Int, now: Long = System.currentTimeMillis(),
): String? {
    if (now - report.optLong("checked_at_ms") !in 0..150_000) return null
    return report.optJSONArray("applications").objects(128).asSequence()
        .filter { it.optString("project") == "nexora-immich" }
        .flatMap { it.optJSONArray("endpoints").objects(32).asSequence() }
        .filter { it.optBoolean("managed") && it.optInt("host_port") == upstreamPort &&
            it.optString("status") in setOf("managed", "expiring") }
        .map { it.optString("url") }
        .firstOrNull { value ->
            safeDiscoverUrl(value) && URI(value).let { it.host == pairedAddress &&
                it.port in 18443..18542 && it.path in setOf("", "/") }
        }
}

private fun absoluteDiscoverPath(path: String): Boolean = path.length in 1..1024 && path.startsWith("/") &&
    (path == "/" || path.substring(1).split('/').all { part ->
        part.isNotEmpty() && part != "." && part != ".." && part.none { it.isISOControl() }
    })

private fun JSONArray?.objects(limit: Int): List<JSONObject> {
    if (this == null) return emptyList()
    return (0 until minOf(length(), limit)).mapNotNull { optJSONObject(it) }
}
