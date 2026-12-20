package io.nexora.mock.backup

import org.json.JSONObject

internal val backgroundBackupId = Regex("[0-9a-f]{32}")

internal data class BackgroundBackupJob(
    val id: String,
    val operation: String,
    val status: String,
    val stage: String?,
    val started: Long?,
    val finished: Long?,
    val snapshotId: Long?,
    val error: String?,
) {
    val active get() = status == "queued" || status == "running"
    val success get() = status == "succeeded" && (operation != "create" || snapshotId != null)
    val label get() = when (status) {
        "queued" -> "Queued"
        "running" -> when (stage) {
            "snapshotting", "creating_snapshot" -> "Creating snapshot"
            "sending", "receiving", "replicating" -> "Replicating backup"
            "backing_up" -> "Creating backup"
            "verifying" -> "Verifying"
            "retention" -> "Applying retention"
            else -> "Checking source and destination"
        }
        "succeeded" -> if (success) "Completed" else "Unconfirmed"
        "failed" -> "Failed"
        "interrupted" -> "Interrupted"
        else -> "Unconfirmed"
    }
    val detail get() = error ?: snapshotId?.takeIf { success }?.let { "Restore point #$it verified." }
}

internal data class BackgroundBackupStatus(val job: BackgroundBackupJob?, val error: String?) {
    companion object {
        fun decode(body: JSONObject, expected: String?): BackgroundBackupStatus {
            require(body.optInt("protocol") == 1 && body.has("job"))
            val job = body.optJSONObject("job")?.let {
                val id = it.getString("id")
                require(backgroundBackupId.matches(id) && (expected == null || id == expected))
                val operation = it.getString("operation")
                val status = it.getString("status")
                require(operation in setOf("create", "run_backup", "run_sources") &&
                    status in setOf("queued", "running", "succeeded", "failed", "interrupted"))
                BackgroundBackupJob(id, operation, status, it.text("stage"), it.time("started_at_ms"),
                    it.time("finished_at_ms"), it.time("snapshot_id")?.takeIf { number -> number > 0 }, it.text("error"))
            }
            require(body.isNull("job") || job != null)
            return BackgroundBackupStatus(job, body.text("error"))
        }
    }
}

private fun JSONObject.text(key: String): String? = (opt(key) as? String)?.takeIf { it.isNotBlank() }?.take(320)
private fun JSONObject.time(key: String): Long? = when (val value = opt(key)) {
    is Int -> value.toLong().takeIf { it >= 0 }
    is Long -> value.takeIf { it >= 0 }
    else -> null
}

internal val BackupOperation.backgroundCreation: Boolean
    get() = this is BackupOperation.Create || this is BackupOperation.RunSources ||
        this is BackupOperation.RegisteredJob && !verify
