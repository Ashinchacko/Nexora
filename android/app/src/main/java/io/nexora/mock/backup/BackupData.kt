package io.nexora.mock.backup

import io.nexora.mock.design.formatBytes
import io.nexora.mock.monitoring.stampLabel
import java.time.Instant
import java.util.Locale
import org.json.JSONArray
import org.json.JSONObject

internal data class BackupReport(
    val ui: BackupUi,
    val status: String,
    val filesystem: String?,
    val alert: String?,
    val alertCode: String?,
    val upgradeRestoreSupported: Boolean,
    val rootConfigVerified: Boolean? = null,
) {
    val configured get() = rootConfigVerified ?: (status in setOf("active", "disabled", "schedule_unverified"))

    companion object {
        fun decode(data: JSONObject): BackupReport {
            val status = data.getString("status")
            val root = data.optJSONObject("root") ?: JSONObject()
            val filesystem = root.label("filesystem")
            val label = when (status) {
                "active" -> "Active"
                "disabled" -> "Disabled"
                "not_configured" -> "Not configured"
                "unsupported" -> "Unsupported filesystem"
                "failed" -> "Failed"
                "snapshot_running" -> "Snapshot running"
                "cleanup_running" -> "Cleanup running"
                "schedule_unverified" -> "Schedule unavailable"
                else -> "Server unavailable"
            }
            val health = listOf(
                "Status" to when {
                    data.optBoolean("snapshot_running") -> "Snapshot running"
                    data.optBoolean("cleanup_running") -> "Cleanup running"
                    else -> label
                },
                "Root filesystem" to (filesystem ?: "Unavailable"),
                "Root subvolume" to (root.label("subvolume") ?: "Unavailable"),
                "Root mount point" to (root.label("mount_point") ?: "Unavailable"),
                "Btrfs UUID" to (root.label("uuid") ?: "Unavailable"),
                "Snapper configuration" to (data.label("config") ?: "Unavailable"),
                "Last snapshot attempt" to data.timestamp("last_attempt_ms"),
                "Last successful snapshot" to data.timestamp("last_success_ms"),
                "Next scheduled snapshot" to data.timestamp("next_snapshot_ms"),
                "Restore points" to (data.integer("snapshot_count")?.toString() ?: "Unavailable"),
                "Automatic snapshots" to data.switchLabel("automatic_snapshots"),
                "Automatic cleanup" to data.switchLabel("automatic_cleanup"),
                "Filesystem free space" to formatBytes(root.integer("free_bytes")),
                "Exclusive snapshot storage" to formatBytes(data.integer("exclusive_bytes")),
            )
            val coverage = buildList {
                add("The root snapshot includes data stored directly in its subvolume. Separate mounts and nested subvolumes are excluded.")
                for (item in data.optJSONArray("coverage").objects(250)) {
                    val mount = item.label("mount_point") ?: continue
                    add(listOfNotNull(mount, item.label("filesystem"), item.label("subvolume"), "Outside the root snapshot").joinToString(" · "))
                }
            }
            val snapshots = data.optJSONArray("snapshots").objects(1000).mapNotNull { item ->
                val id = item.integer("id")?.takeIf { it > 0 } ?: return@mapNotNull null
                val kind = item.label("type") ?: "Unavailable"
                val classification = when (item.label("classification")) {
                    "pre_update", "pre-update" -> "Pre-update"
                    "post_update", "post-update" -> "Post-update"
                    "automatic" -> "Automatic"
                    "manual" -> "Manual"
                    "permanent" -> "Permanent"
                    "important" -> "Important"
                    else -> "Unavailable"
                }
                BackupSnapshot(id, item.label("description") ?: "No description", item.timestamp("created_at_ms"),
                    kind, classification, item.label("cleanup") ?: "None",
                    item.integer("exclusive_bytes")?.let(::formatBytes),
                    canDelete = kind.equals("single", true) && item.opt("active") == false && item.opt("default") == false)
            }.distinctBy { it.id }
            val rawSettings = data.optJSONObject("settings") ?: JSONObject()
            val settings = settingNames.mapValues { rawSettings.label(it.key) ?: "Unavailable" }
            val (code, alert) = when {
                data.label("cleanup_service") == "failed" -> "cleanup" to "Snapper cleanup reported a failure."
                data.label("timeline_service") == "failed" -> "automatic" to "The automatic Snapper service reported a failure."
                status == "failed" -> "status" to "System snapshot status could not be verified."
                (root.integer("free_bytes") ?: Long.MAX_VALUE) < 512L * 1024 * 1024 ->
                    "space" to "The system filesystem has less than 512 MiB free."
                status == "disabled" -> "disabled" to "Automatic system snapshots are disabled."
                else -> null to null
            }
            val notice = when {
                status == "unsupported" -> "System snapshots require a compatible Btrfs root filesystem."
                data.optBoolean("snapshots_truncated") -> "Showing the most recent restore points within the server report limit."
                else -> alert
            }
            return BackupReport(BackupUi(health, coverage, snapshots,
                settings = settings.map { (key, value) -> requireNotNull(settingNames[key]) to value } +
                    ("Quota accounting" to data.switchLabel("quota_accounting")),
                settingValues = settings.filterValues { it != "Unavailable" }, loading = false, result = notice,
                timelineHourly = data.optString("timeline_interval") == "hourly",
                registeredBackups = data.optJSONObject("independent")?.let { value ->
                    runCatching { decodeRegisteredBackups(value) }.getOrNull()
                }),
                status, filesystem, alert, code, data.optBoolean("upgrade_restore_supported"),
                data.opt("root_config_verified") as? Boolean)
        }
    }
}

