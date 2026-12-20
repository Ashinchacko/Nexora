package io.nexora.mock.apps.live

import java.net.URI
import java.time.ZoneId
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject

internal enum class DiscoverState(val label: String) {
    Idle("Available"),
    Queued("Installing"),
    Running("Installing"),
    Failed("Installation failed"),
    AccessRequired("Configuration required"),
    Ready("Installed"),
    Stopped("Stopped"),
    Unmanaged("Configuration required"),
    Unknown("Status unavailable");

    val installing: Boolean get() = this == Queued || this == Running

    companion object {
        fun decode(value: String): DiscoverState = when (value) {
            "idle" -> Idle
            "queued" -> Queued
            "running" -> Running
            "failed" -> Failed
            "access_required" -> AccessRequired
            "ready" -> Ready
            "stopped" -> Stopped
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
)

internal enum class DiscoverOperation(val action: String, val label: String) {
    Start("start", "Start"),
    Restart("restart", "Restart"),
    Stop("stop", "Stop");

    fun applicable(state: DiscoverState): Boolean = when (this) {
        Start -> state == DiscoverState.Stopped
        Restart, Stop -> state == DiscoverState.Ready || state == DiscoverState.AccessRequired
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
    val backupMessage: String,
    val backupAt: Long?,
) {
    companion object {
        fun decode(value: JSONObject): DiscoverSnapshot {
            val state = DiscoverState.decode(value.optString("state"))
            val ok = value.optBoolean("ok", false)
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
                        mount.optString("deviceGroup").take(128))
                }.distinctBy(DiscoverMount::id),
                value.optString("defaultTimezone").takeIf { it in ZoneId.getAvailableZoneIds() } ?: "Etc/UTC",
                if (value.has("mlSupported") && !value.isNull("mlSupported")) value.optBoolean("mlSupported") else null,
                value.optBoolean("manualUpdate"),
                value.optJSONArray("logs").objects(40).map { log ->
                    DiscoverLog(log.optString("stage").take(80), log.optString("message").take(300),
                        log.optLong("updatedAt", 0).takeIf { it in 1..253_402_300_799 })
                }.filter { it.stage.isNotBlank() || it.message.isNotBlank() },
                value.optString("backupMessage").take(300),
                value.optLong("backupAt", 0).takeIf { it in 1..253_402_300_799 },
            )
        }
    }
}

internal data class ImmichSetup(
    val media: String,
    val database: String,
    val backup: String,
    val mediaPath: String = "",
    val databasePath: String = "",
    val backupPath: String = "",
    val timezone: String = "Etc/UTC",
    val ml: Boolean = false,
    val port: Int = 2283,
    val backupEnabled: Boolean = true,
    val backupFrequency: String = "daily",
    val retention: Int = 7,
    val weeklyRetention: Int = 4,
    val monthlyRetention: Int = 3,
) {
    fun encode(action: String): JSONObject = JSONObject()
        .put("action", action)
        .put("media", media)
        .put("database", database)
        .put("backup", if (backupEnabled) backup else "")
        .put("mediaPath", mediaPath)
        .put("databasePath", databasePath)
        .put("backupPath", if (backupEnabled) backupPath else "")
        .put("timezone", timezone)
        .put("ml", ml)
        .put("port", port)
        .put("backupEnabled", backupEnabled)
        .put("backupFrequency", if (backupEnabled) backupFrequency else "daily")
        .put("retention", if (backupEnabled && backupFrequency == "daily") retention else 7)
        .put("weeklyRetention", if (backupEnabled) weeklyRetention else 4)
        .put("monthlyRetention", if (backupEnabled) monthlyRetention else 3)

    fun validFor(mounts: List<DiscoverMount>): Boolean {
        val targets = mounts.associateBy(DiscoverMount::id)
        val mediaMount = targets[media] ?: return false
        val dbMount = targets[database]?.takeIf(DiscoverMount::database) ?: return false
        if (!validDiscoverFolder(mediaMount.path, mediaPath) || !validDiscoverFolder(dbMount.path, databasePath)) return false
        if (backupEnabled) {
            val backupMount = targets[backup] ?: return false
            if (!validDiscoverFolder(backupMount.path, backupPath) ||
                backupFrequency !in setOf("daily", "weekly") ||
                (backupFrequency == "daily" && retention !in 1..30) ||
                weeklyRetention !in 0..52 || monthlyRetention !in 0..24
            ) return false
        }
        return port in 1024..65535 && timezone in ZoneId.getAvailableZoneIds()
    }
}

/** One repository per verified account and pairing. A missing response never replays an install request. */
internal class DiscoverRepository(private val request: suspend (JSONObject) -> JSONObject) {
    private val lock = Mutex()
    @Volatile private var cached: DiscoverSnapshot? = null

    fun cached(): DiscoverSnapshot? = cached

    suspend fun status(): DiscoverSnapshot = exchange(JSONObject().put("action", "status"), cache = true)

    suspend fun preflight(setup: ImmichSetup): DiscoverSnapshot = exchange(setup.encode("preflight"), cache = false)

    suspend fun install(setup: ImmichSetup): DiscoverSnapshot = exchange(setup.encode("install"), cache = true)

    suspend fun retry(jobId: String): DiscoverSnapshot {
        require(jobId.isNotBlank())
        return exchange(JSONObject().put("action", "retry").put("jobId", jobId), cache = true)
    }

    suspend fun operate(operation: DiscoverOperation, snapshot: DiscoverSnapshot): DiscoverSnapshot {
        require(snapshot.ok && snapshot.jobId.isNotBlank() && operation.applicable(snapshot.state))
        return exchange(JSONObject().put("action", operation.action).put("jobId", snapshot.jobId), cache = true)
    }

    private suspend fun exchange(payload: JSONObject, cache: Boolean): DiscoverSnapshot = lock.withLock {
        val response = DiscoverSnapshot.decode(request(payload))
        if (cache && response.ok && response.state != DiscoverState.Unknown) cached = response
        response
    }
}

internal fun safeDiscoverUrl(value: String): Boolean = value.length <= 2_048 && runCatching {
    val url = URI(value)
    url.scheme.equals("https", ignoreCase = true) && url.host != null && url.userInfo == null &&
        url.fragment == null && url.rawQuery == null && (url.port == -1 || url.port in 1..65535)
}.getOrDefault(false)

private fun absoluteDiscoverPath(path: String): Boolean = path.length in 1..1024 && path.startsWith("/") &&
    (path == "/" || path.substring(1).split('/').all { part ->
        part.isNotEmpty() && part != "." && part != ".." && part.none { it.isISOControl() }
    })

internal fun validDiscoverFolder(mount: String, path: String): Boolean =
    path.isEmpty() || (absoluteDiscoverPath(path) &&
        (path == mount || path.startsWith(mount.trimEnd('/') + "/")))

private fun JSONArray?.objects(limit: Int): List<JSONObject> {
    if (this == null) return emptyList()
    return (0 until minOf(length(), limit)).mapNotNull { optJSONObject(it) }
}