private val settingNames = linkedMapOf(
    "TIMELINE_CREATE" to "Hourly snapshots", "TIMELINE_CLEANUP" to "Timeline cleanup",
    "NUMBER_CLEANUP" to "Manual snapshot cleanup", "TIMELINE_LIMIT_HOURLY" to "Hourly retention",
    "TIMELINE_LIMIT_DAILY" to "Daily retention", "TIMELINE_LIMIT_WEEKLY" to "Weekly retention",
    "TIMELINE_LIMIT_MONTHLY" to "Monthly retention", "TIMELINE_LIMIT_YEARLY" to "Yearly retention",
    "NUMBER_LIMIT" to "Normal manual retention", "NUMBER_LIMIT_IMPORTANT" to "Important retention",
    "SPACE_LIMIT" to "Snapshot space threshold", "FREE_LIMIT" to "Free-space threshold",
)

internal data class BackupJob(val id: String, val state: String, val operation: String, val finished: Long?,
    val exitStatus: Int?, val summary: String? = null, val started: Long? = null) {
    val active get() = state == "starting" || state == "running"
    val success get() = state == "succeeded" && exitStatus == 0
    val result get() = when {
        active -> "Open the operation terminal to authorize the backup request."
        success && operation in setOf("run_backup", "verify_backup", "run_sources") ->
            "Request accepted. Check the job report for the result."
        success && operation == "registered_schedule" -> "Backup schedule saved."
        success -> summary ?: "The server recorded a successful snapshot operation."
        state == "failed" -> "The server recorded a failed snapshot operation${exitStatus?.let { " (exit $it)" }.orEmpty()}."
        state == "interrupted" -> "The server restarted during the snapshot operation."
        else -> "The snapshot operation result could not be verified."
    }
}

internal data class BackupJobs(val job: BackupJob?, val error: String?, val busy: Boolean) {
    companion object {
        fun decode(json: JSONObject): BackupJobs {
            val job = json.optJSONObject("job")?.let {
                BackupJob(it.getString("id"), it.getString("state"), it.getString("operation"),
                    it.integer("finished_at_ms"), it.integer("exit_status")?.toInt(), it.label("summary"),
                    it.integer("started_at_ms"))
            }
            return BackupJobs(job, json.label("error"), json.getBoolean("busy"))
        }
    }
}

internal fun BackupOperation.payload(): ByteArray = JSONObject().apply {
    fun retention(value: BackupRetention) { put("retention", value.name.lowercase(Locale.ROOT)) }
    when (val operation = this@payload) {
        is BackupOperation.Create -> { put("op", "create"); put("description", operation.description); retention(operation.retention) }
        is BackupOperation.EditDescription -> { put("op", "description"); put("id", operation.id); put("description", operation.description) }
        is BackupOperation.SetRetention -> { put("op", "retention"); put("id", operation.id); retention(operation.retention) }
        is BackupOperation.Delete -> { put("op", "delete"); put("ids", JSONArray(operation.ids)) }
        is BackupOperation.Compare -> { put("op", "compare"); put("id", operation.id) }
        is BackupOperation.RegisteredJob -> {
            put("op", if (operation.verify) "verify_backup" else "run_backup")
            put("job", operation.id)
        }
        is BackupOperation.RunSources -> { put("op", "run_sources"); put("jobs", JSONArray(operation.ids)) }
        is BackupOperation.ApplyRegisteredSettings -> {
            put("op", "registered_schedule"); put("job", operation.id)
            put("calendar", operation.calendar ?: JSONObject.NULL)
            operation.retention?.let { put("retention_counts", JSONObject(it)) }
        }
        BackupOperation.Configure -> put("op", "configure")
        is BackupOperation.ApplySettings -> { put("op", "settings"); put("settings", JSONObject(operation.values)) }
    }
}.toString().toByteArray(Charsets.UTF_8)

private fun JSONArray?.objects(limit: Int): List<JSONObject> =
    if (this == null) emptyList() else (0 until length().coerceAtMost(limit)).mapNotNull(::optJSONObject)
private fun JSONObject.label(key: String): String? = (opt(key) as? String)?.takeIf { it.isNotBlank() }
private fun JSONObject.integer(key: String): Long? = (opt(key) as? Number)?.toLong()?.takeIf { it >= 0 }
private fun JSONObject.timestamp(key: String): String = integer(key)?.let { stampLabel.format(Instant.ofEpochMilli(it)) } ?: "Unavailable"
private fun JSONObject.switchLabel(key: String): String = when (opt(key)) {
    true -> "Enabled"
    false -> "Disabled"
    else -> "Unavailable"
}
